package com.reajason.javaweb.playframework.injector;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Injects a Netty {@code ChannelInboundHandler} into the pipelines built by Play's bundled
 * {@code play-netty-server} backend.
 *
 * <p>Play's Netty backend does not route requests through an Akka/Pekko {@code MapAsync} stage,
 * so the Akka/Pekko injector can never see a request there. Play builds one pipeline per
 * accepted connection ({@code decoder -> encoder -> decompressor -> http-handler ->
 * request-handler}) plus a server-channel pipeline that publishes accepted {@code Channel}
 * objects to the Play channel sink. This injector:
 *
 * <ul>
 *   <li>walks the live Netty event loops through
 *       {@code SingleThreadEventLoop#registeredChannelsIterator()} to find the pipelines that
 *       already exist at injection time;</li>
 *   <li>adds a handler before {@code http-handler} on every accepted-connection pipeline, where
 *       raw {@code HttpRequest}/{@code HttpContent} messages are visible and an intercepted
 *       request never reaches Play's own handler;</li>
 *   <li>adds a small handler at the head of the server-channel pipeline so connections accepted
 *       later get the same handler when they are registered.</li>
 * </ul>
 *
 * <p>Everything Netty-specific is reached reflectively: the plugin must not compile against the
 * target's Netty version. Like the Akka/Pekko injector this class ships as a single class with
 * no inner classes, because the injector is delivered as one class file.
 */
public final class PlayNettyInjector implements InvocationHandler {

    private static final String[] PLAY_NETTY_CLASSES = {
            "play.core.server.NettyServer",
            "play.core.server.netty.PlayRequestHandler"
    };

    private static final String ANCHOR_HANDLER = "http-handler";
    private static final String REQUEST_HANDLER_PREFIX = "play-shell";
    private static final String ACCEPT_HANDLER_PREFIX = "play-shell-accept";
    private static final String INIT_HANDLER_PREFIX = "play-shell-init";

    private static final int MAX_VISITED = 1000000;
    private static final int MAX_ARRAY_ITEMS = 4096;
    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    private static final long MAX_SCAN_MILLIS = 15000L;

    private final Map<Object, Object> acceptHandlers =
            Collections.synchronizedMap(new IdentityHashMap<Object, Object>());
    private final Map<Object, Object> initHandlers =
            Collections.synchronizedMap(new IdentityHashMap<Object, Object>());
    private final Map<Object, Object> shellHandlers =
            Collections.synchronizedMap(new IdentityHashMap<Object, Object>());
    private final Map<Object, Object[]> tasks =
            Collections.synchronizedMap(new IdentityHashMap<Object, Object[]>());
    private final Map<Object, Object[]> pending =
            Collections.synchronizedMap(new IdentityHashMap<Object, Object[]>());
    private final Set<Object> processedPipelines =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()));
    private final Map<Class<?>, Field[]> fieldCache = new HashMap<Class<?>, Field[]>();

    private ClassLoader targetLoader;
    private Class<?> channelClass;
    private Class<?> serverChannelClass;
    private Class<?> eventLoopClass;
    private Class<?> channelPipelineClass;
    private Class<?> channelHandlerClass;
    private Class<?> channelHandlerContextClass;
    private Class<?> channelInboundHandlerClass;
    private Class<?> httpRequestClass;
    private Class<?> httpContentClass;
    private Class<?> fullHttpRequestClass;
    private Class<?> lastHttpContentClass;
    private Class<?> httpVersionClass;
    private Class<?> httpMethodClass;
    private Class<?> byteBufClass;
    private Class<?> httpHeadersClass;
    private Class<?> referenceCountUtilClass;

    private Object shell;
    private volatile Method shellHandle;
    private volatile Method shellMatches;
    private String requestHandlerName;
    private String acceptHandlerName;
    private String initHandlerName;
    private int installed;
    private int alreadyInstalled;
    private boolean nettyDetected;
    private boolean failureLogged;

    public PlayNettyInjector() {
        try {
            inject();
        } catch (Throwable e) {
            log(e);
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            throw new IllegalStateException("Play Netty injector failed: " + e, e);
        }
    }

    public String getUrlPattern() {
        return "/*";
    }

    public String getClassName() {
        return "";
    }

    public String getBase64String() {
        return "";
    }

    private void inject() throws Exception {
        targetLoader = Thread.currentThread().getContextClassLoader();
        if (targetLoader == null) {
            targetLoader = PlayNettyInjector.class.getClassLoader();
        }
        try {
            resolveNettyTypes();
        } catch (Throwable e) {
            throw new IllegalStateException("Play Netty classes are not on the target classpath "
                    + "(expected play-netty-server); use shellType AkkaHandler or PekkoHandler "
                    + "for the Akka/Pekko HTTP backends.", e);
        }
        shell = loadShell();
        configureHandlerNames();
        scan();
        if (installed == 0 && alreadyInstalled == 0) {
            String provider = nettyProvider();
            throw new IllegalStateException("Play Netty handler was not installed: no Netty "
                    + "ChannelPipeline carrying Play's '" + ANCHOR_HANDLER + "' handler was found"
                    + (nettyDetected ? " (Netty channels exist but no Play request pipeline was reachable)" : "")
                    + ". "
                    + (provider != null
                    ? "play.server.provider=" + provider + " but the Play server pipeline was not reachable."
                    : "The target does not appear to run Play's Netty backend; use shellType "
                    + "AkkaHandler or PekkoHandler instead."));
        }
        System.out.println("[playframework] injected into " + installed + " Netty pipeline(s)"
                + (alreadyInstalled > 0 ? ", " + alreadyInstalled + " already installed" : ""));
    }

    private void resolveNettyTypes() throws Exception {
        channelClass = loadType("io.netty.channel.Channel");
        serverChannelClass = loadType("io.netty.channel.ServerChannel");
        eventLoopClass = loadType("io.netty.channel.EventLoop");
        channelPipelineClass = loadType("io.netty.channel.ChannelPipeline");
        channelHandlerClass = loadType("io.netty.channel.ChannelHandler");
        channelHandlerContextClass = loadType("io.netty.channel.ChannelHandlerContext");
        channelInboundHandlerClass = loadType("io.netty.channel.ChannelInboundHandler");
        httpRequestClass = loadType("io.netty.handler.codec.http.HttpRequest");
        httpContentClass = loadType("io.netty.handler.codec.http.HttpContent");
        fullHttpRequestClass = loadType("io.netty.handler.codec.http.FullHttpRequest");
        lastHttpContentClass = loadType("io.netty.handler.codec.http.LastHttpContent");
        httpVersionClass = loadType("io.netty.handler.codec.http.HttpVersion");
        httpMethodClass = loadType("io.netty.handler.codec.http.HttpMethod");
        byteBufClass = loadType("io.netty.buffer.ByteBuf");
        httpHeadersClass = loadType("io.netty.handler.codec.http.HttpHeaders");
        referenceCountUtilClass = loadType("io.netty.util.ReferenceCountUtil");
    }

    private Class<?> loadType(String name) throws ClassNotFoundException {
        return Class.forName(name, true, targetLoader);
    }

    private Object loadShell() throws Exception {
        try {
            return Class.forName(getClassName(), true, targetLoader).getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException notInjectedYet) {
            byte[] shellBytes = decompress(Base64.getDecoder().decode(getBase64String()));
            Method defineClass = ClassLoader.class.getDeclaredMethod(
                    "defineClass", byte[].class, int.class, int.class);
            defineClass.setAccessible(true);
            Class<?> shellClass = (Class<?>) defineClass.invoke(
                    targetLoader, shellBytes, 0, shellBytes.length);
            return shellClass.getDeclaredConstructor().newInstance();
        }
    }

    /**
     * Names the Netty handlers after the injected shell class.
     *
     * <p>Every injection samples a new shell class name, so two independently injected shells
     * (say Command and Godzilla) get distinct handler names and can coexist on the same
     * pipeline, each forwarding requests the other matches. Deriving the suffix from the shell
     * class instead of the injector instance keeps the name stable for the two instances the
     * generated static initializer creates, so one delivery still installs a single handler.
     */
    private void configureHandlerNames() {
        String identity = getClassName();
        if (identity == null || identity.isEmpty()) {
            identity = getClass().getName();
        }
        requestHandlerName = REQUEST_HANDLER_PREFIX + ":" + identity;
        acceptHandlerName = ACCEPT_HANDLER_PREFIX + ":" + identity;
        initHandlerName = INIT_HANDLER_PREFIX + ":" + identity;
    }

    // ------------------------------------------------------------------
    // Discovery
    // ------------------------------------------------------------------

    private void scan() {
        List<Object> roots = new ArrayList<Object>();
        roots.add(Thread.currentThread());
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread != null && isCandidateThread(thread)) {
                roots.add(thread);
            }
        }

        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        ArrayDeque<Object> queue = new ArrayDeque<Object>();
        for (Object root : roots) {
            if (root != null) {
                queue.add(root);
            }
        }

        long deadline = System.currentTimeMillis() + MAX_SCAN_MILLIS;
        int visitedCount = 0;
        while (!queue.isEmpty() && visitedCount < MAX_VISITED) {
            if ((visitedCount & 1023) == 0 && System.currentTimeMillis() > deadline) {
                break;
            }
            Object object = queue.poll();
            if (object == null || !visited.add(object)) {
                continue;
            }
            visitedCount++;

            Class<?> type = object.getClass();
            if (type.isArray()) {
                enqueueArray(queue, object);
                continue;
            }
            if (isOneOf(type.getName(), PLAY_NETTY_CLASSES)) {
                nettyDetected = true;
            }
            // Walking the selector would need java.base/sun.nio.ch opens; the event loop
            // exposes its channels directly instead.
            if (eventLoopClass.isInstance(object)) {
                inspectEventLoop(object);
                continue;
            }
            if (channelClass.isInstance(object)) {
                inspectChannel(object);
                continue;
            }
            for (Field field : fieldsOf(type)) {
                try {
                    Object value = field.get(object);
                    if (value != null && traversable(value.getClass())) {
                        queue.add(value);
                    }
                } catch (Throwable ignored) {
                    // inaccessible JDK/third-party internals are not on the path we need
                }
            }
        }
    }

    private void inspectEventLoop(Object eventLoop) {
        try {
            Method channels = eventLoop.getClass().getMethod("registeredChannelsIterator");
            Iterator<?> iterator = (Iterator<?>) channels.invoke(eventLoop);
            while (iterator != null && iterator.hasNext()) {
                Object channel = iterator.next();
                if (channel != null) {
                    inspectChannel(channel);
                }
            }
        } catch (Throwable ignored) {
            // a transport without the iterator is covered by the server-pipeline hook
        }
    }

    private void inspectChannel(Object channel) {
        nettyDetected = true;
        try {
            Object pipeline = channelClass.getMethod("pipeline").invoke(channel);
            if (pipeline == null) {
                return;
            }
            if (serverChannelClass.isInstance(channel)) {
                installAcceptHandler(pipeline);
            } else {
                installRequestHandler(pipeline);
            }
        } catch (Throwable ignored) {
            // one connection failing must not abort the remaining pipelines
        }
    }

    private void installRequestHandler(Object pipeline) {
        try {
            Object anchor = channelPipelineClass.getMethod("get", String.class).invoke(pipeline, ANCHOR_HANDLER);
            if (anchor == null || processedPipelines.contains(pipeline)) {
                return;
            }
            processedPipelines.add(pipeline);
            Object existing = channelPipelineClass.getMethod("get", String.class)
                    .invoke(pipeline, requestHandlerName);
            if (existing != null) {
                alreadyInstalled++;
                return;
            }
            Object handler = newInboundHandler();
            shellHandlers.put(handler, Boolean.TRUE);
            channelPipelineClass
                    .getMethod("addBefore", String.class, String.class, channelHandlerClass)
                    .invoke(pipeline, ANCHOR_HANDLER, requestHandlerName, handler);
            installed++;
        } catch (Throwable ignored) {
            // one pipeline failing must not abort the remaining ones
        }
    }

    private void installAcceptHandler(Object pipeline) {
        try {
            if (processedPipelines.contains(pipeline)) {
                return;
            }
            processedPipelines.add(pipeline);
            Object existing = channelPipelineClass.getMethod("get", String.class)
                    .invoke(pipeline, acceptHandlerName);
            if (existing != null) {
                alreadyInstalled++;
                return;
            }
            Object handler = newInboundHandler();
            acceptHandlers.put(handler, Boolean.TRUE);
            channelPipelineClass.getMethod("addFirst", String.class, channelHandlerClass)
                    .invoke(pipeline, acceptHandlerName, handler);
            installed++;
        } catch (Throwable ignored) {
            // the request pipeline hook may still cover existing connections
        }
    }

    private void installInitHandler(Object channel) {
        try {
            Object pipeline = channelClass.getMethod("pipeline").invoke(channel);
            if (pipeline == null) {
                return;
            }
            if (Boolean.TRUE.equals(channelClass.getMethod("isRegistered").invoke(channel))) {
                installRequestHandler(pipeline);
                return;
            }
            Object existing = channelPipelineClass.getMethod("get", String.class)
                    .invoke(pipeline, initHandlerName);
            if (existing != null) {
                return;
            }
            Object handler = newInboundHandler();
            initHandlers.put(handler, Boolean.TRUE);
            channelPipelineClass.getMethod("addFirst", String.class, channelHandlerClass)
                    .invoke(pipeline, initHandlerName, handler);
        } catch (Throwable ignored) {
            // the connection was likely already registered; the scan covered it if reachable
        }
    }

    private Object newInboundHandler() {
        return Proxy.newProxyInstance(targetLoader,
                new Class<?>[]{channelInboundHandlerClass}, this);
    }

    private static boolean isCandidateThread(Thread thread) {
        String type = thread.getClass().getName();
        if (type.startsWith("io.netty.")) {
            return true;
        }
        String name = thread.getName();
        if (name == null) {
            return false;
        }
        return name.toLowerCase(Locale.ENGLISH).indexOf("eventloop") >= 0
                || name.indexOf("MonitorableThread") >= 0
                || name.indexOf("ForkJoinWorkerThread") >= 0;
    }

    // ------------------------------------------------------------------
    // Handler dispatch
    // ------------------------------------------------------------------

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if ("toString".equals(name)) {
            return "PlayShellNettyHandler";
        }
        if ("hashCode".equals(name)) {
            return Integer.valueOf(System.identityHashCode(proxy));
        }
        if ("equals".equals(name)) {
            return Boolean.valueOf(proxy == (args != null && args.length > 0 ? args[0] : null));
        }
        Object[] task = tasks.remove(proxy);
        if (task != null && "run".equals(name)) {
            runTask(task);
            return null;
        }
        if (acceptHandlers.containsKey(proxy)) {
            handleAccept(name, args);
            return null;
        }
        if (initHandlers.containsKey(proxy)) {
            handleInit(proxy, name, args);
            return null;
        }
        if (shellHandlers.containsKey(proxy)) {
            handleShell(proxy, name, args);
            return null;
        }
        return null;
    }

    private void handleAccept(String name, Object[] args) throws Exception {
        if ("channelRead".equals(name)) {
            Object ctx = args[0];
            Object message = args[1];
            if (message != null && channelClass.isInstance(message)) {
                installInitHandler(message);
            }
            fireChannelRead(ctx, message);
            return;
        }
        forwardEvent(name, args);
    }

    private void handleInit(Object proxy, String name, Object[] args) throws Exception {
        if ("channelRegistered".equals(name)) {
            Object ctx = args[0];
            Object pipeline = channelHandlerContextClass.getMethod("pipeline").invoke(ctx);
            installRequestHandler(pipeline);
            try {
                channelPipelineClass.getMethod("remove", String.class)
                        .invoke(pipeline, initHandlerName);
            } catch (Throwable ignored) {
                // already gone
            }
            initHandlers.remove(proxy);
            return;
        }
        forwardEvent(name, args);
    }

    private void handleShell(Object proxy, String name, Object[] args) throws Exception {
        if ("channelRead".equals(name)) {
            onRead(proxy, args[0], args[1]);
            return;
        }
        if ("channelInactive".equals(name)) {
            releasePending(proxy);
            fireChannelInactive(args[0]);
            return;
        }
        if ("handlerRemoved".equals(name)) {
            releasePending(proxy);
            return;
        }
        forwardEvent(name, args);
    }

    private void forwardEvent(String name, Object[] args) throws Exception {
        if ("channelRead".equals(name)) {
            fireChannelRead(args[0], args[1]);
        } else if ("channelReadComplete".equals(name)) {
            fireChannelReadComplete(args[0]);
        } else if ("channelActive".equals(name)) {
            fireChannelActive(args[0]);
        } else if ("channelInactive".equals(name)) {
            fireChannelInactive(args[0]);
        } else if ("channelRegistered".equals(name)) {
            fireChannelRegistered(args[0]);
        } else if ("channelUnregistered".equals(name)) {
            fireChannelUnregistered(args[0]);
        } else if ("exceptionCaught".equals(name)) {
            fireExceptionCaught(args[0], (Throwable) args[1]);
        } else if ("userEventTriggered".equals(name)) {
            fireUserEventTriggered(args[0], args[1]);
        } else if ("channelWritabilityChanged".equals(name)) {
            fireChannelWritabilityChanged(args[0]);
        }
        // handlerAdded / handlerRemoved need no propagation
    }

    // ------------------------------------------------------------------
    // Request interception
    // ------------------------------------------------------------------

    private void onRead(Object proxy, Object ctx, Object message) throws Exception {
        if (httpRequestClass.isInstance(message)) {
            onRequest(proxy, ctx, message);
            return;
        }
        Object[] state = pending.get(proxy);
        if (state != null && httpContentClass.isInstance(message)) {
            onContent(proxy, ctx, message, state);
            return;
        }
        fireChannelRead(ctx, message);
    }

    private void onRequest(Object proxy, Object ctx, Object request) throws Exception {
        if (pending.get(proxy) != null) {
            // The previous request never reached its LastHttpContent; do not capture this one.
            fireChannelRead(ctx, request);
            return;
        }
        if (!matches(request)) {
            fireChannelRead(ctx, request);
            return;
        }
        if (fullHttpRequestClass.isInstance(request)) {
            startWorker(ctx, request, null, request);
            return;
        }
        pending.put(proxy, new Object[]{request, new ArrayList<Object>(), new ByteArrayOutputStream()});
    }

    private void onContent(Object proxy, Object ctx, Object content, Object[] state) throws Exception {
        @SuppressWarnings("unchecked")
        List<Object> chunks = (List<Object>) state[1];
        ByteArrayOutputStream body = (ByteArrayOutputStream) state[2];
        chunks.add(content);
        int length = contentLength(content);
        if (body.size() + length > MAX_BODY_BYTES) {
            pending.remove(proxy);
            fireChannelRead(ctx, state[0]);
            for (Object chunk : chunks) {
                fireChannelRead(ctx, chunk);
            }
            return;
        }
        appendContent(content, body);
        if (!lastHttpContentClass.isInstance(content)) {
            return;
        }

        Object head = state[0];
        pending.remove(proxy);
        Object full = buildFullRequest(head, body.toByteArray());
        if (full == null) {
            fireChannelRead(ctx, head);
            for (Object chunk : chunks) {
                fireChannelRead(ctx, chunk);
            }
            return;
        }
        startWorker(ctx, head, chunks, full);
    }

    private void startWorker(Object ctx, Object head, List<Object> chunks, Object request) throws Exception {
        Runnable runnable = (Runnable) Proxy.newProxyInstance(
                Runnable.class.getClassLoader(), new Class<?>[]{Runnable.class}, this);
        tasks.put(runnable, new Object[]{ctx, head, chunks, request});
        Thread worker = new Thread(runnable, "play-shell-netty");
        worker.setDaemon(true);
        worker.start();
    }

    @SuppressWarnings("unchecked")
    private void runTask(Object[] task) {
        Object ctx = task[0];
        Object head = task[1];
        List<Object> chunks = (List<Object>) task[2];
        Object request = task[3];

        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        if (targetLoader != null) {
            thread.setContextClassLoader(targetLoader);
        }
        Object response = null;
        try {
            response = handle(request);
        } catch (Throwable e) {
            log(e);
        } finally {
            thread.setContextClassLoader(previous);
        }

        try {
            if (response != null) {
                writeAndFlush(ctx, response);
                release(head);
                if (chunks != null) {
                    for (Object chunk : chunks) {
                        release(chunk);
                    }
                }
                if (request != head) {
                    release(request);
                }
            } else {
                if (request != head) {
                    release(request);
                }
                fireChannelRead(ctx, head);
                if (chunks != null) {
                    for (Object chunk : chunks) {
                        fireChannelRead(ctx, chunk);
                    }
                }
            }
        } catch (Throwable e) {
            log(e);
        }
    }

    private boolean matches(Object request) {
        try {
            if (shellMatches == null) {
                shellMatches = shell.getClass().getDeclaredMethod("matches", Object.class);
                shellMatches.setAccessible(true);
            }
            return Boolean.TRUE.equals(shellMatches.invoke(shell, request));
        } catch (Throwable e) {
            log(e);
            return false;
        }
    }

    private Object handle(Object request) {
        try {
            if (shellHandle == null) {
                shellHandle = shell.getClass().getDeclaredMethod(
                        "handle", Object.class, Object.class);
                shellHandle.setAccessible(true);
            }
            return shellHandle.invoke(shell, request, null);
        } catch (Throwable e) {
            log(e);
            return null;
        }
    }

    private void releasePending(Object proxy) {
        Object[] state = pending.remove(proxy);
        if (state == null) {
            return;
        }
        release(state[0]);
        @SuppressWarnings("unchecked")
        List<Object> chunks = (List<Object>) state[1];
        if (chunks != null) {
            for (Object chunk : chunks) {
                release(chunk);
            }
        }
    }

    private static int contentLength(Object content) {
        try {
            Object buffer = content.getClass().getMethod("content").invoke(content);
            return ((Integer) buffer.getClass().getMethod("readableBytes").invoke(buffer)).intValue();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void appendContent(Object content, ByteArrayOutputStream output) {
        try {
            Object buffer = content.getClass().getMethod("content").invoke(content);
            int index = ((Integer) buffer.getClass().getMethod("readerIndex").invoke(buffer)).intValue();
            int length = ((Integer) buffer.getClass().getMethod("readableBytes").invoke(buffer)).intValue();
            if (length <= 0) {
                return;
            }
            byte[] bytes = new byte[length];
            buffer.getClass().getMethod("getBytes", int.class, byte[].class)
                    .invoke(buffer, Integer.valueOf(index), bytes);
            output.write(bytes, 0, length);
        } catch (Throwable ignored) {
            // a chunk that cannot be copied is left out; the shell will see a shorter body
        }
    }

    private Object buildFullRequest(Object head, byte[] body) {
        try {
            ClassLoader loader = head.getClass().getClassLoader();
            Object version = httpRequestClass.getMethod("protocolVersion").invoke(head);
            Object method = httpRequestClass.getMethod("method").invoke(head);
            Object uri = httpRequestClass.getMethod("uri").invoke(head);
            Class<?> unpooled = Class.forName("io.netty.buffer.Unpooled", true, loader);
            Object buffer = unpooled.getMethod("wrappedBuffer", byte[].class)
                    .invoke(null, (Object) body);
            Class<?> implementation = Class.forName(
                    "io.netty.handler.codec.http.DefaultFullHttpRequest", true, loader);
            Class<?> bufferType = Class.forName("io.netty.buffer.ByteBuf", true, loader);
            Object full = implementation.getConstructor(
                            version.getClass(), method.getClass(), String.class, bufferType)
                    .newInstance(version, method, uri, buffer);
            Object sourceHeaders = httpRequestClass.getMethod("headers").invoke(head);
            Object targetHeaders = implementation.getMethod("headers").invoke(full);
            Class<?> headersType = Class.forName(
                    "io.netty.handler.codec.http.HttpHeaders", true, loader);
            targetHeaders.getClass().getMethod("set", headersType)
                    .invoke(targetHeaders, sourceHeaders);
            return full;
        } catch (Throwable e) {
            log(e);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Reflection helpers
    // ------------------------------------------------------------------

    private void fireChannelRead(Object ctx, Object message) throws Exception {
        channelHandlerContextClass.getMethod("fireChannelRead", Object.class).invoke(ctx, message);
    }

    private void fireChannelReadComplete(Object ctx) throws Exception {
        channelHandlerContextClass.getMethod("fireChannelReadComplete").invoke(ctx);
    }

    private void fireChannelActive(Object ctx) throws Exception {
        channelHandlerContextClass.getMethod("fireChannelActive").invoke(ctx);
    }

    private void fireChannelInactive(Object ctx) throws Exception {
        channelHandlerContextClass.getMethod("fireChannelInactive").invoke(ctx);
    }

    private void fireChannelRegistered(Object ctx) throws Exception {
        channelHandlerContextClass.getMethod("fireChannelRegistered").invoke(ctx);
    }

    private void fireChannelUnregistered(Object ctx) throws Exception {
        channelHandlerContextClass.getMethod("fireChannelUnregistered").invoke(ctx);
    }

    private void fireExceptionCaught(Object ctx, Throwable cause) throws Exception {
        channelHandlerContextClass.getMethod("fireExceptionCaught", Throwable.class)
                .invoke(ctx, cause);
    }

    private void fireUserEventTriggered(Object ctx, Object event) throws Exception {
        channelHandlerContextClass.getMethod("fireUserEventTriggered", Object.class)
                .invoke(ctx, event);
    }

    private void fireChannelWritabilityChanged(Object ctx) throws Exception {
        channelHandlerContextClass.getMethod("fireChannelWritabilityChanged").invoke(ctx);
    }

    private void writeAndFlush(Object ctx, Object response) throws Exception {
        channelHandlerContextClass.getMethod("writeAndFlush", Object.class).invoke(ctx, response);
    }

    private void release(Object object) {
        if (object == null) {
            return;
        }
        try {
            referenceCountUtilClass.getMethod("release", Object.class).invoke(null, object);
        } catch (Throwable ignored) {
            // not reference counted
        }
    }

    private String nettyProvider() {
        try {
            Class<?> factory = loadType("com.typesafe.config.ConfigFactory");
            Object config = factory.getMethod("load").invoke(null);
            Object value = config.getClass().getMethod("getString", String.class)
                    .invoke(config, "play.server.provider");
            if (value == null) {
                return null;
            }
            String provider = value.toString();
            return provider.toLowerCase(Locale.ENGLISH).indexOf("netty") >= 0 ? provider : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void enqueueArray(ArrayDeque<Object> queue, Object array) {
        Class<?> component = array.getClass().getComponentType();
        if (component.isPrimitive()) {
            return;
        }
        int length = Math.min(Array.getLength(array), MAX_ARRAY_ITEMS);
        for (int i = 0; i < length; i++) {
            try {
                Object value = Array.get(array, i);
                if (value != null && traversable(value.getClass())) {
                    queue.add(value);
                }
            } catch (Throwable ignored) {
                return;
            }
        }
    }

    private Field[] fieldsOf(Class<?> type) {
        Field[] cached = fieldCache.get(type);
        if (cached != null) {
            return cached;
        }
        List<Field> fields = new ArrayList<Field>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                } catch (Throwable ignored) {
                    continue;
                }
                fields.add(field);
            }
        }
        Field[] result = fields.toArray(new Field[0]);
        fieldCache.put(type, result);
        return result;
    }

    private static boolean traversable(Class<?> type) {
        return type != String.class && type != Class.class && !type.isEnum()
                && !Number.class.isAssignableFrom(type) && type != Boolean.class
                && type != Character.class && !type.isPrimitive();
    }

    private static boolean isOneOf(String value, String[] candidates) {
        for (String candidate : candidates) {
            if (candidate.equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] decompress(byte[] compressed) throws IOException {
        try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) > 0) {
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private void log(Throwable throwable) {
        if (failureLogged) {
            return;
        }
        failureLogged = true;
        throwable.printStackTrace();
    }
}

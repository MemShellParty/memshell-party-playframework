# memshell-party-playframework

Play Framework 服务端插件，同时提供 Godzilla 与 Command 两类内存马。插件放在宿主
`plugins/` 目录即可在启动时被 `PluginBootstrap` 自动装载，无需修改宿主代码。构建目标是
`3.2.0` 正式版宿主 SDK。

## 支持矩阵

| Play 版本 | HTTP 实现 | shellType | shellTool |
| --- | --- | --- | --- |
| 2.8.x | Akka HTTP 10.1.x | `AkkaHandler` | `Godzilla` / `Command` |
| 2.8.x | Netty（`play-netty-server`） | `NettyHandler` | `Godzilla` / `Command` |
| 3.0.x | Pekko HTTP 1.0.x | `PekkoHandler` | `Godzilla` / `Command` |
| 3.0.x | Netty（`play-netty-server`） | `NettyHandler` | `Godzilla` / `Command` |

`AkkaHandler` 与 `PekkoHandler` 共用同一份注入器和 shell 字节码；运行期按请求对象的包名
（`akka.*` / `org.apache.pekko.*`）选择目标 API，因此同一个插件 jar 同时覆盖两代 Play 的
HTTP 流后端。`NettyHandler` 走另一条注入路径：Play 的 Netty 后端不经过 Akka/Pekko 流的
`MapAsync` 阶段，注入器直接挂接 Netty `ChannelPipeline`。三种类型的 shell 同样按请求对象
（`io.netty.*` / `akka.*` / `org.apache.pekko.*`）在运行期分派，因此 Godzilla 与 Command
两套工具只需维护一份 shell 实现。Netty handler 的名字按注入的 shell 类名派生，所以同一个
业务上可以先后注入多个 `NettyHandler`（例如先 Command 再 Godzilla）而不互相覆盖：每个
handler 只处理自己命中的请求，其余继续向后传递。

插件通过 `getToolMappingOverrides()` 把这三个类型挂到内置工具上，不注册新的工具名，界面里的
配置项与宿主自带工具完全一致。

## 构建与测试

依赖全部来自 Maven Central 的正式版本（宿主 SDK `3.2.0`、shelltool `3.2.0` 等），
不需要 `includeBuild`，也不需要本地发布 SDK。本地和 CI 使用同一组仓库，避免开发机的
`mavenLocal()` 里残留一份不同的版本。

```bash
./gradlew :plugin:test      # 单元测试
./gradlew :plugin:jar       # 插件 jar
./gradlew :integration-test:test
```

单元测试校验 `PlayFrameworkServer` 的注册信息：三个 Play 类型到对应注入器的映射、
`Godzilla` / `Command` 的内置工具覆盖、Java 8 下限、`play.core.server` 包名、`handle` /
`matches` 契约，以及 `META-INF/services` 里的 SPI 条目。

集成测试会启动四个真实靶场（Play 2.8 / 3.0 各自的 Akka-Pekko 后端与 Netty 后端），把生成的
注入器通过 `POST /vul/load` 投递进目标进程，再用 Godzilla 协议客户端和 Command 请求验证
连通性：

- `pluginRegistersServerAndTools`：插件 jar 被发现，`PlayFramework` 服务端注册成功，内置
  `Godzilla` 与 `Command` 在它下面都有 `AkkaHandler` / `PekkoHandler` / `NettyHandler` 三种类型。
- `serverRaisesTargetToJava8AndUsesPlayPackage`：`getMinimumTargetJreVersion()` 把默认目标抬到
  Java 8，`getShellPackageName()` 让 shell 落在 `play.core.server` 下。
- `godzillaShellStartsAndAnswers`：四种后端上首个请求定义 payload，后续请求返回 `ok`。
- `commandShellExecutes`：四种后端上表单参数与查询参数都能执行命令并回显。
- `nettyHandlerCoversConnectionsAcceptedAfterInjection`：注入后关闭投递连接，再向新接受的
  连接发命令，验证服务端 accept 钩子覆盖了注入之后建立的连接。
- `nettyHandlerSupportsMultipleShellsOnOnePipeline`：先注入 Command 的 `NettyHandler`，再注入
  Godzilla 的 `NettyHandler`，两者在同一 pipeline 上共存；Godzilla 应答后 Command 仍然可用。
  旧版本第二次注入会打印 `injected into 0 ... already installed`，第二个 shell 永远收不到请求。
- `selectingNettyHandlerOnAnAkkaBackendFailsLoudly` 与
  `selectingAkkaHandlerOnANettyBackendFailsLoudly`：后端与 shellType 不匹配时投递入口返回
  500，错误信息点名应使用的类型。旧版本在这里会打印 `injected into 0 ...` 后仍然成功返回，
  这是 issue #1 报告的静默失效。

Godzilla 客户端是仓库内的 `GodzillaTestClient`，直接实现 AES/md5 协议。官方的
`io.github.beichendream:godzilla:4.01` 是约 32 MB 的桌面端发行包，打包了 FlatLaf、GUI 和
BouncyCastle，没有可直接调用的无头客户端 API，因此没有作为测试依赖引入。

`@BeforeAll` 先跑 `PluginBootstrap.validate(pluginsDir)`，确认模板、契约、generator 构造器都完整，
再执行 `PluginBootstrap.load()`；校验失败时测试直接报出具体条目，不用等到生成期才暴露。

靶场只是注入载体：`/vul/load` 接收 base64 类字节并 `defineClass` + 实例化，模拟一个表达式执行
入口。真实环境用任意代码执行点加载 `MemShellResult#getInjectorBytes()` 即可。

## CI 与产物

`.github/workflows/ci.yml` 在 push 到 `master`、PR 和手动触发时运行四个作业：

1. `unit-test`：`./gradlew :plugin:test`。
2. `integration-test`：构建插件并跑 Play 2.8 / 3.0 × Akka-Pekko / Netty 四套靶场的端到端用例。
3. `package`：前两个作业通过后构建插件 jar，生成 `SHA256SUMS`，上传为 GitHub Actions
   artifact `memshell-party-playframework-plugin`。
4. `verify-artifact`：下载刚上传的 artifact，校验 SHA-256 和 jar 内容，然后通过
   `./gradlew :integration-test:test -PpluginJar=<下载的 jar>` 把 CI 产物重新注入四个靶场。
   这一步保证产物不仅能下载，还能实际生成并连接内存马。

本地取回产物：

```bash
gh run list --workflow=ci.yml --branch=master
gh run download <run-id> -n memshell-party-playframework-plugin -D downloaded
cd downloaded && sha256sum -c SHA256SUMS
```

`integration-test` 的 `preparePlugins` 默认复制 `:plugin:jar`；传 `-PpluginJar=<path>` 时改为复制
指定的 jar，`verify-artifact` 就是用这个入口验证下载件。

## 部署

```bash
mkdir -p <host>/plugins
cp plugin/build/libs/memshell-party-playframework-plugin-1.0.0.jar <host>/plugins/
```

宿主启动时插件目录默认是 `<启动目录>/plugins`，可用 `-Dmemshell.plugins.dir=...` 或环境变量
`MEMSHELL_PLUGINS_DIR` 覆盖。

插件把 shell 类型挂在内置 `Godzilla` / `Command` 上，宿主 classpath 必须有
`memshell-party-shelltool-godzilla` 与 `memshell-party-shelltool-command`（boot 与 gui-app 的默认发行版
已包含）。插件本身不再编译依赖这两个模块。shell 模板由 `ByteBuddyShellGenerator` 通过
`AbstractServer#getInjectorTemplateClassLoader()` 解析，宿主 core 需要带该修复的 3.2.0；
`getMinimumTargetJreVersion()` 与 `getShellPackageName()` 也要求 3.2 宿主。

内存马需要读取请求实体、改写流阶段字段或挂接 Netty pipeline，目标 JVM 必须放开对应模块：

```text
--add-opens java.base/java.lang=ALL-UNNAMED
--add-opens java.base/java.util=ALL-UNNAMED
--add-opens java.base/java.util.concurrent=ALL-UNNAMED
```

## 生成

选择与目标 Play 实际运行的后端一致的 shellType：

```java
ShellConfig shellConfig = ShellConfig.builder()
        .server("PlayFramework")
        .shellTool("Godzilla")           // 或 "Command"
        .shellType("NettyHandler")       // Netty 后端；Akka HTTP 用 "AkkaHandler"，
                                         // Pekko HTTP 用 "PekkoHandler"
        .targetJreVersion(52)
        .build();

Map<String, Object> params = new HashMap<>();
params.put("pass", "playpass");
params.put("key", "0123456789abcdef");

MemShellResult result = new MemShellGenerator().generate(
        shellConfig, InjectorConfig.builder().urlPattern("/*").build(), params);

// 投递：result.getInjectorBytes() 是单类产物，不含内部类。
```

Play 2.8 只要 classpath 上有 `play-netty-server`，而 `application.conf` 没有覆盖
`play.server.provider`，就可能运行在 Netty 后端；`play-netty-server` 的 `reference.conf`
会主动把 `play.server.provider` 设为 `play.core.server.NettyServerProvider`。可用启动日志
`from play.core.server.NettyServer ... Listening for HTTP` 或配置值确认后端。

后端与 shellType 不匹配时注入器不再静默成功：

- `AkkaHandler` / `PekkoHandler` 找不到入站 `HttpRequest` 阶段，或检测到
  `play.server.provider` 指向 Netty 时抛异常；
- `NettyHandler` 在 classpath 上没有 Netty、或找不到 Play 的 `http-handler` pipeline 时抛异常。

异常会从 `defineClass` + 实例化的投递入口抛出，投递端不再看到 200。

Command 工具用 `paramName` 指定参数名，查询串、请求头、`application/x-www-form-urlencoded`
表单三种位置都可取参；三种后端一致。

## 实现要点

- **Akka/Pekko 注入点**：`akka.stream.impl.fusing.MapAsync[Unordered].f`（Pekko 同名）。每次
  `onPush` 都通过 `$outer.f()` 读取该字段，替换为 `scala.Function1` 动态代理即可在路由前
  拦截请求，未命中的请求原样透传给原 handler。
- **Netty 注入点**：Play 为每个已接受连接建立
  `decoder -> encoder -> decompressor -> http-handler -> request-handler` pipeline。注入器从
  Netty event loop 的 `registeredChannelsIterator()` 取出当前连接，在每个 pipeline 的
  `http-handler` 之前插入 `ChannelInboundHandler`，因此看到的是解码后的
  `HttpRequest` / `HttpContent`，命中的请求不会进入 Play 的 handler；未命中的请求按原消息
  顺序透传。服务端 channel 的 pipeline 头部再挂一个 accept 钩子，注入之后新建的连接在
  `channelRegistered` 时补装同一个 handler。
- **请求实体**：Akka/Pekko 路径默认是流式实体，需要 `entity.toStrict(3000, materializer)`，
  因此 shell 在独立线程执行，避免 Play 2.8 的小调度器在 `MapAsync` 回调里死锁。Netty 路径
  在事件循环里聚合 `HttpContent`，到 `LastHttpContent` 后构造 `FullHttpRequest`，shell 直接
  读取 `ByteBuf`，不需要 materializer。
- **响应构造**：Akka/Pekko 路径手工拼 `StatusCode`、`ByteString`、`HttpEntity.Strict`、`Seq`
  与 `HttpResponse`；Netty 路径构造 `DefaultFullHttpResponse` 并设置
  `Content-Length` / keep-alive，通过当前 handler 的 `ctx.writeAndFlush` 写回，绕开
  `HttpStreamsServerHandler` 的请求计数。
- **单类投递**：两个注入器本身兼作 `InvocationHandler` 与后台任务的 `Runnable` 代理，shell
  也不含内部类，所以一次请求只投递一份类字节。Netty 的各种 handler 用 JDK 动态代理实现，
  不在插件里编译依赖 Netty。
- **SDK 3.2 钩子**：`getToolMappingOverrides()` 把三个 Play 类型挂到内置 `Godzilla` /
  `Command`，工具名、配置项和界面条目都与宿主一致。shell 模板由
  `ByteBuddyShellGenerator` 通过 `AbstractServer#getInjectorTemplateClassLoader()` 解析，
  插件不用再把 config 类搬进插件加载器。`getMinimumTargetJreVersion()` 声明 Java 8 下限；
  `getShellPackageName()` 把 shell 放进 `play.core.server`。集成测试用
  `PluginBootstrap.validate()` 在生成前校验模板与契约。

## 上游改进建议

1. **反应式服务端的请求/响应适配 SPI**。当前 shell 契约默认拿 Servlet 的 request/response；
   本插件只能为 Akka/Pekko 与 Netty 分别重写 Godzilla/Command 协议适配（取参、物化、构造
   响应、异步包装）。建议增加 server-neutral 的 `ShellRequest`/`ShellResponse` 或
   `matches/handle` 生命周期，让同一份工具实现复用到 Servlet、Netty、Akka 等多种传输。
2. **shell 的“快速匹配 + 异步处理”契约**。反应式服务端不能同步读 body，否则会阻塞调度器；
   Netty 也不能在事件循环里执行命令。插件只能自己实现 `matches(request)` 预判与独立线程
   执行。建议把这一步纳入 SPI 文档和类型。

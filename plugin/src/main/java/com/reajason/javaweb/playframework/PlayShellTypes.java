package com.reajason.javaweb.playframework;

/**
 * Shell types this plugin adds. {@code AkkaHandler} and {@code PekkoHandler} are plugin-specific
 * names: the host cannot hand a Play-specific type to the built-in Godzilla and Command tools,
 * because a server only contributes injectors, never new shell classes for a built-in tool.
 * {@code NettyHandler} reuses the host's built-in type name because Play's bundled Netty backend
 * fits the standard Netty handler seam; the plugin's tool mapping override supplies Play's shell
 * implementation for it. Each type therefore comes with its own tool entry in this plugin.
 */
public final class PlayShellTypes {

    public static final String AKKA_HANDLER = "AkkaHandler";
    public static final String PEKKO_HANDLER = "PekkoHandler";
    /**
     * Play's bundled Netty backend ({@code play-netty-server}) does not route requests through
     * an Akka/Pekko stream {@code MapAsync} stage, so it needs its own injector and shell type.
     */
    public static final String NETTY_HANDLER = "NettyHandler";

    private PlayShellTypes() {
    }
}

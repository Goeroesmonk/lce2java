package io.github.goeroesmonk.lce2java;

import io.github.goeroesmonk.lce2java.net.LceSession;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import net.lenni0451.lambdaevents.EventHandler;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.plugins.ViaProxyPlugin;
import net.raphimc.viaproxy.plugins.events.ProxyStartEvent;
import net.raphimc.viaproxy.plugins.events.ProxyStopEvent;
import net.raphimc.viaproxy.util.logging.Logger;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * lce2java: LCE Revelations clients join Java Edition servers through ViaProxy.
 * <p>
 * The plugin listens for LCE clients and acts as an LCE server to them. For each LCE client it connects to ViaProxy's
 * own listener as a Java 1.7.10 client (the Java version closest to LCE's 1.6.4 based protocol) and translates between
 * the two. ViaProxy then translates 1.7.10 to whatever version the target server runs.
 */
public class LcePlugin extends ViaProxyPlugin {

    private static LceConfig config;

    private EventLoopGroup group;
    private Channel listener;
    private LanBroadcast lan;

    public static LceConfig config() {
        return config;
    }

    @Override
    public void onEnable() {
        config = new LceConfig(this.getDataFolder());
        io.github.goeroesmonk.lce2java.net.Nbt.htmlColors = config.itemColors();
        ViaProxy.EVENT_MANAGER.register(this);
        Logger.LOGGER.info("lce2java loaded: LCE clients will be accepted on " + config.lceBind() + " once the proxy runs");
    }

    @Override
    public void onDisable() {
        stop();
    }

    @EventHandler
    private void onProxyStart(final ProxyStartEvent event) {
        start();
    }

    @EventHandler
    private void onProxyStop(final ProxyStopEvent event) {
        stop();
    }

    private synchronized void start() {
        if (this.listener != null) return;
        final InetSocketAddress bind = LceConfig.parse(config.lceBind(), 25565);
        final InetSocketAddress proxy = proxyAddress();
        this.group = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
        try {
            this.listener = new ServerBootstrap()
                    .group(this.group)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(final SocketChannel ch) {
                            ch.pipeline().addLast("lce-session", new LceSession(config, proxy));
                        }
                    })
                    .bind(bind).syncUninterruptibly().channel();
            if (config.lanAnnounce()) this.lan = LanBroadcast.start(this.group, config.lanName(), bind.getPort(), config.lanPort(), config.maxPlayers());
            Logger.LOGGER.info("lce2java: listening for LCE Revelations clients on " + bind + " (Java side via ViaProxy at " + proxy + ")");
        } catch (Throwable t) {
            Logger.LOGGER.error("lce2java: could not listen on " + bind, t);
            stop();
        }
    }

    private synchronized void stop() {
        if (this.lan != null) {
            this.lan.stop();
            this.lan = null;
        }
        if (this.listener != null) {
            this.listener.close().syncUninterruptibly();
            this.listener = null;
        }
        if (this.group != null) {
            this.group.shutdownGracefully();
            this.group = null;
        }
    }

    private static InetSocketAddress proxyAddress() {
        if (!"auto".equalsIgnoreCase(config.proxyAddress().trim())) {
            return LceConfig.parse(config.proxyAddress(), 25568);
        }
        final SocketAddress bind = ViaProxy.getConfig().getBindAddress();
        if (bind instanceof InetSocketAddress inet) {
            final InetAddress a = inet.getAddress();
            if (a == null || a.isAnyLocalAddress()) return new InetSocketAddress(InetAddress.getLoopbackAddress(), inet.getPort());
            return inet;
        }
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 25568);
    }

}

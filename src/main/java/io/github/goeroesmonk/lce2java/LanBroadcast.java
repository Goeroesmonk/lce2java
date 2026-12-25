package io.github.goeroesmonk.lce2java;

import io.netty.channel.EventLoopGroup;
import net.raphimc.viaproxy.util.logging.Logger;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Announces the proxy to LCE clients on the same network (their "Join Game" list): a UDP broadcast once a second. */
public final class LanBroadcast {

    /** LCE players that are in the game now. */
    public static final AtomicInteger PLAYERS = new AtomicInteger();

    private static final int MAGIC = 0x4D434C4E; // "MCLN"
    private static final int NET_VERSION = 560;

    private final DatagramSocket socket;
    private final ScheduledFuture<?> task;

    private LanBroadcast(final DatagramSocket socket, final ScheduledFuture<?> task) {
        this.socket = socket;
        this.task = task;
    }

    static LanBroadcast start(final EventLoopGroup group, final String name, final int gamePort, final int discoveryPort, final int maxPlayers) {
        try {
            final DatagramSocket socket = new DatagramSocket();
            socket.setBroadcast(true);
            final InetAddress target = InetAddress.getByName("255.255.255.255");
            final ScheduledFuture<?> task = group.next().scheduleAtFixedRate(() -> {
                try {
                    final byte[] data = packet(name, gamePort, Math.max(1, PLAYERS.get()), maxPlayers);
                    socket.send(new DatagramPacket(data, data.length, target, discoveryPort));
                } catch (Exception ignored) {
                    // no network or no broadcast route: try again next second
                }
            }, 0, 1, TimeUnit.SECONDS);
            Logger.LOGGER.info("lce2java: announcing \"" + name + "\" to LCE clients on the local network (UDP " + discoveryPort + ")");
            return new LanBroadcast(socket, task);
        } catch (Exception e) {
            Logger.LOGGER.warn("lce2java: could not start the LAN announcement: " + e);
            return null;
        }
    }

    void stop() {
        this.task.cancel(false);
        this.socket.close();
    }

    private static byte[] packet(final String name, final int gamePort, final int players, final int maxPlayers) {
        final ByteBuffer b = ByteBuffer.allocate(86).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putShort((short) NET_VERSION);
        b.putShort((short) gamePort);
        for (int i = 0; i < 32; i++) b.putChar(i < name.length() ? name.charAt(i) : '\0');
        b.put((byte) Math.min(players, 255));
        b.put((byte) Math.min(maxPlayers, 255));
        b.putInt(0); // host settings
        b.putInt(0); // texture pack
        b.put((byte) 0); // sub texture pack
        b.put((byte) 1); // joinable
        return b.array();
    }
}

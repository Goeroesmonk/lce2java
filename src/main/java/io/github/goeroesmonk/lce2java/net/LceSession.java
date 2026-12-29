package io.github.goeroesmonk.lce2java.net;

import java.util.concurrent.TimeUnit;
import io.github.goeroesmonk.lce2java.LceConfig;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.socket.nio.NioSocketChannel;
import net.raphimc.viaproxy.util.logging.Logger;

import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One LCE client. Speaks the LCE Windows64 / Revelations network layer to the client and Java 1.7.10 to ViaProxy.
 * <p>
 * LCE wire format: right after accepting the TCP connection the server sends one byte (the client's "small id"). Then
 * both directions send frames of {@code [u32 big endian length][bytes]}; together the frames form a stream of packets
 * (1 byte id + big endian fields, strings as short length + UTF-16).
 * <p>
 * Login: client PreLogin(2) -> server PreLogin(2) -> client Login(1) -> (we join the Java server) -> server Login(1).
 * Both channels run on the same event loop, so no locking is needed.
 */
public final class LceSession extends ChannelInboundHandlerAdapter {

    private static final int JAVA_PROTOCOL = 5; // 1.7.6 - 1.7.10
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final AtomicInteger SMALL_IDS = new AtomicInteger();

    private enum State {PRE_LOGIN, LOGIN, CONNECTING, PLAY, CLOSED}

    private final LceConfig config;
    private final InetSocketAddress proxy;

    private ChannelHandlerContext ctx;
    private ByteBuf net;
    private ByteBuf stream;
    private State state = State.PRE_LOGIN;
    private String lceName = "Player";
    private String javaName = "Player";
    private int netcodeVersion;
    private int skinId, capeId;

    private Channel java;
    private ByteBuf javaIn;
    private boolean javaPlay;

    private final EntityMap entities = new EntityMap();
    private JavaToLce toLce;
    final Crafting crafting = new Crafting();
    /** Crafting clicks waiting for the next client ticks: one batch is sent right before each client movement packet. */
    private final ArrayDeque<List<ByteBuf>> craftTicks = new ArrayDeque<>();
    /** Sprint / sneak as the LCE client has it, and as the Java server (and its anticheat) last heard it. */
    private boolean clientSprint, clientSneak, serverSprint, serverSneak;
    /** A sprint / sneak action was already sent to Java in the current client tick. */
    private boolean sprintActed, sneakActed;
    private int craftWait;

    /** Our Java position (eyes y) and rotation, for re-centering the LCE world. */
    private double px, py, pz;
    private float pyaw, ppitch;
    /** After re-centering: client moves are dropped until the client is at the new LCE position (or the time is up). */
    private long awaitUntil;
    private double awaitX, awaitZ;

    void serverPosition(final double x, final double y, final double z, final float yaw, final float pitch) {
        this.px = x;
        this.py = y;
        this.pz = z;
        this.pyaw = yaw;
        this.ppitch = pitch;
        this.awaitUntil = 0;
    }

    /** A client move (Java coordinates, eyes y): re-centers the LCE world when the player gets near its edge. */
    private void clientMoved(final double x, final double eyeY, final double z) {
        this.px = x;
        this.py = eyeY;
        this.pz = z;
        if (!this.toLce.havePos || !this.toLce.needsRecenter(x, z)) return;
        final List<ByteBuf> out = new ArrayList<>();
        this.toLce.recenter(x, z, out);
        final ByteBuf b = this.ctx.alloc().buffer();
        b.writeByte(0x0D);
        b.writeDouble(x - this.toLce.ox);
        b.writeDouble(eyeY);
        b.writeDouble(eyeY - 1.62);
        b.writeDouble(z - this.toLce.oz);
        b.writeFloat(this.pyaw);
        b.writeFloat(this.ppitch);
        b.writeByte(0);
        out.add(b);
        for (ByteBuf o : out) writeLce(o);
        this.ctx.flush();
        this.awaitX = x - this.toLce.ox;
        this.awaitZ = z - this.toLce.oz;
        this.awaitUntil = System.currentTimeMillis() + 3000;
    }

    /** While waiting for the client to take the re-centered position: drop its old-position moves. */
    private boolean dropMove(final double lceX, final double lceZ, final boolean hasPos) {
        if (this.awaitUntil == 0) return false;
        if (System.currentTimeMillis() > this.awaitUntil) {
            this.awaitUntil = 0;
            return false;
        }
        if (hasPos && Math.abs(lceX - this.awaitX) < 2 && Math.abs(lceZ - this.awaitZ) < 2) {
            this.awaitUntil = 0;
            return false;
        }
        return true;
    }

    public LceSession(final LceConfig config, final InetSocketAddress proxy) {
        this.config = config;
        this.proxy = proxy;
    }

    // ================================================================== LCE side

    @Override
    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
        this.ctx = ctx;
        this.net = ctx.alloc().buffer();
        this.stream = ctx.alloc().buffer();
        this.toLce = new JavaToLce(ctx.alloc(), this.entities, this, this.config.worldSize(), this.config.debug(), this.config.recenter());
        this.toLce.maxShownPlayers = this.config.maxShownPlayers();
        // Ids 0-3 are the local player slots on clients that support split screen: such a client closes the connection
        // right after joining if it is handed one of them. Real servers hand out 4+ (a fork server gives 6), so do the same.
        final int smallId = 4 + Math.floorMod(SMALL_IDS.getAndIncrement(), 4);
        ctx.writeAndFlush(ctx.alloc().buffer(1).writeByte(smallId));
        Logger.LOGGER.info("lce2java: LCE client connected from " + ctx.channel().remoteAddress());
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        this.state = State.CLOSED;
        if (this.java != null) this.java.close();
        if (this.counted) {
            this.counted = false;
            io.github.goeroesmonk.lce2java.LanBroadcast.PLAYERS.decrementAndGet();
        }
        release();
        Logger.LOGGER.info("lce2java: " + this.lceName + " left");
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        if (cause instanceof java.io.IOException) {
            // connection reset / broken pipe: the client quit or crashed without disconnecting, nothing to report
            Logger.LOGGER.info("lce2java: " + (this.lceName == null ? "LCE client" : this.lceName) + " disconnected: " + cause.getMessage());
        } else {
            Logger.LOGGER.error("lce2java: LCE connection error", cause);
        }
        ctx.close();
    }

    private void release() {
        for (List<ByteBuf> batch : this.craftTicks) batch.forEach(ByteBuf::release);
        this.craftTicks.clear();
        if (this.net != null) {
            this.net.release();
            this.net = null;
        }
        if (this.stream != null) {
            this.stream.release();
            this.stream = null;
        }
        if (this.javaIn != null) {
            this.javaIn.release();
            this.javaIn = null;
        }
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        if (!(msg instanceof ByteBuf buf)) return;
        try {
            if (this.net == null || this.state == State.CLOSED) return;
            this.net.writeBytes(buf);
        } finally {
            buf.release();
        }
        try {
            while (this.net.readableBytes() >= 4) {
                final int len = this.net.getInt(this.net.readerIndex());
                if (len < 0 || len > MAX_FRAME) throw new IllegalStateException("Invalid LCE frame length " + len);
                if (this.net.readableBytes() < 4 + len) break;
                this.net.skipBytes(4);
                this.stream.writeBytes(this.net, len);
            }
            this.net.discardSomeReadBytes();
            while (this.stream != null && this.stream.isReadable() && this.state != State.CLOSED) {
                this.stream.markReaderIndex();
                final int id = this.stream.readUnsignedByte();
                if (this.config.debug() && id != 0x0A && id != 0x0B && id != 0x0C && id != 0x0D) {
                    Logger.LOGGER.info("[lce2java] <- LCE 0x" + Integer.toHexString(id));
                }
                try {
                    handleLcePacket(id, this.stream);
                } catch (IndexOutOfBoundsException notComplete) {
                    this.stream.resetReaderIndex();
                    break;
                }
            }
            if (this.stream != null) this.stream.discardSomeReadBytes();
            if (this.java != null) this.java.flush();
        } catch (Throwable t) {
            Logger.LOGGER.error("lce2java: could not read LCE packet", t);
            kick("lce2java error: " + t.getMessage());
        }
    }

    private void handleLcePacket(final int id, final ByteBuf in) {
        switch (this.state) {
            case PRE_LOGIN -> {
                if (id != 0x02) {
                    throw new IllegalStateException("expected PreLogin, got 0x" + Integer.toHexString(id));
                }
                this.netcodeVersion = in.readShort();
                this.lceName = Types.readLce(in);
                in.skipBytes(1 + 4);
                final int players = in.readUnsignedByte();
                in.skipBytes(players * 8 + 14 + 4 + 1 + 4);
                this.javaName = javaName(this.lceName);
                sendPreLogin();
                this.state = State.LOGIN;
            }
            case LOGIN -> {
                if (id == 0x01) {
                    in.readInt(); // protocol
                    Types.readLce(in); // name
                    Types.readLce(in); // level type
                    in.skipBytes(8 + 4 + 1 + 1 + 1 + 8 + 8 + 1 + 4 + 1 + 4 + 1);
                    this.skinId = in.readInt();
                    this.capeId = in.readInt();
                    in.skipBytes(1 + 1 + 4 + 2 + 1);
                    this.state = State.CONNECTING;
                    connectJava();
                } else {
                    skipLce(id, in);
                }
            }
            default -> {
                final ByteBuf javaPacket = lceToJava(id, in);
                if (this.state == State.PLAY && id >= 0x0A && id <= 0x0D && this.toLce != null) streamWorld();
                if (javaPacket != null) {
                    if (this.state == State.PLAY && this.javaPlay) {
                        if (id >= 0x0A && id <= 0x0D) sendCraftBatch();
                        writeJava(javaPacket, false);
                    } else {
                        javaPacket.release();
                    }
                }
            }
        }
    }

    /** Java names: 3..16 of [A-Za-z0-9_]. */
    static String javaName(final String lce) {
        final StringBuilder sb = new StringBuilder();
        for (char c : lce.toCharArray()) {
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_') sb.append(c);
            else if (c == ' ' || c == '-' || c == '.') sb.append('_');
            if (sb.length() == 16) break;
        }
        while (sb.length() < 3) sb.append('_');
        return sb.toString();
    }

    private void sendPreLogin() {
        final ByteBuf b = this.ctx.alloc().buffer();
        b.writeByte(0x02);
        b.writeShort(this.netcodeVersion); // echo the client's version: the plugin speaks whatever it speaks
        Types.writeLce(b, "-");
        b.writeByte(0);           // friends only UGC bits
        b.writeInt(0);            // UGC players version
        b.writeByte(0);           // player xuids
        b.writeZero(14);          // unique save name
        int settings = 2 | 0x80 | 0x400; // difficulty normal, structures, PvP
        if (this.config.trustPlayers()) settings |= 0x800;
        b.writeInt(settings);
        b.writeByte(0);           // host index
        b.writeInt(0);            // texture pack
        writeLce(b);
        this.ctx.flush();
    }

    /** The LCE Login response, built from the Java JoinGame. */
    private void sendLogin(final int lceEid, final int gameMode, final int dimension, final int difficulty, final int maxPlayers, final String levelType) {
        final ByteBuf b = this.ctx.alloc().buffer();
        final long xuid = 0x0009000000000000L | (this.javaName.toLowerCase().hashCode() & 0xFFFFFFFFL);
        b.writeByte(0x01);
        b.writeInt(lceEid);
        Types.writeLce(b, "");
        Types.writeLce(b, JavaToLce.levelType(levelType));
        b.writeLong(0);                   // seed
        b.writeInt(JavaToLce.lceGameMode(gameMode)); // incl. hardcore bit 8 (LCE has no spectator mode)
        b.writeByte(dimension);
        b.writeByte(0);                   // map height (256)
        b.writeByte(Math.min(this.config.maxPlayers(), Math.max(maxPlayers, 1)));
        b.writeLong(xuid);
        b.writeLong(xuid);
        b.writeBoolean(false);            // friends only UGC
        b.writeInt(0);                    // UGC players version
        b.writeByte(difficulty);
        b.writeInt(0);                    // multiplayer instance id
        b.writeByte(0);                   // player index
        b.writeInt(this.skinId);
        b.writeInt(this.capeId);
        b.writeBoolean(false);            // guest
        b.writeBoolean(true);             // new sea level (63, like Java)
        b.writeInt(this.config.trustPlayers() ? (1 << 11) | (1 << 12) : 0); // doors / switches, containers
        b.writeShort(this.config.worldSize());
        b.writeByte(8);                   // hell scale
        writeLce(b);
    }

    /**
     * One LCE client packet -> one Java 1.7 packet (VarInt id + data), or null to drop it.
     * Every LCE packet has to be read whole, also the dropped ones, to keep the stream in sync.
     */
    private ByteBuf lceToJava(final int id, final ByteBuf in) {
        switch (id) {
            case 0x03 -> { // chat
                final int type = in.readShort();
                final int counts = in.readShort();
                final List<String> strings = new ArrayList<>();
                for (int i = 0; i < ((counts >> 4) & 0xF); i++) strings.add(Types.readLce(in));
                in.skipBytes((counts & 0xF) * 4);
                if (this.config.debug()) Logger.LOGGER.info("[lce2java] chat from client: type " + type + ", " + strings);
                if (type != 0 || strings.isEmpty()) return null;
                String text = strings.get(0);
                final String cmd = text.trim().toLowerCase(Locale.ROOT);
                if (cmd.equals("/cords") || cmd.equals("/coords")) {
                    tellCoords();
                    return null;
                }
                if (text.length() > 100) text = text.substring(0, 100);
                final ByteBuf b = java(0x01);
                Types.writeJava(b, text);
                return b;
            }
            case 0x07 -> { // interact
                in.readInt(); // source (us)
                final int target = in.readInt();
                final int action = in.readByte();
                final ByteBuf b = java(0x02);
                b.writeInt(this.entities.java(target));
                b.writeByte(action);
                return b;
            }
            case 0x0A -> {
                final int flags = in.readByte();
                if (dropMove(0, 0, false)) return null;
                final ByteBuf b = java(0x03);
                b.writeBoolean((flags & 1) != 0);
                return b;
            }
            case 0x0B, 0x0D -> { // x, feet y, eyes y, z (+ yaw, pitch)
                final double x = in.readDouble(), y = in.readDouble(), eyes = in.readDouble(), z = in.readDouble();
                float yaw = 0, pitch = 0;
                if (id == 0x0D) {
                    yaw = in.readFloat();
                    pitch = in.readFloat();
                }
                final boolean onGround = (in.readByte() & 1) != 0;
                if (dropMove(x, z, true)) return null;
                if (id == 0x0D) {
                    this.pyaw = yaw;
                    this.ppitch = pitch;
                }
                final double jx = x + this.toLce.ox, jz = z + this.toLce.oz;
                final ByteBuf b = java(id == 0x0D ? 0x06 : 0x04);
                b.writeDouble(jx);
                b.writeDouble(y);
                b.writeDouble(eyes);
                b.writeDouble(jz);
                if (id == 0x0D) {
                    b.writeFloat(yaw);
                    b.writeFloat(pitch);
                }
                b.writeBoolean(onGround);
                if (this.state == State.PLAY) clientMoved(jx, eyes, jz);
                return b;
            }
            case 0x0C -> {
                final float yaw = in.readFloat(), pitch = in.readFloat();
                final boolean onGround = (in.readByte() & 1) != 0;
                if (dropMove(0, 0, false)) return null;
                this.pyaw = yaw;
                this.ppitch = pitch;
                final ByteBuf b = java(0x05);
                b.writeFloat(yaw);
                b.writeFloat(pitch);
                b.writeBoolean(onGround);
                return b;
            }
            case 0x0E -> { // dig
                final int status = in.readUnsignedByte(), x = in.readInt(), y = in.readUnsignedByte(), z = in.readInt(), face = in.readUnsignedByte();
                final boolean noBlock = status == 3 || status == 4 || status == 5; // drop item(s), release use item
                final ByteBuf b = java(0x07);
                b.writeByte(status);
                b.writeInt(noBlock ? x : x + this.toLce.ox);
                b.writeByte(y);
                b.writeInt(noBlock ? z : z + this.toLce.oz);
                b.writeByte(face);
                return b;
            }
            case 0x0F -> { // use item / place block (face 255 = use in the air, no block)
                final int x = in.readInt(), y = in.readUnsignedByte(), z = in.readInt(), face = in.readUnsignedByte();
                final boolean air = face == 255;
                final ByteBuf b = java(0x08);
                b.writeInt(air ? x : x + this.toLce.ox);
                b.writeByte(y);
                b.writeInt(air ? z : z + this.toLce.oz);
                b.writeByte(face);
                Types.itemLceToJava(in, b);
                b.writeBytes(in, 3);
                return b;
            }
            case 0x10 -> {
                final ByteBuf b = java(0x09);
                b.writeShort(in.readShort());
                return b;
            }
            case 0x12 -> { // animate
                in.readInt();
                final ByteBuf b = java(0x0A);
                b.writeInt(this.entities.selfJava);
                b.writeByte(in.readByte());
                return b;
            }
            case 0x13 -> { // player command
                in.readInt();
                int action = in.readByte();
                final int data = in.readInt();
                if (action == 8) action = 6;      // RIDING_JUMP -> horse jump
                else if (action == 9) action = 7; // OPEN_INVENTORY -> open horse inventory
                else if (action > 7) return null;
                if (action == 1 || action == 2) { // sneak: drop it if the server already has this state (we paused it)
                    this.clientSneak = action == 1;
                    if (this.serverSneak == this.clientSneak) return null;
                    this.serverSneak = this.clientSneak;
                    this.sneakActed = true;
                }
                if (action == 4 || action == 5) {
                    this.clientSprint = action == 4;
                    if (this.serverSprint == this.clientSprint) return null;
                    this.serverSprint = this.clientSprint;
                    this.sprintActed = true;
                }
                final ByteBuf b = java(0x0B);
                b.writeInt(this.entities.selfJava);
                b.writeByte(action);
                b.writeInt(data);
                return b;
            }
            case 0x1B -> { // player input
                final ByteBuf b = java(0x0C);
                b.writeBytes(in, 4 + 4 + 1 + 1);
                return b;
            }
            case 0x65 -> {
                final ByteBuf b = java(0x0D);
                final int window = in.readByte();
                if (window != 0 && this.toLce.swallowClose) { // the client closing the screen the server just replaced
                    this.toLce.swallowClose = false;
                    b.release();
                    return null;
                }
                if (window != 0) {
                    this.toLce.windowOpen = false;
                    this.crafting.closeWindow();
                }
                b.writeByte(window);
                return b;
            }
            case 0x66 -> { // container click
                if (this.config.debug()) {
                    final int r = in.readerIndex(); // window, slot, button, action, mode
                    Logger.LOGGER.info("[lce2java] click window " + in.getByte(r) + " slot " + in.getShort(r + 1) + " button " + in.getByte(r + 3) + " mode " + in.getByte(r + 6));
                }
                final ByteBuf b = java(0x0E);
                final byte window = in.readByte();
                final int slot = this.toLce.slotToJava(window, in.readShort());
                if (slot == -1 && this.toLce.padWindow == window) { // one of the empty slots we added to the chest
                    b.release();
                    in.skipBytes(in.readableBytes());
                    return null;
                }
                b.writeByte(window);
                b.writeShort(slot);
                b.writeBytes(in, 1 + 2 + 1);
                Types.itemLceToJava(in, b);
                return b;
            }
            case 0x6A -> {
                final ByteBuf b = java(0x0F);
                b.writeBytes(in, 1 + 2 + 1);
                return b;
            }
            case 0x6B -> { // creative slot
                final ByteBuf b = java(0x10);
                b.writeShort(in.readShort());
                Types.itemLceToJava(in, b);
                return b;
            }
            case 0x6C -> { // enchant / button
                final ByteBuf b = java(0x11);
                b.writeBytes(in, 2);
                return b;
            }
            case 0x82 -> { // sign (+ verified / censored)
                final ByteBuf b = java(0x12);
                b.writeInt(in.readInt() + this.toLce.ox);
                b.writeShort(in.readShort());
                b.writeInt(in.readInt() + this.toLce.oz);
                in.skipBytes(2);
                for (int i = 0; i < 4; i++) {
                    String line = Types.readLce(in);
                    if (line.length() > 15) line = line.substring(0, 15);
                    Types.writeJava(b, line);
                }
                return b;
            }
            case 0xCA -> { // abilities
                final ByteBuf b = java(0x13);
                b.writeBytes(in, 1 + 4 + 4);
                return b;
            }
            case 0xCD -> { // client command: 1 = respawn
                final int action = in.readByte();
                if (action != 1) return null;
                final ByteBuf b = java(0x16);
                b.writeByte(0);
                return b;
            }
            case 0xFF -> {
                Logger.LOGGER.info("lce2java: " + this.lceName + " disconnected by the LCE client (reason " + in.readInt() + ")");
                if (this.java != null) this.java.close();
                this.ctx.close();
                this.state = State.CLOSED;
                return null;
            }
            case 0x9A, 0xA0 -> { // texture (and geometry): a request (no data) for one of our Java skins
                final String name = Types.readJavaUtf(in);
                final int skinId = id == 0xA0 ? in.readInt() : 0;
                final int n = in.readShort();
                if (n > 0) in.skipBytes(n);
                if (id == 0xA0) {
                    in.readInt();
                    final int boxes = in.readShort();
                    if (boxes > 0) in.skipBytes(boxes * (2 + 8 * 4));
                }
                if (n <= 0) sendSkin(id, name, skinId);
                return null;
            }
            case 0x96 -> { // craft item (recipe menu): recipe index -> Java grid clicks
                in.skipBytes(2);
                final int recipe = in.readInt();
                final List<ByteBuf> clicks = new ArrayList<>(), result = new ArrayList<>();
                final String error = this.crafting.craft(recipe, this::java, clicks, result);
                if (error != null) {
                    writeLce(this.toLce.chat("§c" + error));
                    this.ctx.flush();
                    // the LCE client already took the items locally: get the real inventory back from the server
                    this.craftTicks.add(new ArrayList<>(List.of(this.crafting.resync(this::java))));
                    return null;
                }
                this.craftTicks.add(clicks);
                this.craftTicks.add(result);
                return null;
            }
            default -> {
                skipLce(id, in);
                return null;
            }
        }
    }

    /** Reads (and drops) LCE client packets that have no Java counterpart. */
    private static void skipLce(final int id, final ByteBuf in) {
        switch (id) {
            case 0x00 -> in.skipBytes(4); // keep alive (we answer the Java ones ourselves)
            case 0x01 -> {
                in.readInt();
                Types.readLce(in);
                Types.readLce(in);
                in.skipBytes(8 + 4 + 1 + 1 + 1 + 8 + 8 + 1 + 4 + 1 + 4 + 1 + 4 + 4 + 1 + 1 + 4 + 2 + 1);
            }
            case 0x02 -> {
                in.readShort();
                Types.readLce(in);
                in.skipBytes(1 + 4);
                final int players = in.readUnsignedByte();
                in.skipBytes(players * 8 + 14 + 4 + 1 + 4);
            }
            case 0x09 -> { // respawn
                in.skipBytes(1 + 1 + 2);
                Types.readLce(in);
                in.skipBytes(8 + 1 + 1 + 2 + 2 + 1);
            }
            case 0x97 -> in.skipBytes(8);
            case 0x98 -> in.skipBytes(4);
            case 0x99 -> in.skipBytes(5);
            case 0x9D -> { // texture change
                in.skipBytes(4 + 1);
                Types.skipJavaUtf(in);
            }
            case 0x9F -> in.skipBytes(1);
            case 0xA1 -> {
                in.skipBytes(4 + 4);
                Types.skipJavaUtf(in);
            }
            case 0xA6 -> in.skipBytes(1 + 4 + 4);
            case 0xA7 -> { // game command
                in.readInt();
                final int n = in.readShort();
                if (n > 0) in.skipBytes(n);
            }
            case 0xC9 -> in.skipBytes(1 + 2 + 4 + 4);
            case 0xFA -> { // custom payload
                Types.readLce(in);
                final int n = in.readShort();
                if (n > 0) in.skipBytes(n);
            }
            default -> throw new IllegalStateException("Unknown LCE client packet 0x" + Integer.toHexString(id));
        }
    }

    private ByteBuf java(final int id) {
        final ByteBuf b = this.ctx.alloc().buffer();
        Types.writeVarInt(b, id);
        return b;
    }

    /** Frames an LCE packet ([u32 length][packet]) and writes it (no flush). */
    void writeLce(final ByteBuf packet) {
        try {
            if (this.state == State.CLOSED || !this.ctx.channel().isActive()) return;
            if (this.config.debug()) {
                Logger.LOGGER.info("[lce2java] -> LCE 0x" + Integer.toHexString(packet.getUnsignedByte(packet.readerIndex())) + " (" + packet.readableBytes() + " bytes)");
            }
            final ByteBuf framed = this.ctx.alloc().buffer(packet.readableBytes() + 4);
            framed.writeInt(packet.readableBytes());
            framed.writeBytes(packet);
            this.ctx.write(framed);
        } finally {
            packet.release();
        }
    }

    /** Shows the reason in chat, then disconnects the LCE client ("kicked") and the Java side. */
    void kick(final String reason) {
        if (this.state == State.CLOSED) return;
        Logger.LOGGER.info("lce2java: disconnecting " + this.lceName + ": " + reason);
        if (this.ctx.channel().isActive()) {
            // Before the join is complete the client has no player yet: a chat packet then crashes it (null read), so it only gets the disconnect.
            if (this.state == State.PLAY) writeLce(this.toLce.chat("§c" + reason));
            final ByteBuf b = this.ctx.alloc().buffer(5);
            b.writeByte(0xFF);
            b.writeInt(8); // eDisconnect_Kicked
            writeLce(b);
            this.ctx.writeAndFlush(io.netty.buffer.Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
        }
        this.state = State.CLOSED;
        if (this.java != null) this.java.close();
    }

    // ================================================================== Java side

    private void connectJava() {
        Logger.LOGGER.info("lce2java: " + this.lceName + " joins as " + this.javaName + " through ViaProxy at " + this.proxy);
        new Bootstrap()
                .group(this.ctx.channel().eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
                .handler(new JavaHandler())
                .connect(this.proxy)
                .addListener((ChannelFutureListener) f -> {
                    if (!f.isSuccess()) {
                        kick("Could not reach ViaProxy at " + this.proxy + ": " + f.cause().getMessage());
                        return;
                    }
                    this.java = f.channel();
                    if (this.state == State.CLOSED) {
                        this.java.close();
                        return;
                    }
                    final ByteBuf hs = java(0x00);
                    Types.writeVarInt(hs, JAVA_PROTOCOL);
                    Types.writeJava(hs, this.proxy.getHostString());
                    hs.writeShort(this.proxy.getPort());
                    Types.writeVarInt(hs, 2); // login
                    writeJava(hs, false);
                    final ByteBuf login = java(0x00);
                    Types.writeJava(login, this.javaName);
                    writeJava(login, true);
                });
    }

    /** Length-prefixes a Java packet (VarInt id + data) and writes it. */
    private void writeJava(final ByteBuf packet, final boolean flush) {
        try {
            if (this.java == null || !this.java.isActive()) {
                if (this.config.debug()) Logger.LOGGER.info("[lce2java] dropped a packet for the server: not connected");
                return;
            }
            if (this.config.debug() && packet.getByte(packet.readerIndex()) == 0x01) {
                Logger.LOGGER.info("[lce2java] -> Java chat " + ByteBufUtil.hexDump(packet));
            }
            final ByteBuf framed = this.java.alloc().buffer(packet.readableBytes() + 5);
            Types.writeVarInt(framed, packet.readableBytes());
            framed.writeBytes(packet);
            if (flush) this.java.writeAndFlush(framed);
            else this.java.write(framed);
        } finally {
            packet.release();
        }
    }

    /**
     * Runs once per client tick, right before the client's movement packet is forwarded, so everything we add is inside
     * a client tick like a real client's packets (Grim Post / PacketOrderA check that order).
     * <p>
     * Sends the next batch of crafting clicks. Clicks while sprinting or sneaking are flagged (Grim MultiActionsC), so
     * we first wait up to a second for the client to stop by itself, then pause sprint / sneak ourselves and switch it
     * back on after the craft. Only one sprint / sneak change goes out per tick: two in one tick are flagged too
     * (Grim BadPacketsX, PacketOrderH).
     */
    private void sendCraftBatch() {
        final boolean acted = this.sprintActed || this.sneakActed;
        this.sprintActed = this.sneakActed = false;
        if (this.craftTicks.isEmpty()) {
            this.craftWait = 0;
            if (acted) return;
            if (this.serverSprint != this.clientSprint) { // restore what we paused
                this.serverSprint = this.clientSprint;
                writeJava(playerAction(this.serverSprint ? 4 : 5), false);
            } else if (this.serverSneak != this.clientSneak) {
                this.serverSneak = this.clientSneak;
                writeJava(playerAction(this.serverSneak ? 1 : 2), false);
            }
            return;
        }
        if (this.serverSprint || this.serverSneak) {
            final boolean paused = this.serverSprint != this.clientSprint || this.serverSneak != this.clientSneak;
            if (!paused && this.craftWait++ < 20) return; // give the client a second to stop by itself
            if (acted) return;
            if (this.serverSprint) {
                this.serverSprint = false;
                writeJava(playerAction(5), false);
            } else {
                this.serverSneak = false;
                writeJava(playerAction(2), false);
            }
            return;
        }
        this.craftWait = 0;
        for (ByteBuf b : this.craftTicks.poll()) writeJava(b, false);
    }

    private ByteBuf playerAction(final int action) {
        final ByteBuf b = java(0x0B);
        b.writeInt(this.entities.selfJava);
        b.writeByte(action);
        b.writeInt(0);
        return b;
    }

    /** One client tick of a running re-centering (more chunks at their new position). */
    private void streamWorld() {
        final List<ByteBuf> out = new ArrayList<>();
        this.toLce.streamTick(out);
        if (out.isEmpty()) return;
        for (ByteBuf b : out) writeLce(b);
        this.ctx.flush();
    }

    boolean skinsOn() {
        return this.config.skins();
    }

    private void sendSkin(final int packetId, final String name, final int skinId) {
        final var png = Skins.png(name);
        if (png == null) return; // not one of ours
        png.thenAccept(bytes -> this.ctx.executor().execute(() -> {
            final ByteBuf b = this.ctx.alloc().buffer();
            b.writeByte(packetId);
            Types.writeJavaUtf(b, name);
            if (packetId == 0xA0) b.writeInt(skinId);
            b.writeShort(bytes.length);
            b.writeBytes(bytes);
            if (packetId == 0xA0) {
                b.writeInt(0);   // anim override
                b.writeShort(0); // no extra boxes
            }
            writeLce(b);
            this.ctx.flush();
        }));
    }

    /** No skin from the server (offline mode): find one by name at Mojang and change the skin once we have it. */
    void lookUpSkin(final int lceId, final int javaId, final String name) {
        if (!this.config.skinLookup()) return;
        Skins.urlForName(name).thenAccept(url -> {
            if (url == null) return;
            this.ctx.executor().execute(() -> {
                if (this.entities.java(lceId) != javaId) return; // gone meanwhile
                writeLce(this.toLce.textureChange(lceId, Skins.textureName(url)));
                this.ctx.flush();
            });
        });
    }

    /** Answers a rejected transaction of our own crafting clicks (the server waits for this before accepting more). */
    void confirmTransaction(final int window, final short action) {
        final ByteBuf b = java(0x0F);
        b.writeByte(window);
        b.writeShort(action);
        b.writeBoolean(true);
        writeJava(b, true);
    }

    /** /cords: real Java coordinates (the LCE screen shows coordinates relative to the re-centered world). */
    private void tellCoords() {
        final double feet = this.py - 1.62;
        final String dim = switch (this.toLce.dimension) {
            case -1 -> "Nether";
            case 1 -> "End";
            default -> "Overworld";
        };
        writeLce(this.toLce.chat(String.format(Locale.ROOT, "§eJava coordinates: §fX %.1f  Y %.1f  Z %.1f §7(%s)",
                this.px, feet, this.pz, dim)));
        writeLce(this.toLce.chat(String.format(Locale.ROOT, "§7LCE screen: X %.1f  Z %.1f (offset %d, %d)",
                this.px - this.toLce.ox, this.pz - this.toLce.oz, this.toLce.ox, this.toLce.oz)));
        this.ctx.flush();
    }

    void toJavaKeepAlive(final int value) {
        final ByteBuf b = java(0x00);
        b.writeInt(value);
        writeJava(b, true);
    }

    private void onJavaPacket(final int id, final ByteBuf in) throws Exception {
        if (!this.javaPlay) {
            switch (id) {
                case 0x00 -> kick(io.github.goeroesmonk.lce2java.data.ChatText.toLegacy(Types.readJava(in)));
                case 0x01 -> kick("The server is in online mode. Give ViaProxy an account (auth method) or use an offline-mode server.");
                case 0x02 -> {
                    final String uuid = Types.readJava(in);
                    final String name = Types.readJava(in);
                    this.javaPlay = true;
                    Logger.LOGGER.info("lce2java: " + this.lceName + " logged in as " + name + " (" + uuid + ")");
                }
                default -> kick("Unexpected login packet 0x" + Integer.toHexString(id));
            }
            return;
        }
        if (this.state == State.CONNECTING) {
            if (id != 0x01) return; // nothing comes before JoinGame
            final int eid = in.readInt();
            final int gameMode = in.readUnsignedByte();
            final int dimension = in.readByte();
            final int difficulty = in.readUnsignedByte();
            final int maxPlayers = in.readUnsignedByte();
            final String levelType = Types.readJava(in);
            this.toLce.dimension = dimension;
            this.toLce.gameMode = gameMode & 7;
            final int lceEid = this.entities.self(eid);
            sendLogin(lceEid, gameMode, dimension, difficulty, maxPlayers, levelType);
            this.state = State.PLAY;
            this.joinedAt = System.currentTimeMillis();
            this.counted = true;
            io.github.goeroesmonk.lce2java.LanBroadcast.PLAYERS.incrementAndGet();
            sendClientInfo();
            Logger.LOGGER.info("lce2java: " + this.lceName + " joined (entity " + eid + ", game mode " + (gameMode & 7) + ", dimension " + dimension + ")");
            return;
        }
        if (this.state != State.PLAY) return;
        final List<ByteBuf> out = new ArrayList<>(4);
        try {
            this.toLce.translate(id, in, out);
        } catch (Exception | Error e) {
            for (ByteBuf b : out) b.release();
            throw e;
        }
        // The LCE client refuses to open a screen while it is still loading in: hold window packets back for a moment after joining
        final boolean replace = this.toLce.replacing; // a window replaced another: the close goes out now, the open follows once the client closed it
        this.toLce.replacing = false;
        if (replace) writeLce(out.remove(0));
        final long wait = Math.max(4000 - (System.currentTimeMillis() - this.joinedAt), replace ? 300 : 0);
        if (this.held != null || (wait > 0 && (id == 0x2D || id == 0x2E || id == 0x2F || id == 0x30))) {
            if (this.held == null) {
                this.held = new ArrayList<>();
                this.ctx.channel().eventLoop().schedule(() -> {
                    final List<ByteBuf> q = this.held;
                    this.held = null;
                    for (ByteBuf b : q) {
                        if (this.ctx.channel().isActive()) writeLce(b);
                        else b.release();
                    }
                }, Math.max(wait, 0), TimeUnit.MILLISECONDS);
            }
            this.held.addAll(out); // everything after the first held packet queues up too, so the order stays
            return;
        }
        for (ByteBuf b : out) writeLce(b);
    }

    private long joinedAt;
    private boolean counted;
    private List<ByteBuf> held;

    /** What a Java client sends right after joining: its settings and brand (some servers ignore chat from clients that don't). */
    private void sendClientInfo() {
        final ByteBuf settings = java(0x15);
        Types.writeJava(settings, "en_US");
        settings.writeByte(10); // view distance
        settings.writeByte(0); // chat: enabled
        settings.writeBoolean(true); // chat colours
        settings.writeByte(2); // difficulty
        settings.writeBoolean(true); // cape
        writeJava(settings, false);
        final ByteBuf brand = java(0x17);
        Types.writeJava(brand, "MC|Brand");
        final byte[] vanilla = "vanilla".getBytes(io.netty.util.CharsetUtil.UTF_8);
        brand.writeShort(vanilla.length);
        brand.writeBytes(vanilla);
        writeJava(brand, true);
    }

    private final class JavaHandler extends ChannelInboundHandlerAdapter {

        @Override
        public void channelRead(final ChannelHandlerContext jctx, final Object msg) {
            if (!(msg instanceof ByteBuf buf)) return;
            try {
                if (LceSession.this.state == State.CLOSED) return;
                if (LceSession.this.javaIn == null) LceSession.this.javaIn = jctx.alloc().buffer();
                LceSession.this.javaIn.writeBytes(buf);
            } finally {
                buf.release();
            }
            final ByteBuf in = LceSession.this.javaIn;
            int id = -1;
            try {
                while (in.isReadable() && LceSession.this.state != State.CLOSED) {
                    in.markReaderIndex();
                    final int len;
                    try {
                        len = Types.readVarInt(in);
                    } catch (IndexOutOfBoundsException e) {
                        in.resetReaderIndex();
                        break;
                    }
                    if (in.readableBytes() < len) {
                        in.resetReaderIndex();
                        break;
                    }
                    final ByteBuf packet = in.readSlice(len);
                    id = Types.readVarInt(packet);
                    if (LceSession.this.config.debug() && id != 0x15 && id != 0x16 && id != 0x17 && id != 0x12) {
                        Logger.LOGGER.info("[lce2java] <- Java 0x" + Integer.toHexString(id) + " " + ByteBufUtil.hexDump(packet, packet.readerIndex(), Math.min(packet.readableBytes(), 32)));
                    }
                    onJavaPacket(id, packet);
                }
                if (LceSession.this.javaIn != null) LceSession.this.javaIn.discardSomeReadBytes();
                LceSession.this.ctx.flush();
            } catch (Throwable t) {
                Logger.LOGGER.error("lce2java: could not translate Java packet 0x" + Integer.toHexString(id), t);
                kick("lce2java error on server packet 0x" + Integer.toHexString(id) + ": " + t.getMessage());
            }
        }

        @Override
        public void channelInactive(final ChannelHandlerContext jctx) {
            if (LceSession.this.state != State.CLOSED) kick("Lost the connection to the server");
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext jctx, final Throwable cause) {
            Logger.LOGGER.warn("lce2java: Java connection error: " + cause);
            jctx.close();
        }

    }

}

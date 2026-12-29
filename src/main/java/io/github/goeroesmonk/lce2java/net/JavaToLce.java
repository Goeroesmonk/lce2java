package io.github.goeroesmonk.lce2java.net;

import io.github.goeroesmonk.lce2java.data.ChatText;
import io.github.goeroesmonk.lce2java.data.LceSounds;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import net.raphimc.viaproxy.util.logging.Logger;

import io.netty.buffer.ByteBufUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Translates Java 1.7.10 play packets (server -> client) into LCE packets.
 */
public final class JavaToLce {

    private static final Map<String, Integer> ATTRIBUTES = Map.of(
            "generic.maxHealth", 0, "generic.followRange", 1, "generic.knockbackResistance", 2, "generic.movementSpeed", 3,
            "generic.attackDamage", 4, "horse.jumpStrength", 5, "zombie.spawnReinforcements", 6
    );

    private final ByteBufAllocator alloc;
    private final EntityMap entities;
    private final LceSession session;
    private final boolean debug;

    int dimension;
    int gameMode;

    /** Chests LCE can't show as they are (e.g. 36 slots): window id, Java size and the size LCE is told. -1 = none. */
    int padWindow = -1, padFrom, padTo;
    private int windowType = -1;
    /** A window is open on the client; when the server opens another one the client sends a close for the old one, which must not reach the server */
    boolean windowOpen;
    boolean swallowClose;
    int openWindowId;
    /** set when a window replaces an open one: the old screen is closed first and the new one opens a moment later */
    boolean replacing;

    /** LCE has no spectator mode: 3 becomes adventure (2). */
    static int lceGameMode(final int mode) {
        return (mode & 7) == 3 ? (mode & ~7) | 2 : mode;
    }

    /** Java container slot -> LCE slot. */
    int slotToLce(final int window, final int slot) {
        return window == this.padWindow && slot >= this.padFrom ? slot + (this.padTo - this.padFrom) : slot;
    }

    /** LCE container slot -> Java slot, or -1 for one of the empty slots we added. */
    int slotToJava(final int window, final int slot) {
        if (window != this.padWindow || slot < this.padFrom) return slot;
        return slot < this.padTo ? -1 : slot - (this.padTo - this.padFrom);
    }
    /** Chunks the LCE client can have: |chunk x / z| < limit. */
    private final int chunkLimit;
    private final int xzSize;
    /** Config "recenter": false keeps the LCE origin on Java 0,0. */
    private final boolean recentering;

    // ------------------------------------------------------------------ world offset
    // LCE worlds are at most 320 chunks wide around 0,0. The plugin keeps the player near the LCE origin: LCE x = Java x - ox.
    // When the player gets near the LCE edge, the offset moves (re-centering): the cached chunks are sent again at their
    // new LCE coordinates and the entities are moved along.

    /** World offset in blocks (multiples of 16). */
    int ox, oz;
    /** The first position of this world came: the offset is set. */
    boolean havePos;
    /** Java chunk -> LCE world packets (in Java coordinates) to send again after re-centering. */
    private final Map<Long, List<byte[]>> world = new HashMap<>();

    private static long key(final int cx, final int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    /**
     * Half the LCE world width in chunks for the current dimension. The client clamps the world to 320 chunks
     * (LevelData), the Nether is that / hell scale (the client forces scale 8 for 320 wide worlds: 40 chunks). The End
     * has no size of its own on the client (TheEndDimension doesn't override getXZSize), so it is as big as the overworld.
     */
    private int limitChunks() {
        return this.dimension == -1 ? Math.max(this.chunkLimit / 8, 4) : this.chunkLimit;
    }

    /** Is the player (Java block coordinates) far enough from the LCE origin to re-center? */
    boolean needsRecenter(final double x, final double z) {
        if (!this.recentering) return false;
        final int limit = limitChunks() * 16;
        final int t = Math.max(limit - 12 * 16, limit / 2);
        return Math.abs(x - this.ox) > t || Math.abs(z - this.oz) > t;
    }

    // Re-centering is spread over client ticks so it doesn't freeze the client: the chunks right around the player go
    // out at once, the rest nearest-first a few per tick, and the old copies are hidden after that.

    /** Chunks sent at once on re-centering: this radius around the player. */
    private static final int RECENTER_NOW_RADIUS = 2;
    /** Chunks sent per client tick after that, and old chunk positions hidden per tick. */
    private static final int STREAM_PER_TICK = 6, HIDE_PER_TICK = 24;

    /** Java chunks still to send at their new LCE position (nearest first). */
    private final java.util.ArrayDeque<Long> pendingSend = new java.util.ArrayDeque<>();
    private final java.util.Set<Long> pendingSendSet = new java.util.HashSet<>();
    /** Old LCE chunk positions still to hide. */
    private final java.util.LinkedHashSet<Long> pendingHide = new java.util.LinkedHashSet<>();

    /** One client tick: sends the next re-centered chunks, then hides old positions. */
    void streamTick(final List<ByteBuf> out) {
        for (int i = 0; i < STREAM_PER_TICK && !this.pendingSend.isEmpty(); i++) sendCached(this.pendingSend.poll(), out);
        if (!this.pendingSend.isEmpty()) return;
        final java.util.Iterator<Long> it = this.pendingHide.iterator();
        for (int i = 0; i < HIDE_PER_TICK && it.hasNext(); i++) {
            final long p = it.next();
            it.remove();
            out.add(ChunkWriter.visibility(this.alloc, (int) (p >> 32), (int) p, false));
        }
    }

    /** Sends everything still waiting from a re-centering (before the next one starts). */
    private void flushStream(final List<ByteBuf> out) {
        while (!this.pendingSend.isEmpty()) sendCached(this.pendingSend.poll(), out);
        for (long p : this.pendingHide) out.add(ChunkWriter.visibility(this.alloc, (int) (p >> 32), (int) p, false));
        this.pendingHide.clear();
    }

    private void sendCached(final long k, final List<ByteBuf> out) {
        this.pendingSendSet.remove(k);
        final List<byte[]> packets = this.world.get(k);
        final int cx = (int) (k >> 32), cz = (int) k;
        if (packets == null || !inWorld(cx, cz)) return;
        final int lx = cx - (this.ox >> 4), lz = cz - (this.oz >> 4);
        this.pendingHide.remove(key(lx, lz)); // something lives here now: don't hide it later
        out.add(ChunkWriter.visibility(this.alloc, lx, lz, true));
        for (byte[] p : packets) out.add(patch(p));
    }

    /** Moves the LCE origin to (x, z): sends the chunks again shifted (nearest first, see streamTick) and moves the entities. */
    void recenter(final double x, final double z, final List<ByteBuf> out) {
        flushStream(out);
        final java.util.Set<Long> oldPositions = new java.util.LinkedHashSet<>();
        for (long k : this.world.keySet()) {
            final int cx = (int) (k >> 32), cz = (int) k;
            if (inWorld(cx, cz)) oldPositions.add(key(cx - (this.ox >> 4), cz - (this.oz >> 4)));
        }
        final int nx = this.recentering ? Math.floorDiv((int) Math.floor(x), 16) * 16 : 0;
        final int nz = this.recentering ? Math.floorDiv((int) Math.floor(z), 16) * 16 : 0;
        if (this.havePos && (nx != this.ox || nz != this.oz)) {
            Logger.LOGGER.info("[lce2java] re-centering the LCE world on " + nx + ", " + nz);
        }
        this.ox = nx;
        this.oz = nz;
        this.havePos = true;
        // old positions a re-sent chunk will cover don't need hiding (the full chunk replaces them)
        final int pcx = Math.floorDiv((int) Math.floor(x), 16), pcz = Math.floorDiv((int) Math.floor(z), 16);
        final List<Long> chunks = new ArrayList<>();
        for (long k : this.world.keySet()) {
            final int cx = (int) (k >> 32), cz = (int) k;
            if (!inWorld(cx, cz)) continue;
            chunks.add(k);
            oldPositions.remove(key(cx - (this.ox >> 4), cz - (this.oz >> 4)));
        }
        this.pendingHide.addAll(oldPositions);
        chunks.sort(java.util.Comparator.comparingInt(k -> {
            final int dx = (int) (k >> 32) - pcx, dz = (int) (long) k - pcz;
            return dx * dx + dz * dz;
        }));
        for (long k : chunks) {
            final int dx = (int) (k >> 32) - pcx, dz = (int) k - pcz;
            if (Math.abs(dx) <= RECENTER_NOW_RADIUS && Math.abs(dz) <= RECENTER_NOW_RADIUS) {
                sendCached(k, out);
            } else {
                this.pendingSend.add(k);
                this.pendingSendSet.add(k);
            }
        }
        // paintings: remove and spawn again at the new LCE position
        final List<Integer> paintings = new ArrayList<>(this.entities.paintings().keySet());
        for (int start = 0; start < paintings.size(); start += 127) {
            final int n = Math.min(127, paintings.size() - start);
            final ByteBuf b = pkt(0x1D);
            b.writeByte(n);
            for (int i = start; i < start + n; i++) b.writeInt(paintings.get(i));
            out.add(b);
        }
        for (Map.Entry<Integer, EntityMap.Painting> e : this.entities.paintings().entrySet()) out.add(painting(e.getKey(), e.getValue()));
        for (Map.Entry<Integer, int[]> e : this.entities.positions().entrySet()) {
            final int[] pos = e.getValue();
            final byte[] rot = this.entities.rotation(e.getKey());
            final ByteBuf b = pkt(0x22);
            b.writeShort(e.getKey());
            b.writeInt(pos[0] - this.ox * 32);
            b.writeInt(pos[1]);
            b.writeInt(pos[2] - this.oz * 32);
            b.writeByte(rot[0]);
            b.writeByte(rot[1]);
            out.add(b);
        }
    }

    private ByteBuf painting(final int lceId, final EntityMap.Painting p) {
        final ByteBuf b = pkt(0x19);
        b.writeInt(lceId);
        Types.writeLce(b, p.title());
        b.writeInt(p.x() - this.ox);
        b.writeInt(p.y());
        b.writeInt(p.z() - this.oz);
        b.writeInt(p.dir());
        return b;
    }

    /** Keeps a world packet (Java coordinates) for re-centering and sends it shifted when it is inside the LCE world. */
    private void world(final ByteBuf b, final int cx, final int cz, final List<ByteBuf> out) {
        final byte[] bytes = ByteBufUtil.getBytes(b);
        b.release();
        final long k = key(cx, cz);
        final int id = bytes[0] & 0xFF;
        final boolean waiting = this.pendingSendSet.contains(k); // re-centering will send it: only cache for now
        if (id == 0x32) { // visibility
            if (bytes[9] == 0) {
                this.world.remove(k);
                if (waiting) { // unloaded before we sent it again: nothing to do on the client
                    this.pendingSendSet.remove(k);
                    this.pendingSend.remove(k);
                    return;
                }
            }
            if (inWorld(cx, cz)) {
                this.pendingHide.remove(key(cx - (this.ox >> 4), cz - (this.oz >> 4)));
                out.add(patch(bytes));
            }
            return;
        }
        List<byte[]> list = this.world.get(k);
        if (list == null || (id == 0x33 && (bytes[1] & 1) != 0)) {
            list = new ArrayList<>(2);
            this.world.put(k, list);
        }
        if (list.size() < 1024) list.add(bytes);
        if (waiting) return;
        if (inWorld(cx, cz)) {
            this.pendingHide.remove(key(cx - (this.ox >> 4), cz - (this.oz >> 4)));
            out.add(patch(bytes));
        }
    }

    /** A copy of a world packet with its coordinates moved into LCE space. */
    private ByteBuf patch(final byte[] bytes) {
        final ByteBuf b = this.alloc.buffer(bytes.length);
        b.writeBytes(bytes);
        final int cox = this.ox >> 4, coz = this.oz >> 4;
        switch (bytes[0] & 0xFF) {
            case 0x33 -> {
                b.setInt(2, b.getInt(2) - this.ox);
                b.setInt(8, b.getInt(8) - this.oz);
            }
            case 0x34 -> {
                b.setShort(1, b.getShort(1) - cox);
                b.setShort(3, b.getShort(3) - coz);
            }
            case 0x35 -> {
                b.setInt(1, b.getInt(1) - this.ox);
                b.setInt(6, b.getInt(6) - this.oz);
            }
            case 0x32 -> {
                b.setInt(1, b.getInt(1) - cox);
                b.setInt(5, b.getInt(5) - coz);
            }
            default -> {
            }
        }
        return b;
    }

    JavaToLce(final ByteBufAllocator alloc, final EntityMap entities, final LceSession session, final int xzSize, final boolean debug, final boolean recentering) {
        this.recentering = recentering;
        this.alloc = alloc;
        this.entities = entities;
        this.session = session;
        this.xzSize = xzSize;
        this.chunkLimit = xzSize / 2;
        this.debug = debug;
    }

    private ByteBuf pkt(final int id) {
        final ByteBuf b = this.alloc.buffer();
        b.writeByte(id);
        return b;
    }

    /** Longest chat line (visible characters) sent to LCE. */
    private static final int CHAT_WIDTH = 50;

    /** Splits chat at newlines and spaces into short lines; each new line starts with the colour / formatting in force. */
    static List<String> wrapChat(final String text) {
        final List<String> lines = new java.util.ArrayList<>();
        final StringBuilder line = new StringBuilder();
        String style = "", styleAtSpace = "";
        int visible = 0, space = -1;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '§' && i + 1 < text.length()) {
                final char code = text.charAt(++i);
                final String s = "§" + code;
                style = "klmnoKLMNO".indexOf(code) >= 0 ? style + s : s;
                line.append(s);
                continue;
            }
            if (c != '\n') {
                if (c == ' ') {
                    space = line.length();
                    styleAtSpace = style;
                }
                line.append(c);
                if (++visible <= CHAT_WIDTH) continue;
            }
            String rest = "";
            if (c != '\n') {
                final int cut = space > 0 ? space : line.length() - 1;
                final String carry = space > 0 ? styleAtSpace : style;
                rest = carry + line.substring(space > 0 ? cut + 1 : cut);
                line.setLength(cut);
            } else {
                rest = style;
            }
            lines.add(line.toString());
            line.setLength(0);
            line.append(rest);
            visible = 0;
            for (int k = 0; k < rest.length(); k++) {
                if (rest.charAt(k) == '§') k++;
                else visible++;
            }
            space = -1;
        }
        if (visible > 0) lines.add(line.toString());
        return lines;
    }

    public ByteBuf chat(final String text) {
        final ByteBuf b = pkt(0x03);
        b.writeShort(0);      // e_ChatCustom
        b.writeShort(1 << 4); // 1 string, 0 ints
        Types.writeLce(b, text);
        return b;
    }

    private int lvl() {
        return ChunkWriter.levelIdx(this.dimension);
    }

    /** Is this Java chunk inside the LCE world (with the current offset)? */
    private boolean inWorld(final int javaCx, final int javaCz) {
        final int limit = limitChunks();
        final int cx = javaCx - (this.ox >> 4), cz = javaCz - (this.oz >> 4);
        return cx >= -limit && cx < limit && cz >= -limit && cz < limit;
    }

    private static int angle(final float deg) {
        return (int) (deg * 256.0F / 360.0F);
    }

    public void translate(final int id, final ByteBuf in, final List<ByteBuf> out) throws Exception {
        switch (id) {
            case 0x00 -> { // keep alive: answer it ourselves, the LCE client also gets one
                final int v = in.readInt();
                this.session.toJavaKeepAlive(v);
                final ByteBuf b = pkt(0x00);
                b.writeInt(v);
                out.add(b);
            }
            case 0x01 -> in.skipBytes(in.readableBytes()); // join game: handled at login
            case 0x02 -> { // chat
                final String text = ChatText.toLegacy(Types.readJava(in));
                for (final String line : wrapChat(text)) out.add(chat(line));
            }
            case 0x03 -> {
                final ByteBuf b = pkt(0x04);
                b.writeLong(in.readLong());
                b.writeLong(in.readLong());
                out.add(b);
            }
            case 0x04 -> { // equipment
                final int equipEid = in.readInt();
                final short equipSlot = in.readShort();
                final int equipId = in.getShort(in.readerIndex());
                if (equipSlot > 0 && equipId >= 298 && equipId <= 301) {
                    // leather armor: the client crashes when it first draws it (right after loading armor/cloth_2*.png)
                    in.skipBytes(in.readableBytes());
                    return;
                }
                final ByteBuf b = pkt(0x05);
                b.writeInt(this.entities.lce(equipEid));
                b.writeShort(equipSlot);
                Types.itemJavaToLce(in, b);
                out.add(b);
            }
            case 0x05 -> { // spawn position
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                if (this.recentering && !this.havePos && this.world.isEmpty()) { // chunks may come before the first position
                    this.ox = Math.floorDiv(x, 16) * 16;
                    this.oz = Math.floorDiv(z, 16) * 16;
                }
                final ByteBuf b = pkt(0x06);
                b.writeInt(x - this.ox);
                b.writeInt(y);
                b.writeInt(z - this.oz);
                out.add(b);
            }
            case 0x06 -> { // health (+ LCE damage source)
                final ByteBuf b = pkt(0x08);
                b.writeFloat(in.readFloat());
                b.writeShort(in.readShort());
                b.writeFloat(in.readFloat());
                b.writeByte(0);
                out.add(b);
            }
            case 0x07 -> { // respawn
                final int dim = in.readInt();
                final int diff = in.readUnsignedByte();
                final int gm = in.readUnsignedByte();
                final String lt = Types.readJava(in);
                this.dimension = dim;
                this.gameMode = gm & 7;
                this.entities.clear();
                this.shownPlayers.clear();
                this.world.clear();
                this.pendingSend.clear();
                this.pendingSendSet.clear();
                this.pendingHide.clear(); // the respawn unloads the whole LCE level anyway
                this.havePos = false;
                final ByteBuf b = pkt(0x09);
                b.writeByte(dim);
                b.writeByte(lceGameMode(gm));
                b.writeShort(256);
                Types.writeLce(b, levelType(lt));
                b.writeLong(0);
                b.writeByte(diff);
                b.writeBoolean(true);
                b.writeShort(this.entities.selfLce);
                b.writeShort(this.xzSize);
                b.writeByte(8);
                out.add(b);
            }
            case 0x08 -> { // position: 1.7 y = eyes
                final double x = in.readDouble(), y = in.readDouble(), z = in.readDouble();
                final float yaw = in.readFloat(), pitch = in.readFloat();
                final boolean onGround = in.readBoolean();
                if (!this.havePos || needsRecenter(x, z)) recenter(x, z, out);
                this.session.serverPosition(x, y, z, yaw, pitch);
                final ByteBuf b = pkt(0x0D);
                b.writeDouble(x - this.ox);
                b.writeDouble(y);
                b.writeDouble(y - 1.62);
                b.writeDouble(z - this.oz);
                b.writeFloat(yaw);
                b.writeFloat(pitch);
                b.writeByte(onGround ? 1 : 0);
                out.add(b);
            }
            case 0x09 -> { // held item
                final ByteBuf b = pkt(0x10);
                b.writeShort(in.readByte());
                out.add(b);
            }
            case 0x0A -> { // use bed
                final ByteBuf b = pkt(0x11);
                b.writeInt(this.entities.lce(in.readInt()));
                b.writeByte(0);
                b.writeInt(in.readInt() - this.ox);
                b.writeByte(in.readUnsignedByte());
                b.writeInt(in.readInt() - this.oz);
                out.add(b);
            }
            case 0x0B -> { // animation
                final ByteBuf b = pkt(0x12);
                b.writeInt(this.entities.lce(Types.readVarInt(in)));
                b.writeByte(in.readUnsignedByte());
                out.add(b);
            }
            case 0x0C -> spawnPlayer(in, out);
            case 0x0D -> {
                final ByteBuf b = pkt(0x16);
                b.writeInt(this.entities.lce(in.readInt()));
                b.writeInt(this.entities.lce(in.readInt()));
                out.add(b);
            }
            case 0x0E -> spawnObject(in, out);
            case 0x0F -> { // mob
                final int eid = this.entities.lce(Types.readVarInt(in));
                final int type = in.readUnsignedByte();
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final byte yaw = in.readByte(), pitch = in.readByte(), head = in.readByte();
                final short vx = in.readShort(), vy = in.readShort(), vz = in.readShort();
                this.entities.setPos(eid, x, y, z);
                final ByteBuf b = pkt(0x18);
                b.writeShort(eid);
                b.writeByte(type);
                b.writeInt(x - this.ox * 32);
                b.writeInt(y);
                b.writeInt(z - this.oz * 32);
                b.writeByte(yaw);
                b.writeByte(pitch);
                b.writeByte(head);
                b.writeShort(vx);
                b.writeShort(vy);
                b.writeShort(vz);
                Types.metadataJavaToLce(in, b);
                this.entities.rotate(eid, yaw, pitch);
                out.add(b);
            }
            case 0x10 -> { // painting
                final int eid = this.entities.lce(Types.readVarInt(in));
                final EntityMap.Painting p = new EntityMap.Painting(Types.readJava(in), in.readInt(), in.readInt(), in.readInt(), in.readInt());
                this.entities.setPainting(eid, p);
                out.add(painting(eid, p));
            }
            case 0x11 -> { // xp orb
                final int eid = this.entities.lce(Types.readVarInt(in));
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                this.entities.setPos(eid, x, y, z);
                final ByteBuf b = pkt(0x1A);
                b.writeInt(eid);
                b.writeInt(x - this.ox * 32);
                b.writeInt(y);
                b.writeInt(z - this.oz * 32);
                b.writeShort(in.readShort());
                out.add(b);
            }
            case 0x12 -> { // velocity (LCE: short id without the 0x800 "small" flag, ids are < 2048)
                final ByteBuf b = pkt(0x1C);
                b.writeShort(this.entities.lce(in.readInt()) & 0x7FF);
                b.writeShort(in.readShort());
                b.writeShort(in.readShort());
                b.writeShort(in.readShort());
                out.add(b);
            }
            case 0x13 -> { // destroy
                final int count = in.readUnsignedByte();
                final int[] ids = new int[count];
                for (int i = 0; i < count; i++) ids[i] = in.readInt();
                for (int start = 0; start < count; start += 127) {
                    final int n = Math.min(127, count - start);
                    final ByteBuf b = pkt(0x1D);
                    b.writeByte(n);
                    for (int i = start; i < start + n; i++) b.writeInt(this.entities.lce(ids[i]));
                    out.add(b);
                }
                for (int e : ids) {
                    this.entities.remove(e);
                    this.shownPlayers.remove(e);
                }
            }
            case 0x14 -> {
                final ByteBuf b = pkt(0x1E);
                b.writeShort(this.entities.lce(in.readInt()));
                out.add(b);
            }
            case 0x15 -> {
                final int eid = this.entities.lce(in.readInt());
                final byte dx = in.readByte(), dy = in.readByte(), dz = in.readByte();
                this.entities.move(eid, dx, dy, dz);
                final ByteBuf b = pkt(0x1F);
                b.writeShort(eid);
                b.writeByte(dx);
                b.writeByte(dy);
                b.writeByte(dz);
                out.add(b);
            }
            case 0x16 -> { // look: LCE wants deltas
                final int eid = this.entities.lce(in.readInt());
                final byte yaw = in.readByte(), pitch = in.readByte();
                final byte[] old = this.entities.rotate(eid, yaw, pitch);
                final ByteBuf b = pkt(0x20);
                b.writeShort(eid);
                b.writeByte(yaw - old[0]);
                b.writeByte(pitch - old[1]);
                out.add(b);
            }
            case 0x17 -> {
                final int eid = this.entities.lce(in.readInt());
                final byte dx = in.readByte(), dy = in.readByte(), dz = in.readByte();
                final byte yaw = in.readByte(), pitch = in.readByte();
                final byte[] old = this.entities.rotate(eid, yaw, pitch);
                this.entities.move(eid, dx, dy, dz);
                final ByteBuf b = pkt(0x21);
                b.writeShort(eid);
                b.writeByte(dx);
                b.writeByte(dy);
                b.writeByte(dz);
                b.writeByte(yaw - old[0]);
                b.writeByte(pitch - old[1]);
                out.add(b);
            }
            case 0x18 -> { // teleport (absolute)
                final int eid = this.entities.lce(in.readInt());
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final byte yaw = in.readByte(), pitch = in.readByte();
                this.entities.rotate(eid, yaw, pitch);
                this.entities.setPos(eid, x, y, z);
                final ByteBuf b = pkt(0x22);
                b.writeShort(eid);
                b.writeInt(x - this.ox * 32);
                b.writeInt(y);
                b.writeInt(z - this.oz * 32);
                b.writeByte(yaw);
                b.writeByte(pitch);
                out.add(b);
            }
            case 0x19 -> eidByte(in, out, 0x23);
            case 0x1A -> eidByte(in, out, 0x26);
            case 0x1B -> { // attach
                final int rider = in.readInt(), vehicle = in.readInt();
                final boolean leash = in.readBoolean();
                final ByteBuf b = pkt(0x27);
                b.writeInt(this.entities.lce(rider));
                b.writeInt(vehicle < 0 ? -1 : this.entities.lce(vehicle));
                b.writeByte(leash ? 1 : 0);
                out.add(b);
            }
            case 0x1C -> { // metadata
                final ByteBuf b = pkt(0x28);
                b.writeInt(this.entities.lce(in.readInt()));
                Types.metadataJavaToLce(in, b);
                out.add(b);
            }
            case 0x1D -> { // effect
                final ByteBuf b = pkt(0x29);
                b.writeInt(this.entities.lce(in.readInt()));
                b.writeByte(in.readByte());
                b.writeByte(in.readByte());
                b.writeShort(in.readShort());
                out.add(b);
            }
            case 0x1E -> eidByte(in, out, 0x2A);
            case 0x1F -> copy(in, out, 0x2B, "fss");
            case 0x20 -> attributes(in, out);
            case 0x21 -> { // chunk
                final int cx = in.readInt(), cz = in.readInt();
                final boolean groundUp = in.readBoolean();
                final int mask = in.readUnsignedShort(), add = in.readUnsignedShort();
                final int size = in.readInt();
                final byte[] compressed = new byte[size];
                in.readBytes(compressed);
                if (groundUp && mask == 0) {
                    world(ChunkWriter.visibility(this.alloc, cx, cz, false), cx, cz, out);
                    return;
                }
                final byte[] data = ChunkWriter.inflate(compressed, 0, size);
                ChunkWriter.convert(this.alloc, cx, cz, groundUp, mask, add, this.dimension == 0, data, 0, this.dimension, p -> world(p, cx, cz, out));
            }
            case 0x22 -> { // multi block change
                final int cx = in.readInt(), cz = in.readInt();
                final int count = in.readShort();
                in.readInt(); // data size
                final int[] records = new int[count];
                for (int i = 0; i < count; i++) records[i] = in.readInt();
                for (int start = 0; start < count; start += 31) {
                    final int n = Math.min(31, count - start);
                    final ByteBuf b = pkt(0x34);
                    b.writeShort(cx);
                    b.writeShort(cz);
                    b.writeByte(n | (lvl() << 5));
                    for (int i = start; i < start + n; i++) {
                        final int r = records[i];
                        final int x = (r >>> 28) & 15, z = (r >>> 24) & 15, y = (r >>> 16) & 0xFF;
                        final int block = Blocks.block((r >>> 4) & 0xFFF, r & 15);
                        b.writeShort((x << 12) | (z << 8) | 0x80);
                        b.writeByte(y);
                        b.writeByte(block >> 4);
                        b.writeByte(block & 15);
                    }
                    world(b, cx, cz, out);
                }
            }
            case 0x23 -> { // block change
                final int x = in.readInt(), y = in.readUnsignedByte(), z = in.readInt();
                final int id2 = Types.readVarInt(in), meta = in.readUnsignedByte();
                final int block = Blocks.block(id2, meta & 15);
                final ByteBuf b = pkt(0x35);
                b.writeInt(x);
                b.writeByte(y);
                b.writeInt(z);
                b.writeShort(block >> 4);
                b.writeByte((lvl() << 4) | (block & 15));
                world(b, x >> 4, z >> 4, out);
            }
            case 0x24 -> { // block action
                final ByteBuf b = pkt(0x36);
                b.writeInt(in.readInt() - this.ox);
                b.writeShort(in.readShort());
                b.writeInt(in.readInt() - this.oz);
                b.writeByte(in.readUnsignedByte());
                b.writeByte(in.readUnsignedByte());
                b.writeShort(Blocks.block(Types.readVarInt(in), 0) >> 4);
                out.add(b);
            }
            case 0x25 -> { // block break animation
                final ByteBuf b = pkt(0x37);
                b.writeInt(this.entities.lce(Types.readVarInt(in)));
                b.writeInt(in.readInt() - this.ox);
                b.writeInt(in.readInt());
                b.writeInt(in.readInt() - this.oz);
                b.writeByte(in.readByte());
                out.add(b);
            }
            case 0x26 -> { // map chunk bulk
                final int count = in.readShort();
                final int len = in.readInt();
                final boolean sky = in.readBoolean();
                final byte[] compressed = new byte[len];
                in.readBytes(compressed);
                final int[][] meta = new int[count][4];
                for (int i = 0; i < count; i++) {
                    meta[i][0] = in.readInt();
                    meta[i][1] = in.readInt();
                    meta[i][2] = in.readUnsignedShort();
                    meta[i][3] = in.readUnsignedShort();
                }
                final byte[] data = ChunkWriter.inflate(compressed, 0, len);
                int off = 0;
                for (int[] m : meta) {
                    final int sections = Integer.bitCount(m[2]), adds = Integer.bitCount(m[3]);
                    final int size = sections * (4096 + 2048 + 2048 + (sky ? 2048 : 0)) + adds * 2048 + 256;
                    final int cx = m[0], cz = m[1];
                    ChunkWriter.convert(this.alloc, cx, cz, true, m[2], m[3], sky, data, off, this.dimension, p -> world(p, cx, cz, out));
                    off += size;
                }
            }
            case 0x27 -> { // explosion
                final float x = in.readFloat(), y = in.readFloat(), z = in.readFloat(), r = in.readFloat();
                final int count = in.readInt();
                final byte[] records = new byte[count * 3];
                in.readBytes(records);
                final ByteBuf b = pkt(0x3C);
                b.writeBoolean(false);
                b.writeDouble(x - this.ox);
                b.writeDouble(y);
                b.writeDouble(z - this.oz);
                b.writeFloat(r);
                b.writeInt(count);
                b.writeBytes(records);
                b.writeFloat(in.readFloat());
                b.writeFloat(in.readFloat());
                b.writeFloat(in.readFloat());
                out.add(b);
            }
            case 0x28 -> { // level event
                final ByteBuf b = pkt(0x3D);
                b.writeInt(in.readInt());
                b.writeInt(in.readInt() - this.ox);
                b.writeByte(in.readByte());
                b.writeInt(in.readInt() - this.oz);
                b.writeInt(in.readInt());
                b.writeBoolean(in.readBoolean());
                out.add(b);
            }
            case 0x29 -> { // named sound -> LCE sound index
                final String name = Types.readJava(in);
                final int x = in.readInt(), y = in.readInt(), z = in.readInt();
                final float volume = in.readFloat();
                final int pitch = in.readUnsignedByte();
                final int sound = LceSounds.id(name);
                if (sound >= 0) {
                    final ByteBuf b = pkt(0x3E);
                    b.writeInt(sound);
                    b.writeInt(x - this.ox * 8);
                    b.writeInt(y);
                    b.writeInt(z - this.oz * 8);
                    b.writeFloat(volume);
                    b.writeFloat(pitch / 63.0F);
                    out.add(b);
                } else if (this.debug) {
                    Logger.LOGGER.info("[lce2java] no LCE sound for " + name);
                }
            }
            case 0x2A -> in.skipBytes(in.readableBytes()); // particles: LCE names differ, dropped
            case 0x2B -> { // game state
                final int reason = in.readUnsignedByte();
                final float value = in.readFloat();
                if (reason == 3) this.gameMode = (int) value;
                final ByteBuf b = pkt(0x46);
                b.writeByte(reason);
                b.writeByte(reason == 3 ? lceGameMode((int) value) : (int) value);
                out.add(b);
            }
            case 0x2C -> { // global entity (lightning)
                final ByteBuf b = pkt(0x47);
                b.writeInt(this.entities.lce(Types.readVarInt(in)));
                b.writeByte(in.readByte());
                b.writeInt(in.readInt() - this.ox * 32);
                b.writeInt(in.readInt());
                b.writeInt(in.readInt() - this.oz * 32);
                out.add(b);
            }
            case 0x2D -> { // open window
                final int window = in.readUnsignedByte(), type = in.readUnsignedByte();
                final String title = Types.readJava(in);
                final int slots = in.readUnsignedByte();
                final boolean useTitle = in.readBoolean();
                final int eid = type == 11 ? in.readInt() : 0;
                this.session.crafting.openWindow(window, type);
                if (this.windowOpen) { // the client can't open a screen over another one: close the old one first
                    final ByteBuf close = pkt(0x65);
                    close.writeByte(this.openWindowId);
                    out.add(close);
                    this.replacing = true;
                }
                this.windowOpen = true;
                this.openWindowId = window;
                this.windowType = type;
                // The LCE chest screens only exist with 3 or 6 rows: the client closes anything else right away
                this.padWindow = -1;
                int lceSlots = slots;
                if (type == 0 && slots != 27 && slots != 54 && slots > 0 && slots <= 54) {
                    lceSlots = slots <= 27 ? 27 : 54;
                    this.padWindow = window;
                    this.padFrom = slots;
                    this.padTo = lceSlots;
                }
                final ByteBuf b = pkt(0x64);
                b.writeByte(window);
                b.writeByte(type);
                b.writeByte(lceSlots);
                b.writeBoolean(useTitle);
                if (type == 11) b.writeInt(this.entities.lce(eid));
                if (useTitle) Types.writeLce(b, Nbt.strip(title)); // LCE shows window titles as plain text
                out.add(b);
            }
            case 0x2E -> {
                this.windowOpen = false;
                this.windowType = -1;
                this.swallowClose = false;
                this.padWindow = -1;
                this.session.crafting.closeWindow();
                copy(in, out, 0x65, "b");
            }
            case 0x2F -> {
                final ByteBuf b = pkt(0x67);
                final int window = in.readByte(), slot = in.readShort();
                b.writeByte(window);
                b.writeShort(slotToLce(window, slot));
                this.session.crafting.setSlot(window, slot, in);
                Types.itemJavaToLce(in, b);
                out.add(b);
            }
            case 0x30 -> {
                final ByteBuf b = pkt(0x68);
                final int itemsWindow = in.readByte();
                b.writeByte(itemsWindow);
                final int count = in.readShort();
                final int extra = itemsWindow == this.padWindow ? this.padTo - this.padFrom : 0;
                b.writeShort(count + extra);
                this.session.crafting.windowItems(itemsWindow, count, in);
                for (int i = 0; i < count; i++) {
                    if (extra > 0 && i == this.padFrom) for (int k = 0; k < extra; k++) b.writeShort(-1);
                    Types.itemJavaToLce(in, b);
                }
                // some servers only send the chest part: the added slots then come last
                if (extra > 0 && count <= this.padFrom) for (int k = 0; k < extra; k++) b.writeShort(-1);
                out.add(b);
            }
            case 0x31 -> { // window property (furnace: Java burn left / burn max / cook progress / cook total -> LCE cook progress / burn left / burn max)
                final int window = in.readByte(), prop = in.readShort(), value = in.readShort();
                int lceProp = prop;
                if (this.windowType == 2 && window == this.openWindowId) {
                    switch (prop) {
                        case 0 -> lceProp = 1;
                        case 1 -> lceProp = 2;
                        case 2 -> lceProp = 0;
                        default -> lceProp = -1; // LCE assumes the cook time itself
                    }
                }
                if (lceProp >= 0) {
                    final ByteBuf b = pkt(0x69);
                    b.writeByte(window);
                    b.writeShort(lceProp);
                    b.writeShort(value);
                    out.add(b);
                }
            }
            case 0x3F -> { // plugin message: villager trades are the only one LCE has a use for
                final String channel = Types.readJava(in);
                final int len = in.readShort();
                if (channel.equals("MC|TrList") && len > 0) {
                    final ByteBuf data = in.readSlice(len);
                    final ByteBuf payload = this.alloc.buffer();
                    try {
                        payload.writeInt(data.readInt());
                        final int trades = data.readUnsignedByte();
                        payload.writeByte(trades);
                        for (int i = 0; i < trades; i++) {
                            Types.itemJavaToLce(data, payload);          // buy 1
                            Types.itemJavaToLce(data, payload);          // sell
                            final boolean second = data.readBoolean();
                            payload.writeBoolean(second);
                            if (second) Types.itemJavaToLce(data, payload);
                            payload.writeBoolean(data.readBoolean());    // disabled
                            payload.writeInt(data.readInt());            // uses
                            payload.writeInt(data.readInt());            // max uses
                        }
                        final ByteBuf b = pkt(0xFA);
                        Types.writeLce(b, "MC|TrList");
                        b.writeShort(payload.readableBytes());
                        b.writeBytes(payload);
                        out.add(b);
                    } finally {
                        payload.release();
                    }
                } else {
                    in.skipBytes(in.readableBytes());
                }
            }
            case 0x32 -> {
                final int window = in.getByte(in.readerIndex());
                final short action = in.getShort(in.readerIndex() + 1);
                if (this.session.crafting.ownsAction(action)) { // our crafting clicks: answer rejects ourselves
                    in.skipBytes(3);
                    if (!in.readBoolean()) this.session.confirmTransaction(window, action);
                } else {
                    copy(in, out, 0x6A, "bsb");
                }
            }
            case 0x33 -> { // sign (+ verified / censored)
                final ByteBuf b = pkt(0x82);
                b.writeInt(in.readInt() - this.ox);
                b.writeShort(in.readShort());
                b.writeInt(in.readInt() - this.oz);
                b.writeBoolean(true);
                b.writeBoolean(false);
                for (int i = 0; i < 4; i++) Types.writeLce(b, Types.readJava(in));
                out.add(b);
            }
            case 0x34 -> { // map data
                final int mapId = Types.readVarInt(in);
                final int len = in.readUnsignedShort();
                final ByteBuf b = pkt(0x83);
                b.writeShort(358);
                b.writeShort(mapId);
                b.writeShort(len);
                b.writeBytes(in, len);
                out.add(b);
            }
            case 0x35 -> { // tile entity data: not sent
                // LCE clients don't accept TileEntityDataPacket (0x84) from the server: they drop it, and older
                // builds leave its body in the stream, which then reads as junk ("Connection lost").
                in.skipBytes(in.readableBytes());
            }
            case 0x36 -> { // sign editor
                final ByteBuf b = pkt(0x85);
                b.writeByte(0);
                b.writeInt(in.readInt() - this.ox);
                b.writeInt(in.readInt());
                b.writeInt(in.readInt() - this.oz);
                out.add(b);
            }
            case 0x39 -> copy(in, out, 0xCA, "bff");
            case 0x3B -> { // scoreboard objective
                final ByteBuf b = pkt(0xCE);
                Types.writeLce(b, Types.readJava(in));
                Types.writeLce(b, Types.readJava(in));
                b.writeByte(in.readByte());
                out.add(b);
            }
            case 0x3C -> { // score
                final ByteBuf b = pkt(0xCF);
                Types.writeLce(b, Types.readJava(in));
                final byte action = in.readByte();
                b.writeByte(action);
                if (action != 1) {
                    Types.writeLce(b, Types.readJava(in));
                    b.writeInt(in.readInt());
                }
                out.add(b);
            }
            case 0x3D -> {
                final ByteBuf b = pkt(0xD0);
                b.writeByte(in.readByte());
                Types.writeLce(b, Types.readJava(in));
                out.add(b);
            }
            case 0x3E -> { // teams
                final ByteBuf b = pkt(0xD1);
                Types.writeLce(b, Types.readJava(in));
                final byte mode = in.readByte();
                b.writeByte(mode);
                if (mode == 0 || mode == 2) {
                    Types.writeLce(b, Types.readJava(in));
                    Types.writeLce(b, Types.readJava(in));
                    Types.writeLce(b, Types.readJava(in));
                    b.writeByte(in.readByte());
                }
                if (mode == 0 || mode == 3 || mode == 4) {
                    final int count = in.readShort();
                    b.writeShort(count);
                    for (int i = 0; i < count; i++) Types.writeLce(b, Types.readJava(in));
                }
                out.add(b);
            }
            case 0x40 -> this.session.kick(ChatText.toLegacy(Types.readJava(in)));
            default -> {
                // statistics, player list, tab complete, plugin messages: nothing in LCE for them
                in.skipBytes(in.readableBytes());
            }
        }
    }

    static String levelType(final String javaType) {
        return "flat".equalsIgnoreCase(javaType) ? "flat" : "default";
    }

    /** Other players the LCE client has been given (Java entity ids), capped at maxShownPlayers. */
    private final java.util.Set<Integer> shownPlayers = new java.util.HashSet<>();
    int maxShownPlayers = Integer.MAX_VALUE;

    private void spawnPlayer(final ByteBuf in, final List<ByteBuf> out) {
        final int javaId = Types.readVarInt(in);
        if (!this.shownPlayers.contains(javaId)) {
            if (this.shownPlayers.size() >= this.maxShownPlayers) {
                in.skipBytes(in.readableBytes());
                return;
            }
            this.shownPlayers.add(javaId);
        }
        final String uuid = Types.readJava(in);
        String name = Types.readJava(in);
        final int props = Types.readVarInt(in);
        String skinUrl = null;
        for (int i = 0; i < props; i++) {
            final String key = Types.readJava(in), value = Types.readJava(in);
            Types.readJava(in); // signature
            if (key.equals("textures")) skinUrl = Skins.urlFromProperty(value);
        }
        final String skin = this.session.skinsOn() && skinUrl != null ? Skins.textureName(skinUrl) : null;
        final int x = in.readInt(), y = in.readInt(), z = in.readInt();
        final byte yaw = in.readByte(), pitch = in.readByte();
        final short item = in.readShort();
        final int eid = this.entities.lce(javaId);
        this.entities.setPos(eid, x, y, z);
        final long xuid = uuid.hashCode() * 0x9E3779B97F4A7C15L ^ name.hashCode();
        final ByteBuf b = pkt(0x14);
        b.writeInt(eid);
        Types.writeLce(b, name);
        b.writeInt(x - this.ox * 32);
        b.writeInt(y);
        b.writeInt(z - this.oz * 32);
        b.writeByte(yaw);
        b.writeByte(pitch);
        b.writeByte(yaw);          // head
        b.writeShort(item < 0 ? 0 : item);
        b.writeLong(xuid);
        b.writeLong(xuid);
        b.writeByte(0);            // player index
        b.writeInt(skin != null ? Skins.skinId(skin) : 0); // UGC skin: the client asks us for the PNG
        b.writeInt(0);             // cape
        b.writeInt(0);             // privileges
        Types.metadataJavaToLce(in, b);
        this.entities.rotate(eid, yaw, pitch);
        out.add(b);
        if (skin == null) this.session.lookUpSkin(eid, javaId, name);
    }

    /** Changes the skin of a player that is already spawned (LCE TextureChangePacket). */
    ByteBuf textureChange(final int lceId, final String textureName) {
        final ByteBuf b = pkt(0x9D);
        b.writeInt(lceId);
        b.writeByte(0); // skin
        Types.writeJavaUtf(b, textureName);
        return b;
    }

    private void spawnObject(final ByteBuf in, final List<ByteBuf> out) {
        final int eid = this.entities.lce(Types.readVarInt(in));
        final int type = in.readByte();
        final int x = in.readInt(), y = in.readInt(), z = in.readInt();
        final byte pitch = in.readByte(), yaw = in.readByte();
        int data = in.readInt();
        short vx = 0, vy = 0, vz = 0;
        if (data > 0) {
            vx = in.readShort();
            vy = in.readShort();
            vz = in.readShort();
        }
        if (data > 0 && (type == 60 || type == 90 || type == 63 || type == 64 || type == 66 || type == 61 || type == 62 || type == 65 || type == 73 || type == 75)) {
            data = this.entities.lce(data); // owner entity id
        } else if (type == 70) { // falling block: id | meta << 16
            final int block = Blocks.block(data & 0xFFFF, (data >> 16) & 15);
            data = (block >> 4) | ((block & 15) << 16);
        }
        this.entities.rotate(eid, yaw, pitch);
        if (type != 71 && type != 77) this.entities.setPos(eid, x, y, z); // item frames / leash knots hang on blocks
        final ByteBuf b = pkt(0x17);
        b.writeShort(eid);
        b.writeByte(type);
        b.writeInt(x - this.ox * 32);
        b.writeInt(y);
        b.writeInt(z - this.oz * 32);
        b.writeByte(yaw);
        b.writeByte(pitch);
        b.writeInt(data);
        if (data > -1) {
            b.writeShort(vx);
            b.writeShort(vy);
            b.writeShort(vz);
        }
        out.add(b);
    }

    /** Java 1.7 attribute modifier UUIDs -> LCE eMODIFIER_ID. */
    private static final Map<java.util.UUID, Integer> MODIFIERS = Map.ofEntries(
            Map.entry(java.util.UUID.fromString("CB3F55D3-645C-4F38-A497-9C13A33DB5CF"), 1),  // item base damage
            Map.entry(java.util.UUID.fromString("E199AD21-BA8A-4C53-8D13-6182D5C69D3A"), 2),  // mob fleeing
            Map.entry(java.util.UUID.fromString("662A6B8D-DA3E-4C1C-8813-96EA6097278D"), 3),  // sprinting
            Map.entry(java.util.UUID.fromString("020E0DFB-87AE-4653-9556-831010E291A0"), 4),  // enderman attack speed
            Map.entry(java.util.UUID.fromString("49455A49-7EC5-45BA-B886-3B90B23A1718"), 5),  // zombie pigman attack speed
            Map.entry(java.util.UUID.fromString("5CD17E52-A79A-43D3-A529-90FDE04B181E"), 6),  // witch drinking
            Map.entry(java.util.UUID.fromString("B9766B59-9566-4402-BC1F-2EE2A276D836"), 7),  // baby zombie speed
            Map.entry(java.util.UUID.fromString("648D7064-6A60-4F59-8ABE-C2C23A6DD7A9"), 8),  // strength
            Map.entry(java.util.UUID.fromString("5D6F0BA2-1186-46AC-B896-C61C5CEE99CC"), 9),  // health boost
            Map.entry(java.util.UUID.fromString("91AEAA56-376B-4498-935B-2F7F68070635"), 10), // speed
            Map.entry(java.util.UUID.fromString("7107DE5E-7CE8-4030-940E-514C1F160890"), 11), // slowness
            Map.entry(java.util.UUID.fromString("22653B89-116E-49DC-9B6B-9971489B5BE5"), 12)  // weakness
    );

    private void attributes(final ByteBuf in, final List<ByteBuf> out) {
        final int eid = this.entities.lce(in.readInt());
        final int count = in.readInt();
        final ByteBuf body = this.alloc.buffer();
        int written = 0;
        try {
            for (int i = 0; i < count; i++) {
                final String key = Types.readJava(in);
                final double base = in.readDouble();
                final int mods = in.readShort();
                final long[] uuids = new long[mods * 2];
                final double[] amounts = new double[mods];
                final byte[] ops = new byte[mods];
                for (int m = 0; m < mods; m++) {
                    uuids[m * 2] = in.readLong();
                    uuids[m * 2 + 1] = in.readLong();
                    amounts[m] = in.readDouble();
                    ops[m] = in.readByte();
                }
                final Integer attr = ATTRIBUTES.get(key);
                if (attr == null) continue;
                body.writeShort(attr);
                body.writeDouble(base);
                body.writeShort(mods);
                final java.util.Set<Integer> used = new java.util.HashSet<>();
                for (int m = 0; m < mods; m++) {
                    // LCE modifiers have fixed ids instead of UUIDs. Unknown ones are "anonymous" (0), which may repeat.
                    int lceId = MODIFIERS.getOrDefault(new java.util.UUID(uuids[m * 2], uuids[m * 2 + 1]), 0);
                    if (lceId != 0 && !used.add(lceId)) lceId = 0;
                    body.writeInt(lceId);
                    body.writeDouble(amounts[m]);
                    body.writeByte(ops[m]);
                }
                written++;
            }
            if (written > 0) {
                final ByteBuf b = pkt(0x2C);
                b.writeInt(eid);
                b.writeInt(written);
                b.writeBytes(body);
                out.add(b);
            }
        } finally {
            body.release();
        }
    }

    private void eidByte(final ByteBuf in, final List<ByteBuf> out, final int lceId) {
        final ByteBuf b = pkt(lceId);
        b.writeInt(this.entities.lce(in.readInt()));
        b.writeByte(in.readByte());
        out.add(b);
    }

    /** b=byte s=short i=int f=float l=long */
    private void copy(final ByteBuf in, final List<ByteBuf> out, final int lceId, final String spec) {
        final ByteBuf b = pkt(lceId);
        for (int i = 0; i < spec.length(); i++) {
            switch (spec.charAt(i)) {
                case 'b' -> b.writeByte(in.readByte());
                case 's' -> b.writeShort(in.readShort());
                case 'i', 'f' -> b.writeInt(in.readInt());
                case 'l' -> b.writeLong(in.readLong());
                default -> throw new IllegalStateException(spec);
            }
        }
        out.add(b);
    }

}

package io.github.goeroesmonk.lce2java.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;
import java.util.zip.Deflater;

/**
 * Java 1.7.10 chunk data -> LCE BlockRegionUpdate (0x33) packets.
 * <p>
 * LCE full chunk buffer (ys = 256):
 * <pre>
 *   blocks      [65536]           index y*256 + z*16 + x
 *   data        lower + upper     for x, for z, for y pairs: (y low nibble | y+1 high nibble); lower = y 0..127, upper = y 128..255
 *   block light lower + upper     same layout
 *   sky light   lower + upper     same layout
 *   biomes      [256]
 * </pre>
 * Partial regions: blocks in x, z, y order, then the data nibbles (no lighting). The buffer is RLE packed, then zlib.
 */
public final class ChunkWriter {

    private static final int HALF = 128;
    private static final int NIBBLES = 256 * 64;       // one half (128 high) of one nibble array
    private static final int NIBBLE_ARRAY = NIBBLES * 2;
    private static final int DATA_OFF = 65536;
    private static final int BLOCK_LIGHT_OFF = DATA_OFF + NIBBLE_ARRAY;
    private static final int SKY_LIGHT_OFF = BLOCK_LIGHT_OFF + NIBBLE_ARRAY;
    private static final int BIOME_OFF = SKY_LIGHT_OFF + NIBBLE_ARRAY;
    private static final int FULL_SIZE = BIOME_OFF + 256;

    /** (id << 4 | meta) -> LCE (id << 4 | meta), for ids 0..255. */
    private static final int[] REMAP = new int[4096];

    static {
        for (int i = 0; i < 4096; i++) REMAP[i] = Blocks.block(i >> 4, i & 15);
    }

    private ChunkWriter() {
    }

    public static int levelIdx(final int dimension) {
        return dimension == -1 ? 1 : dimension == 1 ? 2 : 0;
    }

    /**
     * One chunk column of a 1.7 ChunkData / MapChunkBulk.
     *
     * @param data   the decompressed chunk data, read from {@code off}
     * @return the offset after this chunk's data
     */
    public static int convert(final ByteBufAllocator alloc, final int cx, final int cz, final boolean groundUp, final int mask, final int addMask,
                              final boolean skyLight, final byte[] data, final int off, final int dimension, final Consumer<ByteBuf> out) {
        final int sections = Integer.bitCount(mask & 0xFFFF);
        final int adds = Integer.bitCount(addMask & 0xFFFF);
        final int blocksOff = off;
        final int metaOff = blocksOff + sections * 4096;
        final int blOff = metaOff + sections * 2048;
        final int slOff = blOff + sections * 2048;
        final int addOff = slOff + (skyLight ? sections * 2048 : 0);
        final int biomeOff = addOff + adds * 2048;
        final int end = biomeOff + (groundUp ? 256 : 0);
        if (end > data.length) throw new IllegalStateException("chunk data too short (" + data.length + " < " + end + ")");

        if (groundUp) {
            out.accept(visibility(alloc, cx, cz, true));
            final byte[] buf = new byte[FULL_SIZE];
            if (!skyLight && dimension == 0) java.util.Arrays.fill(buf, SKY_LIGHT_OFF, BIOME_OFF, (byte) 0xFF);
            int si = 0, ai = 0;
            for (int s = 0; s < 16; s++) {
                if ((mask & (1 << s)) == 0) {
                    if (dimension == 0) fillSkyLight(buf, s, skyLight);
                    if ((addMask & (1 << s)) != 0) ai++;
                    continue;
                }
                final boolean hasAdd = (addMask & (1 << s)) != 0;
                for (int i = 0; i < 4096; i++) {
                    final int x = i & 15, z = (i >> 4) & 15, ly = i >> 8, y = (s << 4) | ly;
                    int id = data[blocksOff + si * 4096 + i] & 0xFF;
                    if (hasAdd) id |= nibble(data, addOff + ai * 2048, i) << 8;
                    final int meta = nibble(data, metaOff + si * 2048, i);
                    final int bl = nibble(data, blOff + si * 2048, i);
                    final int sl = skyLight ? nibble(data, slOff + si * 2048, i) : 0;
                    final int mapped = id < 256 ? REMAP[(id << 4) | meta] : (1 << 4);
                    buf[y * 256 + z * 16 + x] = (byte) (mapped >> 4);
                    setLce(buf, DATA_OFF, x, y, z, mapped & 15);
                    setLce(buf, BLOCK_LIGHT_OFF, x, y, z, bl);
                    setLce(buf, SKY_LIGHT_OFF, x, y, z, sl);
                }
                si++;
                if (hasAdd) ai++;
            }
            System.arraycopy(data, biomeOff, buf, BIOME_OFF, 256);
            out.accept(region(alloc, 0x01, cx << 4, 0, cz << 4, 16, 256, 16, buf, dimension));
        } else {
            // sections only: one partial region per section
            int si = 0, ai = 0;
            for (int s = 0; s < 16; s++) {
                final boolean hasAdd = (addMask & (1 << s)) != 0;
                if ((mask & (1 << s)) == 0) {
                    if (hasAdd) ai++;
                    continue;
                }
                final byte[] buf = new byte[4096 + 2048];
                int p = 0;
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int ly = 0; ly < 16; ly++) {
                    final int i = (ly << 8) | (z << 4) | x;
                    int id = data[blocksOff + si * 4096 + i] & 0xFF;
                    if (hasAdd) id |= nibble(data, addOff + ai * 2048, i) << 8;
                    final int meta = nibble(data, metaOff + si * 2048, i);
                    final int mapped = id < 256 ? REMAP[(id << 4) | meta] : (1 << 4);
                    buf[p++] = (byte) (mapped >> 4);
                }
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int ly = 0; ly < 16; ly += 2) {
                    final int i0 = (ly << 8) | (z << 4) | x, i1 = ((ly + 1) << 8) | (z << 4) | x;
                    final int id0 = data[blocksOff + si * 4096 + i0] & 0xFF, id1 = data[blocksOff + si * 4096 + i1] & 0xFF;
                    final int m0 = REMAP[(id0 << 4) | nibble(data, metaOff + si * 2048, i0)] & 15;
                    final int m1 = REMAP[(id1 << 4) | nibble(data, metaOff + si * 2048, i1)] & 15;
                    buf[p++] = (byte) (m0 | (m1 << 4));
                }
                out.accept(region(alloc, 0x00, cx << 4, s << 4, cz << 4, 16, 16, 16, buf, dimension));
                si++;
                if (hasAdd) ai++;
            }
        }
        return end;
    }

    private static void fillSkyLight(final byte[] buf, final int section, final boolean skyLight) {
        if (!skyLight) return;
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int ly = 0; ly < 16; ly++) {
            setLce(buf, SKY_LIGHT_OFF, x, (section << 4) | ly, z, 15);
        }
    }

    private static int nibble(final byte[] d, final int off, final int i) {
        final int b = d[off + (i >> 1)];
        return (i & 1) == 0 ? b & 15 : (b >> 4) & 15;
    }

    private static void setLce(final byte[] buf, final int base, final int x, final int y, final int z, final int v) {
        final int idx = y < HALF
                ? base + (x * 16 + z) * 64 + (y >> 1)
                : base + NIBBLES + (x * 16 + z) * 64 + ((y - HALF) >> 1);
        if ((y & 1) == 0) buf[idx] = (byte) ((buf[idx] & 0xF0) | v);
        else buf[idx] = (byte) ((buf[idx] & 0x0F) | (v << 4));
    }

    public static ByteBuf visibility(final ByteBufAllocator alloc, final int cx, final int cz, final boolean visible) {
        final ByteBuf b = alloc.buffer(10);
        b.writeByte(0x32);
        b.writeInt(cx);
        b.writeInt(cz);
        b.writeBoolean(visible);
        return b;
    }

    private static ByteBuf region(final ByteBufAllocator alloc, final int flags, final int x, final int y, final int z,
                                  final int xs, final int ys, final int zs, final byte[] raw, final int dimension) {
        final byte[] packed = deflate(rle(raw));
        final ByteBuf b = alloc.buffer(packed.length + 20);
        b.writeByte(0x33);
        b.writeByte(flags);
        b.writeInt(x);
        b.writeShort(y);
        b.writeInt(z);
        b.writeByte(xs - 1);
        b.writeByte(ys - 1);
        b.writeByte(zs - 1);
        b.writeInt(packed.length | (levelIdx(dimension) << 30));
        b.writeBytes(packed);
        return b;
    }

    /** LCE RLE: 255, n (n < 3) = n+1 times 255; 255, n, b = n+1 times b. */
    static byte[] rle(final byte[] in) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(in.length / 4 + 64);
        int i = 0;
        while (i < in.length) {
            final int v = in[i] & 0xFF;
            int run = 1;
            while (i + run < in.length && run < 256 && (in[i + run] & 0xFF) == v) run++;
            if (run >= 4) {
                out.write(255);
                out.write(run - 1);
                out.write(v);
            } else if (v == 255) {
                out.write(255);
                out.write(run - 1);
            } else {
                for (int k = 0; k < run; k++) out.write(v);
            }
            i += run;
        }
        return out.toByteArray();
    }

    static byte[] deflate(final byte[] raw) {
        final Deflater d = new Deflater(Deflater.BEST_SPEED);
        try {
            d.setInput(raw);
            d.finish();
            final ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 2 + 64);
            final byte[] tmp = new byte[16384];
            while (!d.finished()) out.write(tmp, 0, d.deflate(tmp));
            return out.toByteArray();
        } finally {
            d.end();
        }
    }

    public static byte[] inflate(final byte[] in, final int off, final int len) throws java.util.zip.DataFormatException {
        final java.util.zip.Inflater inf = new java.util.zip.Inflater();
        try {
            inf.setInput(in, off, len);
            final ByteArrayOutputStream out = new ByteArrayOutputStream(len * 4);
            final byte[] tmp = new byte[65536];
            while (!inf.finished()) {
                final int n = inf.inflate(tmp);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                out.write(tmp, 0, n);
            }
            return out.toByteArray();
        } finally {
            inf.end();
        }
    }

}

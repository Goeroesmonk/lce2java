package io.github.goeroesmonk.lce2java.net;

import java.nio.ByteBuffer;

/**
 * Minimal NBT walker: moves the "x" / "z" int tags of the root compound (tile entity positions) by the world offset.
 */
final class Nbt {

    private Nbt() {
    }

    static byte[] shiftXZ(final byte[] raw, final int dx, final int dz) {
        if ((dx == 0 && dz == 0) || raw.length < 3 || raw[0] != 10) return raw;
        final byte[] copy = raw.clone();
        try {
            final ByteBuffer b = ByteBuffer.wrap(copy);
            b.get(); // root type
            final int rootName = b.getShort() & 0xFFFF;
            b.position(b.position() + rootName);
            while (b.hasRemaining()) {
                final int type = b.get();
                if (type == 0) break;
                final int nameLen = b.getShort() & 0xFFFF;
                final String name = nameLen == 1 ? String.valueOf((char) copy[b.position()]) : "";
                b.position(b.position() + nameLen);
                if (type == 3 && (name.equals("x") || name.equals("z"))) {
                    final int pos = b.position();
                    b.putInt(pos, b.getInt(pos) + (name.equals("x") ? dx : dz));
                }
                skip(b, type);
            }
            return copy;
        } catch (RuntimeException e) {
            return raw; // not what we expected: leave it
        }
    }

    private static void skip(final ByteBuffer b, final int type) {
        switch (type) {
            case 1 -> b.position(b.position() + 1);
            case 2 -> b.position(b.position() + 2);
            case 3, 5 -> b.position(b.position() + 4);
            case 4, 6 -> b.position(b.position() + 8);
            case 7 -> b.position(b.position() + 4 + b.getInt(b.position()));
            case 8 -> b.position(b.position() + 2 + (b.getShort(b.position()) & 0xFFFF));
            case 9 -> {
                final int elem = b.get();
                final int n = b.getInt();
                for (int i = 0; i < n; i++) skip(b, elem);
            }
            case 10 -> {
                while (true) {
                    final int t = b.get();
                    if (t == 0) return;
                    b.position(b.position() + 2 + (b.getShort(b.position()) & 0xFFFF));
                    skip(b, t);
                }
            }
            case 11 -> b.position(b.position() + 4 + 4 * b.getInt(b.position()));
            default -> throw new IllegalStateException("bad NBT type " + type);
        }
    }

}

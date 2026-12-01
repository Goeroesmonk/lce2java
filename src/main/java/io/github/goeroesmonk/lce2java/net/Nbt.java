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

    /**
     * Java skull NBT -> the fields an LCE skull has (id, x, y, z, SkullType, Rot, ExtraType = owner name). Java 1.7.10
     * skulls carry a nested SkullOwner compound with skin data; LCE reads tags with unchecked casts and only knows the
     * flat fields, so anything else is dropped. Returns null if the data can't be read.
     */
    static byte[] skull(final byte[] raw, final int dx, final int dz) {
        try {
            final ByteBuffer b = ByteBuffer.wrap(raw);
            if (b.get() != 10) return null;
            b.position(b.position() + 2 + (b.getShort(b.position()) & 0xFFFF));
            int x = 0, y = 0, z = 0, type = 0, rot = 0;
            String owner = null;
            while (true) {
                final int t = b.get();
                if (t == 0) break;
                final String name = str(b);
                if (t == 3 && name.equals("x")) x = b.getInt();
                else if (t == 3 && name.equals("y")) y = b.getInt();
                else if (t == 3 && name.equals("z")) z = b.getInt();
                else if (t == 1 && name.equals("SkullType")) type = b.get();
                else if (t == 1 && name.equals("Rot")) rot = b.get();
                else if (t == 8 && (name.equals("ExtraType") || name.equals("SkullOwner"))) owner = str(b);
                else if (t == 10 && name.equals("SkullOwner")) owner = compoundString(b, "Name");
                else skip(b, t);
            }
            final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            final java.io.DataOutputStream o = new java.io.DataOutputStream(bytes);
            o.writeByte(10);
            o.writeUTF("");
            o.writeByte(8); o.writeUTF("id"); o.writeUTF("Skull");
            o.writeByte(3); o.writeUTF("x"); o.writeInt(x + dx);
            o.writeByte(3); o.writeUTF("y"); o.writeInt(y);
            o.writeByte(3); o.writeUTF("z"); o.writeInt(z + dz);
            o.writeByte(1); o.writeUTF("SkullType"); o.writeByte(type);
            o.writeByte(1); o.writeUTF("Rot"); o.writeByte(rot);
            if (owner != null && !owner.isEmpty()) {
                o.writeByte(8); o.writeUTF("ExtraType"); o.writeUTF(owner);
            }
            o.writeByte(0);
            return bytes.toByteArray();
        } catch (RuntimeException | java.io.IOException e) {
            return null;
        }
    }

    private static String str(final ByteBuffer b) {
        final int len = b.getShort() & 0xFFFF;
        final byte[] s = new byte[len];
        b.get(s);
        return new String(s, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Reads a compound (positioned after its name), returning one string field of it. */
    private static String compoundString(final ByteBuffer b, final String field) {
        String found = null;
        while (true) {
            final int t = b.get();
            if (t == 0) return found;
            final String name = str(b);
            if (t == 8 && name.equals(field)) found = str(b);
            else skip(b, t);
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

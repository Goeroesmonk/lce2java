package io.github.goeroesmonk.lce2java.net;

import java.nio.ByteBuffer;

/**
 * Minimal NBT walker: moves the "x" / "z" int tags of the root compound (tile entity positions) by the world offset.
 */
public final class Nbt {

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


    /** Item names and lore: LCE HTML colours (true) or plain text (false). Set from the config. */
    public static volatile boolean htmlColors = true;

    private static final String COLORS = "0123456789abcdef";
    private static final int[] RGB = {0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA, 0xFFAA00, 0xAAAAAA,
            0x555555, 0x5555FF, 0x55FF55, 0x55FFFF, 0xFF5555, 0xFF55FF, 0xFFFF55, 0xFFFFFF};

    /** "§cText" -> LCE's HTML colours (the same {@code <font color>} the client makes for chat). Other formatting codes are dropped. */
    static String html(final String text) {
        if (text.indexOf('§') < 0) return text;
        final StringBuilder sb = new StringBuilder();
        boolean open = false;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c != '§' || i + 1 >= text.length()) {
                sb.append(c);
                continue;
            }
            final char code = Character.toLowerCase(text.charAt(++i));
            final int color = COLORS.indexOf(code);
            if (color >= 0 || code == 'r') {
                if (open) sb.append("</font>");
                open = false;
                if (color >= 0) {
                    sb.append(String.format("<font color=\"#00%06x\">", RGB[color]));
                    open = true;
                }
            }
        }
        if (open) sb.append("</font>");
        return sb.toString();
    }

    /** Removes the colour / formatting codes from text that LCE shows as plain text. */
    static String strip(final String text) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '§' && i + 1 < text.length()) i++;
            else sb.append(text.charAt(i));
        }
        return sb.toString();
    }

    /** Item names and lore get LCE HTML colours (or lose their codes, see htmlColors) (the rest of the NBT is copied as it is). */
    static byte[] colorize(final byte[] raw) {
        if (raw.length < 3 || raw[0] != 10) return raw;
        try {
            final ByteBuffer b = ByteBuffer.wrap(raw);
            final java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(raw.length + 64);
            final java.io.DataOutputStream out = new java.io.DataOutputStream(bos);
            out.writeByte(b.get());
            final int rootName = b.getShort() & 0xFFFF;
            out.writeShort(rootName);
            out.write(raw, b.position(), rootName);
            b.position(b.position() + rootName);
            copy(b, out, 10, "", "");
            return bos.toByteArray();
        } catch (java.io.IOException | RuntimeException e) {
            return raw;
        }
    }

    private static void copy(final ByteBuffer b, final java.io.DataOutputStream out, final int type, final String name, final String parent) throws java.io.IOException {
        switch (type) {
            case 8 -> {
                final int len = b.getShort() & 0xFFFF;
                final byte[] bytes = new byte[len];
                b.get(bytes);
                String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                if ((parent.equals("display") && name.equals("Name")) || parent.equals("Lore")) text = htmlColors ? html(text) : strip(text);
                final byte[] enc = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                out.writeShort(enc.length);
                out.write(enc);
            }
            case 9 -> {
                final int elem = b.get();
                final int n = b.getInt();
                out.writeByte(elem);
                out.writeInt(n);
                for (int i = 0; i < n; i++) copy(b, out, elem, "", name);
            }
            case 10 -> {
                while (true) {
                    final int t = b.get();
                    out.writeByte(t);
                    if (t == 0) return;
                    final int nameLen = b.getShort() & 0xFFFF;
                    final byte[] nb = new byte[nameLen];
                    b.get(nb);
                    out.writeShort(nameLen);
                    out.write(nb);
                    copy(b, out, t, new String(nb, java.nio.charset.StandardCharsets.UTF_8), name);
                }
            }
            default -> {
                final int start = b.position();
                skip(b, type);
                out.write(b.array(), start, b.position() - start);
            }
        }
    }

}

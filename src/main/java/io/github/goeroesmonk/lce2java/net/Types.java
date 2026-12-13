package io.github.goeroesmonk.lce2java.net;

import io.netty.buffer.ByteBuf;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Field helpers for both sides.
 * <ul>
 *     <li>LCE (1.6.4 style): strings = short length + UTF-16BE, NBT uncompressed</li>
 *     <li>Java 1.7.10: strings = VarInt byte length + UTF-8, NBT gzipped</li>
 * </ul>
 */
public final class Types {

    private Types() {
    }

    // ------------------------------------------------------------------ LCE strings

    public static String readLce(final ByteBuf in) {
        final int len = in.readShort();
        if (len < 0) throw new IllegalArgumentException("Negative string length " + len);
        final char[] c = new char[len];
        for (int i = 0; i < len; i++) c[i] = in.readChar();
        return new String(c);
    }

    public static void writeLce(final ByteBuf out, String s) {
        if (s.length() > 32767) s = s.substring(0, 32767);
        out.writeShort(s.length());
        for (int i = 0; i < s.length(); i++) out.writeChar(s.charAt(i));
    }

    /** DataInput.readUTF style string (u16 byte length + UTF-8), used by LCE texture packets. */
    /** Java DataOutput.writeUTF (ASCII only here). */
    public static void writeJavaUtf(final ByteBuf out, final String s) {
        final byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeShort(b.length);
        out.writeBytes(b);
    }

    public static String readJavaUtf(final ByteBuf in) {
        return in.readCharSequence(in.readUnsignedShort(), java.nio.charset.StandardCharsets.UTF_8).toString();
    }

    public static void skipJavaUtf(final ByteBuf in) {
        in.skipBytes(in.readUnsignedShort());
    }

    // ------------------------------------------------------------------ Java 1.7 strings / VarInts

    public static int readVarInt(final ByteBuf in) {
        int value = 0, shift = 0;
        byte b;
        do {
            b = in.readByte();
            value |= (b & 0x7F) << shift;
            shift += 7;
            if (shift > 35) throw new IllegalArgumentException("VarInt too big");
        } while ((b & 0x80) != 0);
        return value;
    }

    public static void writeVarInt(final ByteBuf out, int value) {
        while ((value & ~0x7F) != 0) {
            out.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.writeByte(value);
    }

    public static String readJava(final ByteBuf in) {
        final int len = readVarInt(in);
        if (len < 0 || len > 4 * 32767) throw new IllegalArgumentException("Bad string length " + len);
        return in.readCharSequence(len, StandardCharsets.UTF_8).toString();
    }

    public static void writeJava(final ByteBuf out, final String s) {
        final byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, b.length);
        out.writeBytes(b);
    }

    // ------------------------------------------------------------------ NBT

    /** Java (gzipped, short length) -> LCE (raw, short length). */
    public static void nbtJavaToLce(final ByteBuf in, final ByteBuf out) {
        final short len = in.readShort();
        if (len < 0) {
            out.writeShort(-1);
            return;
        }
        final byte[] gz = new byte[len];
        in.readBytes(gz);
        final byte[] raw = gunzip(gz); // colour codes: Nbt.colorize crashed LCE clients (heap corruption), so item names stay as they are
        out.writeShort(raw.length);
        out.writeBytes(raw);
    }

    /** LCE (raw) -> Java (gzipped). */
    public static void nbtLceToJava(final ByteBuf in, final ByteBuf out) {
        final short len = in.readShort();
        if (len < 0) {
            out.writeShort(-1);
            return;
        }
        final byte[] raw = new byte[len];
        in.readBytes(raw);
        final byte[] gz = gzip(raw);
        out.writeShort(gz.length);
        out.writeBytes(gz);
    }

    public static byte[] gzip(final byte[] raw) {
        try {
            final ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length / 2 + 32);
            try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
                gz.write(raw);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] gunzip(final byte[] data) {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return gz.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ------------------------------------------------------------------ items

    /** Java 1.7 slot -> LCE item (ids remapped to blocks / items LCE has). */
    public static void itemJavaToLce(final ByteBuf in, final ByteBuf out) {
        final short id = in.readShort();
        if (id < 0) {
            out.writeShort(-1);
            return;
        }
        final int count = in.readByte();
        final short damage = in.readShort();
        final int[] mapped = Blocks.item(id, damage);
        out.writeShort(mapped[0]);
        out.writeByte(count);
        out.writeShort(mapped[1]);
        nbtJavaToLce(in, out);
    }

    /** LCE item -> Java 1.7 slot. */
    public static void itemLceToJava(final ByteBuf in, final ByteBuf out) {
        final short id = in.readShort();
        out.writeShort(id);
        if (id >= 0) {
            out.writeByte(in.readByte());
            out.writeShort(in.readShort());
            nbtLceToJava(in, out);
        }
    }

    // ------------------------------------------------------------------ entity metadata

    /**
     * Java 1.7 metadata -> LCE metadata. Same layout (type << 5 | index, 0x7F end), but strings and item NBT differ.
     */
    public static void metadataJavaToLce(final ByteBuf in, final ByteBuf out) {
        while (true) {
            final int header = in.readUnsignedByte();
            out.writeByte(header);
            if (header == 0x7F) return;
            switch (header >> 5) {
                case 0 -> out.writeByte(in.readByte());
                case 1 -> out.writeShort(in.readShort());
                case 2, 3 -> out.writeInt(in.readInt());
                case 4 -> { // LCE reads metadata strings with a 64 character limit (older clients overrun a buffer on longer ones)
                    final String text = readJava(in);
                    writeLce(out, text.length() > 64 ? text.substring(0, 64) : text);
                }
                case 5 -> itemJavaToLce(in, out);
                case 6 -> {
                    out.writeInt(in.readInt());
                    out.writeInt(in.readInt());
                    out.writeInt(in.readInt());
                }
                default -> throw new IllegalArgumentException("Unknown metadata type " + (header >> 5));
            }
        }
    }

}

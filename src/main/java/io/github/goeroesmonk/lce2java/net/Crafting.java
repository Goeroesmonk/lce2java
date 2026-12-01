package io.github.goeroesmonk.lce2java.net;

import io.netty.buffer.ByteBuf;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * LCE crafting menu -> Java crafting grid clicks.
 * <p>
 * The LCE client only sends a recipe index ({@code CraftItemPacket}). The index points into LCE's own recipe list
 * ({@code recipes.txt}, generated from LCE's Recipes.cpp in the same order). We look up the pattern, take the
 * ingredients out of the tracked player inventory one by one, put them into the Java crafting grid (inventory 2x2 or
 * an open crafting table 3x3) and shift-click the result.
 */
final class Crafting {

    private static final int ANY = -1;
    private static final List<Recipe> RECIPES = load();

    /** Player inventory slots in Java window 0 order 9..44 (36 slots: main 27 + hotbar 9). */
    private final Stack[] inv = new Stack[36];
    private int openWindow;
    private int openType = -1;
    private short action = 20000;

    record Stack(int id, int count, int damage, byte[] nbt) {
    }

    record Ing(int id, int aux) {
        boolean matches(final Stack s) {
            return s != null && s.count > 0 && s.id == this.id && (this.aux == ANY || s.damage == this.aux);
        }
    }

    /** Shaped: cells w*h (null = empty). Shapeless: w = 0, cells = ingredients. */
    record Recipe(int w, int h, Ing[] cells, int resultId, int resultCount, int resultAux) {
        boolean shapeless() {
            return this.w == 0;
        }
    }

    // ------------------------------------------------------------------ inventory tracking (Java -> client packets)

    void openWindow(final int window, final int type) {
        this.openWindow = window;
        this.openType = type;
    }

    void closeWindow() {
        this.openWindow = 0;
        this.openType = -1;
    }

    /** Java SetSlot. {@code in} is positioned at the slot data and is not consumed. */
    void setSlot(final int window, final int slot, final ByteBuf in) {
        final int i = invIndex(window, slot);
        if (i >= 0) this.inv[i] = peek(in.duplicate());
    }

    /** Java WindowItems. {@code in} is positioned at the first slot and is not consumed. */
    void windowItems(final int window, final int count, final ByteBuf in) {
        final ByteBuf d = in.duplicate();
        for (int s = 0; s < count; s++) {
            final Stack st = peek(d);
            final int i = invIndex(window, s);
            if (i >= 0) this.inv[i] = st;
        }
    }

    private int invIndex(final int window, final int slot) {
        if (window == 0) return slot >= 9 && slot <= 44 ? slot - 9 : -1;
        if (window == this.openWindow && this.openType == 1) return slot >= 10 && slot <= 45 ? slot - 10 : -1;
        return -1;
    }

    private static Stack peek(final ByteBuf in) {
        final short id = in.readShort();
        if (id < 0) return null;
        final int count = in.readByte();
        final int damage = in.readShort();
        final short len = in.readShort();
        byte[] nbt = null;
        if (len >= 0) {
            nbt = new byte[len];
            in.readBytes(nbt);
        }
        return new Stack(id, count, damage, nbt);
    }

    /** Is this (rejected) transaction one of ours? Then we answer it ourselves. */
    boolean ownsAction(final short a) {
        return a >= 20000;
    }

    // ------------------------------------------------------------------ crafting

    /**
     * Builds the Java click packets for one LCE craft. Returns an error text for the player instead when it can't.
     *
     * The grid clicks go into {@code out}, the result shift-click into {@code nextTick}: it must be sent one client tick
     * later, because anticheats (Grim PacketOrderA) flag pick-up and shift clicks in the same tick.
     *
     * @param packet creates a Java packet buffer with the given packet id
     */
    String craft(final int index, final IntFunction<ByteBuf> packet, final List<ByteBuf> out, final List<ByteBuf> nextTick) {
        if (index < 0 || index >= RECIPES.size()) return "Unknown recipe.";
        final Recipe r = RECIPES.get(index);
        if (r.resultId == 401 || r.resultId == 402) return "Fireworks can't be crafted from the LCE menu on Java servers.";

        final boolean table = this.openType == 1 && this.openWindow > 0;
        final int window = table ? this.openWindow : 0;
        final int grid = table ? 3 : 2;
        final int invBase = table ? 10 : 9;

        // grid slot -> ingredient
        final List<int[]> place = new ArrayList<>(); // {gridSlot}
        final List<Ing> ings = new ArrayList<>();
        if (r.shapeless()) {
            if (r.cells.length > grid * grid) return "You need a crafting table for this.";
            for (int i = 0; i < r.cells.length; i++) {
                place.add(new int[]{1 + i});
                ings.add(r.cells[i]);
            }
        } else {
            if (r.w > grid || r.h > grid) return "You need a crafting table for this.";
            for (int y = 0; y < r.h; y++) {
                for (int x = 0; x < r.w; x++) {
                    final Ing ing = r.cells[y * r.w + x];
                    if (ing == null) continue;
                    place.add(new int[]{1 + y * grid + x});
                    ings.add(ing);
                }
            }
        }

        // find a source slot for every ingredient on a copy of the inventory first, so we send nothing if one is missing
        final Stack[] sim = this.inv.clone();
        final int[] src = new int[ings.size()];
        for (int k = 0; k < ings.size(); k++) {
            src[k] = -1;
            // main inventory (9..35) before the hotbar (36..44), so items in hand stay where they are when possible
            for (int i = 0; i < 36 && src[k] < 0; i++) {
                if (ings.get(k).matches(sim[i])) src[k] = i;
            }
            if (src[k] < 0) return "Missing ingredients.";
            final Stack s = sim[src[k]];
            sim[src[k]] = s.count > 1 ? new Stack(s.id, s.count - 1, s.damage, s.nbt) : null;
        }

        // now click: pick up the stack, right-click one into the grid slot, put the rest back
        for (int k = 0; k < ings.size(); k++) {
            final int slot = invBase + src[k];
            final Stack s = this.inv[src[k]];
            out.add(click(packet, window, slot, 0, 0, s));                 // pick up the whole stack
            out.add(click(packet, window, place.get(k)[0], 1, 0, null));    // right-click: place one
            if (s.count > 1) out.add(click(packet, window, slot, 0, 0, null)); // put the rest back
            this.inv[src[k]] = s.count > 1 ? new Stack(s.id, s.count - 1, s.damage, s.nbt) : null;
        }
        // shift-click the result
        nextTick.add(click(packet, window, 0, 0, 1, new Stack(r.resultId, r.resultCount, r.resultAux, null)));
        return null;
    }

    /**
     * A click that does nothing (outside the window, empty hand) but claims a wrong item, so the server rejects it and
     * sends the whole window again. Used to undo the LCE client's own guess after a craft we couldn't do.
     */
    ByteBuf resync(final IntFunction<ByteBuf> packet) {
        final int window = this.openType == 1 && this.openWindow > 0 ? this.openWindow : 0;
        return click(packet, window, -999, 0, 0, new Stack(1, 1, 0, null));
    }

    private ByteBuf click(final IntFunction<ByteBuf> packet, final int window, final int slot, final int button, final int mode, final Stack clicked) {
        final ByteBuf b = packet.apply(0x0E);
        b.writeByte(window);
        b.writeShort(slot);
        b.writeByte(button);
        b.writeShort(this.action++);
        if (this.action < 20000) this.action = 20000;
        b.writeByte(mode);
        if (clicked == null) {
            b.writeShort(-1);
        } else {
            b.writeShort(clicked.id);
            b.writeByte(clicked.count);
            b.writeShort(clicked.damage);
            if (clicked.nbt == null) {
                b.writeShort(-1);
            } else {
                b.writeShort(clicked.nbt.length);
                b.writeBytes(clicked.nbt);
            }
        }
        return b;
    }

    // ------------------------------------------------------------------ recipe table

    private static List<Recipe> load() {
        final List<Recipe> list = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                Objects.requireNonNull(Crafting.class.getResourceAsStream("/lce2java/recipes.txt")), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                final String[] p = line.split(" ");
                final boolean shaped = p[0].equals("S");
                final String cells = shaped ? p[3] : p[1];
                final String[] res = (shaped ? p[4] : p[2]).split(":");
                final String[] c = cells.split(",");
                final Ing[] ings = new Ing[c.length];
                for (int i = 0; i < c.length; i++) {
                    if (c[i].equals("-")) continue;
                    final String[] ia = c[i].split(":");
                    ings[i] = new Ing(Integer.parseInt(ia[0]), Integer.parseInt(ia[1]));
                }
                list.add(new Recipe(shaped ? Integer.parseInt(p[1]) : 0, shaped ? Integer.parseInt(p[2]) : 0, ings,
                        Integer.parseInt(res[0]), Integer.parseInt(res[1]), Integer.parseInt(res[2])));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return List.copyOf(list);
    }

}

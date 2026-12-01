package io.github.goeroesmonk.lce2java.net;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Java entity ids are ints; LCE sends most entity ids as shorts and some move / velocity packets only carry 11 bits.
 * Java ids are mapped to LCE ids 1..2047 (reused after the entity is removed).
 */
public final class EntityMap {

    private static final int MAX = 2047;

    private final Map<Integer, Integer> toLce = new HashMap<>();
    private final Map<Integer, Integer> toJava = new HashMap<>();
    /** LCE id -> {yaw, pitch} last sent (LCE move packets carry rotation deltas). */
    private final Map<Integer, byte[]> rotations = new HashMap<>();
    private final ArrayDeque<Integer> free = new ArrayDeque<>();
    private int next = 1;

    int selfJava = Integer.MIN_VALUE;
    int selfLce = -1;

    public int lce(final int javaId) {
        if (javaId == this.selfJava) return this.selfLce;
        Integer id = this.toLce.get(javaId);
        if (id != null) return id;
        if (!this.free.isEmpty()) {
            id = this.free.poll();
        } else if (this.next <= MAX) {
            id = this.next++;
        } else {
            // full: reuse the oldest-looking slot (rare: more than 2047 entities in view)
            id = 1 + Math.floorMod(javaId, MAX);
            if (id == this.selfLce) id = id % MAX + 1; // never hand out the player's own id
            final Integer old = this.toJava.remove(id);
            if (old != null) this.toLce.remove(old);
            this.rotations.remove(id);
            this.positions.remove(id);
            this.paintings.remove(id);
        }
        this.toLce.put(javaId, id);
        this.toJava.put(id, javaId);
        return id;
    }

    /** LCE id -> Java id (unknown ids pass through). */
    public int java(final int lceId) {
        if (lceId == this.selfLce) return this.selfJava;
        final Integer id = this.toJava.get(lceId);
        return id == null ? lceId : id;
    }

    public int self(final int javaId) {
        this.selfJava = javaId;
        if (this.selfLce < 0) this.selfLce = lce0(javaId);
        return this.selfLce;
    }

    private int lce0(final int javaId) {
        final int id = this.next++;
        return id;
    }

    public void remove(final int javaId) {
        if (javaId == this.selfJava) return;
        final Integer id = this.toLce.remove(javaId);
        if (id != null) {
            this.toJava.remove(id);
            this.rotations.remove(id);
            this.positions.remove(id);
            this.paintings.remove(id);
            this.free.add(id);
        }
    }

    public void clear() {
        for (Integer id : this.toLce.values()) this.free.add(id);
        this.toLce.clear();
        this.toJava.clear();
        this.rotations.clear();
        this.positions.clear();
        this.paintings.clear();
    }

    /** LCE id -> Java position {x, y, z} in 1/32 blocks (for moving entities when the world is re-centered). */
    private final Map<Integer, int[]> positions = new HashMap<>();
    /** Paintings by LCE id: they have block positions instead of moves, so re-centering spawns them again. */
    private final Map<Integer, Painting> paintings = new HashMap<>();

    record Painting(String title, int x, int y, int z, int dir) {
    }

    public void setPainting(final int lceId, final Painting p) {
        this.paintings.put(lceId, p);
    }

    public Map<Integer, Painting> paintings() {
        return this.paintings;
    }

    public void setPos(final int lceId, final int x, final int y, final int z) {
        this.positions.put(lceId, new int[]{x, y, z});
    }

    public void move(final int lceId, final int dx, final int dy, final int dz) {
        final int[] p = this.positions.get(lceId);
        if (p != null) {
            p[0] += dx;
            p[1] += dy;
            p[2] += dz;
        }
    }

    public Map<Integer, int[]> positions() {
        return this.positions;
    }

    public byte[] rotation(final int lceId) {
        return this.rotations.getOrDefault(lceId, new byte[2]);
    }

    /** Sets the absolute rotation, returns the previous one. */
    public byte[] rotate(final int lceId, final byte yaw, final byte pitch) {
        final byte[] r = this.rotations.computeIfAbsent(lceId, k -> new byte[2]);
        final byte[] old = {r[0], r[1]};
        r[0] = yaw;
        r[1] = pitch;
        return old;
    }

}

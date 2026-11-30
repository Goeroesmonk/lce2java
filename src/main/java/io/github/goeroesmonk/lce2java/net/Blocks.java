package io.github.goeroesmonk.lce2java.net;

/**
 * Java 1.7.10 blocks / items that LCE Revelations (TU19, 1.6.4 based + a few extras) doesn't have, mapped to the closest
 * block it knows. LCE knows blocks 0..160 and 170..173.
 */
public final class Blocks {

    private Blocks() {
    }

    /** Packs (id << 4 | meta). */
    public static int block(final int id, final int meta) {
        int i = id, m = meta;
        switch (id) {
            case 161 -> { i = 18; m = meta & 12; }           // acacia / dark oak leaves
            case 162 -> { i = 17; m = meta & 12; }           // acacia / dark oak log
            case 163, 164 -> i = 53;                          // acacia / dark oak stairs
            case 174 -> { i = 79; m = 0; }                   // packed ice
            case 175 -> { if ((meta & 8) != 0) { i = 0; m = 0; } else { i = 31; m = 1; } } // double plant -> tall grass
            case 38 -> m = 0;                                 // new flowers -> rose
            case 12, 3 -> m = 0;                              // red sand, podzol
            case 5 -> { if ((meta & 7) > 3) m = 0; }          // acacia / dark oak planks
            case 6 -> { if ((meta & 7) > 3) m = meta & 8; }   // acacia / dark oak sapling
            case 125, 126 -> { if ((meta & 7) > 3) m = meta & 8; } // wood slabs
            default -> {
                if ((id > 160 && id < 170) || id > 173) {
                    i = 1;
                    m = 0;
                }
            }
        }
        return (i << 4) | (m & 15);
    }

    /** @return {id, damage} */
    public static int[] item(final int id, final int damage) {
        if (id > 0 && id < 256) {
            final int b = block(id, damage & 15);
            if ((b >> 4) == 0) return new int[]{31, 1};
            return new int[]{b >> 4, (b >> 4) == id ? (id == 5 || id == 6 || id == 38 || id == 12 || id == 3 || id == 125 || id == 126 ? b & 15 : damage) : b & 15};
        }
        if (id == 349 || id == 350) return new int[]{id, 0}; // salmon / clownfish / pufferfish
        return new int[]{id, damage};
    }

}

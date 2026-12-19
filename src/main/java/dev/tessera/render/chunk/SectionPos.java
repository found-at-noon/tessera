package dev.tessera.render.chunk;

/**
 * Packs section coordinates into a single long for hash-map keys.
 */
public final class SectionPos {
    private SectionPos() {
    }

    public static long pack(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42)
                | ((long) (y & 0xFFFFF) << 22)
                | (z & 0x3FFFFF);
    }
}

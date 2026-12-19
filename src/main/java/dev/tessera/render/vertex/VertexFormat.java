package dev.tessera.render.vertex;

/**
 * Vertex layouts used by Tessera terrain meshes.
 *
 * <p><b>Cell-local layout (14 bytes, opaque + cutout)</b>: positions are int16 fixed
 * point (scale {@link #CELL_POS_SCALE}, 1/511 block) relative to the centre of a
 * 128&times;128&times;128-block cell; the cell centre is a shader uniform.
 *
 * <pre>
 *  0  x,y,z    3 x int16   cell-local block position, fixed point 1/511 block
 *  6  u,v      2 x uint16  atlas UV, normalized
 * 10  light    1 x uint8   low nibble block light, high nibble sky light (0..15 each)
 * 11  rgb      3 x uint8   tint * baked face shade, normalized (alpha is always 1)
 * </pre>
 *
 * <p><b>World layout (20 bytes, translucent)</b>: positions are int32 fixed point in
 * world coordinates (1/64 block) so all translucent sections can share one arena and be
 * drawn in global far-to-near order.
 *
 * <pre>
 *  0  x,y,z    3 x int32   world position, fixed point 1/64 block
 * 12  u,v      2 x uint16  atlas UV, normalized
 * 16  light    1 x uint8   low nibble block light, high nibble sky light (0..15 each)
 * 17  rgb      3 x uint8   colour, normalized (alpha is always 1; texture supplies it)
 * </pre>
 */
public final class VertexFormat {
    public static final int LAYOUT_CELL = 0;
    public static final int LAYOUT_WORLD = 1;

    // Cell-local layout (opaque + cutout)
    public static final int CELL_STRIDE = 14;
    public static final int CELL_OFF_POS = 0;
    public static final int CELL_OFF_UV = 6;
    public static final int CELL_OFF_LIGHT = 10;
    public static final int CELL_OFF_COLOR = 11;
    public static final int CELL_POS_SCALE = 511;

    // World layout (translucent)
    public static final int STRIDE = 20;
    public static final int OFF_POS = 0;
    public static final int OFF_UV = 12;
    public static final int OFF_LIGHT = 16;
    public static final int OFF_COLOR = 17;
    public static final int POS_SCALE = 64;

    private VertexFormat() {
    }

    /** Packs a world position (block coordinates) into int32 fixed point (1/64 block). */
    public static int packWorldPos(int originBlock, float localBlock) {
        return (int) Math.round((originBlock + (double) localBlock) * POS_SCALE);
    }

    /** Packs a cell-local position into int16 fixed point (1/511 block). */
    public static short packCellPos(int originBlock, float localBlock, int cellCenterBlock) {
        long v = Math.round((originBlock + (double) localBlock - cellCenterBlock) * CELL_POS_SCALE);
        if (v > Short.MAX_VALUE) v = Short.MAX_VALUE;
        else if (v < Short.MIN_VALUE) v = Short.MIN_VALUE;
        return (short) v;
    }

    public static char packUv(float uv) {
        int v = Math.round(uv * 65535.0f);
        if (v > 65535) v = 65535;
        else if (v < 0) v = 0;
        return (char) v;
    }

    public static byte packLight(int light0To15) {
        int v = (light0To15 * 255 + 7) / 15;
        if (v > 255) v = 255;
        else if (v < 0) v = 0;
        return (byte) v;
    }

    /** Packs block light (low nibble) and sky light (high nibble), each 0..15, into one byte. */
    public static byte packLightNibbles(int blockLight, int skyLight) {
        int block = blockLight < 0 ? 0 : Math.min(blockLight, 15);
        int sky = skyLight < 0 ? 0 : Math.min(skyLight, 15);
        return (byte) (block | (sky << 4));
    }
}

package dev.tessera.render.vertex;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Growable CPU-side vertex + index store for one section and one pass.
 *
 * Block models hand us quads (4 vertices, fan order). Two layouts are supported:
 * <ul>
 *   <li>{@link #world} &mdash; 20-byte vertices with int32 world-fixed positions
 *       (used for translucent geometry, which is drawn in one global arena).</li>
 *   <li>{@link #cell} &mdash; 14-byte vertices with int16 positions relative to a
 *       128-block cell centre (used for opaque/cutout geometry in per-cell arenas).</li>
 * </ul>
 */
public final class MeshBuffer {
    private final int layout;
    private final boolean cellLocal;
    private final int stride;

    private final int originX;
    private final int originY;
    private final int originZ;
    private final int originFixedX;
    private final int originFixedY;
    private final int originFixedZ;
    private final int cellCenterX;
    private final int cellCenterY;
    private final int cellCenterZ;

    private ByteBuffer data;
    private int vertexCount;

    private int[] indices;
    private int indexCount;

    private MeshBuffer(int layout, int originBlockX, int originBlockY, int originBlockZ,
                       int cellCenterX, int cellCenterY, int cellCenterZ, int initialQuads) {
        this.layout = layout;
        this.cellLocal = layout == VertexFormat.LAYOUT_CELL;
        this.stride = layout == VertexFormat.LAYOUT_CELL ? VertexFormat.CELL_STRIDE : VertexFormat.STRIDE;
        this.originX = originBlockX;
        this.originY = originBlockY;
        this.originZ = originBlockZ;
        this.originFixedX = originBlockX * VertexFormat.POS_SCALE;
        this.originFixedY = originBlockY * VertexFormat.POS_SCALE;
        this.originFixedZ = originBlockZ * VertexFormat.POS_SCALE;
        this.cellCenterX = cellCenterX;
        this.cellCenterY = cellCenterY;
        this.cellCenterZ = cellCenterZ;
        this.data = ByteBuffer.allocateDirect(Math.max(64, initialQuads * 4 * stride))
                .order(ByteOrder.nativeOrder());
        this.indices = new int[Math.max(24, initialQuads * 6)];
    }

    /** Buffer with int32 world-fixed positions (20-byte vertices). Used for non-water translucent. */
    public static MeshBuffer world(int originBlockX, int originBlockY, int originBlockZ, int initialQuads) {
        return new MeshBuffer(VertexFormat.LAYOUT_WORLD, originBlockX, originBlockY, originBlockZ, 0, 0, 0, initialQuads);
    }

    /** Buffer with int16 cell-local positions (14-byte vertices). Used for opaque/cutout/water. */
    public static MeshBuffer cell(int originBlockX, int originBlockY, int originBlockZ,
                                  int cellCenterX, int cellCenterY, int cellCenterZ, int initialQuads) {
        return new MeshBuffer(VertexFormat.LAYOUT_CELL, originBlockX, originBlockY, originBlockZ,
                cellCenterX, cellCenterY, cellCenterZ, initialQuads);
    }

    public int layout() {
        return layout;
    }

    public boolean isCellLocal() {
        return cellLocal;
    }

    public int stride() {
        return stride;
    }

    public void reset() {
        data.clear();
        vertexCount = 0;
        indexCount = 0;
    }

    public boolean isEmpty() {
        return vertexCount == 0;
    }

    public int vertexCount() {
        return vertexCount;
    }

    public int indexCount() {
        return indexCount;
    }

    public int quadCount() {
        return vertexCount / 4;
    }

    private void ensure(int bytes) {
        if (data.remaining() >= bytes) {
            return;
        }
        int needed = data.position() + bytes;
        int capacity = data.capacity();
        while (capacity < needed) {
            capacity <<= 1;
        }
        ByteBuffer bigger = ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder());
        data.flip();
        bigger.put(data);
        data = bigger;
    }

    private void addIndex(int value) {
        if (indexCount == indices.length) {
            int[] bigger = new int[indices.length * 2];
            System.arraycopy(indices, 0, bigger, 0, indexCount);
            indices = bigger;
        }
        indices[indexCount++] = value;
    }

    /**
     * Writes one vertex. Positions are section-local block units; light values are
     * 0..15; colour components 0..255.
     */
    public void vertex(float x, float y, float z,
                       float u, float v,
                       int blockLight, int skyLight,
                       int r, int g, int b, int a) {
        ensure(stride);
        if (cellLocal) {
            data.putShort(VertexFormat.packCellPos(originX, x, cellCenterX));
            data.putShort(VertexFormat.packCellPos(originY, y, cellCenterY));
            data.putShort(VertexFormat.packCellPos(originZ, z, cellCenterZ));
            data.putChar(VertexFormat.packUv(u));
            data.putChar(VertexFormat.packUv(v));
            data.put(VertexFormat.packLightNibbles(blockLight, skyLight));
            data.put((byte) r);
            data.put((byte) g);
            data.put((byte) b);
        } else {
            data.putInt(VertexFormat.packWorldPos(originX, x));
            data.putInt(VertexFormat.packWorldPos(originY, y));
            data.putInt(VertexFormat.packWorldPos(originZ, z));
            data.putChar(VertexFormat.packUv(u));
            data.putChar(VertexFormat.packUv(v));
            data.put(VertexFormat.packLightNibbles(blockLight, skyLight));
            data.put((byte) r);
            data.put((byte) g);
            data.put((byte) b);
        }
        appendQuadIndices(vertexCount++);
    }

    private void appendQuadIndices(int index) {
        switch (index & 3) {
            case 2 -> {
                // first triangle of the quad: v0, v1, v2
                addIndex(index - 2);
                addIndex(index - 1);
                addIndex(index);
            }
            case 3 -> {
                // second triangle: v0, v2, v3
                addIndex(index - 3);
                addIndex(index - 1);
                addIndex(index);
            }
            default -> {
                // indices 0 and 1 need no index yet
            }
        }
    }

    /**
     * Computes the centroid of every quad (section-local block units) from the vertices
     * written so far. Uses absolute reads on a duplicate view, so it is safe both before
     * and after {@link #data()} has flipped the buffer. Only valid for world-layout
     * (translucent) buffers.
     */
    public float[] quadCenters() {
        if (cellLocal) {
            throw new IllegalStateException("quadCenters is only supported for world-layout buffers");
        }
        int quads = vertexCount / 4;
        float[] centers = new float[quads * 3];
        ByteBuffer view = data.duplicate().order(ByteOrder.nativeOrder());
        int stride = VertexFormat.STRIDE;
        for (int q = 0; q < quads; q++) {
            int x = 0, y = 0, z = 0;
            for (int v = 0; v < 4; v++) {
                int base = (q * 4 + v) * stride;
                x += view.getInt(base) - originFixedX;
                y += view.getInt(base + 4) - originFixedY;
                z += view.getInt(base + 8) - originFixedZ;
            }
            int i = q * 3;
            float inv = 1.0f / (4.0f * VertexFormat.POS_SCALE);
            centers[i] = x * inv;
            centers[i + 1] = y * inv;
            centers[i + 2] = z * inv;
        }
        return centers;
    }

    /**
     * True when every written vertex has the same world y (fixed point), i.e. the whole
     * mesh is coplanar and horizontal. Distinct block faces in that plane do not overlap,
     * so draw/blend order among its quads is irrelevant and they need no sorting.
     * Only valid for world-layout (translucent) buffers.
     */
    public boolean isCoplanarHorizontal() {
        if (cellLocal) {
            return false;
        }
        int vertices = vertexCount;
        if (vertices == 0) {
            return false;
        }
        ByteBuffer view = data.duplicate().order(ByteOrder.nativeOrder());
        int stride = VertexFormat.STRIDE;
        int y0 = view.getInt(4);
        for (int v = 1; v < vertices; v++) {
            if (view.getInt(v * stride + 4) != y0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Appends all quads of a cell-layout buffer (same section origin) to this world-layout
     * buffer, converting positions/attributes. Used when a section has both water quads
     * (captured in cell layout) and non-water translucent geometry (needs world sorting).
     */
    public void appendCellVerticesToWorld(MeshBuffer cellSource) {
        if (cellLocal || !cellSource.cellLocal) {
            throw new IllegalStateException("appendCellVerticesToWorld requires world <- cell buffers");
        }
        int vertices = cellSource.vertexCount;
        ByteBuffer src = cellSource.data.duplicate().order(ByteOrder.nativeOrder()).order(ByteOrder.nativeOrder());
        for (int v = 0; v < vertices; v++) {
            int base = v * VertexFormat.CELL_STRIDE;
            short px = src.getShort(base);
            short py = src.getShort(base + 2);
            short pz = src.getShort(base + 4);
            char u = src.getChar(base + 6);
            char uv = src.getChar(base + 8);
            int light = src.get(base + 10) & 0xFF;
            int r = src.get(base + 11) & 0xFF;
            int g = src.get(base + 12) & 0xFF;
            int b = src.get(base + 13) & 0xFF;
            float lx = (float) (px / (double) VertexFormat.CELL_POS_SCALE + cellSource.cellCenterX - originX);
            float ly = (float) (py / (double) VertexFormat.CELL_POS_SCALE + cellSource.cellCenterY - originY);
            float lz = (float) (pz / (double) VertexFormat.CELL_POS_SCALE + cellSource.cellCenterZ - originZ);
            vertex(lx, ly, lz, u / 65535.0f, uv / 65535.0f,
                    light & 15, (light >> 4) & 15, r, g, b, 255);
        }
    }

    /**
     * Copies this cell-layout buffer into {@code dst} with the far-LOD vegetation planes
     * removed. {@code ranges} holds ascending quad index pairs [start, end) of vegetation
     * geometry; only quads inside those ranges are candidates, all others copy unchanged.
     */
    public void copyVegetationLod(MeshBuffer dst, int[] ranges, int rangeCount) {
        if (!cellLocal || !dst.cellLocal) {
            throw new IllegalStateException("copyVegetationLod requires cell -> cell buffers");
        }
        int quads = vertexCount / 4;
        int quadBytes = 4 * VertexFormat.CELL_STRIDE;
        ByteBuffer view = data.duplicate().order(ByteOrder.nativeOrder());
        int r = 0;
        for (int q = 0; q < quads; q++) {
            while (r < rangeCount && q >= ranges[2 * r + 1]) {
                r++;
            }
            int off = q * quadBytes;
            if (r < rangeCount && q >= ranges[2 * r] && isVegetationLodDropped(view, off)) {
                continue;
            }
            dst.appendCellQuad(view, off);
        }
    }

    /**
     * True for a quad of a vegetation model whose plane is in the far-LOD half to drop.
     * Vanilla grass/kelp use two diagonal crossed planes (drop the one with normal
     * product negative); seagrass uses four axis planes (drop those with the offset in
     * the lower half of the block).
     */
    private boolean isVegetationLodDropped(ByteBuffer view, int off) {
        int stride = VertexFormat.CELL_STRIDE;
        long x0 = view.getShort(off), y0 = view.getShort(off + 2), z0 = view.getShort(off + 4);
        long x1 = view.getShort(off + stride), y1 = view.getShort(off + stride + 2), z1 = view.getShort(off + stride + 4);
        long x2 = view.getShort(off + 2 * stride), y2 = view.getShort(off + 2 * stride + 2), z2 = view.getShort(off + 2 * stride + 4);
        long ax = x1 - x0, ay = y1 - y0, az = z1 - z0;
        long bx = x2 - x0, by = y2 - y0, bz = z2 - z0;
        long nx = ay * bz - az * by;
        long ny = az * bx - ax * bz;
        long nz = ax * by - ay * bx;
        long absX = Math.abs(nx), absZ = Math.abs(nz);
        if (absX + absZ == 0 || Math.abs(ny) * 100 > absX + absZ) {
            return false;
        }
        if (absX * 100 < absZ) {
            return isLowerHalfOfBlock(z0, cellCenterZ);
        }
        if (absZ * 100 < absX) {
            return isLowerHalfOfBlock(x0, cellCenterX);
        }
        return nx * nz < 0;
    }

    private static boolean isLowerHalfOfBlock(long localFixed, int cellCenterBlock) {
        long absolute = (long) cellCenterBlock * VertexFormat.CELL_POS_SCALE + localFixed;
        long frac = Math.floorMod(absolute, (long) VertexFormat.CELL_POS_SCALE);
        return frac * 2 < VertexFormat.CELL_POS_SCALE;
    }

    private void appendCellQuad(ByteBuffer src, int off) {
        int bytes = 4 * VertexFormat.CELL_STRIDE;
        ensure(bytes);
        ByteBuffer copy = src.duplicate();
        copy.limit(off + bytes);
        copy.position(off);
        data.put(copy);
        for (int i = 0; i < 4; i++) {
            appendQuadIndices(vertexCount++);
        }
    }

    /** Direct access for upload; limit/position at the end of the written data. */
    public ByteBuffer data() {
        data.flip();
        return data;
    }

    public int[] indices() {
        return indices;
    }

    public int byteSize() {
        return vertexCount * stride;
    }
}

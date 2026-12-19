package dev.tessera.render.gl;

/**
 * Slice of a {@link MeshArena} holding one mesh (a section's opaque, cutout or
 * translucent geometry). Offsets are byte offsets into the arena's shared vertex/index
 * buffers.
 *
 * <p>A range is drawn as one or more segments (normally exactly one). Meshes with more
 * than 65,532 vertices are split into multiple 16-bit index segments, each with its own
 * {@code baseVertex} so the local indices stay within unsigned-short range.
 */
public final class MeshRange {
    public int vertexOffset;
    public int vertexBytes;
    public int vertexCount;

    public int indexOffset;
    public int indexBytes;
    /** Total number of indices across all segments. */
    public int indexCount;

    public int segmentCount;
    /** 3 ints per segment: index byte offset (EBO), index count, base vertex. */
    public int[] segments = new int[0];

    /** True when this range draws from the shared static quad index pattern (no own indices). */
    public boolean sharedIndices;

    public boolean isEmpty() {
        return segmentCount == 0;
    }
}

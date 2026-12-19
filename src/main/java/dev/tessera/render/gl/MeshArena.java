package dev.tessera.render.gl;

import dev.tessera.render.vertex.MeshBuffer;
import dev.tessera.render.vertex.VertexFormat;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL32C.glMultiDrawElementsBaseVertex;

/**
 * Shared GPU vertex/index arena for section meshes, with multi-draw submission.
 *
 * <p>Cell-local arenas (opaque/cutout) use 16-byte vertices and <b>16-bit indices</b>;
 * the world arena (translucent) uses 24-byte vertices and 32-bit indices. A visible pass
 * fills reusable count/offset/base-vertex buffers and issues one
 * {@code glMultiDrawElementsBaseVertex} call per cell (or one for the global translucent
 * arena). Mesh slices are sub-allocated with a coalescing free list; the buffers grow
 * (device-to-device copy) or compact on demand. Render thread only.
 */
public final class MeshArena {
    /** 16383 quads = 65532 vertices: the largest quad-aligned chunk that fits uint16 indices. */
    private static final int QUADS_PER_SEGMENT = 16383;

    /** Shared static quad index pattern for cell-local arenas (one buffer for every cell). */
    private static int sharedQuadEbo;

    private final int layout;
    private final boolean cellLocal;
    private final int stride;
    private final boolean shortIndices;
    /** Cell-local arenas draw every quad from one shared static index buffer via baseVertex. */
    private final boolean sharedIndices;
    private final int indexStride;
    private final int indexType;
    private final long initialVertexBytes;
    private final long initialIndexBytes;

    /**
     * @param cellLocal          14-byte cell-local layout + shared indices (true) or
     *                           20-byte world layout + per-range 16-bit indices (false)
     * @param initialVertexBytes minimum vertex-buffer growth step
     * @param initialIndexBytes  minimum index-buffer growth step
     */
    public MeshArena(boolean cellLocal, long initialVertexBytes, long initialIndexBytes) {
        this(cellLocal ? VertexFormat.LAYOUT_CELL : VertexFormat.LAYOUT_WORLD, initialVertexBytes, initialIndexBytes);
    }

    public MeshArena(int layout, long initialVertexBytes, long initialIndexBytes) {
        this.layout = layout;
        this.cellLocal = layout == VertexFormat.LAYOUT_CELL;
        this.stride = layout == VertexFormat.LAYOUT_CELL ? VertexFormat.CELL_STRIDE : VertexFormat.STRIDE;
        // All layouts use 16-bit local indices; oversized meshes are split into segments.
        this.shortIndices = true;
        this.sharedIndices = layout != VertexFormat.LAYOUT_WORLD;
        this.indexStride = Short.BYTES;
        this.indexType = GL_UNSIGNED_SHORT;
        this.initialVertexBytes = initialVertexBytes;
        this.initialIndexBytes = initialIndexBytes;
    }

    /** Reusable direct staging buffers (LWJGL forwards their addresses to the driver). */
    private static IntBuffer indexScratch = BufferUtils.createIntBuffer(4096);
    private static ShortBuffer shortScratch = BufferUtils.createShortBuffer(4096);

    private static IntBuffer stageIndices(int[] source, int count) {
        if (indexScratch.capacity() < count) {
            indexScratch = BufferUtils.createIntBuffer(Math.max(count, indexScratch.capacity() * 2));
        }
        indexScratch.clear();
        indexScratch.put(source, 0, count);
        indexScratch.flip();
        return indexScratch;
    }

    private static void ensureShortScratch(int count) {
        if (shortScratch.capacity() < count) {
            shortScratch = BufferUtils.createShortBuffer(Math.max(count, shortScratch.capacity() * 2));
        }
    }

    private static void ensureSegments(MeshRange range, int count) {
        int needed = count * 3;
        if (range.segments.length < needed) {
            range.segments = new int[needed];
        }
    }

    private int vao;
    private int vbo;
    private int ebo;

    private long vertexCapacity;
    private long indexCapacity;
    /** High-water marks of bump allocation (bytes). */
    private long vertexEnd;
    private long indexEnd;
    private long vertexFreeBytes;
    private long indexFreeBytes;

    /** Free holes keyed by byte offset, value = size in bytes. */
    private final TreeMap<Long, Long> vertexFree = new TreeMap<>();
    private final TreeMap<Long, Long> indexFree = new TreeMap<>();
    private final Set<MeshRange> active = new HashSet<>();

    private IntBuffer drawCounts = BufferUtils.createIntBuffer(256);
    private PointerBuffer drawOffsets = BufferUtils.createPointerBuffer(256);
    private IntBuffer drawBaseVertices = BufferUtils.createIntBuffer(256);

    // ------------------------------------------------------------------
    // uploads / frees
    // ------------------------------------------------------------------

    /**
     * Uploads a freshly built CPU mesh into the arena, reusing the range's existing
     * vertex/index slots when they are large enough. An empty buffer frees the range.
     */
    public void upload(MeshBuffer buffer, MeshRange range) {
        uploadInternal(buffer, range, sharedIndices);
    }

    /**
     * Uploads a mesh that needs no custom index order (all quads coplanar): it uses the
     * shared static quad index pattern instead of its own index slice. World arena only.
     */
    public void uploadShared(MeshBuffer buffer, MeshRange range) {
        uploadInternal(buffer, range, true);
    }

    private void uploadInternal(MeshBuffer buffer, MeshRange range, boolean useShared) {
        int vertexCount = buffer.vertexCount();
        int indexCount = buffer.indexCount();
        if (indexCount == 0) {
            free(range);
            return;
        }
        if (buffer.layout() != layout) {
            throw new IllegalArgumentException("mesh buffer layout does not match arena");
        }
        ensureInitialized();

        int vertexBytes = vertexCount * stride;
        int indexBytes = indexCount * indexStride;

        if (range.vertexBytes < vertexBytes
                || range.vertexBytes > vertexBytes + Math.max(vertexBytes / 4, 256)) {
            if (range.vertexBytes > 0) {
                freeVertex(range.vertexOffset, range.vertexBytes);
                range.vertexBytes = 0;
            }
            long offset = allocateVertex(vertexBytes);
            range.vertexOffset = (int) offset;
            range.vertexBytes = vertexBytes;
        }
        if (useShared) {
            if (range.indexBytes > 0) {
                freeIndex(range.indexOffset, range.indexBytes);
                range.indexBytes = 0;
            }
            range.indexOffset = 0;
        } else if (range.indexBytes < indexBytes
                || range.indexBytes > indexBytes + Math.max(indexBytes / 4, 64)) {
            if (range.indexBytes > 0) {
                freeIndex(range.indexOffset, range.indexBytes);
                range.indexBytes = 0;
            }
            long offset = allocateIndex(indexBytes);
            range.indexOffset = (int) offset;
            range.indexBytes = indexBytes;
        }
        range.sharedIndices = useShared;
        range.vertexCount = vertexCount;
        range.indexCount = indexCount;
        active.add(range);

        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        glBufferSubData(GL_ARRAY_BUFFER, range.vertexOffset, buffer.data());

        if (useShared) {
            // Every quad uses the identical index pattern in the shared static EBO:
            // (0,1,2, 0,2,3) + 4*quad. Only base vertices and counts differ per mesh.
            int quads = vertexCount / 4;
            int segCount = Math.max(1, (quads + QUADS_PER_SEGMENT - 1) / QUADS_PER_SEGMENT);
            ensureSegments(range, segCount);
            int[] seg = range.segments;
            int vertexStart = range.vertexOffset / stride;
            for (int g = 0; g < segCount; g++) {
                int quadStart = g * QUADS_PER_SEGMENT;
                int quadEnd = Math.min(quads, quadStart + QUADS_PER_SEGMENT);
                seg[g * 3] = 0;
                seg[g * 3 + 1] = (quadEnd - quadStart) * 6;
                seg[g * 3 + 2] = vertexStart + quadStart * 4;
            }
            range.segmentCount = segCount;
        } else {
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
            int quads = vertexCount / 4;
            int segCount = Math.max(1, (quads + QUADS_PER_SEGMENT - 1) / QUADS_PER_SEGMENT);
            ensureSegments(range, segCount);
            int[] seg = range.segments;
            int[] src = buffer.indices();
            ensureShortScratch(indexCount);
            ShortBuffer sb = shortScratch;
            sb.clear();
            int total = 0;
            for (int g = 0; g < segCount; g++) {
                int quadStart = g * QUADS_PER_SEGMENT;
                int quadEnd = Math.min(quads, quadStart + QUADS_PER_SEGMENT);
                int idxStart = quadStart * 6;
                int idxEnd = quadEnd * 6;
                int vertexBase = quadStart * 4;
                int count = idxEnd - idxStart;
                for (int i = idxStart; i < idxEnd; i++) {
                    sb.put((short) (src[i] - vertexBase));
                }
                seg[g * 3] = range.indexOffset + total * Short.BYTES;
                seg[g * 3 + 1] = count;
                seg[g * 3 + 2] = range.vertexOffset / stride + vertexBase;
                total += count;
            }
            range.segmentCount = segCount;
            sb.flip();
            glBufferSubData(GL_ELEMENT_ARRAY_BUFFER, range.indexOffset, sb);
        }
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    /**
     * Replaces a range's index list (translucent quad re-sorting) without touching its
     * vertices, growing the index slot if the new list is larger. Indices are mesh-local
     * (0..vertexCount-1) and are converted to per-segment 16-bit indices here.
     */
    public void uploadIndices(MeshRange range, int[] indices, int count) {
        if (count == 0) {
            free(range);
            return;
        }
        int indexBytes = count * indexStride;
        if (range.indexBytes < indexBytes) {
            if (range.indexBytes > 0) {
                freeIndex(range.indexOffset, range.indexBytes);
                range.indexBytes = 0;
            }
            long offset = allocateIndex(indexBytes);
            range.indexOffset = (int) offset;
            range.indexBytes = indexBytes;
        }
        range.indexCount = count;
        active.add(range);

        glBindVertexArray(vao);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
        if (shortIndices) {
            int quads = count / 6;
            int segCount = Math.max(1, (quads + QUADS_PER_SEGMENT - 1) / QUADS_PER_SEGMENT);
            ensureSegments(range, segCount);
            int[] seg = range.segments;
            ensureShortScratch(count);
            ShortBuffer sb = shortScratch;
            sb.clear();
            int total = 0;
            for (int g = 0; g < segCount; g++) {
                int quadStart = g * QUADS_PER_SEGMENT;
                int quadEnd = Math.min(quads, quadStart + QUADS_PER_SEGMENT);
                int idxStart = quadStart * 6;
                int idxEnd = quadEnd * 6;
                int vertexBase = quadStart * 4;
                int segIndices = idxEnd - idxStart;
                for (int i = idxStart; i < idxEnd; i++) {
                    sb.put((short) (indices[i] - vertexBase));
                }
                seg[g * 3] = range.indexOffset + total * Short.BYTES;
                seg[g * 3 + 1] = segIndices;
                seg[g * 3 + 2] = range.vertexOffset / stride + vertexBase;
                total += segIndices;
            }
            range.segmentCount = segCount;
            sb.flip();
            glBufferSubData(GL_ELEMENT_ARRAY_BUFFER, range.indexOffset, sb);
        } else {
            ensureSegments(range, 1);
            range.segments[0] = range.indexOffset;
            range.segments[1] = count;
            range.segments[2] = range.vertexOffset / stride;
            range.segmentCount = 1;
            IntBuffer indexView = stageIndices(indices, count);
            glBufferSubData(GL_ELEMENT_ARRAY_BUFFER, range.indexOffset, indexView);
        }
        glBindVertexArray(0);
    }

    /** Releases both slices of a range back to the arena. */
    public void free(MeshRange range) {
        if (range.vertexBytes > 0) {
            freeVertex(range.vertexOffset, range.vertexBytes);
        }
        if (range.indexBytes > 0) {
            freeIndex(range.indexOffset, range.indexBytes);
        }
        range.vertexOffset = 0;
        range.vertexBytes = 0;
        range.vertexCount = 0;
        range.indexOffset = 0;
        range.indexBytes = 0;
        range.indexCount = 0;
        range.segmentCount = 0;
        range.sharedIndices = false;
        active.remove(range);
    }

    // ------------------------------------------------------------------
    // drawing
    // ------------------------------------------------------------------

    private void ensureDrawCapacity(int draws) {
        if (drawCounts.capacity() < draws) {
            int capacity = drawCounts.capacity();
            while (capacity < draws) {
                capacity <<= 1;
            }
            drawCounts = BufferUtils.createIntBuffer(capacity);
            drawOffsets = BufferUtils.createPointerBuffer(capacity);
            drawBaseVertices = BufferUtils.createIntBuffer(capacity);
        }
    }

    /**
     * Draws the given visible ranges in one {@code glMultiDrawElementsBaseVertex} call,
     * expanding any multi-segment ranges. Offsets must already be final for this frame.
     */
    public void drawMulti(List<MeshRange> ranges, int count) {
        if (count == 0) {
            return;
        }
        // Ranges are in draw order; split into contiguous runs that use the shared index
        // pattern vs their own sorted index slices so blend order is preserved.
        int start = 0;
        while (start < count) {
            boolean shared = ranges.get(start).sharedIndices;
            int end = start + 1;
            while (end < count && ranges.get(end).sharedIndices == shared) {
                end++;
            }
            drawRun(ranges, start, end, shared);
            start = end;
        }
    }

    private void drawRun(List<MeshRange> ranges, int start, int end, boolean shared) {
        int totalDraws = 0;
        for (int i = start; i < end; i++) {
            totalDraws += ranges.get(i).segmentCount;
        }
        if (totalDraws == 0) {
            return;
        }
        ensureDrawCapacity(totalDraws);
        IntBuffer counts = drawCounts;
        PointerBuffer offsets = drawOffsets;
        IntBuffer baseVertices = drawBaseVertices;
        counts.clear();
        offsets.clear();
        baseVertices.clear();
        int d = 0;
        for (int i = start; i < end; i++) {
            MeshRange range = ranges.get(i);
            int[] seg = range.segments;
            for (int s = 0, n = range.segmentCount; s < n; s++, d++) {
                counts.put(d, seg[s * 3 + 1]);
                offsets.put(d, seg[s * 3]);
                baseVertices.put(d, seg[s * 3 + 2]);
            }
        }
        counts.limit(totalDraws);
        offsets.limit(totalDraws);
        baseVertices.limit(totalDraws);

        glBindVertexArray(vao);
        if (shared) {
            ensureSharedQuadIndexBuffer();
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, sharedQuadEbo);
        } else {
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
        }
        glMultiDrawElementsBaseVertex(GL_TRIANGLES, counts, indexType, offsets, baseVertices);
    }

    public int activeRangeCount() {
        return active.size();
    }

    public long vertexCapacityBytes() {
        return vertexCapacity;
    }

    public long indexCapacityBytes() {
        return indexCapacity;
    }

    public long vertexUsedBytes() {
        return vertexEnd - vertexFreeBytes;
    }

    public long indexUsedBytes() {
        return indexEnd - indexFreeBytes;
    }

    // ------------------------------------------------------------------
    // allocation
    // ------------------------------------------------------------------

    private long allocateVertex(long bytes) {
        long offset = allocateFromFree(vertexFree, bytes);
        if (offset >= 0) {
            vertexFreeBytes -= bytes;
            return offset;
        }
        if (vertexEnd + bytes > vertexCapacity) {
            long required = vertexEnd + bytes;
            if (vertexFreeBytes >= bytes && vertexCapacity > 0) {
                compactVertex();
                // After compaction the bump region follows the live data.
                long compactedOffset = vertexEnd;
                vertexEnd += bytes;
                return compactedOffset;
            }
            growVertex(Math.max(required, vertexCapacity + Math.max(vertexCapacity / 4, initialVertexBytes)));
        }
        long offset2 = vertexEnd;
        vertexEnd += bytes;
        return offset2;
    }

    private long allocateIndex(long bytes) {
        long offset = allocateFromFree(indexFree, bytes);
        if (offset >= 0) {
            indexFreeBytes -= bytes;
            return offset;
        }
        if (indexEnd + bytes > indexCapacity) {
            long required = indexEnd + bytes;
            if (indexFreeBytes >= bytes && indexCapacity > 0) {
                compactIndex();
                long compactedOffset = indexEnd;
                indexEnd += bytes;
                return compactedOffset;
            }
            growIndex(Math.max(required, indexCapacity + Math.max(indexCapacity / 4, initialIndexBytes)));
        }
        long offset2 = indexEnd;
        indexEnd += bytes;
        return offset2;
    }

    private static long allocateFromFree(TreeMap<Long, Long> free, long bytes) {
        for (Iterator<Map.Entry<Long, Long>> it = free.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Long> entry = it.next();
            long size = entry.getValue();
            if (size >= bytes) {
                long offset = entry.getKey();
                it.remove();
                if (size > bytes) {
                    // The remainder starts after the allocated slice, not at the same key.
                    free.put(offset + bytes, size - bytes);
                }
                return offset;
            }
        }
        return -1;
    }

    private void freeVertex(long offset, long bytes) {
        if (offset + bytes == vertexEnd) {
            vertexEnd = offset;
            // Coalesce any free block that now touches the new end.
            Map.Entry<Long, Long> last = vertexFree.lastEntry();
            while (last != null && last.getKey() + last.getValue() == vertexEnd) {
                vertexEnd = last.getKey();
                vertexFreeBytes -= last.getValue();
                vertexFree.remove(last.getKey());
                last = vertexFree.lastEntry();
            }
        } else {
            addFree(vertexFree, offset, bytes);
            vertexFreeBytes += bytes;
        }
    }

    private void freeIndex(long offset, long bytes) {
        if (offset + bytes == indexEnd) {
            indexEnd = offset;
            Map.Entry<Long, Long> last = indexFree.lastEntry();
            while (last != null && last.getKey() + last.getValue() == indexEnd) {
                indexEnd = last.getKey();
                indexFreeBytes -= last.getValue();
                indexFree.remove(last.getKey());
                last = indexFree.lastEntry();
            }
        } else {
            addFree(indexFree, offset, bytes);
            indexFreeBytes += bytes;
        }
    }

    private static void addFree(TreeMap<Long, Long> free, long offset, long bytes) {
        Map.Entry<Long, Long> before = free.floorEntry(offset - 1);
        if (before != null && before.getKey() + before.getValue() == offset) {
            offset = before.getKey();
            bytes += before.getValue();
            free.remove(before.getKey());
        }
        long nextKey = offset + bytes;
        Long after = free.get(nextKey);
        if (after != null) {
            bytes += after;
            free.remove(nextKey);
        }
        free.put(offset, bytes);
    }

    // ------------------------------------------------------------------
    // GPU buffer management
    // ------------------------------------------------------------------

    private void ensureInitialized() {
        if (vao == 0) {
            vao = glGenVertexArrays();
            vbo = glGenBuffers();
            if (sharedIndices) {
                glBindVertexArray(vao);
                ensureSharedQuadIndexBuffer();
                ebo = sharedQuadEbo;
            } else {
                ebo = glGenBuffers();
            }
            setupVertexArray();
        }
    }

    /** Builds the shared quad index pattern once; caller must have a VAO bound. */
    private static void ensureSharedQuadIndexBuffer() {
        if (sharedQuadEbo != 0) {
            return;
        }
        int id = glGenBuffers();
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, id);
        int indexCount = QUADS_PER_SEGMENT * 6;
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, (long) indexCount * Short.BYTES, GL_STATIC_DRAW);
        ShortBuffer data = BufferUtils.createShortBuffer(indexCount);
        for (int q = 0; q < QUADS_PER_SEGMENT; q++) {
            int b = q * 4;
            data.put((short) b).put((short) (b + 1)).put((short) (b + 2));
            data.put((short) b).put((short) (b + 2)).put((short) (b + 3));
        }
        data.flip();
        glBufferSubData(GL_ELEMENT_ARRAY_BUFFER, 0L, data);
        sharedQuadEbo = id;
    }

    /** (Re)specifies the VAO attribute layout for the current VBO/EBO ids. */
    private void setupVertexArray() {
        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
        if (layout == VertexFormat.LAYOUT_CELL) {
            int cellStride = VertexFormat.CELL_STRIDE;
            glEnableVertexAttribArray(0);
            glVertexAttribPointer(0, 3, GL_SHORT, false, cellStride, VertexFormat.CELL_OFF_POS);
            glEnableVertexAttribArray(1);
            glVertexAttribPointer(1, 2, GL_UNSIGNED_SHORT, true, cellStride, VertexFormat.CELL_OFF_UV);
            glEnableVertexAttribArray(2);
            // One packed byte read as an integer: low nibble block light, high nibble sky light.
            glVertexAttribIPointer(2, 1, GL_UNSIGNED_BYTE, cellStride, VertexFormat.CELL_OFF_LIGHT);
            glEnableVertexAttribArray(3);
            // RGB only; GLSL supplies aColor.a = 1.0 for a 3-component attribute.
            glVertexAttribPointer(3, 3, GL_UNSIGNED_BYTE, true, cellStride, VertexFormat.CELL_OFF_COLOR);
        } else if (layout == VertexFormat.LAYOUT_WORLD) {
            int stride = VertexFormat.STRIDE;
            glEnableVertexAttribArray(0);
            glVertexAttribIPointer(0, 3, GL_INT, stride, VertexFormat.OFF_POS);
            glEnableVertexAttribArray(1);
            glVertexAttribPointer(1, 2, GL_UNSIGNED_SHORT, true, stride, VertexFormat.OFF_UV);
            glEnableVertexAttribArray(2);
            // One packed byte read as an integer: low nibble block light, high nibble sky light.
            glVertexAttribIPointer(2, 1, GL_UNSIGNED_BYTE, stride, VertexFormat.OFF_LIGHT);
            glEnableVertexAttribArray(3);
            // RGB only; GLSL supplies aColor.a = 1.0 for a 3-component attribute.
            glVertexAttribPointer(3, 3, GL_UNSIGNED_BYTE, true, stride, VertexFormat.OFF_COLOR);
        }
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    private void growVertex(long newCapacity) {
        int newVbo = glGenBuffers();
        glBindBuffer(GL_ARRAY_BUFFER, newVbo);
        glBufferData(GL_ARRAY_BUFFER, newCapacity, GL_DYNAMIC_DRAW);
        if (vbo != 0 && vertexEnd > 0) {
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, vbo);
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, newVbo);
            org.lwjgl.opengl.GL31C.glCopyBufferSubData(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER,
                    org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, vertexEnd);
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, 0);
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, 0);
        }
        if (vbo != 0) {
            glDeleteBuffers(vbo);
        }
        vbo = newVbo;
        vertexCapacity = newCapacity;
        setupVertexArray();
    }

    private void growIndex(long newCapacity) {
        int newEbo = glGenBuffers();
        glBindVertexArray(vao);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, newEbo);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, newCapacity, GL_DYNAMIC_DRAW);
        glBindVertexArray(0);
        if (ebo != 0 && indexEnd > 0) {
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, ebo);
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, newEbo);
            org.lwjgl.opengl.GL31C.glCopyBufferSubData(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER,
                    org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, indexEnd);
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, 0);
            org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, 0);
        }
        if (ebo != 0) {
            glDeleteBuffers(ebo);
        }
        ebo = newEbo;
        indexCapacity = newCapacity;
        setupVertexArray();
    }

    /** Packs live vertex slices towards offset 0 (same buffer size). */
    private void compactVertex() {
        List<MeshRange> ranges = new ArrayList<>();
        for (MeshRange range : active) {
            if (range.vertexBytes > 0 && range.vertexCount > 0) {
                ranges.add(range);
            }
        }
        ranges.sort(Comparator.comparingInt(r -> r.vertexOffset));
        int newVbo = glGenBuffers();
        glBindBuffer(GL_ARRAY_BUFFER, newVbo);
        glBufferData(GL_ARRAY_BUFFER, vertexCapacity, GL_DYNAMIC_DRAW);
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, vbo);
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, newVbo);
        long cursor = 0;
        for (MeshRange range : ranges) {
            long used = (long) range.vertexCount * stride;
            org.lwjgl.opengl.GL31C.glCopyBufferSubData(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER,
                    org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, range.vertexOffset, cursor, used);
            int oldBase = range.vertexOffset / stride;
            int newBase = (int) (cursor / stride);
            int delta = newBase - oldBase;
            range.vertexOffset = (int) cursor;
            range.vertexBytes = (int) used;
            if (delta != 0) {
                int[] seg = range.segments;
                for (int s = 0; s < range.segmentCount; s++) {
                    seg[s * 3 + 2] += delta;
                }
            }
            cursor += used;
        }
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, 0);
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, 0);
        glDeleteBuffers(vbo);
        vbo = newVbo;
        vertexEnd = cursor;
        vertexFreeBytes = 0;
        vertexFree.clear();
        setupVertexArray();
    }

    /** Packs live index slices towards offset 0 (same buffer size). */
    private void compactIndex() {
        List<MeshRange> ranges = new ArrayList<>();
        for (MeshRange range : active) {
            if (range.indexBytes > 0 && range.indexCount > 0) {
                ranges.add(range);
            }
        }
        ranges.sort(Comparator.comparingInt(r -> r.indexOffset));
        int newEbo = glGenBuffers();
        glBindVertexArray(vao);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, newEbo);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, indexCapacity, GL_DYNAMIC_DRAW);
        glBindVertexArray(0);
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, ebo);
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, newEbo);
        long cursor = 0;
        for (MeshRange range : ranges) {
            long used = (long) range.indexCount * indexStride;
            long oldOffset = range.indexOffset;
            org.lwjgl.opengl.GL31C.glCopyBufferSubData(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER,
                    org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, oldOffset, cursor, used);
            int delta = (int) (cursor - oldOffset);
            range.indexOffset = (int) cursor;
            range.indexBytes = (int) used;
            if (delta != 0) {
                int[] seg = range.segments;
                for (int s = 0; s < range.segmentCount; s++) {
                    seg[s * 3] += delta;
                }
            }
            cursor += used;
        }
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_READ_BUFFER, 0);
        org.lwjgl.opengl.GL31C.glBindBuffer(org.lwjgl.opengl.GL31C.GL_COPY_WRITE_BUFFER, 0);
        glDeleteBuffers(ebo);
        ebo = newEbo;
        indexEnd = cursor;
        indexFreeBytes = 0;
        indexFree.clear();
        setupVertexArray();
    }

    /** Destroys all GPU resources and resets the arena. */
    public void reset() {
        if (vao != 0) {
            glDeleteVertexArrays(vao);
            glDeleteBuffers(vbo);
            if (!sharedIndices) {
                glDeleteBuffers(ebo);
            }
        }
        vao = 0;
        vbo = 0;
        ebo = 0;
        vertexCapacity = 0;
        indexCapacity = 0;
        vertexEnd = 0;
        indexEnd = 0;
        vertexFreeBytes = 0;
        indexFreeBytes = 0;
        vertexFree.clear();
        indexFree.clear();
        active.clear();
    }
}

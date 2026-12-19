package dev.tessera.render.chunk;

import dev.tessera.render.gl.MeshArena;
import dev.tessera.render.gl.MeshRange;

import java.util.ArrayList;
import java.util.List;

/**
 * A 128&times;128&times;128-block cell (8&times;8&times;8 sections) owning one GPU arena
 * of 16-byte cell-local vertices for opaque and cutout geometry. Grouping sections by
 * cell lets opaque/cutout geometry use compact int16 positions while still drawing each
 * cell with a single multi-draw call; translucent geometry stays in the global arena to
 * preserve global back-to-front ordering.
 */
public final class MeshCell {
    public static final int SECTIONS_PER_CELL = 8;
    public static final int CELL_BLOCK_SIZE = SECTIONS_PER_CELL << 4; // 128
    public static final int CELL_CENTER_OFFSET = CELL_BLOCK_SIZE >> 1; // 64

    public final long key;
    public final int cellX;
    public final int cellY;
    public final int cellZ;
    public final int centerX;
    public final int centerY;
    public final int centerZ;

    public final MeshArena arena = new MeshArena(true, 256L * 1024, 64L * 1024);
    /** Scratch range list for one multi-draw pass (render thread only). */
    public final List<MeshRange> ranges = new ArrayList<>();

    public MeshCell(long key, int cellX, int cellY, int cellZ) {
        this.key = key;
        this.cellX = cellX;
        this.cellY = cellY;
        this.cellZ = cellZ;
        this.centerX = cellCenter(cellX);
        this.centerY = cellCenter(cellY);
        this.centerZ = cellCenter(cellZ);
    }

    public static int cellCoord(int sectionCoord) {
        return Math.floorDiv(sectionCoord, SECTIONS_PER_CELL);
    }

    public static int cellCenter(int cellCoord) {
        return (cellCoord << 7) + CELL_CENTER_OFFSET;
    }
}

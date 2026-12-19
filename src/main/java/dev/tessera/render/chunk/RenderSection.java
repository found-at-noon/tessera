package dev.tessera.render.chunk;

import dev.tessera.render.gl.MeshRange;
import dev.tessera.render.vertex.MeshBuffer;
import net.minecraft.util.math.Box;

/**
 * Render state for a single non-empty 16x16x16 section. Empty sections are not tracked;
 * scratch buffers are allocated lazily when a section is first meshed. GPU meshes live
 * as slices ({@link MeshRange}) of the renderer's shared {@code MeshArena}.
 */
public final class RenderSection {
    public final int sectionX;
    public final int sectionY;
    public final int sectionZ;
    public final Box bounds;
    public final int generation;

    /** Scratch buffers: owned by the worker while {@link #inFlight}, then by the upload drain. */
    public MeshBuffer scratch;
    public MeshBuffer scratchMipped;
    public MeshBuffer scratchCutout;
    /** Cutout geometry with one plane dropped from vegetation (far LOD); empty if none. */
    public MeshBuffer scratchCutoutLod;
    public MeshBuffer scratchTranslucent;
    /** Fluid (water) quads captured in cell-local layout. */
    public MeshBuffer scratchWater;
    /** Solid-only geometry (opaque textures, no discard in the fragment shader). */
    public MeshRange mesh;
    /** Cutout-mipped geometry (leaves etc., mipmapped with alpha cutoff 0.5). */
    public MeshRange meshMipped;
    public MeshRange meshCutout;
    /** Far-LOD cutout geometry; null when the section has no vegetation (LOD equals full). */
    public MeshRange meshCutoutLod;
    /** Non-water translucent geometry (glass, ice, tripwire, or mixed sections) in the world arena. */
    public MeshRange meshTranslucent;
    /** Water-only geometry in the cell arena (14-byte vertices, shared quad indices). */
    public MeshRange meshWater;
    /** Cell arena holding {@link #mesh}, {@link #meshMipped}, {@link #meshCutout} and {@link #meshWater}; null if none exist. */
    public MeshCell cell;

    public boolean dirty;
    /** True while this section is present in the renderer's dirty queue. */
    public boolean dirtyQueued;
    public boolean built;
    public boolean inFlight;
    /** Set when the chunk is unloaded or the world changes, so late results are dropped. */
    public boolean removed;

    /** Section-local centroids of the translucent quads (3 floats per quad), for sorting. */
    public float[] translucentCenters = new float[0];
    public int translucentQuadCount;
    public boolean translucentNeedsSort = true;
    public double translucentSortX;
    public double translucentSortY;
    public double translucentSortZ;

    public double distSq;

    public RenderSection(int sectionX, int sectionY, int sectionZ, int generation) {
        this.sectionX = sectionX;
        this.sectionY = sectionY;
        this.sectionZ = sectionZ;
        this.generation = generation;
        double x = sectionX << 4;
        double y = sectionY << 4;
        double z = sectionZ << 4;
        this.bounds = new Box(x, y, z, x + 16.0, y + 16.0, z + 16.0);
    }
}

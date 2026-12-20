package dev.tessera.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.tessera.TesseraClient;
import dev.tessera.config.TesseraConfig;
import dev.tessera.mixin.WorldRendererAccessor;
import dev.tessera.render.chunk.BuiltChunkAccess;
import dev.tessera.render.chunk.ChunkRegionCache;
import dev.tessera.render.chunk.MeshCell;
import dev.tessera.render.chunk.RenderSection;
import dev.tessera.render.chunk.SectionMesher;
import dev.tessera.render.chunk.SectionPos;
import dev.tessera.render.gl.MeshArena;
import dev.tessera.render.gl.MeshRange;
import dev.tessera.render.gl.ShaderProgram;
import dev.tessera.render.vertex.MeshBuffer;
import dev.tessera.render.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.render.chunk.ChunkBuilder;
import net.minecraft.client.render.chunk.ChunkRendererRegion;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;
import org.lwjgl.opengl.ARBTimerQuery;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the section graph and drives Tessera's terrain passes.
 *
 * <p>All methods are called from the render thread (section map, GL uploads, draws)
 * except {@link SectionMesher#build}, which runs on the worker pool.
 *
 * <p>Visibility culling (occlusion graph traversal + frustum) is delegated to vanilla's
 * {@code ChunkRenderingDataPreparer}: it runs asynchronously off-thread, is updated
 * incrementally, and reads the real per-section occlusion graphs that
 * {@code VanillaChunkBridge} supplies to vanilla's chunk data. Each frame we simply map
 * vanilla's visible {@code builtChunks} list to our sections.
 */
public final class TesseraRenderer {
    private static final TesseraRenderer INSTANCE = new TesseraRenderer();
    private static final AtomicInteger THREAD_IDS = new AtomicInteger();

    public static TesseraRenderer get() {
        return INSTANCE;
    }

    /** True when Tessera has taken over vanilla's chunk meshing and drawing. */
    public static boolean shouldOverrideVanilla() {
        TesseraConfig config = TesseraConfig.get();
        return config.enabled && config.replaceVanillaTerrain;
    }

    private final Long2ObjectMap<RenderSection> sections = new Long2ObjectOpenHashMap<>();
    /** Per-column region snapshots, built on the render thread and read by workers. */
    private final ChunkRegionCache regionCache = new ChunkRegionCache();
    /** Shared GPU arena for translucent meshes (20-byte world-fixed vertices). */
    private final MeshArena translucentArena = new MeshArena(false, 2L * 1024 * 1024, 512L * 1024);
    /** 128-block cells owning arenas of compact 16-byte vertices for opaque/cutout meshes. */
    private final Long2ObjectMap<MeshCell> cells = new Long2ObjectOpenHashMap<>();
    private final List<MeshCell> drawCells = new ArrayList<>();
    private final ConcurrentLinkedQueue<RenderSection> completed = new ConcurrentLinkedQueue<>();

    /** Sections waiting to be (re)meshed; avoids scanning every section each frame. */
    private final List<RenderSection> dirtySections = new ArrayList<>();
    private final List<RenderSection> candidates = new ArrayList<>();
    /** Our sections corresponding to vanilla's visible section list this frame. */
    private final List<RenderSection> frameCandidates = new ArrayList<>();
    private boolean framePrepared;
    private int lastBuiltSize = -1;
    private int lastVisibleListVersion = -1;
    private int lastFrameSectionVersion = -1;
    private boolean classificationDirty = true;
    private double lastClassifyX = Double.NaN;
    private double lastClassifyY = Double.NaN;
    private double lastClassifyZ = Double.NaN;
    private double lastClassifyDistSq = -1.0;
    private double lastClassifyCutoutDistSq = -1.0;
    private double lastClassifyLodDistSq = -1.0;
    private int cutoutCulledSections;
    private int visibleListVersion;
    private int sectionVersion;

    private final List<RenderSection> visibleOpaque = new ArrayList<>();
    private final List<RenderSection> visibleMipped = new ArrayList<>();
    private final List<RenderSection> visibleCutout = new ArrayList<>();
    private final List<RenderSection> visibleCutoutLod = new ArrayList<>();
    private final List<RenderSection> visibleTranslucent = new ArrayList<>();
    /** Water-only sections stored in the cell arenas (14-byte cell-local layout). */
    private final List<RenderSection> visibleWater = new ArrayList<>();
    /** Scratch list of ranges handed to the arena for one multi-draw call. */
    private final List<MeshRange> drawRanges = new ArrayList<>();

    /** Reusable scratch for translucent quad sorting (render thread only). */
    private long[] translucentSortKeys = new long[0];
    private int[] translucentSortIndices = new int[0];
    /** Reusable scratch for per-pass section distance sorting. */
    private long[] distanceKeys = new long[0];
    private RenderSection[] sortScratch = new RenderSection[0];
    /** Re-sort a section's translucent quads once the camera has moved this far (blocks). */
    private static final double TRANSLUCENT_RESORT_DISTANCE_SQ = 1.0;

    private final int threadCount = TesseraConfig.get().workerThreads > 0
            ? TesseraConfig.get().workerThreads
            : Math.max(2, Runtime.getRuntime().availableProcessors() - 2);

    private final ExecutorService workers = Executors.newFixedThreadPool(threadCount, r -> {
        Thread t = new Thread(r, "tessera-mesh-" + THREAD_IDS.getAndIncrement());
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private ShaderProgram shader;
    private ShaderProgram cellShader;
    private ShaderProgram solidShader;
    private int generation;
    /** Bumped whenever a section is added to {@link #sections}; invalidates negative caches. */
    private int sectionAddVersion;

    // Optional frame-time statistics (logFrameStats).
    private long statWindowStart;
    private long statFrames;
    private long statUploadNanos;
    private long statSubmitNanos;
    private long statCollectNanos;
    private long statOpaqueNanos;
    private long statTranslucentNanos;
    /** Submitted quads per pass in the current stats window (solid, mipped, cutout, translucent). */
    private final long[] statQuads = new long[4];
    private final Matrix4f mvpScratch = new Matrix4f();
    private final float[] matrixScratch = new float[16];

    // Optional per-pass GPU timers (ARB_timer_query timestamp counters, which do not
    // conflict with vanilla GlTimer's active GL_TIME_ELAPSED query), sampled 1 frame in 20.
    // Slots: 0 solid, 1 cutout-mipped, 2 cutout, 3 translucent; two query ids per slot.
    private final int[] gpuQueries = {-1, -1, -1, -1, -1, -1, -1, -1};
    private final boolean[] gpuQueryPending = new boolean[4];
    private final long[] gpuNanos = new long[4];
    private final int[] gpuSamples = new int[4];
    private boolean gpuTimersChecked;
    private boolean gpuTimersAvailable;
    private int gpuSampleCounter;
    private boolean gpuSamplingFrame;

    private TesseraRenderer() {
    }

    // ------------------------------------------------------------------
    // lifecycle / dirty tracking (render thread)
    // ------------------------------------------------------------------

    /**
     * Region snapshot provider for vanilla's block-entity/occlusion rebuild task, so it
     * shares Tessera's per-column LRU snapshots instead of building its own.
     */
    public ChunkRendererRegion getRegionForVanilla(net.minecraft.world.World world, net.minecraft.util.math.ChunkSectionPos pos) {
        return regionCache.getOrBuild(world, pos.getSectionX(), pos.getSectionY(), pos.getSectionZ());
    }

    /** Called after vanilla repopulates its visible built-chunk list. */
    public void onVisibleChunksChanged() {
        visibleListVersion++;
    }

    public void onChunkLoad(ClientWorld world, WorldChunk chunk) {
        ChunkPos chunkPos = chunk.getPos();
        // Neighbouring snapshots may have captured an empty chunk here before it loaded.
        regionCache.invalidateAround(chunkPos.x, chunkPos.z);
        // Sections in neighbouring chunks that were meshed before this chunk arrived saw
        // air here; remesh them so their border geometry (fluid corners, culled faces)
        // picks up the new chunk.
        markNeighbourColumnsDirty(world, chunk);
        ChunkSection[] sectionArray = chunk.getSectionArray();
        int bottom = world.getBottomSectionCoord();
        int gen = generation;
        for (int i = 0; i < sectionArray.length; i++) {
            ChunkSection chunkSection = sectionArray[i];
            if (chunkSection == null || chunkSection.isEmpty()) {
                continue;
            }
            int sectionY = bottom + i;
            RenderSection section = new RenderSection(chunkPos.x, sectionY, chunkPos.z, gen);
            RenderSection previous = sections.put(SectionPos.pack(chunkPos.x, sectionY, chunkPos.z), section);
            if (previous != null) {
                dispose(previous);
            }
            sectionAddVersion++;
            markDirty(section);
        }
    }

    public void onChunkUnload(ClientWorld world, WorldChunk chunk) {
        ChunkPos chunkPos = chunk.getPos();
        regionCache.invalidateAround(chunkPos.x, chunkPos.z);
        int bottom = world.getBottomSectionCoord();
        int top = world.getTopSectionCoord();
        for (int sectionY = bottom; sectionY < top; sectionY++) {
            RenderSection removed = sections.remove(SectionPos.pack(chunkPos.x, sectionY, chunkPos.z));
            if (removed != null) {
                dispose(removed);
            }
        }
        // Neighbouring sections may have been meshed against this chunk's blocks; remesh
        // them once it is gone.
        markNeighbourColumnsDirty(world, chunk);
    }

    /**
     * Marks built sections in the neighbouring chunk columns that can depend on the given
     * chunk dirty. A section's mesh reads blocks one step outside its chunk (fluid corner
     * heights, face culling, AO), so sections in the same or adjacent vertical section
     * layer as any non-empty section of the chunk need rebuilding when it loads/unloads.
     */
    private void markNeighbourColumnsDirty(ClientWorld world, WorldChunk chunk) {
        ChunkPos chunkPos = chunk.getPos();
        ChunkSection[] sectionArray = chunk.getSectionArray();
        int bottom = world.getBottomSectionCoord();
        int top = world.getTopSectionCoord();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int cx = chunkPos.x + dx;
                int cz = chunkPos.z + dz;
                for (int i = 0; i < sectionArray.length; i++) {
                    ChunkSection chunkSection = sectionArray[i];
                    if (chunkSection == null || chunkSection.isEmpty()) {
                        continue;
                    }
                    int sectionY = bottom + i;
                    for (int dy = -1; dy <= 1; dy++) {
                        int y = sectionY + dy;
                        if (y < bottom || y >= top) {
                            continue;
                        }
                        RenderSection section = sections.get(SectionPos.pack(cx, y, cz));
                        if (section == null || section.removed) {
                            continue;
                        }
                        // Sections that became empty have no geometry to rebuild.
                        if (section.built && section.mesh == null && section.meshMipped == null
                                && section.meshCutout == null && section.meshTranslucent == null
                                && section.meshWater == null) {

                            continue;
                        }
                        markDirty(section);
                    }
                }
            }
        }
    }

    public void onBlockChanged(int blockX, int blockY, int blockZ) {
        int sx = blockX >> 4, sy = blockY >> 4, sz = blockZ >> 4;
        // Snapshots of this chunk column and its neighbours all contain the changed block.
        regionCache.invalidateAround(sx, sz);
        // A block placed into a previously empty section needs that section tracked first.
        long key = SectionPos.pack(sx, sy, sz);
        RenderSection section = sections.get(key);
        if (section == null) {
            ClientWorld world = MinecraftClient.getInstance().world;
            if (world != null) {
                WorldChunk chunk = world.getChunk(sx, sz);
//? if >=1.21 {
                if (chunk != null && !chunk.isSectionEmpty(sy)) {
//?} else {
                /*if (chunk != null) {
                    int sectionIndex = chunk.sectionCoordToIndex(sy);
                    if (sectionIndex < 0 || sectionIndex >= chunk.getSectionArray().length
                            || chunk.getSection(sectionIndex).isEmpty()) {
                        chunk = null;
                    }
                }
                if (chunk != null) {
                    *///?}
                    section = new RenderSection(sx, sy, sz, generation);
                    sections.put(key, section);
                    sectionAddVersion++;
                    markDirty(section);
                }
            }
        } else {
            markDirty(section);
        }
        // The changed block can affect faces of all six neighbours.
        markDirty(sx + 1, sy, sz);
        markDirty(sx - 1, sy, sz);
        markDirty(sx, sy + 1, sz);
        markDirty(sx, sy - 1, sz);
        markDirty(sx, sy, sz + 1);
        markDirty(sx, sy, sz - 1);
    }

    private void markDirty(RenderSection section) {
        section.dirty = true;
        if (!section.dirtyQueued) {
            section.dirtyQueued = true;
            dirtySections.add(section);
        }
    }

    private void markDirty(int sx, int sy, int sz) {
        RenderSection section = sections.get(SectionPos.pack(sx, sy, sz));
        if (section != null) {
            markDirty(section);
        }
    }

    /** Called when the world or resource packs change. */
    public void reset() {
        for (RenderSection section : sections.values()) {
            dispose(section);
        }
        sections.clear();
        regionCache.clear();
        completed.clear();
        dirtySections.clear();
        candidates.clear();
        frameCandidates.clear();
        framePrepared = false;
        classificationDirty = true;
        cutoutCulledSections = 0;
        lastClassifyCutoutDistSq = -1.0;
        lastClassifyLodDistSq = -1.0;
        lastBuiltSize = -1;
        lastVisibleListVersion = -1;
        lastFrameSectionVersion = -1;
        sectionVersion++;
        visibleOpaque.clear();
        visibleMipped.clear();
        visibleCutout.clear();
        visibleCutoutLod.clear();
        visibleTranslucent.clear();
        visibleWater.clear();
        drawRanges.clear();
        drawCells.clear();
        for (MeshCell cell : cells.values()) {
            cell.arena.reset();
        }
        cells.clear();
        translucentArena.reset();
        statWindowStart = 0L;
        statFrames = 0;
        statUploadNanos = statSubmitNanos = statCollectNanos = statOpaqueNanos = statTranslucentNanos = 0L;
        statQuads[0] = statQuads[1] = statQuads[2] = statQuads[3] = 0L;
        resetGpuTimers();
        sectionAddVersion++;
        generation++;
    }

    private void resetGpuTimers() {
        for (int i = 0; i < gpuQueries.length; i++) {
            if (gpuQueries[i] != -1) {
                GL15C.glDeleteQueries(gpuQueries[i]);
                gpuQueries[i] = -1;
            }
        }
        for (int i = 0; i < 4; i++) {
            gpuQueryPending[i] = false;
            gpuNanos[i] = 0L;
            gpuSamples[i] = 0;
        }
        gpuSampleCounter = 0;
        gpuSamplingFrame = false;
    }

    private void ensureGpuQueries() {
        if (!gpuTimersChecked) {
            gpuTimersChecked = true;
            gpuTimersAvailable = GL.getCapabilities().GL_ARB_timer_query;
        }
        if (!gpuTimersAvailable || gpuQueries[0] != -1) {
            return;
        }
        for (int i = 0; i < gpuQueries.length; i++) {
            gpuQueries[i] = GL15C.glGenQueries();
            if (gpuQueries[i] == 0) {
                gpuTimersAvailable = false;
                return;
            }
        }
    }

    /** Called at the start of the opaque frame; samples GPU timers every 20th frame. */
    private void beginGpuSample() {
        gpuSamplingFrame = (++gpuSampleCounter % 20) == 0;
        if (!gpuSamplingFrame) {
            return;
        }
        ensureGpuQueries();
        if (!gpuTimersAvailable) {
            return;
        }
        for (int i = 0; i < 4; i++) {
            if (gpuQueryPending[i]) {
                long start = ARBTimerQuery.glGetQueryObjectui64(gpuQueries[i * 2], GL15C.GL_QUERY_RESULT);
                long end = ARBTimerQuery.glGetQueryObjectui64(gpuQueries[i * 2 + 1], GL15C.GL_QUERY_RESULT);
                if (end > start) {
                    gpuNanos[i] += end - start;
                }
                gpuSamples[i]++;
                gpuQueryPending[i] = false;
            }
        }
    }

    private void startGpuQuery(int slot) {
        if (!gpuSamplingFrame || !gpuTimersAvailable || gpuQueries[slot * 2] == -1) {
            return;
        }
        ARBTimerQuery.glQueryCounter(gpuQueries[slot * 2], ARBTimerQuery.GL_TIMESTAMP);
    }

    private void endGpuQuery(int slot) {
        if (!gpuSamplingFrame || !gpuTimersAvailable || gpuQueries[slot * 2 + 1] == -1) {
            return;
        }
        ARBTimerQuery.glQueryCounter(gpuQueries[slot * 2 + 1], ARBTimerQuery.GL_TIMESTAMP);
        gpuQueryPending[slot] = true;
    }

    public void reloadShaders() {
        if (shader != null) {
            shader.close();
            shader = null;
        }
        if (cellShader != null) {
            cellShader.close();
            cellShader = null;
        }
        if (solidShader != null) {
            solidShader.close();
            solidShader = null;
        }
    }

    private void dispose(RenderSection section) {
        section.removed = true;
        if (section.mesh != null) {
            section.cell.arena.free(section.mesh);
            section.mesh = null;
        }
        if (section.meshMipped != null) {
            section.cell.arena.free(section.meshMipped);
            section.meshMipped = null;
        }
        if (section.meshCutout != null) {
            section.cell.arena.free(section.meshCutout);
            section.meshCutout = null;
        }
        if (section.meshCutoutLod != null) {
            section.cell.arena.free(section.meshCutoutLod);
            section.meshCutoutLod = null;
        }
        if (section.meshTranslucent != null) {
            translucentArena.free(section.meshTranslucent);
            section.meshTranslucent = null;
        }
        if (section.meshWater != null) {
            section.cell.arena.free(section.meshWater);
            section.meshWater = null;
        }
        releaseCellIfEmpty(section);
        sectionVersion++;
    }

    private void releaseCellIfEmpty(RenderSection section) {
        MeshCell cell = section.cell;
        if (cell == null) {
            return;
        }
        if (section.mesh == null && section.meshMipped == null && section.meshCutout == null
                && section.meshWater == null) {
            section.cell = null;
            if (cell.arena.activeRangeCount() == 0) {
                cells.remove(cell.key);
                cell.arena.reset();
            }
        }
    }

    private MeshCell getOrCreateCell(RenderSection section) {
        int cx = MeshCell.cellCoord(section.sectionX);
        int cy = MeshCell.cellCoord(section.sectionY);
        int cz = MeshCell.cellCoord(section.sectionZ);
        long key = SectionPos.pack(cx, cy, cz);
        MeshCell cell = cells.get(key);
        if (cell == null) {
            cell = new MeshCell(key, cx, cy, cz);
            cells.put(key, cell);
        }
        return cell;
    }

    // ------------------------------------------------------------------
    // per-frame pipeline (render thread)
    // ------------------------------------------------------------------

    /**
     * Opaque pass (solid + cutout-mipped, then cutout), run at the solid layer's call
     * site so it lands before entities.
     *
     * @return true when Tessera actually owns the terrain pass this frame
     */
    public boolean render(double camX, double camY, double camZ,
                          Matrix4f projection, Matrix4f modelView) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientWorld world = client.world;
        if (world == null) {
            return false;
        }
        TesseraConfig cfg = TesseraConfig.get();
        if (!cfg.enabled) {
            return false;
        }

        if (shader == null) {
            shader = createShader("/assets/tessera/shaders/terrain.vert");
            if (shader == null) {
                return false;
            }
        }
        if (cellShader == null) {
            cellShader = createShader("/assets/tessera/shaders/terrain_cell.vert");
            if (cellShader == null) {
                return false;
            }
        }
        if (solidShader == null) {
            solidShader = createShader("/assets/tessera/shaders/terrain_cell.vert",
                    "/assets/tessera/shaders/terrain_solid.frag");
            if (solidShader == null) {
                return false;
            }
        }
        boolean stats = cfg.logFrameStats;
        if (stats) {
            beginGpuSample();
        } else {
            gpuSamplingFrame = false;
        }
        long t0 = stats ? System.nanoTime() : 0L;

        uploadCompleted();

        long t1 = stats ? System.nanoTime() : 0L;

        int camSX = MathHelper.floor(camX) >> 4;
        int camSY = MathHelper.floor(camY) >> 4;
        int camSZ = MathHelper.floor(camZ) >> 4;
        int buildRadius = buildRadius(cfg, client);
        double buildRadiusSq = (double) buildRadius * buildRadius;

        submitBuilds(world, client.getBlockRenderManager(), camSX, camSY, camSZ, buildRadiusSq, cfg);

        long t2 = stats ? System.nanoTime() : 0L;

        // Vanilla's visibility graph + frustum result for this frame; asynchronous and
        // incrementally maintained by ChunkRenderingDataPreparer. Both the visible-section
        // mapping and the pass classification are cached until something actually changes.
        prepareFrame(client, camX, camY, camZ, buildRadiusSq * 256.0);

        long t3 = stats ? System.nanoTime() : 0L;

        drawOpaque(client, camX, camY, camZ, projection, modelView);

        if (stats) {
            long t4 = System.nanoTime();
            statUploadNanos += t1 - t0;
            statSubmitNanos += t2 - t1;
            statCollectNanos += t3 - t2;
            statOpaqueNanos += t4 - t3;
            statFrames++;
        }
        return true;
    }

    /**
     * Translucent pass (water, glass, ice, tripwire), drawn at the translucent layer's
     * call site so it lands after entities and in the right framebuffer.
     */
    public void renderTranslucent(double camX, double camY, double camZ,
                                  Matrix4f projection, Matrix4f modelView) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientWorld world = client.world;
        if (world == null || !TesseraConfig.get().enabled) {
            return;
        }
        if (shader == null) {
            shader = createShader("/assets/tessera/shaders/terrain.vert");
            if (shader == null) {
                return;
            }
        }
        if (cellShader == null) {
            cellShader = createShader("/assets/tessera/shaders/terrain_cell.vert");
            if (cellShader == null) {
                return;
            }
        }
        TesseraConfig cfg = TesseraConfig.get();
        boolean stats = cfg.logFrameStats;
        long tStart = stats ? System.nanoTime() : 0L;

        uploadCompleted();
        int buildRadius = buildRadius(cfg, client);
        prepareFrame(client, camX, camY, camZ, (double) buildRadius * buildRadius * 256.0);

        if (!visibleTranslucent.isEmpty() || !visibleWater.isEmpty()) {
            GlStateManager._enableDepthTest();
            GlStateManager._depthMask(true);
            GlStateManager._enableCull();
            GlStateManager._enableBlend();
            GlStateManager._blendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA,
                    GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            startGpuQuery(3);

            // Non-water translucent geometry (glass, ice, tripwire, mixed sections): world
            // arena with per-quad far-to-near sorting.
            if (!visibleTranslucent.isEmpty() && bindPass(client, camX, camY, camZ, projection, modelView, shader, true, 0.0f)) {
                // Sort before submitting: re-sorting may reallocate a range's index slice.
                for (RenderSection section : visibleTranslucent) {
                    sortTranslucent(section, camX, camY, camZ);
                }
                fillRangesByDistance(visibleTranslucent);
                translucentArena.drawMulti(drawRanges, drawRanges.size());
                unbindPass();
            }

            // Water-only sections: 14-byte cell-local vertices in the cell arenas, shared
            // static quad indices, drawn far-to-near per cell with the cell shader.
            if (!visibleWater.isEmpty() && bindPass(client, camX, camY, camZ, projection, modelView, cellShader, true, 0.0f)) {
                drawWaterRanges(camX, camY, camZ);
                unbindPass();
            }
            endGpuQuery(3);
            GlStateManager._disableBlend();
        }
        if (stats) {
            statTranslucentNanos += System.nanoTime() - tStart;
        }
        maybeLogStats(cfg);
    }

    /**
     * Sorts a section's translucent quads back to front by centroid distance to the
     * camera and uploads the reordered index buffer. Only runs when the mesh was just
     * rebuilt or the camera has moved at least one block since the last sort.
     */
    private void sortTranslucent(RenderSection section, double camX, double camY, double camZ) {
        int quads = section.translucentQuadCount;
        MeshRange mesh = section.meshTranslucent;
        if (mesh == null || mesh.sharedIndices || quads <= 0) {
            return;
        }
        if (!section.translucentNeedsSort) {
            double dx = camX - section.translucentSortX;
            double dy = camY - section.translucentSortY;
            double dz = camZ - section.translucentSortZ;
            if (dx * dx + dy * dy + dz * dz < TRANSLUCENT_RESORT_DISTANCE_SQ) {
                return;
            }
        }
        section.translucentNeedsSort = false;
        section.translucentSortX = camX;
        section.translucentSortY = camY;
        section.translucentSortZ = camZ;

        if (translucentSortKeys.length < quads) {
            translucentSortKeys = new long[quads];
        }
        int indexCount = quads * 6;
        if (translucentSortIndices.length < indexCount) {
            translucentSortIndices = new int[indexCount];
        }

        long[] keys = translucentSortKeys;
        float[] centers = section.translucentCenters;
        double originX = (section.sectionX << 4) - camX;
        double originY = (section.sectionY << 4) - camY;
        double originZ = (section.sectionZ << 4) - camZ;
        for (int q = 0; q < quads; q++) {
            int ci = q * 3;
            double x = originX + centers[ci];
            double y = originY + centers[ci + 1];
            double z = originZ + centers[ci + 2];
            float d2 = (float) (x * x + y * y + z * z);
            // Non-negative float bits are monotonic, so sorting the packed longs sorts by
            // distance; the low 32 bits carry the quad index. Iterate in reverse for
            // far-to-near order.
            keys[q] = ((long) Float.floatToRawIntBits(d2) << 32) | (q & 0xFFFFFFFFL);
        }
        Arrays.sort(keys, 0, quads);

        int[] indices = translucentSortIndices;
        int w = 0;
        for (int k = quads - 1; k >= 0; k--) {
            int base = (int) keys[k] * 4;
            // Same fan triangulation as MeshBuffer: v0 v1 v2, v0 v2 v3.
            indices[w++] = base;
            indices[w++] = base + 1;
            indices[w++] = base + 2;
            indices[w++] = base;
            indices[w++] = base + 2;
            indices[w++] = base + 3;
        }
        translucentArena.uploadIndices(mesh, indices, indexCount);
    }
    private void submitBuilds(ClientWorld world, BlockRenderManager blockRenderManager,
                              int camSX, int camSY, int camSZ, double radiusSq, TesseraConfig cfg) {
        candidates.clear();
        if (dirtySections.isEmpty()) {
            return;
        }
        int size = dirtySections.size();
        for (int i = 0; i < size; ) {
            RenderSection section = dirtySections.get(i);
            if (section.removed || !section.dirty) {
                section.dirtyQueued = false;
                swapRemove(dirtySections, i);
                size--;
                continue;
            }
            if (section.inFlight) {
                i++;
                continue;
            }
            double dx = section.sectionX - camSX;
            double dy = section.sectionY - camSY;
            double dz = section.sectionZ - camSZ;
            double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > radiusSq) {
                i++;
                continue;
            }
            section.distSq = d2;
            candidates.add(section);
            i++;
        }
        if (candidates.isEmpty()) {
            return;
        }

        candidates.sort(Comparator.comparingDouble(s -> s.distSq));
        int budget = Math.max(1, cfg.maxSectionBuildsPerFrame);
        int count = candidates.size();
        int submitted = 0;
        for (int c = 0; c < count && submitted < budget; c++) {
            RenderSection section = candidates.get(c);
            section.dirty = false;
            section.dirtyQueued = false;
            section.inFlight = true;
            dirtySections.remove(section);
            submitted++;

            // Build or fetch the per-column snapshot here on the render thread; workers
            // only ever read the immutable snapshot handed to them.
            ChunkRendererRegion region = regionCache.getOrBuild(world,
                    section.sectionX, section.sectionY, section.sectionZ);

            if (cfg.threadedMeshing) {
                workers.execute(() -> runBuild(section, region, blockRenderManager));
            } else {
                runBuild(section, region, blockRenderManager);
                uploadCompleted();
            }
        }
        candidates.clear();
    }

    private static <T> void swapRemove(List<T> list, int index) {
        int last = list.size() - 1;
        if (index != last) {
            list.set(index, list.get(last));
        }
        list.remove(last);
    }

    private void runBuild(RenderSection section, ChunkRendererRegion region,
                          BlockRenderManager blockRenderManager) {
        try {
            SectionMesher.build(section, region, blockRenderManager);
        } catch (Throwable t) {
            TesseraClient.LOG.error("Tessera mesh build failed for section {}, {}, {}",
                    section.sectionX, section.sectionY, section.sectionZ, t);
        } finally {
            completed.add(section);
        }
    }

    private void uploadCompleted() {
        RenderSection section;
        while ((section = completed.poll()) != null) {
            section.inFlight = false;
            if (section.removed || section.generation != generation) {
                continue;
            }
            if (section.scratch != null) {
                MeshCell cell = getOrCreateCell(section);
                section.mesh = uploadPass(cell.arena, section.scratch, section.mesh);
                section.meshMipped = uploadPass(cell.arena, section.scratchMipped, section.meshMipped);
                section.meshCutout = uploadPass(cell.arena, section.scratchCutout, section.meshCutout);
                section.meshCutoutLod = uploadPass(cell.arena, section.scratchCutoutLod, section.meshCutoutLod);

                boolean hasBlockTranslucent = section.scratchTranslucent != null
                        && section.scratchTranslucent.indexCount() > 0;
                boolean hasWater = section.scratchWater != null && section.scratchWater.indexCount() > 0;
                if (hasBlockTranslucent && hasWater) {
                    // Mixed section (water + glass/ice/tripwire): fold the cell-layout water
                    // quads into the world-layout translucent buffer so everything is sorted
                    // together far-to-near as before.
                    section.scratchTranslucent.appendCellVerticesToWorld(section.scratchWater);
                }
                section.meshTranslucent = uploadPass(translucentArena, section.scratchTranslucent, section.meshTranslucent);
                if (!hasBlockTranslucent && hasWater) {
                    // Water-only section: cell-local 14-byte vertices + shared static indices.
                    section.meshWater = uploadPass(cell.arena, section.scratchWater, section.meshWater);
                } else if (section.meshWater != null) {
                    cell.arena.free(section.meshWater);
                    section.meshWater = null;
                }
                section.cell = cell;
                releaseCellIfEmpty(section);

                if (hasBlockTranslucent) {
                    // Keep the quad centroids for camera-relative re-sorting on the render thread;
                    // the worker may reuse the scratch buffer on the next rebuild.
                    section.translucentCenters = section.scratchTranslucent.quadCenters();
                    section.translucentQuadCount = section.scratchTranslucent.quadCount();
                    section.translucentNeedsSort = true;
                } else {
                    section.translucentQuadCount = 0;
                    section.translucentNeedsSort = false;
                }
            }
            section.built = true;
            sectionVersion++;
        }
    }

    /**
     * Uploads a scratch buffer into its arena slice. Empty buffers release the range;
     * ranges are created lazily on first geometry.
     */
    private static MeshRange uploadPass(MeshArena arena, MeshBuffer scratch, MeshRange range) {
        return uploadPass(arena, scratch, range, false);
    }

    private static MeshRange uploadPass(MeshArena arena, MeshBuffer scratch, MeshRange range,
                                        boolean sharedIndices) {
        if (scratch == null) {
            return range;
        }
        if (scratch.indexCount() == 0) {
            if (range != null) {
                arena.free(range);
            }
            return null;
        }
        if (range == null) {
            range = new MeshRange();
        }
        if (sharedIndices) {
            arena.uploadShared(scratch, range);
        } else {
            arena.upload(scratch, range);
        }
        return range;
    }

    /**
     * Refreshes the vanilla-visible section mapping and the per-pass classification only
     * when the visible list, section set or camera position/max distance actually changed.
     */
    private void prepareFrame(MinecraftClient client, double camX, double camY, double camZ,
                              double maxDistSq) {
        ObjectArrayList<ChunkBuilder.BuiltChunk> built = visibleBuiltChunks(client.worldRenderer);
        int builtSize = built.size();
        if (!framePrepared
                || builtSize != lastBuiltSize
                || visibleListVersion != lastVisibleListVersion
                || sectionVersion != lastFrameSectionVersion) {
            collectFrameCandidates(built);
            lastBuiltSize = builtSize;
            lastVisibleListVersion = visibleListVersion;
            lastFrameSectionVersion = sectionVersion;
            framePrepared = true;
            classificationDirty = true;
        }
        int cutoutDistance = TesseraConfig.get().cutoutDistance;
        double cutoutDistSq = cutoutDistance > 0 ? (double) cutoutDistance * cutoutDistance : Double.MAX_VALUE;
        int lodDistance = TesseraConfig.get().cutoutLodDistance;
        double lodDistSq = lodDistance > 0 ? (double) lodDistance * lodDistance : Double.MAX_VALUE;
        if (classificationDirty
                || camX != lastClassifyX || camY != lastClassifyY || camZ != lastClassifyZ
                || maxDistSq != lastClassifyDistSq || cutoutDistSq != lastClassifyCutoutDistSq
                || lodDistSq != lastClassifyLodDistSq) {
            classifyVisible(camX, camY, camZ, maxDistSq, cutoutDistSq, lodDistSq);
            lastClassifyX = camX;
            lastClassifyY = camY;
            lastClassifyZ = camZ;
            lastClassifyDistSq = maxDistSq;
            lastClassifyCutoutDistSq = cutoutDistSq;
            lastClassifyLodDistSq = lodDistSq;
            classificationDirty = false;
        }
    }

    /** Scratch list of visible built chunks for 1.20.1, where vanilla wraps them in ChunkInfo. */
    private final ObjectArrayList<ChunkBuilder.BuiltChunk> builtChunksScratch = new ObjectArrayList<>();

    /** Returns vanilla's current visible built-chunk list for this renderer version. */
    public ObjectArrayList<ChunkBuilder.BuiltChunk> visibleBuiltChunks(WorldRenderer worldRenderer) {
//? if >=1.20.4 {
        return ((WorldRendererAccessor) worldRenderer).tessera$getBuiltChunks();
//?} else {
        /*ObjectArrayList<?> infos = ((WorldRendererAccessor) worldRenderer).tessera$getVisibleChunkInfos();
        builtChunksScratch.clear();
        for (int i = 0, n = infos.size(); i < n; i++) {
            builtChunksScratch.add(((dev.tessera.mixin.ChunkInfoAccessor) infos.get(i)).tessera$getChunk());
        }
        return builtChunksScratch;
        *///?}
    }

    private void collectFrameCandidates(ObjectArrayList<ChunkBuilder.BuiltChunk> built) {
        frameCandidates.clear();
        int gen = generation;
        int addVersion = sectionAddVersion;
        for (int i = 0, n = built.size(); i < n; i++) {
            ChunkBuilder.BuiltChunk builtChunk = built.get(i);
            BlockPos origin = builtChunk.getOrigin();
            long key = SectionPos.pack(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
            BuiltChunkAccess cache = (BuiltChunkAccess) builtChunk;
            RenderSection section;
            if (cache.tessera$getOriginKey() == key) {
                RenderSection cached = cache.tessera$getSection();
                if (cached != null && !cached.removed && cached.generation == gen) {
                    section = cached;
                } else if (cached == null && cache.tessera$getAddVersion() == addVersion) {
                    // Known absent, and no section has been added since this was cached.
                    continue;
                } else {
                    section = sections.get(key);
                    cache.tessera$setCached(key, section, addVersion);
                }
            } else {
                section = sections.get(key);
                cache.tessera$setCached(key, section, addVersion);
            }
            if (section != null && section.built) {
                frameCandidates.add(section);
            }
        }
    }

    private void drawOpaque(MinecraftClient client, double camX, double camY, double camZ,
                            Matrix4f projection, Matrix4f modelView) {
        if (visibleOpaque.isEmpty() && visibleMipped.isEmpty() && visibleCutout.isEmpty()
                && visibleCutoutLod.isEmpty()) {
            return;
        }
        GlStateManager._enableDepthTest();
        GlStateManager._depthMask(true);
        GlStateManager._enableCull();
        GlStateManager._disableBlend();

        // Solid-only geometry: mipmapped atlas, fully opaque textures, no alpha test.
        // Front to back so early-Z/Hi-Z can reject hidden fragments before shading.
        if (!visibleOpaque.isEmpty() && bindPass(client, camX, camY, camZ, projection, modelView, solidShader, true, 0.0f)) {
            startGpuQuery(0);
            drawCellRanges(visibleOpaque, camX, camY, camZ, MeshPass.OPAQUE, solidShader);
            endGpuQuery(0);
            unbindPass();
        }

        // Cutout-mipped (leaves and other alpha-tested mipmapped blocks): mipmapped
        // atlas, alpha cutoff 0.5. A lower cutoff lets dark trilinear fringe texels from
        // the mipmap bleeding pass through, which shows up as black seams at range.
        if (!visibleMipped.isEmpty() && bindPass(client, camX, camY, camZ, projection, modelView, cellShader, true, 0.5f)) {
            startGpuQuery(1);
            drawCellRanges(visibleMipped, camX, camY, camZ, MeshPass.MIPPED, cellShader);
            endGpuQuery(1);
            unbindPass();
        }

        // Cutout (grass tufts, flowers, saplings, torches): non-mipmapped atlas, cutoff 0.1.
        if ((!visibleCutout.isEmpty() || !visibleCutoutLod.isEmpty())
                && bindPass(client, camX, camY, camZ, projection, modelView, cellShader, false, 0.1f)) {
            startGpuQuery(2);
            drawCellRanges(visibleCutout, camX, camY, camZ, MeshPass.CUTOUT, cellShader);
            drawCellRanges(visibleCutoutLod, camX, camY, camZ, MeshPass.CUTOUT_LOD, cellShader);
            endGpuQuery(2);
            unbindPass();
        }
    }

    private enum MeshPass {
        OPAQUE, MIPPED, CUTOUT, TRANSLUCENT, CUTOUT_LOD
    }

    /**
     * Classifies this frame's vanilla-visible sections into the solid, cutout-mipped,
     * cutout and translucent lists in a single pass (with one distance computation per
     * section), then sorts each list nearest-first. Sorting happens here rather than per
     * frame in the draw path: the result is cached until the camera or visible set changes.
     */
    private void classifyVisible(double camX, double camY, double camZ, double maxDistSq,
                                 double cutoutDistSq, double lodDistSq) {
        visibleOpaque.clear();
        visibleMipped.clear();
        visibleCutout.clear();
        visibleCutoutLod.clear();
        visibleTranslucent.clear();
        visibleWater.clear();
        cutoutCulledSections = 0;
        Vec3d cameraPos = new Vec3d(camX, camY, camZ);
        for (int i = 0, n = frameCandidates.size(); i < n; i++) {
            RenderSection section = frameCandidates.get(i);
            boolean hasOpaque = section.mesh != null && !section.mesh.isEmpty();
            boolean hasMipped = section.meshMipped != null && !section.meshMipped.isEmpty();
            boolean hasCutout = section.meshCutout != null && !section.meshCutout.isEmpty();
            boolean hasTranslucent = section.meshTranslucent != null && !section.meshTranslucent.isEmpty();
            boolean hasWater = section.meshWater != null && !section.meshWater.isEmpty();
            if (!hasOpaque && !hasMipped && !hasCutout && !hasTranslucent && !hasWater) {
                continue;
            }
            double d2 = section.bounds.squaredMagnitude(cameraPos);
            if (d2 > maxDistSq) {
                continue;
            }
            section.distSq = d2;
            if (hasOpaque) {
                visibleOpaque.add(section);
            }
            if (hasMipped) {
                visibleMipped.add(section);
            }
            if (hasCutout) {
                // Cutout vegetation LOD: drop distant cutout-only geometry (seagrass,
                // kelp, grass, flowers...) beyond the configured radius.
                if (d2 > cutoutDistSq) {
                    cutoutCulledSections++;
                } else if (d2 > lodDistSq && section.meshCutoutLod != null) {
                    visibleCutoutLod.add(section);
                } else {
                    visibleCutout.add(section);
                }
            }
            if (hasTranslucent) {
                visibleTranslucent.add(section);
            }
            if (hasWater) {
                visibleWater.add(section);
            }
        }
        sortSectionsNearestFirst(visibleOpaque);
        sortSectionsNearestFirst(visibleMipped);
        sortSectionsNearestFirst(visibleCutout);
        sortSectionsNearestFirst(visibleCutoutLod);
        sortSectionsNearestFirst(visibleTranslucent);
        sortSectionsNearestFirst(visibleWater);
    }

    /**
     * Sorts the list in place by section distance ascending (nearest first), packing
     * float distance bits and the original index into primitive longs.
     */
    private void sortSectionsNearestFirst(List<RenderSection> list) {
        int n = list.size();
        if (n <= 1) {
            return;
        }
        if (distanceKeys.length < n) {
            distanceKeys = new long[n];
        }
        if (sortScratch.length < n) {
            sortScratch = new RenderSection[n];
        }
        long[] keys = distanceKeys;
        RenderSection[] snapshot = sortScratch;
        for (int i = 0; i < n; i++) {
            RenderSection section = list.get(i);
            snapshot[i] = section;
            float d2 = (float) section.distSq;
            keys[i] = ((long) Float.floatToRawIntBits(d2) << 32) | (i & 0xFFFFFFFFL);
        }
        Arrays.sort(keys, 0, n);
        for (int k = 0; k < n; k++) {
            list.set(k, snapshot[(int) keys[k]]);
        }
    }

    /**
     * Fills {@link #drawRanges} with the translucent mesh slices in far-to-near order
     * (the visible list is kept sorted nearest-first).
     */
    private void fillRangesByDistance(List<RenderSection> list) {
        drawRanges.clear();
        for (int i = list.size() - 1; i >= 0; i--) {
            MeshRange range = list.get(i).meshTranslucent;
            drawRanges.add(range);
            statQuads[3] += range.vertexCount / 4;
        }
    }

    /**
     * Groups the given pass's visible ranges by 128-block cell (in nearest-first cell
     * order) and issues one multi-draw call per cell using the cell-local shader. The
     * section list is already sorted nearest-first by {@link #classifyVisible}.
     */
    private void drawCellRanges(List<RenderSection> sections, double camX, double camY, double camZ,
                                MeshPass pass, ShaderProgram program) {
        int n = sections.size();
        if (n == 0) {
            return;
        }
        for (int k = 0; k < n; k++) {
            RenderSection section = sections.get(k);
            MeshRange range = switch (pass) {
                case OPAQUE -> section.mesh;
                case MIPPED -> section.meshMipped;
                case CUTOUT -> section.meshCutout;
                case TRANSLUCENT -> section.meshTranslucent;
                case CUTOUT_LOD -> section.meshCutoutLod;
            };
            MeshCell cell = section.cell;
            if (cell.ranges.isEmpty()) {
                drawCells.add(cell);
            }
            cell.ranges.add(range);
            statQuads[pass == MeshPass.CUTOUT_LOD ? MeshPass.CUTOUT.ordinal() : pass.ordinal()] += range.vertexCount / 4;
        }
        for (int c = 0, cn = drawCells.size(); c < cn; c++) {
            MeshCell cell = drawCells.get(c);
            // Must target the program bound for this pass (solidShader for solid geometry).
            program.setVec3("uCellOrigin",
                    (float) (cell.centerX - camX),
                    (float) (cell.centerY - camY),
                    (float) (cell.centerZ - camZ));
            cell.arena.drawMulti(cell.ranges, cell.ranges.size());
            cell.ranges.clear();
        }
        drawCells.clear();
    }

    /**
     * Groups water-only sections by 128-block cell and issues one multi-draw per cell in
     * far-to-near order using the cell-local shader and shared static quad indices.
     */
    private void drawWaterRanges(double camX, double camY, double camZ) {
        int n = visibleWater.size();
        if (n == 0) {
            return;
        }
        for (int k = n - 1; k >= 0; k--) {
            RenderSection section = visibleWater.get(k);
            MeshRange range = section.meshWater;
            MeshCell cell = section.cell;
            if (cell.ranges.isEmpty()) {
                drawCells.add(cell);
            }
            cell.ranges.add(range);
            statQuads[3] += range.vertexCount / 4;
        }
        for (int c = 0, cn = drawCells.size(); c < cn; c++) {
            MeshCell cell = drawCells.get(c);
            cellShader.setVec3("uCellOrigin",
                    (float) (cell.centerX - camX),
                    (float) (cell.centerY - camY),
                    (float) (cell.centerZ - camZ));
            cell.arena.drawMulti(cell.ranges, cell.ranges.size());
            cell.ranges.clear();
        }
        drawCells.clear();
    }

    private static int buildRadius(TesseraConfig cfg, MinecraftClient client) {
        int viewDistance = client.options.getClampedViewDistance();
        if (cfg.sectionBuildDistance <= 0) {
            return Math.max(1, viewDistance);
        }
        return Math.max(1, Math.min(cfg.sectionBuildDistance, Math.max(viewDistance, 2)));
    }

    private void maybeLogStats(TesseraConfig cfg) {
        if (!cfg.logFrameStats) {
            statWindowStart = 0L;
            statFrames = 0;
            statUploadNanos = statSubmitNanos = statCollectNanos = statOpaqueNanos = statTranslucentNanos = 0L;
            return;
        }
        long now = System.nanoTime();
        if (statWindowStart == 0L) {
            statWindowStart = now;
            return;
        }
        long elapsed = now - statWindowStart;
        if (elapsed < 5_000_000_000L || statFrames == 0) {
            return;
        }
        double frames = statFrames;
        String gpuStats = "";
        if (gpuSamples[0] + gpuSamples[1] + gpuSamples[2] + gpuSamples[3] > 0) {
            gpuStats = String.format(Locale.ROOT,
                    " | gpu solid %.2f ms, mipped %.2f ms, cutout %.2f ms, translucent %.2f ms",
                    gpuSamples[0] > 0 ? gpuNanos[0] / (double) gpuSamples[0] / 1e6 : 0.0,
                    gpuSamples[1] > 0 ? gpuNanos[1] / (double) gpuSamples[1] / 1e6 : 0.0,
                    gpuSamples[2] > 0 ? gpuNanos[2] / (double) gpuSamples[2] / 1e6 : 0.0,
                    gpuSamples[3] > 0 ? gpuNanos[3] / (double) gpuSamples[3] / 1e6 : 0.0);
        }
        String quadStats = String.format(Locale.ROOT,
                " | quads/frame solid %d, mipped %d, cutout %d (culled %d sections), translucent %d",
                (long) (statQuads[0] / frames), (long) (statQuads[1] / frames),
                (long) (statQuads[2] / frames), cutoutCulledSections, (long) (statQuads[3] / frames));
        TesseraClient.LOG.info(String.format(Locale.ROOT,
                "Tessera stats: %.1f fps | upload %.2f ms, submit %.2f ms, collect %.2f ms, opaque %.2f ms, translucent %.2f ms%s%s | %d visible sections, %d tracked, %d region snapshots, %d cells | arena %.1f/%.1f MB vram, %.1f/%.1f MB ibo, %d live meshes",
                frames * 1e9 / elapsed,
                statUploadNanos / frames / 1e6,
                statSubmitNanos / frames / 1e6,
                statCollectNanos / frames / 1e6,
                statOpaqueNanos / frames / 1e6,
                statTranslucentNanos / frames / 1e6,
                gpuStats, quadStats,
                frameCandidates.size(),
                sections.size(), regionCache.size(), cells.size(),
                totalVertexUsedBytes() / 1048576.0, totalVertexCapacityBytes() / 1048576.0,
                totalIndexUsedBytes() / 1048576.0, totalIndexCapacityBytes() / 1048576.0,
                totalActiveRanges()));
        statWindowStart = now;
        statFrames = 0;
        statUploadNanos = statSubmitNanos = statCollectNanos = statOpaqueNanos = statTranslucentNanos = 0L;
        statQuads[0] = statQuads[1] = statQuads[2] = statQuads[3] = 0L;
        for (int i = 0; i < 4; i++) {
            gpuNanos[i] = 0L;
            gpuSamples[i] = 0;
        }
    }

    private long totalVertexUsedBytes() {
        long sum = translucentArena.vertexUsedBytes();
        for (MeshCell cell : cells.values()) {
            sum += cell.arena.vertexUsedBytes();
        }
        return sum;
    }

    private long totalVertexCapacityBytes() {
        long sum = translucentArena.vertexCapacityBytes();
        for (MeshCell cell : cells.values()) {
            sum += cell.arena.vertexCapacityBytes();
        }
        return sum;
    }

    private long totalIndexUsedBytes() {
        long sum = translucentArena.indexUsedBytes();
        for (MeshCell cell : cells.values()) {
            sum += cell.arena.indexUsedBytes();
        }
        return sum;
    }

    private long totalIndexCapacityBytes() {
        long sum = translucentArena.indexCapacityBytes();
        for (MeshCell cell : cells.values()) {
            sum += cell.arena.indexCapacityBytes();
        }
        return sum;
    }

    private int totalActiveRanges() {
        int sum = translucentArena.activeRangeCount();
        for (MeshCell cell : cells.values()) {
            sum += cell.arena.activeRangeCount();
        }
        return sum;
    }

    /**
     * Binds a shader, shared uniforms and textures for one pass.
     *
     * @param program      terrain shader (world-fixed translucent) or cell shader (opaque/cutout)
     * @param mipmap       sample the atlas with mipmaps (solid/cutout_mipped/translucent)
     *                     or only level 0 (cutout)
     * @param alphaCutoff  fragment alpha below this is discarded; 0 disables the discard
     */
    private boolean bindPass(MinecraftClient client, double camX, double camY, double camZ,
                             Matrix4f projection, Matrix4f modelView, ShaderProgram program,
                             boolean mipmap, float alphaCutoff) {
        SpriteAtlasTexture atlas = client.getBakedModelManager().getAtlas(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
        int atlasId = atlas.getGlId();
        if (atlasId <= 0) {
            return false;
        }
        program.use();
        program.setInt("uAtlas", 0);
        program.setInt("uLightmap", 2);
        // Fold projection * modelView once on the CPU: one mat4 multiply per vertex.
        mvpScratch.set(projection).mul(modelView);
        mvpScratch.get(matrixScratch);
        program.setMat4("uMVP", matrixScratch);
        program.setFloat("uAlphaCutoff", alphaCutoff);

        // World-fixed shaders only: integer fixed-point camera anchor + fractional part.
        if (program == shader) {
            int fx = (int) Math.floor(camX * VertexFormat.POS_SCALE);
            int fy = (int) Math.floor(camY * VertexFormat.POS_SCALE);
            int fz = (int) Math.floor(camZ * VertexFormat.POS_SCALE);
            program.setVec3i("uCameraFixed", fx, fy, fz);
            program.setVec3("uCameraFrac",
                    (float) (camX - fx / (double) VertexFormat.POS_SCALE),
                    (float) (camY - fy / (double) VertexFormat.POS_SCALE),
                    (float) (camZ - fz / (double) VertexFormat.POS_SCALE));
        }

//? if >=1.21.4 {
        /*net.minecraft.client.render.Fog fog = RenderSystem.getShaderFog();
        program.setVec3("uFogColor", fog.red(), fog.green(), fog.blue());
        program.setFloat("uFogAlpha", fog.alpha());
        program.setFloat("uFogStart", fog.start());
        program.setFloat("uFogEnd", fog.end());
        program.setInt("uFogShape", fog.shape().getId());
*///?} else {
        float[] fogColor = RenderSystem.getShaderFogColor();
        program.setVec3("uFogColor", fogColor[0], fogColor[1], fogColor[2]);
        program.setFloat("uFogAlpha", fogColor.length > 3 ? fogColor[3] : 1.0f);
        program.setFloat("uFogStart", RenderSystem.getShaderFogStart());
        program.setFloat("uFogEnd", RenderSystem.getShaderFogEnd());
        program.setInt("uFogShape", RenderSystem.getShaderFogShape().getId());
        //?}

        // Bind the lightmap explicitly: the vertex shaders sample it per vertex (like
        // vanilla's terrain shaders), and the opaque pass runs before the solid layer's
        // own ENABLE_LIGHTMAP phase, and the translucent pass runs after entities.
//? if >=1.21.4 {
        /*// 1.21.4 records shader textures instead of binding them (ShaderProgram.bind does
        // the GL bind, which we bypass), and AbstractTexture.setFilter skips rebinding when
        // the filter is unchanged. Bind both textures ourselves so every pass is complete.
        GlStateManager._activeTexture(GL13C.GL_TEXTURE2);
        client.gameRenderer.getLightmapTextureManager().enable();
        GlStateManager._bindTexture(RenderSystem.getShaderTexture(2));
        // Match the atlas filtering of the vanilla layer this pass replaces: mipmapped
        // for solid/cutout_mipped/translucent, nearest-texel level 0 for cutout.
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
        atlas.setFilter(false, mipmap);
        GlStateManager._bindTexture(atlasId);
*///?} else {
        GlStateManager._activeTexture(GL13C.GL_TEXTURE2);
        client.gameRenderer.getLightmapTextureManager().enable();
        // Match the atlas filtering of the vanilla layer this pass replaces: mipmapped
        // for solid/cutout_mipped/translucent, nearest-texel level 0 for cutout.
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
        atlas.setFilter(false, mipmap);
        //?}
        return true;
    }

    private void unbindPass() {
        GlStateManager._glBindVertexArray(0);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
        GlStateManager._bindTexture(0);

        // We bound our program with raw glUseProgram, bypassing vanilla's ShaderProgram
        // static cache. unbind() resets both GL and that cache, so vanilla's next bind()
        // always re-binds instead of assuming its program is still active.
        net.minecraft.client.gl.ShaderProgram previous = RenderSystem.getShader();
        if (previous != null) {
            previous.unbind();
        } else {
            GlStateManager._glUseProgram(0);
        }
    }

    private static ShaderProgram createShader(String vertexPath) {
        return createShader(vertexPath, "/assets/tessera/shaders/terrain.frag");
    }

    private static ShaderProgram createShader(String vertexPath, String fragmentPath) {
        try {
            String vertex = readText(vertexPath);
            String fragment = readText(fragmentPath);
            return new ShaderProgram(vertex, fragment);
        } catch (Exception e) {
            TesseraClient.LOG.error("Failed to create Tessera terrain shader " + vertexPath, e);
            return null;
        }
    }

    private static String readText(String path) throws IOException {
        try (InputStream in = TesseraRenderer.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("Missing shader resource " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

package dev.tessera.render.chunk;

import net.minecraft.client.render.chunk.ChunkRendererRegion;
import net.minecraft.client.render.chunk.ChunkRendererRegionBuilder;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-column LRU cache of {@link ChunkRendererRegion} snapshots.
 *
 * <p>A region covers a 3&times;3 chunk area around one chunk column and copies the
 * block-state palettes of all sections in those chunks. Vanilla builds a fresh region
 * for every section rebuild; Tessera's mesher needs the same data for every section in
 * a column. One snapshot per column can serve both (Tessera's worker builds and vanilla's
 * block-entity/occlusion rebuild task) and is read concurrently once built.
 *
 * <p>Snapshots must only be created and invalidated on the render thread:
 * {@link ChunkRendererRegionBuilder#build} reads live chunks via {@code world.getChunk},
 * which is not safe from worker threads. The returned region itself is immutable and
 * may be handed to workers. Entries are kept in access-order and evicted oldest-first
 * beyond {@link #MAX_ENTRIES}; eviction only drops the cache's reference, so in-flight
 * workers keep their snapshot alive until they are done.
 */
public final class ChunkRegionCache {
    /** Maximum number of cached columns; keeps retained snapshot memory bounded. */
    private static final int MAX_ENTRIES = 512;

    private final LinkedHashMap<Long, ChunkRendererRegion> regions =
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, ChunkRendererRegion> eldest) {
                    return size() > MAX_ENTRIES;
                }
            };

    /**
     * Returns the cached snapshot for the column containing the given section, building
     * it on the calling (render) thread if needed.
     *
     * @return the snapshot, or {@code null} if the section is empty (or its chunk is
     *         not loaded), in which case there is nothing to mesh
     */
    @Nullable
    public ChunkRendererRegion getOrBuild(World world, int sectionX, int sectionY, int sectionZ) {
        long key = ChunkPos.toLong(sectionX, sectionZ);
        ChunkRendererRegion region = regions.get(key);
        if (region != null) {
            return region;
        }
//? if >=1.21 {
        region = new ChunkRendererRegionBuilder()
                .build(world, ChunkSectionPos.from(sectionX, sectionY, sectionZ));
//?} else {
        /*net.minecraft.util.math.BlockPos origin = new net.minecraft.util.math.BlockPos(
                sectionX << 4, sectionY << 4, sectionZ << 4);
        region = new ChunkRendererRegionBuilder()
                .build(world, origin.add(-1, -1, -1), origin.add(16, 16, 16), 1);
        *///?}
        if (region != null) {
            regions.put(key, region);
        }
        return region;
    }

    /**
     * Drops the snapshot of the changed column and its eight neighbours: a block change
     * in one chunk is visible in every snapshot whose 3&times;3 area includes it.
     */
    public void invalidateAround(int chunkX, int chunkZ) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                regions.remove(ChunkPos.toLong(chunkX + dx, chunkZ + dz));
            }
        }
    }

    public void clear() {
        regions.clear();
    }

    public int size() {
        return regions.size();
    }
}

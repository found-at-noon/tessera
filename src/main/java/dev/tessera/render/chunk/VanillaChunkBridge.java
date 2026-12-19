package dev.tessera.render.chunk;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.block.entity.BlockEntityRenderDispatcher;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.render.chunk.ChunkOcclusionDataBuilder;
import net.minecraft.client.render.chunk.ChunkRendererRegion;
import net.minecraft.client.render.chunk.SectionBuilder;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;

/**
 * Keeps vanilla's chunk-section bookkeeping alive while Tessera owns the meshing.
 *
 * <p>Vanilla's chunk renderer does two jobs in {@code SectionBuilder.build}: it meshes
 * the solid/cutout/translucent geometry into per-layer buffers, and it collects the
 * block entities of the section (split into culled and never-culled lists). Tessera
 * draws the geometry itself, but block entity rendering is still driven from vanilla's
 * {@code ChunkBuilder.ChunkData}. This replacement does only the block-entity part.
 */
public final class VanillaChunkBridge {
    private VanillaChunkBridge() {
    }

    /**
     * Drop-in replacement for {@code SectionBuilder.build} used from vanilla's rebuild
     * task. Produces no GL buffers; only block entity lists and visible occlusion data.
     */
    public static SectionBuilder.RenderData buildBlockEntityData(ChunkSectionPos sectionPos,
                                                                 ChunkRendererRegion region) {
        SectionBuilder.RenderData data = new SectionBuilder.RenderData();

        // Build the same occlusion graph vanilla's SectionBuilder would have produced, so
        // vanilla's visibility traversal can cull hidden sections (and their block entities)
        // instead of being told everything is visible.
        ChunkOcclusionDataBuilder occlusionBuilder = new ChunkOcclusionDataBuilder();

        BlockEntityRenderDispatcher dispatcher = MinecraftClient.getInstance().getBlockEntityRenderDispatcher();
        BlockPos.Mutable pos = new BlockPos.Mutable();
        int originX = sectionPos.getMinX();
        int originY = sectionPos.getMinY();
        int originZ = sectionPos.getMinZ();

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    pos.set(originX + x, originY + y, originZ + z);
                    BlockState state = region.getBlockState(pos);
                    if (state.isOpaqueFullCube(region, pos)) {
                        occlusionBuilder.markClosed(pos);
                    }
                    if (!state.hasBlockEntity()) {
                        continue;
                    }
                    BlockEntity blockEntity = region.getBlockEntity(pos);
                    if (blockEntity == null) {
                        continue;
                    }
                    BlockEntityRenderer<BlockEntity> renderer = dispatcher.get(blockEntity);
                    if (renderer == null) {
                        continue;
                    }
                    data.blockEntities.add(blockEntity);
                    if (renderer.rendersOutsideBoundingBox(blockEntity)) {
                        data.noCullingBlockEntities.add(blockEntity);
                    }
                }
            }
        }
        data.chunkOcclusionData = occlusionBuilder.build();
        return data;
    }
}

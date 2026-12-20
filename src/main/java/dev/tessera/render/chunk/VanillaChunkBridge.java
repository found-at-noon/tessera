package dev.tessera.render.chunk;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.block.entity.BlockEntityRenderDispatcher;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.render.chunk.ChunkOcclusionDataBuilder;
import net.minecraft.client.render.chunk.ChunkRendererRegion;
//? if >=1.21 {
import net.minecraft.client.render.chunk.SectionBuilder;
//?}
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.world.BlockView;

import java.util.List;

/**
 * Keeps vanilla's chunk-section bookkeeping alive while Tessera owns the meshing.
 *
 * <p>Vanilla's chunk renderer does two jobs when it rebuilds a section: it meshes
 * the solid/cutout/translucent geometry into per-layer buffers, and it collects the
 * block entities of the section (split into culled and never-culled lists). Tessera
 * draws the geometry itself, but block entity rendering is still driven from vanilla's
 * {@code ChunkBuilder.ChunkData}. This bridge does only the occlusion and block-entity
 * part.
 */
public final class VanillaChunkBridge {
    private VanillaChunkBridge() {
    }

    static boolean isOpaqueFullCube(BlockState state, BlockView view, BlockPos pos) {
//? if >=1.21.4 {
        /*return state.isOpaqueFullCube();
*///?} else {
        return state.isOpaqueFullCube(view, pos);
        //?}
    }

//? if >=1.21 {
    // Drop-in replacement for SectionBuilder.build used from vanilla's rebuild task.
    // Produces no GL buffers; only block entity lists and visible occlusion data.
    public static SectionBuilder.RenderData buildBlockEntityData(ChunkSectionPos sectionPos,
                                                                 ChunkRendererRegion region) {
        SectionBuilder.RenderData data = new SectionBuilder.RenderData();
        ChunkOcclusionDataBuilder occlusionBuilder = new ChunkOcclusionDataBuilder();
        populate(sectionPos, region, data.blockEntities, data.noCullingBlockEntities, occlusionBuilder);
        data.chunkOcclusionData = occlusionBuilder.build();
        return data;
    }
//?}

    /**
     * Builds the occlusion graph and culled/never-culled block entity lists for one
     * section. Shared by the 1.21+ SectionBuilder hook and the 1.20.x rebuild-task hook.
     * A null region (world not ready) leaves the occlusion graph open.
     */
    public static void populate(ChunkSectionPos sectionPos, ChunkRendererRegion region,
                                List<BlockEntity> blockEntities,
                                List<BlockEntity> noCullingBlockEntities,
                                ChunkOcclusionDataBuilder occlusionBuilder) {
        if (region == null) {
            return;
        }

        // Build the same occlusion graph vanilla would have produced, so vanilla's
        // visibility traversal can cull hidden sections (and their block entities)
        // instead of being told everything is visible.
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
                    if (isOpaqueFullCube(state, region, pos)) {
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
                    blockEntities.add(blockEntity);
                    if (renderer.rendersOutsideBoundingBox(blockEntity)) {
                        noCullingBlockEntities.add(blockEntity);
                    }
                }
            }
        }
    }
}

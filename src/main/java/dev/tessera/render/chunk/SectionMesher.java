package dev.tessera.render.chunk;

import dev.tessera.config.TesseraConfig;
import dev.tessera.render.vertex.MeshBuffer;
import java.util.Arrays;
import net.minecraft.block.Block;
import net.minecraft.block.BlockRenderType;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.block.BlockModelRenderer;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.render.chunk.ChunkRendererRegion;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.fluid.FluidState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;
import org.jetbrains.annotations.Nullable;

/**
 * Builds one section's meshes. Runs on a worker thread: all world reads go through a
 * {@link ChunkRendererRegion}, which holds copied palettes rather than live chunks.
 * The region is a per-column snapshot from {@link ChunkRegionCache}, built on the render
 * thread and shared by every section in that column.
 *
 * <p>Rather than reimplementing block model baking, we drive vanilla's model
 * renderer with a capturing consumer and convert its output to our vertex format.
 * Geometry is split into four buffers to match vanilla's layer state:
 * solid (opaque, mipmapped, no alpha test), cutout-mipped (mipmapped, alpha cutoff
 * 0.5), cutout (no mipmaps, alpha cutoff 0.1) and translucent/tripwire.
 */
public final class SectionMesher {
    private static final Direction[] DIRECTIONS = Direction.values();

    private SectionMesher() {
    }

    public static void build(RenderSection section, @Nullable ChunkRendererRegion region,
                             BlockRenderManager blockRenderManager) {
        int originX = section.sectionX << 4;
        int originY = section.sectionY << 4;
        int originZ = section.sectionZ << 4;

        if (section.scratch == null) {
            int cellCenterX = MeshCell.cellCenter(MeshCell.cellCoord(section.sectionX));
            int cellCenterY = MeshCell.cellCenter(MeshCell.cellCoord(section.sectionY));
            int cellCenterZ = MeshCell.cellCenter(MeshCell.cellCoord(section.sectionZ));
            section.scratch = MeshBuffer.cell(originX, originY, originZ,
                    cellCenterX, cellCenterY, cellCenterZ, 256);
            section.scratchMipped = MeshBuffer.cell(originX, originY, originZ,
                    cellCenterX, cellCenterY, cellCenterZ, 64);
            section.scratchCutout = MeshBuffer.cell(originX, originY, originZ,
                    cellCenterX, cellCenterY, cellCenterZ, 64);
            section.scratchCutoutLod = MeshBuffer.cell(originX, originY, originZ,
                    cellCenterX, cellCenterY, cellCenterZ, 64);
            section.scratchTranslucent = MeshBuffer.world(originX, originY, originZ, 64);
            section.scratchWater = MeshBuffer.cell(originX, originY, originZ,
                    cellCenterX, cellCenterY, cellCenterZ, 64);
        }
        MeshBuffer opaqueOut = section.scratch;
        opaqueOut.reset();
        MeshBuffer mippedOut = section.scratchMipped;
        mippedOut.reset();
        MeshBuffer cutoutOut = section.scratchCutout;
        cutoutOut.reset();
        MeshBuffer cutoutLodOut = section.scratchCutoutLod;
        cutoutLodOut.reset();
        boolean lodEnabled = TesseraConfig.get().cutoutLodDistance > 0;
        int[] vegetationRanges = new int[0];
        int vegetationRangeCount = 0;
        MeshBuffer translucentOut = section.scratchTranslucent;
        translucentOut.reset();
        MeshBuffer waterOut = section.scratchWater;
        waterOut.reset();

        if (region == null) {
            return;
        }

        CapturingVertexConsumer opaque = new CapturingVertexConsumer(opaqueOut);
        CapturingVertexConsumer mipped = new CapturingVertexConsumer(mippedOut);
        CapturingVertexConsumer cutout = new CapturingVertexConsumer(cutoutOut);
        CapturingVertexConsumer translucent = new CapturingVertexConsumer(translucentOut);
        CapturingVertexConsumer water = new CapturingVertexConsumer(waterOut);
        BlockPos.Mutable pos = new BlockPos.Mutable();
        BlockPos.Mutable neighbour = new BlockPos.Mutable();
        MatrixStack matrices = new MatrixStack();
        Random random = Random.create();

        BlockModelRenderer.enableBrightnessCache();
        try {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        pos.set(originX + x, originY + y, originZ + z);
                        BlockState state = region.getBlockState(pos);
                        if (state.isAir()) {
                            continue;
                        }

                        // Fast path for buried solid blocks: if the block is an opaque full
                        // cube with no fluid and all six neighbours are opaque full cubes,
                        // none of its faces can be visible. Skipping the model pipeline here
                        // avoids most of the work in underground sections.
                        if (VanillaChunkBridge.isOpaqueFullCube(state, region, pos)) {
                            if (state.getFluidState().isEmpty()
                                    && isFullyOccluded(region, pos, neighbour)) {
                                continue;
                            }
                        }

                        FluidState fluid = state.getFluidState();
                        if (!fluid.isEmpty()) {
                            // Fluid translucent layer = water, captured in cell-local layout.
                            CapturingVertexConsumer target = targetFor(RenderLayers.getFluidLayer(fluid), opaque, mipped, cutout, water);
                            if (target != null) {
                                blockRenderManager.renderFluid(pos, region, target, state, fluid);
                                target.flush();
                            }
                        }

                        if (state.getRenderType() == BlockRenderType.MODEL) {
                            CapturingVertexConsumer target = targetFor(RenderLayers.getBlockLayer(state), opaque, mipped, cutout, translucent);
                            if (target != null) {
                                boolean vegetation = lodEnabled && target == cutout && isVegetation(state);
                                int firstQuad = vegetation ? cutoutOut.quadCount() : 0;
                                matrices.push();
                                matrices.translate(x, y, z);
                                blockRenderManager.renderBlock(state, pos, region, matrices, target, true, random);
                                matrices.pop();
                                target.flush();
                                if (vegetation && cutoutOut.quadCount() > firstQuad) {
                                    if (vegetationRangeCount * 2 + 2 > vegetationRanges.length) {
                                        vegetationRanges = Arrays.copyOf(vegetationRanges, Math.max(16, vegetationRanges.length * 2));
                                    }
                                    vegetationRanges[vegetationRangeCount * 2] = firstQuad;
                                    vegetationRanges[vegetationRangeCount * 2 + 1] = cutoutOut.quadCount();
                                    vegetationRangeCount++;
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            BlockModelRenderer.disableBrightnessCache();
        }
        if (vegetationRangeCount > 0) {
            cutoutOut.copyVegetationLod(cutoutLodOut, vegetationRanges, vegetationRangeCount);
        }
    }

    private static boolean isVegetation(BlockState state) {
        Block block = state.getBlock();
        return block == Blocks.SEAGRASS || block == Blocks.TALL_SEAGRASS
                || block == Blocks.KELP || block == Blocks.KELP_PLANT
//? if >=1.20.3 {
                || block == Blocks.SHORT_GRASS || block == Blocks.TALL_GRASS
//?} else {
                /*|| block == Blocks.GRASS || block == Blocks.TALL_GRASS
                *///?}
                || block == Blocks.FERN || block == Blocks.LARGE_FERN;
    }

    private static boolean isFullyOccluded(ChunkRendererRegion region, BlockPos.Mutable pos,
                                           BlockPos.Mutable neighbour) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        for (Direction direction : DIRECTIONS) {
            neighbour.set(x + direction.getOffsetX(), y + direction.getOffsetY(), z + direction.getOffsetZ());
            if (!VanillaChunkBridge.isOpaqueFullCube(region.getBlockState(neighbour), region, neighbour)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Routes a vanilla render layer to the matching Tessera buffer, or {@code null} for
     * layers with no chunk geometry we need to draw.
     */
    private static CapturingVertexConsumer targetFor(RenderLayer layer,
                                                     CapturingVertexConsumer opaque,
                                                     CapturingVertexConsumer mipped,
                                                     CapturingVertexConsumer cutout,
                                                     CapturingVertexConsumer translucent) {
        // Solid geometry has no alpha test at all, so it gets its own buffer/pass and a
        // discard-free fragment shader (early-Z friendly).
        if (layer == RenderLayer.getSolid()) {
            return opaque;
        }
        if (layer == RenderLayer.getCutoutMipped()) {
            return mipped;
        }
        // Vanilla samples the cutout layer from the non-mipmapped atlas with alpha cutoff
        // 0.1; cutout_mipped uses mipmaps with cutoff 0.5. Mixing them darkens edges.
        if (layer == RenderLayer.getCutout()) {
            return cutout;
        }
        // Tripwire is a chunk block layer with blending/culling rules close enough to
        // the translucent pass; there are no other block layers in chunk rendering.
        if (layer == RenderLayer.getTranslucent() || layer == RenderLayer.getTripwire()) {
            return translucent;
        }
        return null;
    }
}

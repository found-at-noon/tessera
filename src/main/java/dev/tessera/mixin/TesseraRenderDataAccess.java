//? if <1.21 {
/*package dev.tessera.mixin;

import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.render.chunk.ChunkOcclusionData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

// 1.20.x's ChunkBuilder.BuiltChunk.RebuildTask.RenderData is a private nested class.
// This accessor mixin is applied to it so Tessera's rebuild-task replacement can fill
// the occlusion graph and block-entity lists without reflecting on field names
// (which differ in the remapped production jar).
@Mixin(targets = "net.minecraft.client.render.chunk.ChunkBuilder$BuiltChunk$RebuildTask$RenderData")
public interface TesseraRenderDataAccess {
    @Accessor("blockEntities")
    List<BlockEntity> tessera$blockEntities();

    @Accessor("noCullingBlockEntities")
    List<BlockEntity> tessera$noCullingBlockEntities();

    @Accessor("chunkOcclusionData")
    void tessera$setChunkOcclusionData(ChunkOcclusionData data);
}
*///?}

package dev.tessera.mixin;

import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 1.20.1 keeps its visible chunks as {@code WorldRenderer.ChunkInfo} wrappers in
 * {@code chunkInfos}; this exposes the {@code BuiltChunk} each wrapper holds.
 */
@Mixin(targets = "net.minecraft.client.render.WorldRenderer$ChunkInfo")
public interface ChunkInfoAccessor {
    @Accessor("chunk")
    ChunkBuilder.BuiltChunk tessera$getChunk();
}

package dev.tessera.mixin;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.chunk.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes vanilla's per-frame visible section list (occlusion + frustum culled, updated
 * asynchronously by Vanilla's {@code ChunkRenderingDataPreparer} using the occlusion
 * graphs Tessera feeds through {@code VanillaChunkBridge}).
 */
@Mixin(WorldRenderer.class)
public interface WorldRendererAccessor {
    @Accessor("builtChunks")
    ObjectArrayList<ChunkBuilder.BuiltChunk> tessera$getBuiltChunks();
}

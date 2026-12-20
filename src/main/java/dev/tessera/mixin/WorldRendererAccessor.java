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
    // 1.20.4's Yarn mappings leave the rebuilt-chunk list field unnamed (the same list
    // 1.21+ calls builtChunks).
//? if >=1.21 {
    @Accessor("builtChunks")
//?} else if >=1.20.4 {
    /*@Accessor("field_45616")
*///?} else {
    /*// 1.20.1 stores its visible chunks as ChunkInfo wrappers in chunkInfos. The generic
    // type is widened to ObjectArrayList so the accessor descriptor matches the field;
    // this method is never called on 1.20.1 (see WorldRendererMixin#updateChunks).
    @Accessor("chunkInfos")
    *///?}
    ObjectArrayList<ChunkBuilder.BuiltChunk> tessera$getBuiltChunks();
}

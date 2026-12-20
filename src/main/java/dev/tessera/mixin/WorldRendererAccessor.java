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
    ObjectArrayList<ChunkBuilder.BuiltChunk> tessera$getBuiltChunks();
//?} else if >=1.20.4 {
    /*@Accessor("field_45616")
    ObjectArrayList<ChunkBuilder.BuiltChunk> tessera$getBuiltChunks();
*///?} else {
    /*// 1.20.1 stores its visible chunks as ChunkInfo wrappers in chunkInfos; unwrap them
    // through ChunkInfoAccessor (see TesseraRenderer#visibleBuiltChunks).
    @Accessor("chunkInfos")
    ObjectArrayList<?> tessera$getVisibleChunkInfos();
    *///?}
}

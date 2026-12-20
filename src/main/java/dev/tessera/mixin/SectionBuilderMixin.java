//? if >=1.21 {
package dev.tessera.mixin;

import com.mojang.blaze3d.systems.VertexSorter;
import dev.tessera.render.TesseraRenderer;
import dev.tessera.render.chunk.VanillaChunkBridge;
import net.minecraft.client.render.chunk.BlockBufferAllocatorStorage;
import net.minecraft.client.render.chunk.ChunkRendererRegion;
import net.minecraft.client.render.chunk.SectionBuilder;
import net.minecraft.util.math.ChunkSectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionBuilder.class)
public abstract class SectionBuilderMixin {
    // While Tessera owns terrain, vanilla's chunk rebuild tasks skip their meshing
    // entirely (no vertex buffers, no model pass) and only rebuild the block-entity
    // lists that vanilla still renders.
    @Inject(method = "build", at = @At("HEAD"), cancellable = true)
    private void tessera$build(ChunkSectionPos sectionPos, ChunkRendererRegion renderRegion,
                               VertexSorter vertexSorter, BlockBufferAllocatorStorage allocatorStorage,
                               CallbackInfoReturnable<SectionBuilder.RenderData> cir) {
        if (TesseraRenderer.shouldOverrideVanilla()) {
            cir.setReturnValue(VanillaChunkBridge.buildBlockEntityData(sectionPos, renderRegion));
        }
    }
}
//?}

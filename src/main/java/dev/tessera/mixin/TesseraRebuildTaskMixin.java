//? if <1.21 {
/*package dev.tessera.mixin;

import dev.tessera.render.TesseraRenderer;
import dev.tessera.render.chunk.VanillaChunkBridge;
import net.minecraft.client.render.chunk.BlockBufferBuilderStorage;
import net.minecraft.client.render.chunk.ChunkBuilder;
import net.minecraft.client.render.chunk.ChunkOcclusionDataBuilder;
import net.minecraft.client.render.chunk.ChunkRendererRegion;
import net.minecraft.util.math.ChunkSectionPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Constructor;

// 1.20.x builds section meshes directly inside RebuildTask.render; before 1.21
// there is no SectionBuilder to replace. While Tessera owns terrain, skip the
// model/fluid meshing there and only produce the occlusion graph and block-entity lists
// that vanilla still uses for visibility and block-entity rendering.
//
// RebuildTask and its RenderData class are private, so RenderData is constructed
// reflectively (only its no-arg constructor is needed; its class is the sole nested
// class of the task, so no obfuscated class names are hard-coded) and filled through
// TesseraRenderDataAccess, whose field names Mixin remaps for production jars.
@Mixin(targets = "net.minecraft.client.render.chunk.ChunkBuilder$BuiltChunk$RebuildTask")
public abstract class TesseraRebuildTaskMixin {
    @Shadow
    @Final
    ChunkBuilder.BuiltChunk field_20839;

    @Shadow
    protected ChunkRendererRegion region;

    @Unique
    private static volatile Constructor<?> tessera$renderDataCtor;

    @Unique
    private static Constructor<?> tessera$renderDataConstructor(Class<?> rebuildTaskClass) {
        Constructor<?> ctor = tessera$renderDataCtor;
        if (ctor != null) {
            return ctor;
        }
        synchronized (TesseraRebuildTaskMixin.class) {
            ctor = tessera$renderDataCtor;
            if (ctor == null) {
                Class<?> dataClass = null;
                for (Class<?> nested : rebuildTaskClass.getDeclaredClasses()) {
                    try {
                        nested.getDeclaredConstructor();
                        dataClass = nested;
                        break;
                    } catch (NoSuchMethodException ignored) {
                        // not the render-data class
                    }
                }
                if (dataClass == null) {
                    throw new IllegalStateException("Tessera: RenderData class not found on " + rebuildTaskClass);
                }
                try {
                    ctor = dataClass.getDeclaredConstructor();
                    ctor.setAccessible(true);
                } catch (NoSuchMethodException e) {
                    throw new IllegalStateException("Tessera: cannot access 1.20 rebuild data", e);
                }
                tessera$renderDataCtor = ctor;
            }
        }
        return ctor;
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void tessera$render(float x, float y, float z, BlockBufferBuilderStorage buffers,
                                CallbackInfoReturnable<Object> cir) {
        if (!TesseraRenderer.shouldOverrideVanilla()) {
            return;
        }
        ChunkRendererRegion current = this.region;
        this.region = null;
        Object data;
        try {
            data = tessera$renderDataConstructor(this.getClass()).newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Tessera: failed to create 1.20 section data", e);
        }
        TesseraRenderDataAccess access = (TesseraRenderDataAccess) data;
        ChunkOcclusionDataBuilder occlusion = new ChunkOcclusionDataBuilder();
        ChunkSectionPos sectionPos = ChunkSectionPos.from(field_20839.getOrigin());
        VanillaChunkBridge.populate(sectionPos, current, access.tessera$blockEntities(),
                access.tessera$noCullingBlockEntities(), occlusion);
        access.tessera$setChunkOcclusionData(occlusion.build());
        cir.setReturnValue(data);
    }
}
*///?}

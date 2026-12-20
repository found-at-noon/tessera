package dev.tessera.mixin;

import dev.tessera.config.TesseraConfig;
import dev.tessera.render.TesseraRenderer;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.ChunkBuilderMode;
import net.minecraft.client.render.Frustum;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.chunk.ChunkBuilder;
import net.minecraft.client.render.chunk.ChunkRendererRegionBuilder;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.resource.ResourceManager;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.profiler.Profiler;
import net.minecraft.world.chunk.light.LightingProvider;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

@Mixin(WorldRenderer.class)
public abstract class WorldRendererMixin {
    @Shadow
    @Final
    private MinecraftClient client;
    @Shadow
    private ClientWorld world;
//? if =1.20.4 {
    /*@Shadow
    private ChunkBuilder field_45614;
*///?} else {
    @Shadow
    private ChunkBuilder chunkBuilder;
    //?}

    @Unique
    private ChunkBuilder tessera$chunkBuilder() {
//? if =1.20.4 {
        /*return field_45614;
*///?} else {
        return chunkBuilder;
        //?}
    }

    /** Whether our opaque pass drew this frame; gates cancellation of the cutout layers. */
    @Unique
    private boolean tessera$ownsTerrain;
    /** Reusable list for vanilla rebuild scheduling (render thread only). */
    @Unique
    private final List<ChunkBuilder.BuiltChunk> tessera$rebuildList = new ArrayList<>();

    /**
     * At the solid layer's call site Tessera draws everything opaque (solid + cutout +
     * cutout-mipped) itself and cancels vanilla's solid pass, so vanilla no longer sets
     * up its terrain shader or walks every built chunk for an empty layer. The two
     * cutout layers are cancelled for the same reason.
     *
     * <p>Note the matrix order vanilla passes to {@code renderLayer}: the first is the
     * camera view (position) matrix and the second is the projection matrix.
     *
     * <p>The translucent layer is replaced too, but unlike the opaque pass it must keep
     * the layer's own start/end drawing brackets: they switch blending and depth mask
     * and, with Fabulous graphics, bind the translucent framebuffer. Tripwire geometry is
     * already drawn in Tessera's translucent buffer, so vanilla's tripwire pass is
     * cancelled whenever Tessera owns terrain.
     */
//? if >=1.21 {
    @Inject(method = "renderLayer", at = @At("HEAD"), cancellable = true)
    private void tessera$renderLayer(RenderLayer layer, double x, double y, double z,
                                      Matrix4f modelView, Matrix4f projection, CallbackInfo ci) {
        tessera$handleRenderLayer(layer, x, y, z, modelView, projection, ci);
    }
//?} else {
    /*@Inject(method = "renderLayer", at = @At("HEAD"), cancellable = true)
    private void tessera$renderLayer(RenderLayer layer, MatrixStack matrices, double x, double y, double z,
                                      Matrix4f projection, CallbackInfo ci) {
        tessera$handleRenderLayer(layer, x, y, z, matrices.peek().getPositionMatrix(), projection, ci);
    }
    *///?}

    @Unique
    private void tessera$handleRenderLayer(RenderLayer layer, double x, double y, double z,
                                           Matrix4f modelView, Matrix4f projection, CallbackInfo ci) {
        TesseraConfig config = TesseraConfig.get();
        if (!config.enabled || !config.replaceVanillaTerrain) {
            return;
        }
        if (layer == RenderLayer.getSolid()) {
            tessera$ownsTerrain = TesseraRenderer.get().render(x, y, z, projection, modelView);
            if (tessera$ownsTerrain) {
                ci.cancel();
            }
        } else if (layer == RenderLayer.getTranslucent()) {
            layer.startDrawing();
            try {
                TesseraRenderer.get().renderTranslucent(x, y, z, projection, modelView);
            } finally {
                layer.endDrawing();
            }
            ci.cancel();
        } else if (tessera$ownsTerrain && (layer == RenderLayer.getCutout()
                || layer == RenderLayer.getCutoutMipped()
                || layer == RenderLayer.getTripwire())) {
            ci.cancel();
        }
    }

    /**
     * Vanilla's {@code updateChunks} allocates a {@code ChunkSectionPos} for every
     * visible built chunk on every frame, even when nothing needs rebuilding (thousands
     * of allocations per frame at RD32). Reimplemented here with the same behaviour but
     * checking {@code needsRebuild()} first so the steady state only reads a boolean per
     * visible chunk and reuses the scratch list. Only active while Tessera owns terrain.
     */
//? if >=1.20.4 {
    @Inject(method = "updateChunks", at = @At("HEAD"), cancellable = true)
//?}
    private void tessera$updateChunks(Camera camera, CallbackInfo ci) {
        if (!TesseraRenderer.shouldOverrideVanilla()) {
            return;
        }
        ci.cancel();
//? if >=1.21.4 {
        /*Profiler profiler = net.minecraft.util.profiler.Profilers.get();
*///?} else {
        Profiler profiler = client.getProfiler();
        //?}
        profiler.push("populate_sections_to_compile");
        LightingProvider lightingProvider = world.getLightingProvider();
        ChunkRendererRegionBuilder regionBuilder = new ChunkRendererRegionBuilder();
        BlockPos cameraPos = camera.getBlockPos();
        List<ChunkBuilder.BuiltChunk> rebuild = tessera$rebuildList;
        rebuild.clear();
        ObjectArrayList<ChunkBuilder.BuiltChunk> built =
                TesseraRenderer.get().visibleBuiltChunks((WorldRenderer) (Object) this);
        ChunkBuilderMode mode = client.options.getChunkBuilderMode().getValue();
        for (int i = 0, size = built.size(); i < size; i++) {
            ChunkBuilder.BuiltChunk chunk = built.get(i);
            if (!chunk.needsRebuild()) {
                continue;
            }
            BlockPos origin = chunk.getOrigin();
//? if >=1.21.4 {
            /*// 1.21.4 gates rebuilds on shouldBuild() (nearby or fully surrounded by
            // loaded chunks) instead of a per-section lighting check.
            if (!chunk.shouldBuild()) {
                continue;
            }
*///?} else {
            ChunkSectionPos sectionPos = ChunkSectionPos.from(origin);
            if (!lightingProvider.isLightingEnabled(sectionPos)) {
                continue;
            }
            //?}
            boolean important = false;
            if (mode == ChunkBuilderMode.NEARBY) {
                BlockPos center = origin.add(8, 8, 8);
                important = center.getSquaredDistance(cameraPos) < 768.0 || chunk.needsImportantRebuild();
            } else if (mode == ChunkBuilderMode.PLAYER_AFFECTED) {
                important = chunk.needsImportantRebuild();
            }
            if (important) {
                profiler.push("build_near_sync");
                tessera$chunkBuilder().rebuild(chunk, regionBuilder);
                chunk.cancelRebuild();
                profiler.pop();
            } else {
                rebuild.add(chunk);
            }
        }
        profiler.swap("upload");
        tessera$chunkBuilder().upload();
        profiler.swap("schedule_async_compile");
        for (int i = 0, n = rebuild.size(); i < n; i++) {
            ChunkBuilder.BuiltChunk chunk = rebuild.get(i);
            chunk.scheduleRebuild(tessera$chunkBuilder(), regionBuilder);
            chunk.cancelRebuild();
        }
        rebuild.clear();
        profiler.pop();
    }

    /** Lets Tessera refresh its cached visible-section list when vanilla rebuilds it. */
    @Inject(method = "applyFrustum", at = @At("TAIL"))
    private void tessera$afterApplyFrustum(Frustum frustum, CallbackInfo ci) {
        TesseraRenderer.get().onVisibleChunksChanged();
    }

    @Inject(method = "setWorld", at = @At("HEAD"))
    private void tessera$setWorld(ClientWorld world, CallbackInfo ci) {
        TesseraRenderer.get().reset();
        tessera$ownsTerrain = false;
    }

    @Inject(method = "reload", at = @At("TAIL"))
    private void tessera$reload(ResourceManager manager, CallbackInfo ci) {
        TesseraRenderer.get().reloadShaders();
    }
}

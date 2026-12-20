package dev.tessera.mixin;

import dev.tessera.render.TesseraRenderer;
import dev.tessera.render.chunk.BuiltChunkAccess;
import dev.tessera.render.chunk.RenderSection;
import net.minecraft.client.render.chunk.ChunkBuilder;
import net.minecraft.client.render.chunk.ChunkRendererRegion;
import net.minecraft.client.render.chunk.ChunkRendererRegionBuilder;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * While Tessera owns terrain, vanilla's section rebuild task (which still collects block
 * entities and the occlusion graph) reuses Tessera's per-column region snapshot instead
 * of building its own throwaway 3&times;3-chunk snapshot for every section. Also carries
 * the cached Tessera section for this built chunk's current origin.
 */
@Mixin(ChunkBuilder.BuiltChunk.class)
public abstract class BuiltChunkMixin implements BuiltChunkAccess {
    @Unique
    private long tessera$originKey = Long.MIN_VALUE;
    @Unique
    private RenderSection tessera$section;
    @Unique
    private int tessera$addVersion = -1;

//? if >=1.21 {
    @Redirect(
            method = "createRebuildTask",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/render/chunk/ChunkRendererRegionBuilder;build(Lnet/minecraft/world/World;Lnet/minecraft/util/math/ChunkSectionPos;)Lnet/minecraft/client/render/chunk/ChunkRendererRegion;"
            )
    )
    private ChunkRendererRegion tessera$reuseRegionSnapshot(ChunkRendererRegionBuilder builder,
                                                            World world, ChunkSectionPos sectionPos) {
        if (TesseraRenderer.shouldOverrideVanilla()) {
            return TesseraRenderer.get().getRegionForVanilla(world, sectionPos);
        }
        return builder.build(world, sectionPos);
    }
//?} else {
    /*@Redirect(
            method = "createRebuildTask",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/render/chunk/ChunkRendererRegionBuilder;build(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/util/math/BlockPos;I)Lnet/minecraft/client/render/chunk/ChunkRendererRegion;"
            )
    )
    private ChunkRendererRegion tessera$reuseRegionSnapshot(ChunkRendererRegionBuilder builder,
                                                            World world, BlockPos start, BlockPos end, int offset) {
        if (TesseraRenderer.shouldOverrideVanilla()) {
            // Vanilla passes origin-1 .. origin+16 around the section; recover the section pos.
            return TesseraRenderer.get().getRegionForVanilla(world,
                    ChunkSectionPos.from((start.getX() + 1) >> 4, (start.getY() + 1) >> 4,
                            (start.getZ() + 1) >> 4));
        }
        return builder.build(world, start, end, offset);
    }
    *///?}

    @Override
    public long tessera$getOriginKey() {
        return this.tessera$originKey;
    }

    @Override
    public RenderSection tessera$getSection() {
        return this.tessera$section;
    }

    @Override
    public int tessera$getAddVersion() {
        return this.tessera$addVersion;
    }

    @Override
    public void tessera$setCached(long originKey, RenderSection section, int addVersion) {
        this.tessera$originKey = originKey;
        this.tessera$section = section;
        this.tessera$addVersion = addVersion;
    }
}

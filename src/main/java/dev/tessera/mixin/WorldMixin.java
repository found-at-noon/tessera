package dev.tessera.mixin;

import dev.tessera.render.TesseraRenderer;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(World.class)
public abstract class WorldMixin {
    /**
     * Marks the affected section (and its six neighbours, whose shared faces may
     * change) dirty whenever a block state actually changes on the client.
     */
    @Inject(method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z", at = @At("RETURN"))
    private void tessera$onSetBlockState(BlockPos pos, BlockState state, int flags, int maxUpdateDepth,
                                         CallbackInfoReturnable<Boolean> cir) {
        if ((Object) this instanceof ClientWorld && cir.getReturnValueZ()) {
            TesseraRenderer.get().onBlockChanged(pos.getX(), pos.getY(), pos.getZ());
        }
    }
}

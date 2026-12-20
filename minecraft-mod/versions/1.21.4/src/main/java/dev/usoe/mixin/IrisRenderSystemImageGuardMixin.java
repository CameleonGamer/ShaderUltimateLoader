package dev.usoe.mixin;

import dev.usoe.client.ShadowPassCache;
import net.irisshaders.iris.gl.IrisRenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Prevents live entity / block-entity / translucent shadow draws on {@link ShadowPassCache}
 * {@code LIVE}-entity HIT frames from corrupting cached voxel images (e.g. rethinking-voxels'
 * {@code imageAtomicAdd(voxelCols, ...)} and {@code imageAtomicOr(occupancyVolume, ...)}).
 * Redirecting the bound texture ID to {@code 0} makes OpenGL discard writes cleanly in hardware
 * while keeping {@code shadowtex0} and {@code shadowcolor*} entity shadows 100% live and smooth.
 */
@Mixin(value = IrisRenderSystem.class, remap = false)
public abstract class IrisRenderSystemImageGuardMixin {
    @ModifyVariable(
        method = "bindImageTexture",
        at = @At("HEAD"),
        argsOnly = true,
        ordinal = 1,
        remap = false
    )
    private static int usoe$guardShadowVoxelImageWrite(int texture) {
        if (ShadowPassCache.shouldRedirectImageWriteToNull(texture)) {
            return 0;
        }
        return texture;
    }
}

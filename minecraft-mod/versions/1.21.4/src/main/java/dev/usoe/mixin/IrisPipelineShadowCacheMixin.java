package dev.usoe.mixin;

import dev.usoe.client.ShadowPassCache;
import dev.usoe.client.ShadowRendererAccess;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.irisshaders.iris.shadows.ShadowRenderer;
import org.lwjgl.opengl.ARBClearTexture;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Synchronizes Iris {@link IrisRenderingPipeline#beginLevelRendering()} per-frame
 * {@code ARBClearTexture.glClearTexImage} clears with {@link ShadowPassCache}.
 * When {@link ShadowPassCache} hits (e.g. rethinking-voxels' {@code occupancyVolume} and
 * {@code voxelCols} are reused in VRAM), their clears are skipped so the cached 3D voxel
 * lightmaps remain intact at zero copy cost.
 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class IrisPipelineShadowCacheMixin {
    @Shadow
    @Final
    private ShadowRenderer shadowRenderer;

    @Shadow
    @Final
    private ShadowCompositeRenderer shadowCompositeRenderer;

    @Shadow
    private ShadowRenderTargets shadowRenderTargets;

    @Inject(method = "beginLevelRendering", at = @At("HEAD"), remap = false)
    private void usoe$onBeginLevelRendering(CallbackInfo ci) {
        if (shadowRenderer instanceof ShadowRendererAccess access) {
            ShadowPassCache.onBeginLevelRendering(
                access.usoe$getTargets(),
                access.usoe$getCompositeRenderer(),
                access.usoe$getResolution(),
                access.usoe$getHalfPlaneLength()
            );
        } else {
            ShadowPassCache.onBeginLevelRendering(shadowRenderTargets, shadowCompositeRenderer, 0, 0.0f);
        }
    }

    @Redirect(
        method = "beginLevelRendering",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/opengl/ARBClearTexture;glClearTexImage(IIII[I)V"
        ),
        remap = false
    )
    private void usoe$redirectClearTexImage(int texture, int level, int format, int type, int[] data) {
        if (!ShadowPassCache.shouldSkipClearImage(texture)) {
            ARBClearTexture.glClearTexImage(texture, level, format, type, data);
        }
    }
}

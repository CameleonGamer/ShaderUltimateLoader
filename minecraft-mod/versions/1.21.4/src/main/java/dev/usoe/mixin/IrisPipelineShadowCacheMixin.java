package dev.usoe.mixin;

import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.usoe.client.ShadowPassCache;
import dev.usoe.client.ShadowRendererAccess;
import net.irisshaders.iris.gl.program.ComputeProgram;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.targets.ClearPass;
import org.joml.Vector4f;
import org.lwjgl.opengl.ARBClearTexture;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Synchronizes Iris {@link IrisRenderingPipeline#beginLevelRendering()} per-frame clears
 * with {@link ShadowPassCache}:
 * - Skips {@code ARBClearTexture.glClearTexImage} for shadow/voxel {@code GlImage}s
 *   (e.g. rethinking-voxels' {@code occupancyVolume} and {@code voxelCols}).
 * - Skips {@code shadowClearPasses} / {@code shadowClearPassesFull} {@link ClearPass#execute}
 *   so {@code shadowtex0}, {@code shadowtex1}, {@code shadowcolor0}, and {@code shadowcolor1}
 *   are NOT wiped to empty on frames where {@code ShadowRenderer.renderShadows()} is reused from cache!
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

    @Shadow
    private ImmutableList<ClearPass> shadowClearPasses;

    @Shadow
    private ImmutableList<ClearPass> shadowClearPassesFull;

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

    @Redirect(
        method = "beginLevelRendering",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/targets/ClearPass;execute(Lorg/joml/Vector4f;)V"
        ),
        remap = false
    )
    private void usoe$redirectClearPassExecute(ClearPass pass, Vector4f color) {
        boolean isShadowClear = (shadowClearPasses != null && shadowClearPasses.contains(pass))
            || (shadowClearPassesFull != null && shadowClearPassesFull.contains(pass));
        if (isShadowClear && ShadowPassCache.shouldSkipShadowClearPass()) {
            return;
        }
        pass.execute(color);
    }

    @Redirect(
        method = "beginLevelRendering",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/RenderSystem;clear(I)V"
        ),
        remap = false
    )
    private void usoe$redirectShadowDepthClear(int mask) {
        if (mask == GL11.GL_DEPTH_BUFFER_BIT && ShadowPassCache.shouldSkipShadowDepthClear()) {
            return;
        }
        RenderSystem.clear(mask);
    }

    @Redirect(
        method = "beginLevelRendering",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/gl/program/ComputeProgram;dispatch(FF)V"
        ),
        remap = false
    )
    private void usoe$redirectShadowComputeDispatch(ComputeProgram program, float width, float height) {
        if (ShadowPassCache.shouldSkipShadowComputeDispatch()) {
            return;
        }
        program.dispatch(width, height);
    }
}

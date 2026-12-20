package dev.usoe.mixin;

import dev.usoe.client.ShadowPassCache;
import dev.usoe.client.ShadowRendererAccess;
import net.irisshaders.iris.mixin.LevelRendererAccessor;
import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.minecraft.client.render.Camera;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks Iris {@link ShadowRenderer#renderShadows} to enable {@link ShadowPassCache}
 * (strict {@code 0 ULP} mode or explicit opt-in {@code perf} voxel/shadow caching mode).
 * Zero overhead and zero behavior change when disabled (default).
 */
@Mixin(value = ShadowRenderer.class, remap = false)
public abstract class ShadowRendererCacheMixin implements ShadowRendererAccess {
    @Shadow
    @Final
    private ShadowRenderTargets targets;

    @Shadow
    @Final
    private ShadowCompositeRenderer compositeRenderer;

    @Shadow
    @Final
    private int resolution;

    @Shadow
    @Final
    private float halfPlaneLength;

    @Override
    public ShadowRenderTargets usoe$getTargets() {
        return targets;
    }

    @Override
    public ShadowCompositeRenderer usoe$getCompositeRenderer() {
        return compositeRenderer;
    }

    @Override
    public int usoe$getResolution() {
        return resolution;
    }

    @Override
    public float usoe$getHalfPlaneLength() {
        return halfPlaneLength;
    }

    @Inject(method = "renderShadows", at = @At("HEAD"), cancellable = true, remap = false)
    private void usoe$beforeRenderShadows(LevelRendererAccessor accessor, Camera camera, CallbackInfo ci) {
        if (ShadowPassCache.beforeRenderShadows(targets, compositeRenderer, resolution, halfPlaneLength)) {
            ci.cancel();
        }
    }

    @Inject(method = "renderShadows", at = @At("RETURN"), remap = false)
    private void usoe$afterRenderShadows(LevelRendererAccessor accessor, Camera camera, CallbackInfo ci) {
        ShadowPassCache.afterRenderShadows(targets, resolution, halfPlaneLength);
    }
}

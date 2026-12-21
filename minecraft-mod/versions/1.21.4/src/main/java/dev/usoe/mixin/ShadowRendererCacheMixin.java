package dev.usoe.mixin;

import dev.usoe.client.ShaderLodController;
import dev.usoe.client.ShadowPassCache;
import dev.usoe.client.ShadowRendererAccess;
import net.irisshaders.iris.mixin.LevelRendererAccessor;
import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.BufferBuilderStorage;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.Entity;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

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
        if (ShaderLodController.shouldSkipAllShadows()) {
            ci.cancel();
            return;
        }
        if (ShadowPassCache.beforeRenderShadows(targets, compositeRenderer, resolution, halfPlaneLength)) {
            ci.cancel();
        }
    }

    @Inject(
        method = "renderShadows",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;setupShadowViewport()V"
        ),
        remap = false
    )
    private void usoe$applyShadowChunkLod(LevelRendererAccessor accessor, Camera camera, CallbackInfo ci) {
        ShadowRenderer.renderDistance = ShaderLodController.clampShadowRenderDistance(ShadowRenderer.renderDistance);
    }

    @Redirect(
        method = "renderShadows",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/mixin/LevelRendererAccessor;invokeRenderSectionLayer(Lnet/minecraft/client/render/RenderLayer;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V",
            remap = true
        ),
        remap = false
    )
    private void usoe$redirectRenderSectionLayer(
        LevelRendererAccessor accessor,
        RenderLayer layer,
        double x, double y, double z,
        Matrix4f modelView,
        Matrix4f projection
    ) {
        boolean isTrans = (layer == RenderLayer.getTranslucent());
        boolean isCutout = (layer == RenderLayer.getCutout() || layer == RenderLayer.getCutoutMipped());
        if (!isTrans && ShadowPassCache.shouldSkipTerrainShadowLayer()) {
            return;
        }
        if (isCutout && !ShaderLodController.isCutoutShadowsEnabled()) {
            ShaderLodController.recordCulledLayer();
            return;
        }
        if (isTrans && !ShaderLodController.isTranslucentShadowsEnabled()) {
            ShaderLodController.recordCulledLayer();
            return;
        }
        accessor.invokeRenderSectionLayer(layer, x, y, z, modelView, projection);
    }

    @Redirect(
        method = "renderEntities",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/mixin/LevelRendererAccessor;invokeRenderEntity(Lnet/minecraft/entity/Entity;DDDFLnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/VertexConsumerProvider;)V",
            remap = true
        ),
        remap = false
    )
    private void usoe$redirectRenderShadowEntity(
        LevelRendererAccessor accessor,
        Entity entity,
        double camX, double camY, double camZ,
        float tickDelta,
        MatrixStack matrices,
        VertexConsumerProvider consumers
    ) {
        if (ShaderLodController.shouldCullShadowEntity(entity, camX, camY, camZ)) {
            return;
        }
        accessor.invokeRenderEntity(entity, camX, camY, camZ, tickDelta, matrices, consumers);
    }

    @Redirect(
        method = "renderShadows",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/shadows/ShadowRenderingState;renderBlockEntities(Lnet/irisshaders/iris/shadows/ShadowRenderer;Lnet/minecraft/client/render/BufferBuilderStorage;Lnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/Camera;DDDFZZ)I",
            remap = true
        ),
        remap = false
    )
    private int usoe$redirectBlockEntities(
        ShadowRenderer self,
        BufferBuilderStorage buffers,
        MatrixStack matrices,
        Camera camera,
        double camX, double camY, double camZ,
        float tickDelta,
        boolean hasOutline,
        boolean flag
    ) {
        if (!ShaderLodController.isBlockEntityShadowsEnabled()) {
            return 0;
        }
        return ShadowRenderingState.renderBlockEntities(self, buffers, matrices, camera, camX, camY, camZ, tickDelta, hasOutline, flag);
    }

    @Inject(
        method = "renderShadows",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/RenderSystem;getModelViewStack()Lorg/joml/Matrix4fStack;",
            ordinal = 2
        ),
        remap = false
    )
    private void usoe$beforeShadowEntities(LevelRendererAccessor accessor, Camera camera, CallbackInfo ci) {
        ShadowPassCache.onBeforeShadowEntities(targets, resolution);
    }

    @Redirect(
        method = "renderShadows",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/shadows/ShadowCompositeRenderer;renderAll()V"
        ),
        remap = false
    )
    private void usoe$redirectShadowCompositeRenderAll(ShadowCompositeRenderer renderer) {
        if (ShadowPassCache.shouldSkipShadowCompositeOnLiveEntityHit()) {
            return;
        }
        renderer.renderAll();
    }

    @Inject(method = "renderShadows", at = @At("RETURN"), remap = false)
    private void usoe$afterRenderShadows(LevelRendererAccessor accessor, Camera camera, CallbackInfo ci) {
        ShadowPassCache.afterRenderShadows(targets, compositeRenderer, resolution, halfPlaneLength);
    }

    @Inject(method = "createShadowModelView", at = @At("HEAD"), cancellable = true, remap = false)
    private static void usoe$overrideShadowModelViewHead(
        float sunPathRotation, float intervalSize, float nearPlane, float farPlane,
        CallbackInfoReturnable<MatrixStack> cir
    ) {
        MatrixStack cached = ShadowPassCache.getReprojectedShadowModelViewIfHit();
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "createShadowModelView", at = @At("RETURN"), remap = false)
    private static void usoe$recordShadowModelViewReturn(
        float sunPathRotation, float intervalSize, float nearPlane, float farPlane,
        CallbackInfoReturnable<MatrixStack> cir
    ) {
        ShadowPassCache.recordShadowModelView(cir.getReturnValue());
    }
}

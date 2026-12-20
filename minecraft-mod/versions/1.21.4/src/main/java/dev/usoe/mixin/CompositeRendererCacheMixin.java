package dev.usoe.mixin;

import dev.usoe.client.CompositePassCache;
import dev.usoe.client.IrisPassProfiler;
import net.irisshaders.iris.pathways.FullScreenQuadRenderer;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Intercepts {@link FullScreenQuadRenderer#renderQuad()} inside Iris's {@link CompositeRenderer#renderAll()}
 * so USOE's strict, self-verifying inter-frame VRAM cache can run when `/usoe cache on` is enabled.
 * Zero visual impact and zero overhead when disabled (default).
 */
@Mixin(value = CompositeRenderer.class, remap = false)
public abstract class CompositeRendererCacheMixin {
    @Redirect(
        method = "renderAll",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/pathways/FullScreenQuadRenderer;renderQuad()V"
        ),
        remap = false
    )
    private void usoe$redirectRenderQuad(FullScreenQuadRenderer instance) {
        CompositePassCache.executeOrReuseQuad(instance, IrisPassProfiler.currentPassName(), false);
    }
}

package dev.usoe.mixin;

import com.google.common.collect.ImmutableList;
import dev.usoe.client.CompositePassCache;
import dev.usoe.client.ShadowCompositeAccess;
import dev.usoe.client.ShadowPassCache;
import net.irisshaders.iris.gl.image.GlImage;
import net.irisshaders.iris.pathways.FullScreenQuadRenderer;
import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.Set;

/**
 * Exposes safe read-only metadata from Iris {@link ShadowCompositeRenderer} (custom images and
 * compute-pass detection) and delegates pure raster {@code shadowcomp} passes to
 * {@link CompositePassCache} when {@link ShadowPassCache} is in STRICT mode.
 */
@Mixin(value = ShadowCompositeRenderer.class, remap = false)
public abstract class ShadowCompositeCacheMixin implements ShadowCompositeAccess {
    @Shadow
    @Final
    private ImmutableList<?> passes;

    @Shadow
    @Final
    private Set<GlImage> irisCustomImages;

    @Unique
    private Boolean usoe$cachedHasCompute;

    @Unique
    private Set<Integer> usoe$cachedImageIds;

    @Unique
    private Boolean usoe$cachedHasClearedImages;

    @Unique
    private int usoe$quadIndex;

    @Override
    public boolean usoe$hasComputePasses() {
        if (usoe$cachedHasCompute == null) {
            boolean found = false;
            if (passes != null) {
                for (Object pass : passes) {
                    if (pass == null) continue;
                    if (pass.getClass().getSimpleName().equals("ComputeOnlyPass")) {
                        found = true;
                        break;
                    }
                    try {
                        Field f = pass.getClass().getDeclaredField("computes");
                        f.setAccessible(true);
                        Object computes = f.get(pass);
                        if (computes instanceof Object[] arr) {
                            for (Object c : arr) {
                                if (c != null) {
                                    found = true;
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                        // Conservative fallback: if we cannot inspect, assume compute exists (F-04)
                        found = true;
                    }
                    if (found) break;
                }
            }
            usoe$cachedHasCompute = found;
        }
        return usoe$cachedHasCompute;
    }

    @Override
    public Set<Integer> usoe$getCustomImageIds() {
        if (usoe$cachedImageIds == null) {
            usoe$cachedImageIds = ShadowPassCache.extractCustomImageIds(irisCustomImages);
        }
        return usoe$cachedImageIds;
    }

    @Override
    public boolean usoe$hasAnyClearedCustomImages() {
        if (usoe$cachedHasClearedImages == null) {
            boolean any = false;
            if (irisCustomImages != null) {
                for (GlImage img : irisCustomImages) {
                    if (img != null && img.shouldClear()) {
                        any = true;
                        break;
                    }
                }
            }
            usoe$cachedHasClearedImages = any;
        }
        return usoe$cachedHasClearedImages;
    }

    @Inject(method = "renderAll", at = @At("HEAD"), remap = false)
    private void usoe$resetQuadIndex(CallbackInfo ci) {
        usoe$quadIndex = 0;
    }

    @Redirect(
        method = "renderAll",
        at = @At(
            value = "INVOKE",
            target = "Lnet/irisshaders/iris/pathways/FullScreenQuadRenderer;renderQuad()V"
        ),
        remap = false
    )
    private void usoe$redirectShadowCompQuad(FullScreenQuadRenderer instance) {
        int idx = usoe$quadIndex++;
        if (ShadowPassCache.canReusePureShadowCompPass(this)) {
            CompositePassCache.executeOrReuseQuad(instance, "shadowcomp#" + idx, false);
        } else {
            instance.renderQuad();
        }
    }
}

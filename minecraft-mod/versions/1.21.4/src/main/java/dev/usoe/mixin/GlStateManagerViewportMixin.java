package dev.usoe.mixin;

import com.mojang.blaze3d.platform.GlStateManager;
import dev.usoe.client.DynamicResController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts {@link GlStateManager#_viewport(int, int, int, int)} while {@link DynamicResController}
 * has {@code worldFb} active so ANY pass (entities, block entities, particles, weather, clouds,
 * hand, or Iris restores) attempting to set the native window viewport is cleanly redirected to
 * {@code (0, 0, scaledW, scaledH)}. Shadow maps and offscreen passes with different dimensions
 * are untouched. Zero overhead when {@code DynamicResController} is OFF (default, F-07).
 */
@Mixin(value = GlStateManager.class, remap = false)
public abstract class GlStateManagerViewportMixin {
    @Inject(method = "_viewport", at = @At("HEAD"), cancellable = true, remap = false)
    private static void usoe$clampViewportForDynamicRes(int x, int y, int width, int height, CallbackInfo ci) {
        if (DynamicResController.redirectViewportIfNative(x, y, width, height)) {
            ci.cancel();
        }
    }
}

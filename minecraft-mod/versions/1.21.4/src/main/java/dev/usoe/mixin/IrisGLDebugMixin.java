package dev.usoe.mixin;

import dev.usoe.client.IrisPassProfiler;
import net.irisshaders.iris.gl.GLDebug;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Read-only instrumentation hook around Iris's own {@link GLDebug#pushGroup} / {@link GLDebug#popGroup}
 * pass markers. Zero overhead when `/usoe profile` is idle; never alters draw state or shader outputs.
 */
@Mixin(value = GLDebug.class, remap = false)
public abstract class IrisGLDebugMixin {
    @Inject(method = "pushGroup", at = @At("HEAD"), remap = false)
    private static void usoe$onPushGroup(int id, String name, CallbackInfo ci) {
        IrisPassProfiler.onPushGroup(id, name);
    }

    @Inject(method = "popGroup", at = @At("RETURN"), remap = false)
    private static void usoe$onPopGroup(CallbackInfo ci) {
        IrisPassProfiler.onPopGroup();
    }
}

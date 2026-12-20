package dev.usoe.mixin;

import dev.usoe.client.UsoeClientMod;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Lightweight, read-only frame timing hook (GL_TIME_ELAPSED) around GameRenderer.render.
 * Never alters render state, draw order, or shader outputs (F-01, F-05).
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Inject(method = "render", at = @At("HEAD"))
    private void usoe$onRenderHead(RenderTickCounter tickCounter, boolean tick, CallbackInfo ci) {
        UsoeClientMod.onFrameBegin();
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void usoe$onRenderReturn(RenderTickCounter tickCounter, boolean tick, CallbackInfo ci) {
        UsoeClientMod.onFrameEnd();
    }
}

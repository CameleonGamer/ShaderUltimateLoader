package dev.usoe.mixin;

import dev.usoe.client.DynamicResController;
import dev.usoe.client.UsoeClientMod;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Lightweight frame timing hook (GL_TIMESTAMP) around {@code GameRenderer.render}
 * plus opt-in Dynamic Internal Resolution Scaling hooks around {@code GameRenderer.renderWorld}.
 * Zero visual impact and zero overhead when {@code DynamicResController} is OFF (default, F-07).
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

    @Inject(method = "renderWorld", at = @At("HEAD"))
    private void usoe$onRenderWorldHead(RenderTickCounter tickCounter, CallbackInfo ci) {
        DynamicResController.beginWorldRender();
    }

    @Inject(method = "renderWorld", at = @At("RETURN"))
    private void usoe$onRenderWorldReturn(RenderTickCounter tickCounter, CallbackInfo ci) {
        DynamicResController.endWorldRender();
    }
}

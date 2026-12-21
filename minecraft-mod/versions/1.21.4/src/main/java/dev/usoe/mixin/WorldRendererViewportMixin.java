package dev.usoe.mixin;

import dev.usoe.client.DynamicResController;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Ensures the active GL viewport and GlStateManager viewport cache match {@code worldFb}
 * when {@link DynamicResController} is active during {@code WorldRenderer.renderEntities}.
 * Zero overhead when {@code DynamicResController} is OFF (default, F-07).
 */
@Mixin(WorldRenderer.class)
public abstract class WorldRendererViewportMixin {
    @Inject(method = "renderEntities", at = @At("HEAD"))
    private void usoe$enforceScaledViewportForEntities(
        MatrixStack matrices,
        VertexConsumerProvider.Immediate vertexConsumers,
        Camera camera,
        RenderTickCounter tickCounter,
        List<Entity> entities,
        CallbackInfo ci
    ) {
        DynamicResController.enforceScaledViewportIfSwapped();
    }
}

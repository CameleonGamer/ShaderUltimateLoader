package dev.usoe.mixin;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Allows {@link dev.usoe.client.DynamicResController} to temporarily swap Minecraft's main
 * {@link Framebuffer} for a scaled world render target strictly during {@code GameRenderer.renderWorld},
 * keeping the HUD, chat, inventory, and window dimensions at full native resolution.
 */
@Mixin(MinecraftClient.class)
public interface MinecraftClientAccessor {
    @Accessor("framebuffer")
    Framebuffer usoe$getFramebuffer();

    @Mutable
    @Accessor("framebuffer")
    void usoe$setFramebuffer(Framebuffer framebuffer);
}

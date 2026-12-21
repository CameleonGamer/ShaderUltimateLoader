package dev.usoe.mixin;

import net.minecraft.client.util.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Allows {@link dev.usoe.client.DynamicResController} to keep {@code Window.getFramebufferWidth/Height}
 * strictly synchronized with the scaled {@code worldFb} during {@code GameRenderer.renderWorld},
 * preventing viewport/projection mismatches between terrain, entities, and Iris passes.
 */
@Mixin(Window.class)
public interface WindowAccessor {
    @Accessor("framebufferWidth")
    int usoe$getFramebufferWidth();

    @Accessor("framebufferHeight")
    int usoe$getFramebufferHeight();

    @Mutable
    @Accessor("framebufferWidth")
    void usoe$setFramebufferWidth(int width);

    @Mutable
    @Accessor("framebufferHeight")
    void usoe$setFramebufferHeight(int height);
}

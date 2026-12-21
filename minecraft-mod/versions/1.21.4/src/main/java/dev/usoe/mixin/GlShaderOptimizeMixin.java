package dev.usoe.mixin;

import com.mojang.blaze3d.platform.GlStateManager;
import dev.usoe.client.GlslMemoryOptimizer;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.gl.shader.GlShader;
import net.irisshaders.iris.gl.shader.ShaderType;
import net.irisshaders.iris.gl.shader.ShaderWorkarounds;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks Iris's {@link GlShader#createShader} to run {@link GlslMemoryOptimizer} purely in memory
 * (zero edits to shaderpack files on disk, F-01). Automatically falls back to the untouched
 * original source if an optimized shader fails GL compilation (F-04).
 * Zero overhead when {@link GlslMemoryOptimizer} is OFF (default, F-07).
 */
@Mixin(value = GlShader.class, remap = false)
public abstract class GlShaderOptimizeMixin {
    @Inject(method = "createShader", at = @At("HEAD"), cancellable = true, remap = false)
    private static void usoe$optimizeShaderSource(
        ShaderType type,
        String name,
        String source,
        CallbackInfoReturnable<Integer> cir
    ) {
        if (!GlslMemoryOptimizer.isEnabled()) {
            return;
        }
        String optimized = GlslMemoryOptimizer.optimize(type, name, source);
        if (optimized == source) {
            return;
        }
        int handle = GlStateManager.glCreateShader(type.id);
        ShaderWorkarounds.safeShaderSource(handle, optimized);
        GlStateManager.glCompileShader(handle);
        if (GlStateManager.glGetShaderi(handle, GL20.GL_COMPILE_STATUS) == GL11.GL_TRUE) {
            cir.setReturnValue(handle);
            return;
        }
        // Automatic F-04 fallback: discard broken optimized shader and let Iris compile the original untouched source.
        GlStateManager.glDeleteShader(handle);
        GlslMemoryOptimizer.recordFallback(name);
    }
}

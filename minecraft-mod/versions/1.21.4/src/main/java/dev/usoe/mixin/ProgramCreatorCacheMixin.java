package dev.usoe.mixin;

import com.mojang.blaze3d.platform.GlStateManager;
import dev.usoe.client.GlProgramBinaryCache;
import net.irisshaders.iris.gl.GLDebug;
import net.irisshaders.iris.gl.shader.GlShader;
import net.irisshaders.iris.gl.shader.ProgramCreator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks Iris's {@link ProgramCreator#create} to serve pre-linked GPU shader program binaries
 * from {@link GlProgramBinaryCache} (drastically reducing world-load and {@code F3+R} freezes).
 * Automatically falls back to standard {@code glLinkProgram} on any miss or driver rejection (F-04).
 */
@Mixin(value = ProgramCreator.class, remap = false)
public abstract class ProgramCreatorCacheMixin {
    @Inject(method = "create", at = @At("HEAD"), cancellable = true, remap = false)
    private static void usoe$tryLoadOrCacheProgram(
        String name,
        GlShader[] shaders,
        CallbackInfoReturnable<Integer> cir
    ) {
        if (!GlProgramBinaryCache.isEnabled() || !GlProgramBinaryCache.isSupported()) {
            return;
        }
        int program = GlStateManager.glCreateProgram();
        GlStateManager._glBindAttribLocation(program, 11, "iris_Entity");
        GlStateManager._glBindAttribLocation(program, 11, "mc_Entity");
        GlStateManager._glBindAttribLocation(program, 12, "mc_midTexCoord");
        GlStateManager._glBindAttribLocation(program, 13, "at_tangent");
        GlStateManager._glBindAttribLocation(program, 14, "at_midBlock");
        GlStateManager._glBindAttribLocation(program, 0, "Position");
        GlStateManager._glBindAttribLocation(program, 1, "UV0");

        if (GlProgramBinaryCache.tryLoadBinary(program, name, shaders)) {
            GLDebug.nameObject(0x82E2, program, name); // GL_PROGRAM
            cir.setReturnValue(program);
            return;
        }

        // Cache miss -> link normally with retrievable hint and save binary for next time.
        GlProgramBinaryCache.prepareRetrievableHint(program);
        for (GlShader shader : shaders) {
            GLDebug.nameObject(0x82E1, shader.getHandle(), shader.getName()); // GL_SHADER
            GlStateManager.glAttachShader(program, shader.getHandle());
        }
        GlStateManager.glLinkProgram(program);
        GLDebug.nameObject(0x82E2, program, name);
        for (GlShader shader : shaders) {
            net.irisshaders.iris.gl.IrisRenderSystem.detachShader(program, shader.getHandle());
        }
        if (GlStateManager.glGetProgrami(program, 0x8B82) == 1) { // GL_LINK_STATUS == GL_TRUE
            GlProgramBinaryCache.saveBinary(program, name, shaders);
            cir.setReturnValue(program);
            return;
        }
        // Failed link -> delete our temp program and let Iris run its normal path & log the real error.
        GlStateManager.glDeleteProgram(program);
    }
}

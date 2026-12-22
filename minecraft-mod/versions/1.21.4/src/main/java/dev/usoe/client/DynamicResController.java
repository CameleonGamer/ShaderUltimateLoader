package dev.usoe.client;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.usoe.mixin.MinecraftClientAccessor;
import dev.usoe.mixin.WindowAccessor;
import net.irisshaders.iris.api.v0.IrisApi;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.SimpleFramebuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opt-in Dynamic Internal Resolution Scaling for GPU-bound systems & iGPUs (e.g. AMD Radeon Vega 8).
 *
 * Guarantees:
 * - OFF by default (scale = 1.0f) so strict 0 ULP fidelity is never altered without opt-in (F-07).
 * - Zero modification to shaderpack files on disk (F-01).
 * - Keeps Minecraft's main framebuffer and Window at native resolution so HUD, chat, inventory,
 *   and mouse coordinates stay 100% razor-sharp.
 * - Swaps {@code MinecraftClient.framebuffer} to a persistent scaled {@link SimpleFramebuffer}
 *   strictly during {@code GameRenderer.renderWorld}, letting Iris automatically resize its
 *   {@code RenderTargets} (gbuffer + deferred + composite + final) ONCE per scale change.
 * - Upscales the finished world frame back into the native main framebuffer using a single
 *   hardware {@code glBlitFramebuffer(..., GL_LINEAR)}.
 * - Automatically falls back to native resolution on any error (F-04).
 */
public final class DynamicResController {
    private static final Logger LOGGER = LoggerFactory.getLogger("usoe");

    public enum Mode {
        OFF(1.00f),
        QUALITY(0.85f),
        BALANCED(0.75f),
        PERF(0.67f),
        ULTRA(0.50f),
        AUTO(0.75f);

        final float defaultScale;

        Mode(float defaultScale) {
            this.defaultScale = defaultScale;
        }
    }

    public static final float MIN_SCALE = 0.35f;
    public static final float MAX_SCALE = 1.00f;

    private static Mode mode = Mode.OFF;
    private static float activeScale = 1.00f;
    private static float manualScale = -1.0f;
    private static float sharpness = 0.60f; // 0.0 = pure GL_LINEAR, 1.0 = max CAS sharpening
    private static int targetFps = 60;

    // Auto-adapt state (hysteresis over 40 ticks ~ 2s so RenderTargets don't churn)
    private static int tickCounter = 0;
    private static final int AUTO_INTERVAL_TICKS = 40;
    private static final float[] AUTO_STEPS = { 1.00f, 0.85f, 0.75f, 0.67f, 0.58f, 0.50f };

    // Persistent scaled world framebuffer (deferred delete avoids nvoglv64.dll use-after-free when toggling OFF)
    private static SimpleFramebuffer worldFb = null;
    private static int releaseCountdown = 0;
    private static Framebuffer savedMainFb = null;
    private static int savedWindowFbW = -1;
    private static int savedWindowFbH = -1;
    private static boolean swappedThisFrame = false;
    private static boolean inViewportRedirect = false;
    private static boolean loggedEntityViewport = false;
    private static int lastWinW = 0;
    private static int lastWinH = 0;
    private static int lastScaledW = 0;
    private static int lastScaledH = 0;
    private static long upscaledFrames = 0L;
    private static boolean failedGuard = false;

    // Portable OpenGL 3.2 Core (GLSL 150) Contrast-Adaptive Sharpening (CAS) upscaler
    // Compatible with AMD, NVIDIA, and Intel GPUs. Falls back cleanly to GL_LINEAR on error (F-04).
    private static int casProgram = 0;
    private static int casVao = 0;
    private static int casUniformTex = -1;
    private static int casUniformTexelSize = -1;
    private static int casUniformSharpness = -1;
    private static boolean casInitAttempted = false;
    private static boolean casAvailable = false;

    private static final String CAS_VERT_SRC = """
        #version 150 core
        out vec2 vUv;
        void main() {
            vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
            vUv = pos * 0.5 + 0.5;
            gl_Position = vec4(pos, 0.0, 1.0);
        }
        """;

    private static final String CAS_FRAG_SRC = """
        #version 150 core
        in vec2 vUv;
        out vec4 fragColor;
        uniform sampler2D uTex;
        uniform vec2 uTexelSize;
        uniform float uSharpness;

        void main() {
            vec3 c = texture(uTex, vUv).rgb;
            vec3 n = texture(uTex, vUv + vec2(0.0, -uTexelSize.y)).rgb;
            vec3 s = texture(uTex, vUv + vec2(0.0,  uTexelSize.y)).rgb;
            vec3 w = texture(uTex, vUv + vec2(-uTexelSize.x, 0.0)).rgb;
            vec3 e = texture(uTex, vUv + vec2( uTexelSize.x, 0.0)).rgb;

            // Contrast-adaptive min/max envelope (AMD FidelityFX CAS-inspired, GLSL 150 portable)
            vec3 mn = min(min(min(n, s), min(w, e)), c);
            vec3 mx = max(max(max(n, s), max(w, e)), c);
            vec3 rcpMx = 1.0 / max(mx, vec3(1e-5));
            vec3 amp = clamp(min(mn, 1.0 - mx) * rcpMx, 0.0, 1.0);
            amp = sqrt(amp);

            float peak = -1.0 / mix(8.0, 5.0, clamp(uSharpness, 0.0, 1.0));
            vec3 wgt = amp * peak;
            vec3 rcpWgt = 1.0 / (1.0 + 4.0 * wgt);
            vec3 sharpened = (c + (n + s + w + e) * wgt) * rcpWgt;

            fragColor = vec4(clamp(sharpened, 0.0, 1.0), 1.0);
        }
        """;

    private DynamicResController() {}

    public static Mode getMode() {
        return mode;
    }

    public static float getActiveScale() {
        return activeScale;
    }

    public static int getTargetFps() {
        return targetFps;
    }

    public static float getSharpness() {
        return sharpness;
    }

    public static void setSharpness(float value) {
        sharpness = Math.max(0.0f, Math.min(1.0f, value));
    }

    public static boolean isActive() {
        return !failedGuard && mode != Mode.OFF && activeScale < 0.995f;
    }

    public static void setMode(Mode newMode) {
        if (newMode == null) return;
        mode = newMode;
        manualScale = -1.0f;
        failedGuard = false;
        activeScale = newMode.defaultScale;
        tickCounter = 0;
        if (newMode == Mode.OFF) {
            scheduleReleaseWorldFb();
        } else {
            releaseCountdown = 0;
        }
    }

    public static void setManualScale(float scale) {
        float clamped = Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
        failedGuard = false;
        manualScale = clamped;
        activeScale = clamped;
        if (clamped >= 0.995f) {
            mode = Mode.OFF;
            scheduleReleaseWorldFb();
        } else {
            releaseCountdown = 0;
            mode = Mode.PERF;
        }
    }

    public static void setTargetFps(int fps) {
        targetFps = Math.max(24, Math.min(240, fps));
    }

    public static void onClientTick() {
        if (failedGuard || mode != Mode.AUTO || manualScale > 0.0f) {
            return;
        }
        tickCounter++;
        if (tickCounter < AUTO_INTERVAL_TICKS) {
            return;
        }
        tickCounter = 0;

        if (!IrisApi.getInstance().isShaderPackInUse()) {
            return;
        }
        double avgMs = UsoeClientMod.getGpuFrameAvgMs();
        if (avgMs <= 0.1) {
            return;
        }
        double budgetMs = 1000.0 / targetFps;
        int idx = closestStepIndex(activeScale);

        if (avgMs > budgetMs * 1.15 && idx < AUTO_STEPS.length - 1) {
            // Frame too slow -> drop one resolution step
            activeScale = AUTO_STEPS[idx + 1];
            LOGGER.info("[USOE] DynamicRes AUTO: frame avg={}ms > budget={}ms -> scale={}",
                String.format("%.1f", avgMs), String.format("%.1f", budgetMs),
                String.format("%.2f", activeScale));
        } else if (avgMs < budgetMs * 0.68 && idx > 0) {
            // Plenty of headroom -> step resolution back up
            activeScale = AUTO_STEPS[idx - 1];
            LOGGER.info("[USOE] DynamicRes AUTO: frame avg={}ms < budget={}ms -> scale={}",
                String.format("%.1f", avgMs), String.format("%.1f", budgetMs),
                String.format("%.2f", activeScale));
        }
    }

    private static int closestStepIndex(float scale) {
        int best = 0;
        float bestDiff = Math.abs(scale - AUTO_STEPS[0]);
        for (int i = 1; i < AUTO_STEPS.length; i++) {
            float d = Math.abs(scale - AUTO_STEPS[i]);
            if (d < bestDiff) {
                bestDiff = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * Called at HEAD of {@code GameRenderer.renderWorld}. Swaps {@code MinecraftClient.framebuffer}
     * to the scaled {@link SimpleFramebuffer} if scaling is active.
     */
    public static void beginWorldRender() {
        swappedThisFrame = false;
        savedMainFb = null;
        if (!isActive()) {
            // Defer worldFb deletion by several frames so Iris rebinds mainFb and the GPU driver finishes in-flight draws.
            if (worldFb != null && releaseCountdown > 0) {
                releaseCountdown--;
                if (releaseCountdown == 0) {
                    releaseWorldFb();
                }
            }
            return;
        }
        try {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client == null || client.world == null || client.getWindow() == null) {
                return;
            }
            if (!IrisApi.getInstance().isShaderPackInUse()) {
                return;
            }
            MinecraftClientAccessor accessor = (MinecraftClientAccessor) client;
            Framebuffer mainFb = accessor.usoe$getFramebuffer();
            if (mainFb == null || mainFb == worldFb) {
                return;
            }

            int winW = Math.max(1, mainFb.textureWidth);
            int winH = Math.max(1, mainFb.textureHeight);
            int scaledW = Math.max(320, Math.round(winW * activeScale));
            int scaledH = Math.max(180, Math.round(winH * activeScale));
            if (scaledW >= winW && scaledH >= winH) {
                return;
            }

            if (worldFb == null) {
                worldFb = new SimpleFramebuffer(scaledW, scaledH, true);
                worldFb.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
                worldFb.setTexFilter(GL11.GL_LINEAR);
                worldFb.clear();
                LOGGER.info("[USOE] DynamicRes created worldFb {}x{} (native {}x{}, scale={})",
                    scaledW, scaledH, winW, winH, String.format("%.2f", activeScale));
            } else if (worldFb.textureWidth != scaledW || worldFb.textureHeight != scaledH) {
                worldFb.resize(scaledW, scaledH);
                worldFb.setTexFilter(GL11.GL_LINEAR);
                worldFb.clear();
                CompositePassCache.reset();
                LOGGER.info("[USOE] DynamicRes resized worldFb {}x{} (native {}x{}, scale={})",
                    scaledW, scaledH, winW, winH, String.format("%.2f", activeScale));
            }

            lastWinW = winW;
            lastWinH = winH;
            lastScaledW = scaledW;
            lastScaledH = scaledH;
            savedMainFb = mainFb;

            WindowAccessor windowAcc = (WindowAccessor) (Object) client.getWindow();
            savedWindowFbW = windowAcc.usoe$getFramebufferWidth();
            savedWindowFbH = windowAcc.usoe$getFramebufferHeight();
            windowAcc.usoe$setFramebufferWidth(scaledW);
            windowAcc.usoe$setFramebufferHeight(scaledH);

            accessor.usoe$setFramebuffer(worldFb);
            worldFb.beginWrite(true);
            GL11.glDepthMask(true);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
            swappedThisFrame = true;
        } catch (Throwable t) {
            LOGGER.error("[USOE] DynamicRes beginWorldRender failed; disabling cleanly (F-04).", t);
            failedGuard = true;
            restoreIfSwapped();
            releaseWorldFb();
        }
    }

    /**
     * Called at RETURN of {@code GameRenderer.renderWorld}. Restores the native main framebuffer
     * and performs a single hardware {@code GL_LINEAR} blit upscale before HUD/GUI draws.
     */
    public static void endWorldRender() {
        if (!swappedThisFrame || savedMainFb == null || worldFb == null) {
            restoreIfSwapped();
            return;
        }
        Framebuffer mainFb = savedMainFb;
        try {
            restoreIfSwapped();

            // Upscale worldFb (scaled) -> mainFb (native full-res)
            // Use portable GLSL 150 CAS sharpening when sharpness > 0 and compiled cleanly;
            // fall back transparently to hardware GL_LINEAR blit otherwise (F-04).
            if (sharpness > 0.005f && ensureCasReady()) {
                upscaleWithCas(worldFb, mainFb);
            } else {
                upscaleWithLinearBlit(worldFb, mainFb);
            }

            // Re-bind native mainFb with full viewport for crisp HUD/GUI rendering
            mainFb.beginWrite(true);
            RenderSystem.viewport(0, 0, lastWinW, lastWinH);
            upscaledFrames++;
        } catch (Throwable t) {
            LOGGER.error("[USOE] DynamicRes endWorldRender failed; disabling cleanly (F-04).", t);
            failedGuard = true;
            restoreIfSwapped();
            releaseWorldFb();
        }
    }

    /**
     * Intercepts {@code GlStateManager._viewport(0, 0, nativeW, nativeH)} while {@code worldFb}
     * is bound and re-issues it with {@code (0, 0, scaledW, scaledH)} so entities, particles,
     * weather, clouds, and hand all share the exact same scaled viewport.
     */
    public static boolean redirectViewportIfNative(int x, int y, int width, int height) {
        if (inViewportRedirect || !swappedThisFrame || lastScaledW <= 0 || lastScaledH <= 0) {
            return false;
        }
        if (x == 0 && y == 0 && width == lastWinW && height == lastWinH) {
            inViewportRedirect = true;
            try {
                RenderSystem.viewport(0, 0, lastScaledW, lastScaledH);
            } finally {
                inViewportRedirect = false;
            }
            return true;
        }
        return false;
    }

    /**
     * Guards against any pass resetting the GL viewport to native window dimensions before
     * {@code WorldRenderer.renderEntities} draws into the scaled {@code worldFb}.
     */
    public static void enforceScaledViewportIfSwapped() {
        if (!swappedThisFrame || lastScaledW <= 0 || lastScaledH <= 0) {
            return;
        }
        int[] vp = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, vp);
        if (!loggedEntityViewport) {
            loggedEntityViewport = true;
            LOGGER.info("[USOE] DynamicRes renderEntities entry viewport=({},{},{}x{}) expected=({}x{})",
                vp[0], vp[1], vp[2], vp[3], lastScaledW, lastScaledH);
        }
        if (vp[2] != lastScaledW || vp[3] != lastScaledH || vp[0] != 0 || vp[1] != 0) {
            RenderSystem.viewport(0, 0, lastScaledW, lastScaledH);
        }
    }

    private static void restoreIfSwapped() {
        try {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client != null) {
                if (savedMainFb != null) {
                    ((MinecraftClientAccessor) client).usoe$setFramebuffer(savedMainFb);
                }
                if (savedWindowFbW > 0 && savedWindowFbH > 0 && client.getWindow() != null) {
                    WindowAccessor windowAcc = (WindowAccessor) (Object) client.getWindow();
                    windowAcc.usoe$setFramebufferWidth(savedWindowFbW);
                    windowAcc.usoe$setFramebufferHeight(savedWindowFbH);
                }
            }
        } catch (Throwable ignored) {
            // Best-effort restore
        }
        savedMainFb = null;
        savedWindowFbW = -1;
        savedWindowFbH = -1;
        swappedThisFrame = false;
    }

    private static void upscaleWithLinearBlit(SimpleFramebuffer src, Framebuffer dst) {
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        boolean scissorWasEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        if (scissorWasEnabled) {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, src.fbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, dst.fbo);
        GL30.glBlitFramebuffer(
            0, 0, lastScaledW, lastScaledH,
            0, 0, lastWinW, lastWinH,
            GL11.GL_COLOR_BUFFER_BIT,
            GL11.GL_LINEAR
        );

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
        if (scissorWasEnabled) {
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
        }
    }

    private static void upscaleWithCas(SimpleFramebuffer src, Framebuffer dst) {
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int prevReadFb = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDrawFb = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        boolean blendWas = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean depthWas = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean cullWas = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean scissorWas = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean depthMaskWas = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

        try {
            if (blendWas) GL11.glDisable(GL11.GL_BLEND);
            if (depthWas) GL11.glDisable(GL11.GL_DEPTH_TEST);
            if (cullWas) GL11.glDisable(GL11.GL_CULL_FACE);
            if (scissorWas) GL11.glDisable(GL11.GL_SCISSOR_TEST);
            if (depthMaskWas) GL11.glDepthMask(false);

            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, dst.fbo);
            RenderSystem.viewport(0, 0, lastWinW, lastWinH);

            GL20.glUseProgram(casProgram);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, src.getColorAttachment());
            GL20.glUniform1i(casUniformTex, 0);
            GL20.glUniform2f(casUniformTexelSize, 1.0f / lastScaledW, 1.0f / lastScaledH);
            GL20.glUniform1f(casUniformSharpness, sharpness);

            GL30.glBindVertexArray(casVao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D);
            GL13.glActiveTexture(prevActiveTex);
            GL30.glBindVertexArray(prevVao);
            GL20.glUseProgram(prevProgram);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFb);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFb);
            if (depthMaskWas) GL11.glDepthMask(true);
            if (blendWas) GL11.glEnable(GL11.GL_BLEND);
            if (depthWas) GL11.glEnable(GL11.GL_DEPTH_TEST);
            if (cullWas) GL11.glEnable(GL11.GL_CULL_FACE);
            if (scissorWas) GL11.glEnable(GL11.GL_SCISSOR_TEST);
        }
    }

    private static boolean ensureCasReady() {
        if (casInitAttempted) {
            return casAvailable;
        }
        casInitAttempted = true;
        int vert = 0;
        int frag = 0;
        try {
            vert = compileShader(GL20.GL_VERTEX_SHADER, CAS_VERT_SRC);
            frag = compileShader(GL20.GL_FRAGMENT_SHADER, CAS_FRAG_SRC);
            int prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vert);
            GL20.glAttachShader(prog, frag);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                String log = GL20.glGetProgramInfoLog(prog);
                GL20.glDeleteProgram(prog);
                LOGGER.warn("[USOE] DynamicRes CAS link failed; falling back to GL_LINEAR (F-04): {}", log);
                return false;
            }
            casProgram = prog;
            casUniformTex = GL20.glGetUniformLocation(prog, "uTex");
            casUniformTexelSize = GL20.glGetUniformLocation(prog, "uTexelSize");
            casUniformSharpness = GL20.glGetUniformLocation(prog, "uSharpness");
            casVao = GL30.glGenVertexArrays();
            casAvailable = true;
            LOGGER.info("[USOE] DynamicRes CAS upscaler ready (GLSL 150 core, AMD/NVIDIA/Intel compatible).");
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[USOE] DynamicRes CAS init failed; falling back to GL_LINEAR (F-04): {}", t.getMessage());
            releaseCas();
            return false;
        } finally {
            if (vert != 0) GL20.glDeleteShader(vert);
            if (frag != 0) GL20.glDeleteShader(frag);
        }
    }

    private static int compileShader(int type, String src) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, src);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(id);
            GL20.glDeleteShader(id);
            throw new IllegalStateException("CAS shader compile error: " + log);
        }
        return id;
    }

    private static void releaseCas() {
        casAvailable = false;
        if (casProgram != 0) {
            try { GL20.glDeleteProgram(casProgram); } catch (Throwable ignored) {}
            casProgram = 0;
        }
        if (casVao != 0) {
            try { GL30.glDeleteVertexArrays(casVao); } catch (Throwable ignored) {}
            casVao = 0;
        }
        casUniformTex = -1;
        casUniformTexelSize = -1;
        casUniformSharpness = -1;
    }

    public static void shutdown() {
        restoreIfSwapped();
        releaseWorldFb();
        releaseCas();
        casInitAttempted = false;
    }

    private static void scheduleReleaseWorldFb() {
        if (worldFb != null) {
            releaseCountdown = 6; // wait 6 frames after Iris returns to mainFb before deleting textures/FBO
            CompositePassCache.reset();
        }
    }

    private static void releaseWorldFb() {
        releaseCountdown = 0;
        if (worldFb != null) {
            try {
                worldFb.delete();
            } catch (Throwable ignored) {
                // Best-effort GL cleanup
            }
            worldFb = null;
        }
        lastScaledW = 0;
        lastScaledH = 0;
        CompositePassCache.reset();
    }

    public static String formatStatus() {
        int pct = Math.round(activeScale * 100.0f);
        int pixPct = Math.round(activeScale * activeScale * 100.0f);
        String size = (worldFb != null && lastScaledW > 0)
            ? (lastScaledW + "x" + lastScaledH + "->" + lastWinW + "x" + lastWinH)
            : "native";
        String filter = (sharpness > 0.005f && (!casInitAttempted || casAvailable)) ? "CAS" : "LINEAR";
        return String.format("mode=%s | scale=%.2f (%d%%, ~%d%% px) | filter=%s(sharp=%d%%) | target=%dFPS | res=%s | frames=%d%s",
            mode, activeScale, pct, pixPct, filter, Math.round(sharpness * 100.0f), targetFps, size, upscaledFrames,
            failedGuard ? " | FAILED_GUARD" : "");
    }
}

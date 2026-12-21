package dev.usoe.client;

import dev.usoe.mixin.MinecraftClientAccessor;
import net.irisshaders.iris.api.v0.IrisApi;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.SimpleFramebuffer;
import org.lwjgl.opengl.GL11;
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
    private static int targetFps = 60;

    // Auto-adapt state (hysteresis over 40 ticks ~ 2s so RenderTargets don't churn)
    private static int tickCounter = 0;
    private static final int AUTO_INTERVAL_TICKS = 40;
    private static final float[] AUTO_STEPS = { 1.00f, 0.85f, 0.75f, 0.67f, 0.58f, 0.50f };

    // Persistent scaled world framebuffer
    private static SimpleFramebuffer worldFb = null;
    private static Framebuffer savedMainFb = null;
    private static boolean swappedThisFrame = false;
    private static int lastWinW = 0;
    private static int lastWinH = 0;
    private static int lastScaledW = 0;
    private static int lastScaledH = 0;
    private static long upscaledFrames = 0L;
    private static boolean failedGuard = false;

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
            releaseWorldFb();
        }
    }

    public static void setManualScale(float scale) {
        float clamped = Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
        failedGuard = false;
        manualScale = clamped;
        activeScale = clamped;
        if (clamped >= 0.995f) {
            mode = Mode.OFF;
            releaseWorldFb();
        } else {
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
                LOGGER.info("[USOE] DynamicRes resized worldFb {}x{} (native {}x{}, scale={})",
                    scaledW, scaledH, winW, winH, String.format("%.2f", activeScale));
            }

            lastWinW = winW;
            lastWinH = winH;
            lastScaledW = scaledW;
            lastScaledH = scaledH;
            savedMainFb = mainFb;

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

            // Hardware linear upscale blit: worldFb (scaled) -> mainFb (native full-res)
            int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            boolean scissorWasEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            if (scissorWasEnabled) {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
            }

            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, worldFb.fbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, mainFb.fbo);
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

            // Re-bind native mainFb with full viewport for crisp HUD/GUI rendering
            mainFb.beginWrite(true);
            GL11.glViewport(0, 0, lastWinW, lastWinH);
            upscaledFrames++;
        } catch (Throwable t) {
            LOGGER.error("[USOE] DynamicRes endWorldRender failed; disabling cleanly (F-04).", t);
            failedGuard = true;
            restoreIfSwapped();
            releaseWorldFb();
        }
    }

    private static void restoreIfSwapped() {
        if (savedMainFb != null) {
            try {
                MinecraftClient client = MinecraftClient.getInstance();
                if (client != null) {
                    ((MinecraftClientAccessor) client).usoe$setFramebuffer(savedMainFb);
                }
            } catch (Throwable ignored) {
                // Best-effort restore
            }
        }
        savedMainFb = null;
        swappedThisFrame = false;
    }

    public static void shutdown() {
        restoreIfSwapped();
        releaseWorldFb();
    }

    private static void releaseWorldFb() {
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
    }

    public static String formatStatus() {
        int pct = Math.round(activeScale * 100.0f);
        int pixPct = Math.round(activeScale * activeScale * 100.0f);
        String size = (worldFb != null && lastScaledW > 0)
            ? (lastScaledW + "x" + lastScaledH + "->" + lastWinW + "x" + lastWinH)
            : "native";
        return String.format("mode=%s | scale=%.2f (%d%%, ~%d%% px) | target=%dFPS | res=%s | frames=%d%s",
            mode, activeScale, pct, pixPct, targetFps, size, upscaledFrames,
            failedGuard ? " | FAILED_GUARD" : "");
    }
}

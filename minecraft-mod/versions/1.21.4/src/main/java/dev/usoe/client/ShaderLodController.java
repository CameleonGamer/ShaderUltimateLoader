package dev.usoe.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.LightType;
import net.minecraft.world.RaycastContext;
import org.joml.Vector3f;

/**
 * Runtime distance-based Shader LOD controller (F-01, F-07).
 *
 * Guarantees:
 * - OFF by default so strict 0 ULP fidelity is never altered without explicit user opt-in.
 * - Zero modification to original shaderpack files on disk (F-01).
 * - Scales shader workload smoothly based on chunk/camera distance:
 *   1. Caps effective {@code ShadowRenderer.renderDistance} (chunks) dynamically with no shader reload.
 *   2. Culls distant entity shadows beyond {@code entityShadowDist} blocks from the camera.
 *   3. Optionally drops {@code CUTOUT}/{@code CUTOUT_MIPPED} (foliage/grass) and {@code TRANSLUCENT}
 *      shadow layers + distant {@code BlockEntity} shadow passes on higher LOD tiers.
 * - {@link Mode#AUTO} adapts tiers automatically from live {@link GlTimerProbe} {@code avgMs}
 *   with hysteresis so it never oscillates.
 */
public final class ShaderLodController {
    public enum Mode {
        OFF,
        LOW,
        MEDIUM,
        HIGH,
        AUTO
    }

    public enum Tier {
        OFF(0, 0, true, true, true),
        LOW(10, 48, true, true, true),
        MEDIUM(8, 32, false, true, true),
        // Keep translucentShadows=true even on HIGH so water/caustics/glass data in shadow.glsl stays intact!
        HIGH(6, 18, false, true, false);

        final int maxShadowChunks;
        final int maxEntityDist;
        final boolean cutoutShadows;
        final boolean translucentShadows;
        final boolean blockEntityShadows;

        Tier(int maxShadowChunks, int maxEntityDist, boolean cutout, boolean translucent, boolean blockEntities) {
            this.maxShadowChunks = maxShadowChunks;
            this.maxEntityDist = maxEntityDist;
            this.cutoutShadows = cutout;
            this.translucentShadows = translucent;
            this.blockEntityShadows = blockEntities;
        }
    }

    private static Mode mode = Mode.OFF;
    private static Tier activeTier = Tier.OFF;
    private static int targetFps = 60;

    // Optional manual overrides (-1 / null = use activeTier default)
    private static int overrideShadowChunks = -1;
    private static int overrideEntityDist = -1;
    private static Boolean overrideCutout = null;
    private static Boolean overrideTranslucent = null;
    private static Boolean overrideBlockEntities = null;

    // Auto-adapt state (hysteresis)
    private static int tickCounter = 0;
    private static int skyCheckCounter = 0;
    private static long culledEntities = 0L;
    private static long culledBehindEntities = 0L;
    private static long culledOccludedEntities = 0L;
    private static long skippedSkyFrames = 0L;
    private static long culledLayers = 0L;
    private static boolean cullBehindCamera = true;
    private static boolean cullOccludedEntities = true;
    private static boolean skySkipEnabled = true;
    private static boolean skyOccludedNow = false;
    private static final float BEHIND_SAFE_RADIUS_SQ = 12.0f * 12.0f;
    private static final float OCCLUSION_SAFE_RADIUS_SQ = 6.0f * 6.0f;
    private static final float BEHIND_DOT_THRESHOLD = -0.25f;

    private ShaderLodController() {}

    public static Mode getMode() {
        return mode;
    }

    public static Tier getActiveTier() {
        return activeTier;
    }

    public static int getTargetFps() {
        return targetFps;
    }

    public static void setMode(Mode newMode) {
        if (newMode == null) return;
        mode = newMode;
        clearOverrides();
        activeTier = switch (newMode) {
            case OFF -> Tier.OFF;
            case LOW -> Tier.LOW;
            case MEDIUM -> Tier.MEDIUM;
            case HIGH -> Tier.HIGH;
            case AUTO -> Tier.LOW;
        };
        tickCounter = 0;
        culledEntities = 0L;
        culledLayers = 0L;
        ShadowPassCache.invalidateSoft();
    }

    public static void setTargetFps(int fps) {
        targetFps = Math.max(24, Math.min(240, fps));
    }

    public static void setCullBehindCamera(boolean enabled) {
        cullBehindCamera = enabled;
    }

    public static boolean isCullBehindCameraEnabled() {
        return cullBehindCamera;
    }

    public static void setCullOccludedEntities(boolean enabled) {
        cullOccludedEntities = enabled;
    }

    public static boolean isCullOccludedEntitiesEnabled() {
        return cullOccludedEntities;
    }

    public static void setSkySkipEnabled(boolean enabled) {
        skySkipEnabled = enabled;
        if (!enabled) {
            skyOccludedNow = false;
        }
    }

    public static boolean isSkySkipEnabled() {
        return skySkipEnabled;
    }

    /**
     * Returns {@code true} when {@code ShadowRenderer.renderShadows()} can be completely skipped
     * because the player is inside a fully occluded cave/interior with zero sky light nearby.
     */
    public static boolean shouldSkipAllShadows() {
        if (mode != Mode.OFF && skySkipEnabled && skyOccludedNow) {
            skippedSkyFrames++;
            return true;
        }
        return false;
    }

    public static void setOverrideShadowChunks(int chunks) {
        overrideShadowChunks = chunks <= 0 ? -1 : Math.max(2, Math.min(32, chunks));
        ShadowPassCache.invalidateSoft();
    }

    public static void setOverrideEntityDist(int blocks) {
        overrideEntityDist = blocks <= 0 ? -1 : Math.max(8, Math.min(128, blocks));
    }

    public static void setOverrideCutout(boolean enabled) {
        overrideCutout = enabled;
        ShadowPassCache.invalidateSoft();
    }

    public static void setOverrideTranslucent(boolean enabled) {
        overrideTranslucent = enabled;
        ShadowPassCache.invalidateSoft();
    }

    public static void setOverrideBlockEntities(boolean enabled) {
        overrideBlockEntities = enabled;
    }

    public static void clearOverrides() {
        overrideShadowChunks = -1;
        overrideEntityDist = -1;
        overrideCutout = null;
        overrideTranslucent = null;
        overrideBlockEntities = null;
    }

    public static int getEffectiveShadowChunks() {
        return overrideShadowChunks >= 0 ? overrideShadowChunks : activeTier.maxShadowChunks;
    }

    public static int getEffectiveEntityDist() {
        return overrideEntityDist >= 0 ? overrideEntityDist : activeTier.maxEntityDist;
    }

    public static boolean isCutoutShadowsEnabled() {
        return overrideCutout != null ? overrideCutout : activeTier.cutoutShadows;
    }

    public static boolean isTranslucentShadowsEnabled() {
        return overrideTranslucent != null ? overrideTranslucent : activeTier.translucentShadows;
    }

    public static boolean isBlockEntityShadowsEnabled() {
        return overrideBlockEntities != null ? overrideBlockEntities : activeTier.blockEntityShadows;
    }

    public static boolean isAnyLodActive() {
        return getEffectiveShadowChunks() > 0
            || getEffectiveEntityDist() > 0
            || !isCutoutShadowsEnabled()
            || !isTranslucentShadowsEnabled()
            || !isBlockEntityShadowsEnabled();
    }

    /**
     * Clamps {@code ShadowRenderer.renderDistance} dynamically by chunk count without reloading shaders.
     */
    public static int clampShadowRenderDistance(int currentChunks) {
        int cap = getEffectiveShadowChunks();
        if (cap > 0 && currentChunks > cap) {
            return cap;
        }
        return currentChunks;
    }

    /**
     * Distance-based entity shadow culling inside {@code ShadowRenderer.renderEntities(...)}.
     */
    public static boolean shouldCullShadowEntity(Entity entity, double camX, double camY, double camZ) {
        int maxDist = getEffectiveEntityDist();
        if (maxDist <= 0 || entity == null) {
            return false;
        }
        double dx = entity.getX() - camX;
        double dy = entity.getY() - camY;
        double dz = entity.getZ() - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq > (double) maxDist * (double) maxDist) {
            culledEntities++;
            return true;
        }
        // Visibility culling: skip shadow-map rendering for entities well behind the camera
        // (keeping a 12m safety bubble so shadows cast into view from just behind never pop).
        MinecraftClient mc = MinecraftClient.getInstance();
        Camera cam = (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.getCamera() : null;
        if (cullBehindCamera && distSq > BEHIND_SAFE_RADIUS_SQ && cam != null) {
            Vector3f fwd = cam.getHorizontalPlane();
            double invLen = 1.0 / Math.sqrt(distSq);
            double dot = (dx * fwd.x() + dy * fwd.y() + dz * fwd.z()) * invLen;
            if (dot < BEHIND_DOT_THRESHOLD) {
                culledBehindEntities++;
                culledEntities++;
                return true;
            }
        }
        // Line-of-sight occlusion culling: skip shadow-map rendering for entities strictly hidden
        // behind solid opaque obstacles beyond a 6m safety radius.
        if (cullOccludedEntities && distSq > OCCLUSION_SAFE_RADIUS_SQ && mc != null && mc.world != null) {
            Vec3d from = new Vec3d(camX, camY, camZ);
            Vec3d to = new Vec3d(entity.getX(), entity.getY() + entity.getHeight() * 0.5, entity.getZ());
            BlockHitResult hit = mc.world.raycast(new RaycastContext(
                from, to, RaycastContext.ShapeType.VISUAL, RaycastContext.FluidHandling.NONE, entity
            ));
            if (hit != null && hit.getType() == HitResult.Type.BLOCK) {
                double hitDistSq = hit.getPos().squaredDistanceTo(from);
                if (hitDistSq + 0.5 < distSq) {
                    culledOccludedEntities++;
                    culledEntities++;
                    return true;
                }
            }
        }
        return false;
    }

    public static void recordCulledLayer() {
        culledLayers++;
    }

    /**
     * Called once per client tick when {@code mode == Mode.AUTO}.
     * Adjusts {@link #activeTier} slowly with hysteresis based on live GPU {@code avgMs}.
     */
    public static void onClientTick() {
        // Check sky occlusion every 10 ticks (~0.5s) when LOD + skySkip are enabled.
        if (mode != Mode.OFF && skySkipEnabled) {
            skyCheckCounter++;
            if (skyCheckCounter >= 10) {
                skyCheckCounter = 0;
                updateSkyOcclusionState();
            }
        } else {
            skyOccludedNow = false;
        }

        if (mode != Mode.AUTO) {
            return;
        }
        tickCounter++;
        if (tickCounter < 60) { // evaluate once every 3s to prevent rapid LOD oscillation
            return;
        }
        tickCounter = 0;
        double avgMs = UsoeClientMod.getGpuFrameAvgMs();
        if (avgMs <= 0.1) {
            return;
        }
        double budgetMs = 1000.0 / targetFps;
        Tier[] tiers = Tier.values();
        int idx = activeTier.ordinal();
        if (avgMs > budgetMs * 1.20 && idx < tiers.length - 1) {
            activeTier = tiers[idx + 1];
            ShadowPassCache.invalidateSoft();
            UsoeClientMod.LOGGER.info("[USOE] ShaderLOD AUTO -> {} (avg={}ms > budget={}ms)",
                activeTier, String.format("%.2f", avgMs), String.format("%.2f", budgetMs));
        } else if (avgMs < budgetMs * 0.72 && idx > 0) {
            activeTier = tiers[idx - 1];
            ShadowPassCache.invalidateSoft();
            UsoeClientMod.LOGGER.info("[USOE] ShaderLOD AUTO -> {} (avg={}ms < headroom)",
                activeTier, String.format("%.2f", avgMs));
        }
    }

    private static void updateSkyOcclusionState() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.world == null || mc.player == null) {
            skyOccludedNow = false;
            return;
        }
        ClientWorld world = mc.world;
        BlockPos base = BlockPos.ofFloored(mc.player.getEyePos());
        int maxSky = world.getLightLevel(LightType.SKY, base);
        if (maxSky == 0) maxSky = Math.max(maxSky, world.getLightLevel(LightType.SKY, base.north(4)));
        if (maxSky == 0) maxSky = Math.max(maxSky, world.getLightLevel(LightType.SKY, base.south(4)));
        if (maxSky == 0) maxSky = Math.max(maxSky, world.getLightLevel(LightType.SKY, base.east(4)));
        if (maxSky == 0) maxSky = Math.max(maxSky, world.getLightLevel(LightType.SKY, base.west(4)));
        if (maxSky == 0) maxSky = Math.max(maxSky, world.getLightLevel(LightType.SKY, base.up(3)));
        skyOccludedNow = (maxSky == 0);
    }

    public static String formatStatus() {
        int chunks = getEffectiveShadowChunks();
        int entDist = getEffectiveEntityDist();
        return String.format(
            "mode=%s | tier=%s | target=%dFPS | shadowChunks=%s | entityDist=%s | cutout=%s | trans=%s | blockEnt=%s | behind=%s occ=%s skySkip=%s(%s) | culledEnt=%d (beh=%d occ=%d) skyFrames=%d culledLayers=%d",
            mode, activeTier, targetFps,
            chunks > 0 ? (chunks + "ch") : "pack",
            entDist > 0 ? (entDist + "m") : "pack",
            isCutoutShadowsEnabled() ? "ON" : "OFF",
            isTranslucentShadowsEnabled() ? "ON" : "OFF",
            isBlockEntityShadowsEnabled() ? "ON" : "OFF",
            cullBehindCamera ? "ON" : "OFF",
            cullOccludedEntities ? "ON" : "OFF",
            skySkipEnabled ? "ON" : "OFF",
            skyOccludedNow ? "SKIPPING" : "CLEAR",
            culledEntities, culledBehindEntities, culledOccludedEntities, skippedSkyFrames, culledLayers
        );
    }
}

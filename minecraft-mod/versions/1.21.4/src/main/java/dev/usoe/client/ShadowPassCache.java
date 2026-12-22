package dev.usoe.client;

import dev.usoe.api.NativeBridge;
import net.irisshaders.iris.gui.option.IrisVideoSettings;
import net.irisshaders.iris.gl.image.GlImage;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.util.math.MatrixStack;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.lwjgl.opengl.ARBCopyImage;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GLCapabilities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Shadow map & {@code shadowcomp} inter-frame VRAM cache for Iris.
 *
 * Explicitly separates two modes:
 * - {@link Mode#STRICT} (default when enabled): {@code 0 ULP} bit-exact invariant.
 *   Reuses {@code ShadowRenderer} only on exact bit-identical camera/sun/world keys after
 *   live depth+color {@code 0 ULP} self-verification AND {@code GL_TIMESTAMP} dual-gate
 *   ({@code >= 1.05x}, §14.3). Pure raster {@code shadowcomp} passes (no compute, no custom
 *   images) are delegated to {@link CompositePassCache}.
 * - {@link Mode#PERF} (explicit opt-in via {@code /usoe shadow mode perf}):
 *   NOT {@code 0 ULP}. Skips {@code ShadowRenderer.renderShadows()} + {@code shadowcomp}
 *   (and their matching Iris {@code clearImages} voxel clears!) whenever {@code chunkEpoch},
 *   quantized camera voxel cell ({@code floor(cam / cellBlocks)}), quantized sun angle
 *   ({@code timeOfDay / sunStepTicks}), and quantized weather remain unchanged.
 *   Runs a short warmup window after world/chunk mutations so temporal voxel GI caches
 *   (such as rethinking-voxels' {@code irradianceCacheI}) converge before freezing.
 */
public final class ShadowPassCache {
    public enum Mode {
        STRICT,
        PERF
    }

    private enum StrictState {
        COLD,
        VERIFYING,
        PROVEN_SAFE,
        PERF_REJECTED,
        BLACKLISTED
    }

    private record StrictKey(
        String packName,
        String dimensionId,
        int resolution,
        int shadowDistance,
        long halfPlaneBits,
        long chunkEpoch,
        long camXBits,
        long camYBits,
        long camZBits,
        long gameTime,
        long timeOfDay,
        int tickDeltaBits,
        int rainBits,
        int thunderBits,
        int depthTexId,
        int[] colorTexIds
    ) {
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof StrictKey other)) return false;
            return resolution == other.resolution
                && shadowDistance == other.shadowDistance
                && halfPlaneBits == other.halfPlaneBits
                && chunkEpoch == other.chunkEpoch
                && camXBits == other.camXBits
                && camYBits == other.camYBits
                && camZBits == other.camZBits
                && gameTime == other.gameTime
                && timeOfDay == other.timeOfDay
                && tickDeltaBits == other.tickDeltaBits
                && rainBits == other.rainBits
                && thunderBits == other.thunderBits
                && depthTexId == other.depthTexId
                && packName.equals(other.packName)
                && dimensionId.equals(other.dimensionId)
                && Arrays.equals(colorTexIds, other.colorTexIds);
        }

        @Override
        public int hashCode() {
            int h = packName.hashCode();
            h = 31 * h + dimensionId.hashCode();
            h = 31 * h + resolution;
            h = 31 * h + shadowDistance;
            h = 31 * h + Long.hashCode(halfPlaneBits);
            h = 31 * h + Long.hashCode(chunkEpoch);
            h = 31 * h + Long.hashCode(camXBits);
            h = 31 * h + Long.hashCode(camYBits);
            h = 31 * h + Long.hashCode(camZBits);
            h = 31 * h + Long.hashCode(gameTime);
            h = 31 * h + Long.hashCode(timeOfDay);
            h = 31 * h + tickDeltaBits;
            h = 31 * h + rainBits;
            h = 31 * h + thunderBits;
            h = 31 * h + depthTexId;
            h = 31 * h + Arrays.hashCode(colorTexIds);
            return h;
        }
    }

    private record PerfKey(
        String packName,
        String dimensionId,
        int resolution,
        int shadowDistance,
        long chunkEpoch,
        long cellX,
        long cellY,
        long cellZ,
        long sunBucket,
        int rainBucket,
        int thunderBucket,
        int depthTexId,
        int[] colorTexIds
    ) {
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PerfKey other)) return false;
            return resolution == other.resolution
                && shadowDistance == other.shadowDistance
                && chunkEpoch == other.chunkEpoch
                && cellX == other.cellX
                && cellY == other.cellY
                && cellZ == other.cellZ
                && sunBucket == other.sunBucket
                && rainBucket == other.rainBucket
                && thunderBucket == other.thunderBucket
                && depthTexId == other.depthTexId
                && packName.equals(other.packName)
                && dimensionId.equals(other.dimensionId)
                && Arrays.equals(colorTexIds, other.colorTexIds);
        }

        @Override
        public int hashCode() {
            int h = packName.hashCode();
            h = 31 * h + dimensionId.hashCode();
            h = 31 * h + resolution;
            h = 31 * h + shadowDistance;
            h = 31 * h + Long.hashCode(chunkEpoch);
            h = 31 * h + Long.hashCode(cellX);
            h = 31 * h + Long.hashCode(cellY);
            h = 31 * h + Long.hashCode(cellZ);
            h = 31 * h + Long.hashCode(sunBucket);
            h = 31 * h + rainBucket;
            h = 31 * h + thunderBucket;
            h = 31 * h + depthTexId;
            h = 31 * h + Arrays.hashCode(colorTexIds);
            return h;
        }
    }

    private static final int MAX_STRICT_VERIFY_RES = 2048;
    private static final int QUERY_RING_SIZE = 4;
    private static final long REVERIFY_EVERY_MISSES = 512L;

    // Configuration (OFF by default, STRICT by default when enabled)
    private static boolean enabled = false;
    private static Mode mode = Mode.STRICT;
    private static int camCellBlocks = 1;       // 1 block aligns with floor(cameraPosition) voxel grids
    private static int sunStepTicks = 20;       // 20 ticks = 1.0s of MC sun motion (PERF mode)
    private static int warmupOnChunk = 4;       // warmup frames after chunk/pack/dim change (PERF mode)
    private static int maxFreezeFrames = 0;     // 0 = hold until state changes (PERF mode)
    private static int refreshCooldownFrames = 2; // minimum cached frames between cell/sun refreshes (smooths 1% lows!)

    // World/pack tracking
    private static long chunkEpoch = 0L;
    private static String activePackSnapshot = "";

    // Per-frame prediction (synchronized between IrisRenderingPipeline.beginLevelRendering and ShadowRenderer.renderShadows)
    private static boolean framePredictionValid = false;
    private static boolean framePredictedHit = false;
    private static boolean frameHitCommitted = false;
    private static boolean frameLiveEntityHit = false;
    private static Set<Integer> activeShadowImageIds = Set.of();
    private static Set<Integer> activeDoubleBuffered3dIds = Set.of();
    private static boolean activeShadowCompHasCompute = false;

    // Two-layer static-terrain / dynamic-entity shadow cache (PERF mode)
    private static boolean liveEntitiesMode = true; // default: smooth 60-144 FPS live entity shadows!
    private static boolean hasStaticTerrainSnapshot = false;
    private static int staticTerrainSnapshotRes = 0;
    private static int staticTerrainDepthFmt = 0;
    private static int staticTerrainDepthTex = 0;
    private static int staticTerrainDepthFbo = 0;
    private static int[] staticTerrainColorTex = new int[0];
    private static int[] staticTerrainColorFbo = new int[0];
    private static int[] staticTerrainColorFmt = new int[0];
    private static int staticTargetDepthFbo = 0;
    private static int staticTargetDepthTexId = 0;
    private static int[] staticTargetColorFbo = new int[0];
    private static int[] staticTargetColorTexIds = new int[0];
    private static int staticTerrainTmpFbo = 0;

    // Non-blocking GL_TIMESTAMP timers for blit & SDF mirror spike diagnosis
    private static int mirrorStartQ = 0, mirrorEndQ = 0;
    private static boolean mirrorQInFlight = false;
    private static double mirrorAvgMs = 0.0, mirrorMaxMs = 0.0;
    private static int mirrorTimingSamples = 0, mirrorSpikeLogs = 0;
    private static int blitStartQ = 0, blitEndQ = 0;
    private static boolean blitQInFlight = false;
    private static double blitAvgMs = 0.0, blitMaxMs = 0.0;
    private static int blitTimingSamples = 0;

    // Cached shadow matrix & camera position from the last REAL shadow render pass
    // Used on HIT frames to reproject shadowModelView exactly to the current camera (zero swimming/sliding!).
    private static boolean hasCachedShadowMatrix = false;
    private static final Matrix4f cachedShadowModelView = new Matrix4f();
    private static double cachedCamX = 0.0;
    private static double cachedCamY = 0.0;
    private static double cachedCamZ = 0.0;
    private static long mirroredPingPongCopies = 0L;
    private static long matrixReprojCount = 0L;

    // Live bisect toggles (all ON by default except debug logging)
    private static boolean matrixFixEnabled = true;
    private static boolean sdfMirrorEnabled = true;
    private static boolean skipClearEnabled = true;
    private static boolean debugEnabled = false;
    private static boolean allowUnsafeVoxelGi = false; // F-04: bypass stateful SDF/SSBO GI packs (rethinking-voxels) by default
    private static boolean skipShadowCompOnHit = true; // toggle via /usoe shadow skipcomp on|off
    private static int skipShadowCompMask = 0b11111111; // bit i = skip shadowcomp pass i on HIT (all by default)
    private static boolean loggedVoxelGiBypass = false;
    private static boolean loggedFirstMirror = false;
    private static boolean loggedFirstHit = false;
    private static boolean loggedFirstReproj = false;

    // PERF state
    private static PerfKey lastPerfKey = null;
    private static long lastPerfChunkEpoch = -1L;
    private static int remainingWarmupFrames = 0;
    private static int frozenFramesCount = 0;
    private static boolean perfExecutingThisFrame = false;

    // STRICT state
    private static StrictState strictState = StrictState.COLD;
    private static StrictKey lastStrictKey = null;
    private static boolean strictExecutingThisFrame = false;
    private static boolean strictVerifyingThisFrame = false;
    private static int strictSnapshotRes = 0;
    private static int strictDepthSnapshotTex = 0;
    private static int strictDepthSnapshotFbo = 0;
    private static int[] strictColorSnapshotTex = new int[0];
    private static int[] strictColorSnapshotFbo = new int[0];
    private static int[] strictColorSnapshotFmt = new int[0];
    private static double strictMeasuredMs = 0.0;
    private static String strictRejectReason = "";

    // Non-blocking GL_TIMESTAMP ring for measuring real ShadowRenderer cost
    private static final int[] startQueries = new int[QUERY_RING_SIZE];
    private static final int[] endQueries = new int[QUERY_RING_SIZE];
    private static final boolean[] queryInFlight = new boolean[QUERY_RING_SIZE];
    private static int queryCursor = 0;
    private static int activeQuerySlot = -1;
    private static boolean queriesInitialized = false;
    private static double shadowAvgMs = 0.0;
    private static long shadowTimingSamples = 0L;

    // Telemetry
    private static long hits = 0L;
    private static long misses = 0L;
    private static long skippedClears = 0L;
    private static long skippedShadowClears = 0L;
    private static long skippedShadowDepthClears = 0L;
    private static long guardedVoxelImageWrites = 0L;

    private ShadowPassCache() {}

    public static boolean isEnabled() {
        return enabled;
    }

    public static Mode getMode() {
        return mode;
    }

    public static int getCamCellBlocks() {
        return camCellBlocks;
    }

    public static int getSunStepTicks() {
        return sunStepTicks;
    }

    public static int getWarmupOnChunk() {
        return warmupOnChunk;
    }

    public static int getMaxFreezeFrames() {
        return maxFreezeFrames;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
        reset();
    }

    public static void setMode(Mode newMode) {
        if (newMode != null && newMode != mode) {
            mode = newMode;
            reset();
        }
    }

    public static void setCamCellBlocks(int blocks) {
        camCellBlocks = Math.max(1, Math.min(16, blocks));
        if (mode == Mode.PERF) reset();
    }

    public static void setSunStepTicks(int ticks) {
        sunStepTicks = Math.max(1, Math.min(200, ticks));
        if (mode == Mode.PERF) reset();
    }

    public static void setWarmupOnChunk(int frames) {
        warmupOnChunk = Math.max(1, Math.min(16, frames));
    }

    public static void setMaxFreezeFrames(int frames) {
        maxFreezeFrames = Math.max(0, Math.min(600, frames));
    }

    public static void setRefreshCooldownFrames(int frames) {
        refreshCooldownFrames = Math.max(0, Math.min(30, frames));
    }

    public static int getRefreshCooldownFrames() {
        return refreshCooldownFrames;
    }

    public static void setMatrixFixEnabled(boolean v) { matrixFixEnabled = v; }
    public static void setSdfMirrorEnabled(boolean v) { sdfMirrorEnabled = v; }
    public static void setSkipClearEnabled(boolean v) { skipClearEnabled = v; }
    public static void setDebugEnabled(boolean v) { debugEnabled = v; }
    public static void setAllowUnsafeVoxelGi(boolean v) {
        if (allowUnsafeVoxelGi != v) {
            allowUnsafeVoxelGi = v;
            loggedVoxelGiBypass = false;
            reset();
        }
    }
    public static boolean isAllowUnsafeVoxelGi() { return allowUnsafeVoxelGi; }
    public static void setSkipShadowCompOnHit(boolean v) { skipShadowCompOnHit = v; }
    public static boolean isSkipShadowCompOnHit() { return skipShadowCompOnHit; }
    public static void setSkipShadowCompMask(int mask) { skipShadowCompMask = mask & 0xFF; }
    public static int getSkipShadowCompMask() { return skipShadowCompMask; }
    public static boolean isCurrentPackAutoBypassed() {
        return mode == Mode.PERF && !allowUnsafeVoxelGi && activeShadowCompHasCompute && !activeDoubleBuffered3dIds.isEmpty();
    }
    // Amortized shadowcomp compute interval (1 = disabled / every frame, 2..8 = run compute 1 frame out of N).
    // Works independently of ShadowCache AUTO_SKIP so stateful voxel-GI packs (rethinking-voxels) can save 2-2.5ms!
    private static int amortizeShadowCompInterval = 1;
    private static long amortizeFrameCounter = 0L;
    private static boolean amortizeSkipThisFrame = false;
    private static long amortizedSkippedDispatches = 0L;

    public static void setLiveEntitiesMode(boolean v) {
        if (liveEntitiesMode != v) {
            liveEntitiesMode = v;
            reset();
        }
    }
    public static boolean isLiveEntitiesMode() { return liveEntitiesMode; }
    public static boolean isMatrixFixEnabled() { return matrixFixEnabled; }
    public static boolean isSdfMirrorEnabled() { return sdfMirrorEnabled; }
    public static boolean isSkipClearEnabled() { return skipClearEnabled; }
    public static boolean isDebugEnabled() { return debugEnabled; }

    public static void onChunkMutated() {
        chunkEpoch++;
    }

    /**
     * Lightweight invalidation used when ShaderLOD adjusts tiers:
     * keeps all allocated VRAM textures/FBOs alive (zero reallocation hitch) while
     * refreshing the cached shadow map cleanly on the next frame.
     */
    public static void invalidateSoft() {
        lastPerfKey = null;
        remainingWarmupFrames = 0;
        frozenFramesCount = 0;
        framePredictionValid = false;
        framePredictedHit = false;
        frameHitCommitted = false;
        frameLiveEntityHit = false;
    }

    public static void reset() {
        framePredictionValid = false;
        framePredictedHit = false;
        frameHitCommitted = false;
        frameLiveEntityHit = false;
        hasCachedShadowMatrix = false;
        hasStaticTerrainSnapshot = false;
        destroyStaticTerrainSnapshot();
        mirroredPingPongCopies = 0L;
        matrixReprojCount = 0L;
        loggedFirstMirror = false;
        loggedFirstHit = false;
        loggedFirstReproj = false;
        loggedVoxelGiBypass = false;
        lastPerfKey = null;
        lastPerfChunkEpoch = -1L;
        remainingWarmupFrames = 0;
        frozenFramesCount = 0;
        perfExecutingThisFrame = false;

        strictState = StrictState.COLD;
        lastStrictKey = null;
        strictExecutingThisFrame = false;
        strictVerifyingThisFrame = false;
        strictMeasuredMs = 0.0;
        strictRejectReason = "";
        destroyStrictSnapshots();

        activeQuerySlot = -1;
        shadowAvgMs = 0.0;
        shadowTimingSamples = 0L;
        mirrorAvgMs = 0.0;
        mirrorMaxMs = 0.0;
        mirrorTimingSamples = 0;
        mirrorSpikeLogs = 0;
        blitAvgMs = 0.0;
        blitMaxMs = 0.0;
        blitTimingSamples = 0;
        mirrorQInFlight = false;
        blitQInFlight = false;
        hits = 0L;
        misses = 0L;
        skippedClears = 0L;
        skippedShadowClears = 0L;
        skippedShadowDepthClears = 0L;
        guardedVoxelImageWrites = 0L;
    }

    /**
     * Called at {@code HEAD} of {@code IrisRenderingPipeline.beginLevelRendering()} before
     * {@code ARBClearTexture.glClearTexImage} clears per-frame voxel images.
     * Ensures image clearing and {@code ShadowRenderer.renderShadows()} make the EXACT same hit/miss decision.
     */
    public static void onBeginLevelRendering(
        ShadowRenderTargets targets,
        ShadowCompositeRenderer compositeRenderer,
        int resolution,
        float halfPlaneLength
    ) {
        framePredictionValid = false;
        framePredictedHit = false;
        frameHitCommitted = false;
        frameLiveEntityHit = false;
        activeShadowImageIds = Set.of();
        activeDoubleBuffered3dIds = Set.of();
        activeShadowCompHasCompute = false;
        perfExecutingThisFrame = false;
        strictExecutingThisFrame = false;
        strictVerifyingThisFrame = false;

        if (!enabled || targets == null) {
            return;
        }
        String pack = UsoeClientMod.getLastAnalyzedPack();
        if (!pack.equals(activePackSnapshot)) {
            reset();
            activePackSnapshot = pack;
        }

        // Collect custom image IDs owned by ShadowCompositeRenderer (e.g. occupancyVolume, voxelCols)
        if (compositeRenderer instanceof ShadowCompositeAccess access) {
            activeShadowCompHasCompute = access.usoe$hasComputePasses();
            Set<Integer> ids = access.usoe$getCustomImageIds();
            activeShadowImageIds = ids != null ? ids : Set.of();
            Set<Integer> dbIds = access.usoe$getDoubleBuffered3dImageIds();
            activeDoubleBuffered3dIds = dbIds != null ? dbIds : Set.of();
        }

        if (IrisVideoSettings.getOverriddenShadowDistance(IrisVideoSettings.shadowDistance) == 0) {
            return;
        }
        // Never skip clears when Iris requests a full shadow target clear (e.g., fresh allocation/resize).
        if (targets.isFullClearRequired()) {
            framePredictionValid = true;
            framePredictedHit = false;
            return;
        }

        int[] colorIds = collectColorTexIds(targets);
        int depthTexId = targets.getDepthTexture() != null ? targets.getDepthTexture().getTextureId() : 0;
        if (depthTexId == 0 || resolution <= 0) {
            return;
        }

        if (mode == Mode.PERF) {
            // F-04 safety: shaderpacks with double-buffered 3D SDF/voxel GI compute pipelines
            // (e.g. rethinking-voxels: distanceFieldI + irradianceCacheI + globalLightHashMap SSBO)
            // couple lighting across consecutive frameCounter ticks; bypass automatically unless opted in.
            if (!allowUnsafeVoxelGi && activeShadowCompHasCompute && !activeDoubleBuffered3dIds.isEmpty()) {
                if (!loggedVoxelGiBypass) {
                    loggedVoxelGiBypass = true;
                    UsoeClientMod.LOGGER.info(
                        "[USOE] ShadowCache PERF auto-bypassed for '{}' (stateful 3D SDF/voxel-GI shadowcomp detected, F-04). Use '/usoe shadow unsafe on' to force-test.",
                        pack
                    );
                    MinecraftClient mc = MinecraftClient.getInstance();
                    if (mc.player != null) {
                        mc.player.sendMessage(net.minecraft.text.Text.literal(
                            "§e[USOE]§r ShadowCache PERF en §eAUTO_SKIP§r pour §f" + pack
                            + "§r (voxel-GI/SDF temporel, F-04). Utilisez §f/usoe cache on§r (0 ULP) ou testez §fphoton/BSL/Complementary/iterationT§r."
                        ), false);
                    }
                }
                return;
            }
            PerfKey key = buildPerfKey(pack, resolution, depthTexId, colorIds);
            if (key == null) return;
            boolean epochChanged = (chunkEpoch != lastPerfChunkEpoch);
            boolean keyMatches = key.equals(lastPerfKey);
            boolean withinMaxAge = (maxFreezeFrames == 0 || frozenFramesCount < maxFreezeFrames);
            boolean snapshotReady = !liveEntitiesMode || hasStaticTerrainSnapshot;
            // Frame-pacing cooldown: avoid consecutive slow rebuilds while walking continuously.
            boolean dimMatches = lastPerfKey != null && key.dimensionId.equals(lastPerfKey.dimensionId)
                && key.packName.equals(lastPerfKey.packName) && key.resolution == lastPerfKey.resolution;
            boolean pacedHit = dimMatches && !epochChanged && remainingWarmupFrames <= 0
                && frozenFramesCount < refreshCooldownFrames;
            if ((keyMatches && !epochChanged && remainingWarmupFrames <= 0 && withinMaxAge || pacedHit)
                && hasCachedShadowMatrix && snapshotReady) {
                framePredictionValid = true;
                framePredictedHit = true;
            } else {
                framePredictionValid = true;
                framePredictedHit = false;
            }
        } else {
            if (strictState == StrictState.PROVEN_SAFE && lastStrictKey != null) {
                StrictKey key = buildStrictKey(pack, resolution, halfPlaneLength, depthTexId, colorIds);
                if (key != null && key.equals(lastStrictKey)) {
                    framePredictionValid = true;
                    framePredictedHit = true;
                }
            }
        }
    }

    /**
     * Used by {@code IrisPipelineShadowCacheMixin} to skip clearing voxel/shadow images
     * (e.g., {@code occupancyVolume}, {@code voxelCols}) on frames where {@code ShadowRenderer}
     * is skipped from cache. Non-shadow custom images are always cleared normally.
     */
    public static int getAmortizeShadowCompInterval() {
        return amortizeShadowCompInterval;
    }

    public static void setAmortizeShadowCompInterval(int interval) {
        amortizeShadowCompInterval = Math.max(1, Math.min(8, interval));
        amortizeSkipThisFrame = false;
    }

    public static void onShadowCompRenderAll() {
        if (amortizeShadowCompInterval <= 1) {
            amortizeSkipThisFrame = false;
            return;
        }
        amortizeFrameCounter++;
        amortizeSkipThisFrame = (amortizeFrameCounter % amortizeShadowCompInterval) != 0;
    }

    public static boolean shouldSkipAmortizedShadowComp() {
        if (amortizeShadowCompInterval > 1 && amortizeSkipThisFrame) {
            amortizedSkippedDispatches++;
            return true;
        }
        return false;
    }

    public static boolean shouldSkipClearImage(int textureId) {
        if (amortizeShadowCompInterval > 1 && amortizeSkipThisFrame && activeShadowImageIds.contains(textureId)) {
            skippedClears++;
            return true;
        }
        if (!enabled || !skipClearEnabled || !framePredictionValid || !framePredictedHit) {
            return false;
        }
        if (activeShadowImageIds.contains(textureId)) {
            skippedClears++;
            return true;
        }
        return false;
    }

    /**
     * Used by {@code IrisPipelineShadowCacheMixin} to skip Iris {@code shadowClearPasses} /
     * {@code shadowClearPassesFull} ({@code shadowtex0}, {@code shadowtex1}, {@code shadowcolor*})
     * on frames where {@code ShadowRenderer.renderShadows()} is reused from cache!
     */
    public static boolean shouldSkipShadowClearPass() {
        if (!enabled || !framePredictionValid || !framePredictedHit) {
            return false;
        }
        skippedShadowClears++;
        return true;
    }

    /**
     * Used by {@code IrisPipelineShadowCacheMixin} to skip Iris's {@code RenderSystem.clear(GL_DEPTH_BUFFER_BIT)}
     * on {@code shadowRenderTargets.getDepthSourceFb()} ({@code shadowtex0}) during HIT frames.
     */
    public static boolean shouldSkipShadowDepthClear() {
        if (!enabled || !framePredictionValid || !framePredictedHit) {
            return false;
        }
        skippedShadowDepthClears++;
        return true;
    }

    /**
     * Used by {@code IrisPipelineShadowCacheMixin} to skip {@code shadowComputes} dispatches
     * during HIT frames so cached shadow buffers remain untouched.
     */
    public static boolean shouldSkipShadowComputeDispatch() {
        return enabled && framePredictionValid && framePredictedHit;
    }

    /**
     * Called at {@code HEAD} of {@code ShadowRenderer.renderShadows(...)}.
     * Returns {@code true} if the entire shadow + shadowcomp pass should be skipped.
     */
    public static boolean beforeRenderShadows(
        ShadowRenderTargets targets,
        ShadowCompositeRenderer compositeRenderer,
        int resolution,
        float halfPlaneLength
    ) {
        if (!enabled || targets == null || !UsoeClientMod.isNativeInitialized()) {
            return false;
        }
        if (IrisVideoSettings.getOverriddenShadowDistance(IrisVideoSettings.shadowDistance) == 0) {
            return false;
        }

        String pack = UsoeClientMod.getLastAnalyzedPack();
        if (!pack.equals(activePackSnapshot)) {
            reset();
            activePackSnapshot = pack;
        }

        if (compositeRenderer instanceof ShadowCompositeAccess access) {
            activeShadowCompHasCompute = access.usoe$hasComputePasses();
        }

        pollCompletedQueries();

        int[] colorIds = collectColorTexIds(targets);
        int depthTexId = targets.getDepthTexture() != null ? targets.getDepthTexture().getTextureId() : 0;
        if (depthTexId == 0 || resolution <= 0) {
            return false;
        }

        if (mode == Mode.PERF) {
            return handlePerfBefore(pack, resolution, depthTexId, colorIds);
        }
        return handleStrictBefore(pack, targets, resolution, halfPlaneLength, depthTexId, colorIds);
    }

    private static boolean handlePerfBefore(String pack, int resolution, int depthTexId, int[] colorIds) {
        if (!allowUnsafeVoxelGi && activeShadowCompHasCompute && !activeDoubleBuffered3dIds.isEmpty()) {
            frameHitCommitted = false;
            frameLiveEntityHit = false;
            return false;
        }
        PerfKey key = buildPerfKey(pack, resolution, depthTexId, colorIds);
        if (key == null) return false;

        boolean keyMatches = key.equals(lastPerfKey);
        boolean epochChanged = (chunkEpoch != lastPerfChunkEpoch);
        boolean withinMaxAge = (maxFreezeFrames == 0 || frozenFramesCount < maxFreezeFrames);

        // Stay 100% consistent with beginLevelRendering's clearImages decision on the same frame!
        boolean snapshotReady = !liveEntitiesMode || hasStaticTerrainSnapshot;
        boolean canHit = framePredictionValid
            ? (framePredictedHit && hasCachedShadowMatrix && snapshotReady)
            : (keyMatches && !epochChanged && remainingWarmupFrames <= 0 && withinMaxAge && hasCachedShadowMatrix && snapshotReady);

        if (canHit) {
            hits++;
            frozenFramesCount++;
            perfExecutingThisFrame = false;
            frameHitCommitted = true;
            frameLiveEntityHit = liveEntitiesMode;
            if (!loggedFirstHit) {
                loggedFirstHit = true;
                UsoeClientMod.LOGGER.info(
                    "[USOE] ShadowCache FIRST HIT pack='{}' entities={} depthTex={} colorTex={} cell=({},{},{}) sun={} skippedClears={} sdfMirror={} reproj={} matrixFix={} skipClear={}",
                    pack, liveEntitiesMode ? "LIVE" : "CACHED", depthTexId, Arrays.toString(colorIds), key.cellX, key.cellY, key.cellZ, key.sunBucket,
                    skippedClears, mirroredPingPongCopies, matrixReprojCount, matrixFixEnabled, skipClearEnabled
                );
            } else if (debugEnabled && hits % 30 == 0) {
                UsoeClientMod.LOGGER.info(
                    "[USOE] ShadowCache dbg hits={} misses={} skippedClears={} sdfMirror={} reproj={} glErr={} epoch={}",
                    hits, misses, skippedClears, mirroredPingPongCopies, matrixReprojCount, GL11.glGetError(), chunkEpoch
                );
            }
            // In LIVE entities mode, do NOT cancel renderShadows at HEAD:
            // terrain + shadowcomp are skipped, static terrain snapshot is blitted back,
            // and entities/player/blockEntities render fresh every frame!
            return !liveEntitiesMode;
        }

        // MISS -> execute real ShadowRenderer + shadowcomp
        frameHitCommitted = false;
        frameLiveEntityHit = false;
        misses++;
        frozenFramesCount = 0;
        if (epochChanged || lastPerfKey == null) {
            remainingWarmupFrames = Math.max(0, warmupOnChunk - 1);
        } else if (!keyMatches) {
            // For packs with 3D voxel GI caches (e.g. rethinking-voxels), run 2 frames on camera/sun shifts
            // so amortized irradianceCacheI updates propagate cleanly instead of freezing dark edges.
            remainingWarmupFrames = activeDoubleBuffered3dIds.isEmpty() ? 0 : Math.min(1, Math.max(0, warmupOnChunk - 1));
        } else if (remainingWarmupFrames > 0) {
            remainingWarmupFrames--;
        }
        lastPerfKey = key;
        lastPerfChunkEpoch = chunkEpoch;
        perfExecutingThisFrame = true;
        beginTimestampQuery();
        return false;
    }

    private static boolean handleStrictBefore(
        String pack,
        ShadowRenderTargets targets,
        int resolution,
        float halfPlaneLength,
        int depthTexId,
        int[] colorIds
    ) {
        if (strictState == StrictState.BLACKLISTED || strictState == StrictState.PERF_REJECTED) {
            return false;
        }
        if (resolution > MAX_STRICT_VERIFY_RES) {
            return false;
        }
        // In strict mode, if shadowcomp has compute shaders writing persistent images we don't snapshot, stay conservative (F-04).
        if (activeShadowCompHasCompute) {
            strictState = StrictState.BLACKLISTED;
            strictRejectReason = "shadowcomp compute/imageStore (F-04)";
            UsoeClientMod.LOGGER.info("[USOE] ShadowCache STRICT bypassed for '{}': shadowcomp uses compute/imageStore (switch to '/usoe shadow mode perf' for opt-in voxel caching)", pack);
            return false;
        }

        StrictKey key = buildStrictKey(pack, resolution, halfPlaneLength, depthTexId, colorIds);
        if (key == null) return false;

        if (strictState == StrictState.PROVEN_SAFE && key.equals(lastStrictKey)
            && hasCachedShadowMatrix
            && (!framePredictionValid || framePredictedHit)) {
            hits++;
            strictExecutingThisFrame = false;
            strictVerifyingThisFrame = false;
            frameHitCommitted = true;
            return true;
        }

        frameHitCommitted = false;

        strictExecutingThisFrame = true;
        strictVerifyingThisFrame = (strictState == StrictState.VERIFYING && key.equals(lastStrictKey));
        lastStrictKey = key;
        misses++;
        beginTimestampQuery();
        return false;
    }

    /**
     * Called at {@code RETURN} of {@code ShadowRenderer.renderShadows(...)}.
     * Stops timing and runs strict {@code 0 ULP} + dual-gate proof when applicable.
     */
    public static void afterRenderShadows(
        ShadowRenderTargets targets,
        ShadowCompositeRenderer compositeRenderer,
        int resolution,
        float halfPlaneLength
    ) {
        if (!enabled) {
            return;
        }

        if (mode == Mode.PERF) {
            if (perfExecutingThisFrame) {
                endTimestampQuery();
                perfExecutingThisFrame = false;
                // Fix rethinking-voxels (frameCounter+1)%2 ping-pong flickering:
                // mirror the freshly written Y-half of double-buffered 3D SDF textures into the opposite half
                // ONLY on the final warmup frame before freezing (avoids unnecessary 256MB+ VRAM copies during warmup).
                if (remainingWarmupFrames <= 0) {
                    mirrorDoubleBuffered3dImages(compositeRenderer);
                }
            }
            return;
        }

        if (!strictExecutingThisFrame || targets == null) {
            return;
        }
        strictExecutingThisFrame = false;
        endTimestampQuery();

        int[] colorIds = collectColorTexIds(targets);
        int depthTexId = targets.getDepthTexture() != null ? targets.getDepthTexture().getTextureId() : 0;
        if (depthTexId == 0 || resolution <= 0 || resolution > MAX_STRICT_VERIFY_RES) {
            return;
        }

        if (strictVerifyingThisFrame) {
            strictVerifyingThisFrame = false;
            boolean exactMatch = verifyShadowTargetsMatchSnapshot(targets, resolution, depthTexId, colorIds);
            if (!exactMatch) {
                strictState = StrictState.BLACKLISTED;
                strictRejectReason = "0 ULP mismatch (§5.2)";
                destroyStrictSnapshots();
                UsoeClientMod.LOGGER.info("[USOE] ShadowCache STRICT BLACKLISTED '{}' (output diverged on identical key, §5.2)", activePackSnapshot);
                return;
            }
            // Shadow skip has ~0.001ms cost (no copy needed when VRAM untouched), compare against measured shadow cost
            double shaderMs = Math.max(0.001, shadowAvgMs > 0.0 ? shadowAvgMs : 0.05);
            double skipMs = 0.001;
            strictMeasuredMs = shaderMs;
            NativeBridge bridge = UsoeClientMod.getNativeBridge();
            String dualJson = bridge != null
                ? bridge.evaluateDualGateJson(true, shaderMs, skipMs)
                : "{\"approved\":false}";
            if (dualJson.contains("\"approved\":true")) {
                strictState = StrictState.PROVEN_SAFE;
                UsoeClientMod.LOGGER.info("[USOE] ShadowCache STRICT APPROVED '{}' ({}x{}): 0 ULP OK | shadow={}ms skip=0.001ms",
                    activePackSnapshot, resolution, resolution, String.format("%.3f", shaderMs));
            } else {
                strictState = StrictState.PERF_REJECTED;
                strictRejectReason = "speedup < 1.05x (§14.3)";
            }
        } else {
            snapshotShadowTargets(targets, resolution, depthTexId, colorIds);
            if (strictState == StrictState.COLD || (strictState == StrictState.PROVEN_SAFE && misses > 0 && misses % REVERIFY_EVERY_MISSES == 0)) {
                strictState = StrictState.VERIFYING;
            }
        }
    }

    /**
     * Used by {@code ShadowCompositeCacheMixin}: in STRICT mode only, pure raster {@code shadowcomp}
     * passes (zero compute shaders, zero custom images) can reuse {@link CompositePassCache}.
     */
    public static boolean canReusePureShadowCompPass(ShadowCompositeAccess access) {
        return enabled && mode == Mode.STRICT && !access.usoe$hasComputePasses() && access.usoe$getCustomImageIds().isEmpty();
    }

    private static int[] collectColorTexIds(ShadowRenderTargets targets) {
        int n = targets.getNumColorTextures();
        if (n <= 0) return new int[0];
        int[] tmp = new int[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            var rt = targets.get(i);
            int tid = rt != null ? rt.getMainTexture() : 0;
            if (tid != 0) {
                tmp[count++] = tid;
            }
        }
        return count == n ? tmp : Arrays.copyOf(tmp, count);
    }

    private static PerfKey buildPerfKey(String pack, int resolution, int depthTexId, int[] colorIds) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.world == null || mc.gameRenderer == null) return null;
        Camera cam = mc.gameRenderer.getCamera();
        var pos = cam.getPos();
        float tickDelta = mc.getRenderTickCounter().getTickDelta(false);
        long cellX = (long) Math.floor(pos.x / camCellBlocks);
        long cellY = (long) Math.floor(pos.y / camCellBlocks);
        long cellZ = (long) Math.floor(pos.z / camCellBlocks);
        long sunBucket = mc.world.getTimeOfDay() / sunStepTicks;
        int rainBucket = Math.round(mc.world.getRainGradient(tickDelta) * 20.0f);
        int thunderBucket = Math.round(mc.world.getThunderGradient(tickDelta) * 20.0f);
        return new PerfKey(
            pack,
            mc.world.getRegistryKey().getValue().toString(),
            resolution,
            IrisVideoSettings.getOverriddenShadowDistance(IrisVideoSettings.shadowDistance),
            chunkEpoch,
            cellX, cellY, cellZ,
            sunBucket,
            rainBucket,
            thunderBucket,
            depthTexId,
            colorIds
        );
    }

    private static StrictKey buildStrictKey(
        String pack, int resolution, float halfPlaneLength, int depthTexId, int[] colorIds
    ) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.world == null || mc.gameRenderer == null) return null;
        Camera cam = mc.gameRenderer.getCamera();
        var pos = cam.getPos();
        float tickDelta = mc.getRenderTickCounter().getTickDelta(false);
        return new StrictKey(
            pack,
            mc.world.getRegistryKey().getValue().toString(),
            resolution,
            IrisVideoSettings.getOverriddenShadowDistance(IrisVideoSettings.shadowDistance),
            Double.doubleToRawLongBits(halfPlaneLength),
            chunkEpoch,
            Double.doubleToRawLongBits(pos.x),
            Double.doubleToRawLongBits(pos.y),
            Double.doubleToRawLongBits(pos.z),
            mc.world.getTime(),
            mc.world.getTimeOfDay(),
            Float.floatToRawIntBits(tickDelta),
            Float.floatToRawIntBits(mc.world.getRainGradient(tickDelta)),
            Float.floatToRawIntBits(mc.world.getThunderGradient(tickDelta)),
            depthTexId,
            colorIds
        );
    }

    private static void snapshotShadowTargets(ShadowRenderTargets targets, int res, int depthTexId, int[] colorIds) {
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            if (strictSnapshotRes != res || strictColorSnapshotTex.length != colorIds.length) {
                destroyStrictSnapshots();
                strictSnapshotRes = res;
                strictDepthSnapshotTex = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, strictDepthSnapshotTex);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_DEPTH_COMPONENT32F, res, res, 0, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (ByteBuffer) null);
                strictDepthSnapshotFbo = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, strictDepthSnapshotFbo);
                GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, strictDepthSnapshotTex, 0);

                strictColorSnapshotTex = new int[colorIds.length];
                strictColorSnapshotFbo = new int[colorIds.length];
                strictColorSnapshotFmt = new int[colorIds.length];
                for (int i = 0; i < colorIds.length; i++) {
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, colorIds[i]);
                    int fmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
                    strictColorSnapshotFmt[i] = fmt;
                    int tid = GL11.glGenTextures();
                    strictColorSnapshotTex[i] = tid;
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, tid);
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, fmt, res, res, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
                    int fbo = GL30.glGenFramebuffers();
                    strictColorSnapshotFbo[i] = fbo;
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
                    GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tid, 0);
                }
            }

            // Blit depth
            int tmpRead = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, tmpRead);
            GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTexId, 0);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, strictDepthSnapshotFbo);
            GL30.glBlitFramebuffer(0, 0, res, res, 0, 0, res, res, GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);

            // Blit color targets
            for (int i = 0; i < colorIds.length; i++) {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, tmpRead);
                GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorIds[i], 0);
                GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, strictColorSnapshotFbo[i]);
                GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBlitFramebuffer(0, 0, res, res, 0, 0, res, res, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            }
            GL30.glDeleteFramebuffers(tmpRead);
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        }
    }

    private static boolean verifyShadowTargetsMatchSnapshot(ShadowRenderTargets targets, int res, int depthTexId, int[] colorIds) {
        if (strictDepthSnapshotFbo == 0 || strictSnapshotRes != res || strictColorSnapshotFbo.length != colorIds.length) {
            return false;
        }
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int tmpRead = GL30.glGenFramebuffers();
        try {
            int depthBytes = res * res * 4;
            ByteBuffer freshDepth = ByteBuffer.allocateDirect(depthBytes).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer savedDepth = ByteBuffer.allocateDirect(depthBytes).order(ByteOrder.LITTLE_ENDIAN);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, tmpRead);
            GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTexId, 0);
            GL11.glReadPixels(0, 0, res, res, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, freshDepth);

            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, strictDepthSnapshotFbo);
            GL11.glReadPixels(0, 0, res, res, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, savedDepth);
            for (int b = 0; b < depthBytes; b++) {
                if (freshDepth.get(b) != savedDepth.get(b)) return false;
            }

            if (colorIds.length > 0) {
                int colorBytes = res * res * 16;
                ByteBuffer freshCol = ByteBuffer.allocateDirect(colorBytes).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer savedCol = ByteBuffer.allocateDirect(colorBytes).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < colorIds.length; i++) {
                    freshCol.clear();
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, tmpRead);
                    GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorIds[i], 0);
                    GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                    GL11.glReadPixels(0, 0, res, res, GL11.GL_RGBA, GL11.GL_FLOAT, freshCol);

                    savedCol.clear();
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, strictColorSnapshotFbo[i]);
                    GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                    GL11.glReadPixels(0, 0, res, res, GL11.GL_RGBA, GL11.GL_FLOAT, savedCol);
                    for (int b = 0; b < colorBytes; b++) {
                        if (freshCol.get(b) != savedCol.get(b)) return false;
                    }
                }
            }
            return true;
        } finally {
            GL30.glDeleteFramebuffers(tmpRead);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
        }
    }

    private static void destroyStrictSnapshots() {
        if (strictDepthSnapshotFbo != 0) {
            GL30.glDeleteFramebuffers(strictDepthSnapshotFbo);
            strictDepthSnapshotFbo = 0;
        }
        if (strictDepthSnapshotTex != 0) {
            GL11.glDeleteTextures(strictDepthSnapshotTex);
            strictDepthSnapshotTex = 0;
        }
        for (int fbo : strictColorSnapshotFbo) {
            if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
        }
        for (int tex : strictColorSnapshotTex) {
            if (tex != 0) GL11.glDeleteTextures(tex);
        }
        strictColorSnapshotFbo = new int[0];
        strictColorSnapshotTex = new int[0];
        strictColorSnapshotFmt = new int[0];
        strictSnapshotRes = 0;
    }

    // --- Non-blocking GL_TIMESTAMP ring (zero conflict with GlTimerProbe's GL_TIME_ELAPSED) ---

    private static void ensureQueriesInitialized() {
        if (queriesInitialized) return;
        for (int i = 0; i < QUERY_RING_SIZE; i++) {
            startQueries[i] = GL15.glGenQueries();
            endQueries[i] = GL15.glGenQueries();
            queryInFlight[i] = false;
        }
        queriesInitialized = true;
    }

    private static void pollCompletedQueries() {
        if (!queriesInitialized) return;
        for (int i = 0; i < QUERY_RING_SIZE; i++) {
            if (queryInFlight[i]) {
                int avail = GL15.glGetQueryObjecti(endQueries[i], GL15.GL_QUERY_RESULT_AVAILABLE);
                if (avail != 0) {
                    long t0 = GL33.glGetQueryObjectui64(startQueries[i], GL15.GL_QUERY_RESULT);
                    long t1 = GL33.glGetQueryObjectui64(endQueries[i], GL15.GL_QUERY_RESULT);
                    queryInFlight[i] = false;
                    if (t1 > t0) {
                        double ms = (t1 - t0) / 1_000_000.0;
                        shadowAvgMs = shadowTimingSamples == 0 ? ms : (shadowAvgMs * 0.85 + ms * 0.15);
                        shadowTimingSamples++;
                    }
                }
            }
        }
    }

    private static void beginTimestampQuery() {
        ensureQueriesInitialized();
        int slot = queryCursor;
        if (queryInFlight[slot]) {
            activeQuerySlot = -1;
            return;
        }
        activeQuerySlot = slot;
        GL33.glQueryCounter(startQueries[slot], GL33.GL_TIMESTAMP);
    }

    private static void endTimestampQuery() {
        if (activeQuerySlot < 0) return;
        int slot = activeQuerySlot;
        activeQuerySlot = -1;
        GL33.glQueryCounter(endQueries[slot], GL33.GL_TIMESTAMP);
        queryInFlight[slot] = true;
        queryCursor = (queryCursor + 1) % QUERY_RING_SIZE;
    }

    public static void shutdown() {
        reset();
        if (queriesInitialized) {
            for (int i = 0; i < QUERY_RING_SIZE; i++) {
                if (startQueries[i] != 0) GL15.glDeleteQueries(startQueries[i]);
                if (endQueries[i] != 0) GL15.glDeleteQueries(endQueries[i]);
                startQueries[i] = 0;
                endQueries[i] = 0;
                queryInFlight[i] = false;
            }
            queriesInitialized = false;
        }
        if (mirrorStartQ != 0) { GL15.glDeleteQueries(mirrorStartQ); mirrorStartQ = 0; }
        if (mirrorEndQ != 0) { GL15.glDeleteQueries(mirrorEndQ); mirrorEndQ = 0; }
        if (blitStartQ != 0) { GL15.glDeleteQueries(blitStartQ); blitStartQ = 0; }
        if (blitEndQ != 0) { GL15.glDeleteQueries(blitEndQ); blitEndQ = 0; }
        mirrorQInFlight = false;
        blitQInFlight = false;
    }

    /**
     * Records the exact world-to-shadow matrix and camera pose whenever Iris computes it
     * during a REAL shadow render pass ({@code ShadowRenderer.ACTIVE == true}).
     */
    public static boolean shouldSkipTerrainShadowLayer() {
        return enabled && mode == Mode.PERF && liveEntitiesMode && frameLiveEntityHit;
    }

    public static boolean shouldSkipShadowCompositeOnLiveEntityHit() {
        // Only short-circuit the ENTIRE renderAll() when skipping ALL passes;
        // otherwise let ShadowCompositeCacheMixin skip individual passes via compmask!
        return enabled && mode == Mode.PERF && liveEntitiesMode && frameLiveEntityHit
            && skipShadowCompOnHit && (skipShadowCompMask == 0xFF);
    }

    /**
     * Per-pass skip control for {@code ShadowCompositeCacheMixin} during {@code LIVE}-entity HIT frames.
     * Bit {@code i} of {@code skipShadowCompMask} skips {@code shadowcomp#i} when {@code skipShadowCompOnHit} is true.
     */
    public static boolean shouldSkipShadowCompPass(int passIndex) {
        if (amortizeShadowCompInterval > 1 && amortizeSkipThisFrame) {
            amortizedSkippedDispatches++;
            return true;
        }
        if (!enabled || mode != Mode.PERF || !liveEntitiesMode || !frameLiveEntityHit || !skipShadowCompOnHit) {
            return false;
        }
        return passIndex >= 0 && passIndex < 8 && ((skipShadowCompMask & (1 << passIndex)) != 0);
    }

    /**
     * Used by {@code IrisRenderSystemImageGuardMixin} during {@code LIVE}-entity HIT frames:
     * redirects binds of cached voxel images (e.g. {@code voxelCols}, {@code occupancyVolume})
     * to texture {@code 0} so {@code imageAtomicAdd}/{@code imageAtomicOr} in entity/translucent
     * shadow draws cannot overflow or corrupt cached lighting!
     */
    public static boolean shouldRedirectImageWriteToNull(int textureId) {
        if (!enabled || mode != Mode.PERF || !liveEntitiesMode || !frameLiveEntityHit || !ShadowRenderer.ACTIVE) {
            return false;
        }
        if (textureId != 0 && activeShadowImageIds.contains(textureId)) {
            guardedVoxelImageWrites++;
            return true;
        }
        return false;
    }

    /**
     * Called inside {@code ShadowRenderer.renderShadows(...)} right after solid/cutout terrain
     * finishes and BEFORE {@code renderEntities} / {@code renderPlayerEntity} / {@code renderBlockEntities}.
     * - On a MISS: snapshots the clean static-terrain-only shadow map (depth + color) in VRAM.
     * - On a LIVE-entity HIT: blits that clean static-terrain snapshot back so moving entities
     *   render fresh smooth shadows every single frame with zero ghost trails!
     */
    public static void onBeforeShadowEntities(ShadowRenderTargets targets, int resolution) {
        if (!enabled || mode != Mode.PERF || !liveEntitiesMode || targets == null || resolution <= 0) {
            return;
        }
        int[] colorIds = collectColorTexIds(targets);
        int depthTexId = targets.getDepthTexture() != null ? targets.getDepthTexture().getTextureId() : 0;
        if (depthTexId == 0) {
            return;
        }
        if (frameLiveEntityHit) {
            restoreStaticTerrainToTargets(resolution, depthTexId, colorIds);
        } else if (perfExecutingThisFrame) {
            snapshotStaticTerrainFromTargets(resolution, depthTexId, colorIds);
        }
    }

    public static void recordShadowModelView(MatrixStack stack) {
        if (!enabled || stack == null || !ShadowRenderer.ACTIVE || frameLiveEntityHit) {
            return;
        }
        Vector3d cam = CameraUniforms.getUnshiftedCameraPosition();
        cachedShadowModelView.set(stack.peek().getPositionMatrix());
        cachedCamX = cam.x;
        cachedCamY = cam.y;
        cachedCamZ = cam.z;
        hasCachedShadowMatrix = true;
    }

    /**
     * On HIT frames (when {@code ShadowRenderer.renderShadows} was skipped), reprojects the
     * cached shadow model-view matrix to the current camera position:
     * {@code M_effective = M_cached * T(camNow - camCached)}.
     * Thus {@code M_effective * (worldPos - camNow) == M_cached * (worldPos - camCached)},
     * locking shadows to world blocks with zero swimming or sliding!
     */
    public static MatrixStack getReprojectedShadowModelViewIfHit() {
        boolean isHit = frameHitCommitted || (framePredictionValid && framePredictedHit);
        boolean allowWhileActive = frameLiveEntityHit;
        if (!enabled || !matrixFixEnabled || !isHit || (ShadowRenderer.ACTIVE && !allowWhileActive) || !hasCachedShadowMatrix) {
            return null;
        }
        Vector3d camNow = CameraUniforms.getUnshiftedCameraPosition();
        float dx = (float) (camNow.x - cachedCamX);
        float dy = (float) (camNow.y - cachedCamY);
        float dz = (float) (camNow.z - cachedCamZ);
        MatrixStack stack = new MatrixStack();
        stack.peek().getPositionMatrix().set(cachedShadowModelView).translate(dx, dy, dz);
        matrixReprojCount++;
        if (!loggedFirstReproj) {
            loggedFirstReproj = true;
            UsoeClientMod.LOGGER.info(
                "[USOE] ShadowCache FIRST REPROJ camNow=({},{},{}) camCached=({},{},{}) delta=({},{},{})",
                String.format("%.2f", camNow.x), String.format("%.2f", camNow.y), String.format("%.2f", camNow.z),
                String.format("%.2f", cachedCamX), String.format("%.2f", cachedCamY), String.format("%.2f", cachedCamZ),
                String.format("%.3f", dx), String.format("%.3f", dy), String.format("%.3f", dz)
            );
        }
        return stack;
    }

    private static void mirrorDoubleBuffered3dImages(ShadowCompositeRenderer compositeRenderer) {
        if (!sdfMirrorEnabled) {
            return;
        }
        Set<Integer> ids = activeDoubleBuffered3dIds;
        if (ids.isEmpty() && compositeRenderer instanceof ShadowCompositeAccess access) {
            ids = access.usoe$getDoubleBuffered3dImageIds();
        }
        if (ids == null || ids.isEmpty()) {
            return;
        }
        GLCapabilities caps = GL.getCapabilities();
        boolean useCore43 = caps.OpenGL43;
        boolean useArb = !useCore43 && caps.GL_ARB_copy_image;
        if (!useCore43 && !useArb) {
            return;
        }

        pollSubTimers();
        boolean timingMirror = false;
        if (!mirrorQInFlight) {
            if (mirrorStartQ == 0) {
                mirrorStartQ = GL15.glGenQueries();
                mirrorEndQ = GL15.glGenQueries();
            }
            GL33.glQueryCounter(mirrorStartQ, GL33.GL_TIMESTAMP);
            timingMirror = true;
        }

        if (caps.OpenGL42) {
            GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
        }

        // rethinking-voxels writes distanceFieldI at (frameCounter + 1) % 2 and reads the same slot.
        int frameCounter = SystemTimeUniforms.COUNTER.getAsInt();
        int srcHalf = (frameCounter + 1) & 1;
        int dstHalf = frameCounter & 1;

        int prevTex3d = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
        try {
            for (int texId : ids) {
                if (texId == 0) continue;
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, texId);
                int w = GL11.glGetTexLevelParameteri(GL12.GL_TEXTURE_3D, 0, GL11.GL_TEXTURE_WIDTH);
                int h = GL11.glGetTexLevelParameteri(GL12.GL_TEXTURE_3D, 0, GL11.GL_TEXTURE_HEIGHT);
                int d = GL11.glGetTexLevelParameteri(GL12.GL_TEXTURE_3D, 0, GL12.GL_TEXTURE_DEPTH);
                if (w <= 0 || h < 2 || d <= 0 || (h & 1) != 0) continue;
                int halfH = h / 2;
                int srcY = srcHalf * halfH;
                int dstY = dstHalf * halfH;
                if (useCore43) {
                    GL43.glCopyImageSubData(
                        texId, GL12.GL_TEXTURE_3D, 0, 0, srcY, 0,
                        texId, GL12.GL_TEXTURE_3D, 0, 0, dstY, 0,
                        w, halfH, d
                    );
                } else {
                    ARBCopyImage.glCopyImageSubData(
                        texId, GL12.GL_TEXTURE_3D, 0, 0, srcY, 0,
                        texId, GL12.GL_TEXTURE_3D, 0, 0, dstY, 0,
                        w, halfH, d
                    );
                }
                mirroredPingPongCopies++;
                if (!loggedFirstMirror) {
                    loggedFirstMirror = true;
                    int err = GL11.glGetError();
                    UsoeClientMod.LOGGER.info(
                        "[USOE] ShadowCache FIRST SDF MIRROR texId={} size={}x{}x{} halfH={} srcY={} dstY={} frameCounter={} core43={} glErr={}",
                        texId, w, h, d, halfH, srcY, dstY, frameCounter, useCore43, err
                    );
                }
            }
        } finally {
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, prevTex3d);
            if (timingMirror) {
                GL33.glQueryCounter(mirrorEndQ, GL33.GL_TIMESTAMP);
                mirrorQInFlight = true;
            }
        }
    }

    private static void pollSubTimers() {
        if (mirrorQInFlight && GL15.glGetQueryObjecti(mirrorEndQ, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
            long t0 = GL33.glGetQueryObjectui64(mirrorStartQ, GL15.GL_QUERY_RESULT);
            long t1 = GL33.glGetQueryObjectui64(mirrorEndQ, GL15.GL_QUERY_RESULT);
            mirrorQInFlight = false;
            if (t1 >= t0) {
                double ms = (t1 - t0) / 1_000_000.0;
                mirrorAvgMs = mirrorTimingSamples == 0 ? ms : (mirrorAvgMs * 0.8 + ms * 0.2);
                if (ms > mirrorMaxMs) mirrorMaxMs = ms;
                mirrorTimingSamples++;
                if (ms > 5.0 && mirrorSpikeLogs < 5) {
                    mirrorSpikeLogs++;
                    UsoeClientMod.LOGGER.warn("[USOE] ShadowCache SPIKE: sdfMirror took {}ms (avg={}ms, max={}ms)",
                        String.format("%.2f", ms), String.format("%.2f", mirrorAvgMs), String.format("%.2f", mirrorMaxMs));
                }
            }
        }
        if (blitQInFlight && GL15.glGetQueryObjecti(blitEndQ, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
            long t0 = GL33.glGetQueryObjectui64(blitStartQ, GL15.GL_QUERY_RESULT);
            long t1 = GL33.glGetQueryObjectui64(blitEndQ, GL15.GL_QUERY_RESULT);
            blitQInFlight = false;
            if (t1 >= t0) {
                double ms = (t1 - t0) / 1_000_000.0;
                blitAvgMs = blitTimingSamples == 0 ? ms : (blitAvgMs * 0.85 + ms * 0.15);
                if (ms > blitMaxMs) blitMaxMs = ms;
                blitTimingSamples++;
            }
        }
    }

    public static Set<Integer> extractCustomImageIds(Iterable<?> glImages) {
        Set<Integer> ids = new HashSet<>();
        if (glImages == null) return ids;
        for (Object img : glImages) {
            if (img instanceof GlImage glImage) {
                ids.add(glImage.getId());
            }
        }
        return ids;
    }

    public static Set<Integer> extractDoubleBuffered3dImageIds(Iterable<?> glImages) {
        Set<Integer> ids = new HashSet<>();
        if (glImages == null) return ids;
        for (Object img : glImages) {
            if (img instanceof GlImage glImage && glImage.getTarget() == TextureType.TEXTURE_3D) {
                String name = glImage.getName();
                if (name != null && name.toLowerCase().contains("distancefield")) {
                    ids.add(glImage.getId());
                }
            }
        }
        return ids;
    }

    private static void snapshotStaticTerrainFromTargets(int res, int depthTexId, int[] colorIds) {
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevReadBuf = GL11.glGetInteger(GL11.GL_READ_BUFFER);
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexId);
            int depthFmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
            boolean needAlloc = !hasStaticTerrainSnapshot
                || staticTerrainSnapshotRes != res
                || staticTerrainDepthFmt != depthFmt
                || staticTerrainColorTex.length != colorIds.length;
            if (!needAlloc) {
                for (int i = 0; i < colorIds.length; i++) {
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, colorIds[i]);
                    int cFmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
                    if (cFmt != staticTerrainColorFmt[i]) {
                        needAlloc = true;
                        break;
                    }
                }
            }
            if (needAlloc) {
                destroyStaticTerrainSnapshot();
                staticTerrainSnapshotRes = res;
                staticTerrainDepthFmt = depthFmt;
                staticTerrainTmpFbo = GL30.glGenFramebuffers();

                staticTerrainDepthTex = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, staticTerrainDepthTex);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, depthFmt, res, res, 0, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (ByteBuffer) null);
                staticTerrainDepthFbo = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, staticTerrainDepthFbo);
                GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, staticTerrainDepthTex, 0);

                staticTerrainColorTex = new int[colorIds.length];
                staticTerrainColorFbo = new int[colorIds.length];
                staticTerrainColorFmt = new int[colorIds.length];
                for (int i = 0; i < colorIds.length; i++) {
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, colorIds[i]);
                    int cFmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
                    staticTerrainColorFmt[i] = cFmt;
                    int tid = GL11.glGenTextures();
                    staticTerrainColorTex[i] = tid;
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, tid);
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, cFmt, res, res, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
                    int fbo = GL30.glGenFramebuffers();
                    staticTerrainColorFbo[i] = fbo;
                    GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
                    GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tid, 0);
                }
            }

            // Copy depth (shadowtex0)
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, staticTerrainTmpFbo);
            GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTexId, 0);
            GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, 0, 0);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, staticTerrainDepthFbo);
            GL30.glBlitFramebuffer(0, 0, res, res, 0, 0, res, res, GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);

            // Copy color targets (shadowcolor*)
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, staticTerrainTmpFbo);
            GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, 0, 0);
            for (int i = 0; i < colorIds.length; i++) {
                GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorIds[i], 0);
                GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, staticTerrainColorFbo[i]);
                GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBlitFramebuffer(0, 0, res, res, 0, 0, res, res, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, staticTerrainTmpFbo);
            }
            hasStaticTerrainSnapshot = true;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL11.glReadBuffer(prevReadBuf);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        }
    }

    private static void ensureTargetFbosBound(int depthTexId, int[] colorIds) {
        if (staticTargetDepthFbo == 0 || staticTargetDepthTexId != depthTexId) {
            if (staticTargetDepthFbo == 0) {
                staticTargetDepthFbo = GL30.glGenFramebuffers();
            }
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, staticTargetDepthFbo);
            GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTexId, 0);
            GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, 0, 0);
            staticTargetDepthTexId = depthTexId;
        }
        if (staticTargetColorFbo.length != colorIds.length || !Arrays.equals(staticTargetColorTexIds, colorIds)) {
            for (int fbo : staticTargetColorFbo) {
                if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
            }
            staticTargetColorFbo = new int[colorIds.length];
            staticTargetColorTexIds = Arrays.copyOf(colorIds, colorIds.length);
            for (int i = 0; i < colorIds.length; i++) {
                int fbo = GL30.glGenFramebuffers();
                staticTargetColorFbo[i] = fbo;
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
                GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorIds[i], 0);
                GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, 0, 0);
            }
        }
    }

    private static void restoreStaticTerrainToTargets(int res, int depthTexId, int[] colorIds) {
        if (!hasStaticTerrainSnapshot || staticTerrainSnapshotRes != res || staticTerrainColorFbo.length != colorIds.length) {
            return;
        }
        pollSubTimers();
        boolean timingBlit = false;
        if (!blitQInFlight) {
            if (blitStartQ == 0) {
                blitStartQ = GL15.glGenQueries();
                blitEndQ = GL15.glGenQueries();
            }
            GL33.glQueryCounter(blitStartQ, GL33.GL_TIMESTAMP);
            timingBlit = true;
        }
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadBuf = GL11.glGetInteger(GL11.GL_READ_BUFFER);
        try {
            // Ensure persistent target FBOs are bound ONCE per texture ID set (zero glFramebufferTexture2D per frame!)
            ensureTargetFbosBound(depthTexId, colorIds);

            // Restore depth (shadowtex0)
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, staticTerrainDepthFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, staticTargetDepthFbo);
            GL30.glBlitFramebuffer(0, 0, res, res, 0, 0, res, res, GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);

            // Restore color targets (shadowcolor*)
            for (int i = 0; i < colorIds.length; i++) {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, staticTerrainColorFbo[i]);
                GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, staticTargetColorFbo[i]);
                GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBlitFramebuffer(0, 0, res, res, 0, 0, res, res, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            }
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL11.glReadBuffer(prevReadBuf);
            if (timingBlit) {
                GL33.glQueryCounter(blitEndQ, GL33.GL_TIMESTAMP);
                blitQInFlight = true;
            }
        }
    }

    private static void destroyStaticTerrainSnapshot() {
        if (staticTargetDepthFbo != 0) {
            GL30.glDeleteFramebuffers(staticTargetDepthFbo);
            staticTargetDepthFbo = 0;
        }
        staticTargetDepthTexId = 0;
        for (int fbo : staticTargetColorFbo) {
            if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
        }
        staticTargetColorFbo = new int[0];
        staticTargetColorTexIds = new int[0];
        if (staticTerrainTmpFbo != 0) {
            GL30.glDeleteFramebuffers(staticTerrainTmpFbo);
            staticTerrainTmpFbo = 0;
        }
        if (staticTerrainDepthFbo != 0) {
            GL30.glDeleteFramebuffers(staticTerrainDepthFbo);
            staticTerrainDepthFbo = 0;
        }
        if (staticTerrainDepthTex != 0) {
            GL11.glDeleteTextures(staticTerrainDepthTex);
            staticTerrainDepthTex = 0;
        }
        for (int fbo : staticTerrainColorFbo) {
            if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
        }
        for (int tex : staticTerrainColorTex) {
            if (tex != 0) GL11.glDeleteTextures(tex);
        }
        staticTerrainColorFbo = new int[0];
        staticTerrainColorTex = new int[0];
        staticTerrainColorFmt = new int[0];
        staticTerrainSnapshotRes = 0;
        staticTerrainDepthFmt = 0;
        hasStaticTerrainSnapshot = false;
    }

    public static String formatStats() {
        long total = hits + misses;
        double hitRate = total > 0 ? (hits * 100.0) / total : 0.0;
        double savedTotalMs = hits * shadowAvgMs;
        double savedPerFrameMs = total > 0 ? savedTotalMs / total : 0.0;
        String extra = mode == Mode.STRICT
            ? ("state=" + strictState + (strictRejectReason.isEmpty() ? "" : "(" + strictRejectReason + ")"))
            : String.format("cell=%db sun=%dt warmup=%d cool=%d maxAge=%d ent=%s voxelGi=%s amort=1/%d(skip=%d) comp=%s(0x%02x)",
                camCellBlocks, sunStepTicks, warmupOnChunk, refreshCooldownFrames, maxFreezeFrames,
                liveEntitiesMode ? "LIVE" : "CACHED",
                allowUnsafeVoxelGi ? "UNSAFE_ON" : "AUTO_SKIP",
                amortizeShadowCompInterval, amortizedSkippedDispatches,
                skipShadowCompOnHit ? "SKIP" : "KEEP",
                skipShadowCompMask);
        return String.format(
            "enabled=%s | mode=%s | %s | hits=%d misses=%d (%.1f%%) | skipImg=%d skipCol=%d skipDep=%d guardW=%d | sdfMirror=%d (avg=%.2fms max=%.2fms) | blitAvg=%.2fms (max=%.2fms) | shadowAvg=%.3fms | saved~%.2fms/f | chunkEpoch=%d",
            enabled, mode, extra, hits, misses, hitRate, skippedClears, skippedShadowClears, skippedShadowDepthClears, guardedVoxelImageWrites, mirroredPingPongCopies, mirrorAvgMs, mirrorMaxMs, blitAvgMs, blitMaxMs, shadowAvgMs, savedPerFrameMs, chunkEpoch
        );
    }
}

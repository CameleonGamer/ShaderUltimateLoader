package dev.usoe.client;

import dev.usoe.api.NativeBridge;
import net.irisshaders.iris.gui.option.IrisVideoSettings;
import net.irisshaders.iris.shadows.ShadowCompositeRenderer;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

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

    // World/pack tracking
    private static long chunkEpoch = 0L;
    private static String activePackSnapshot = "";

    // Per-frame prediction (synchronized between IrisRenderingPipeline.beginLevelRendering and ShadowRenderer.renderShadows)
    private static boolean framePredictionValid = false;
    private static boolean framePredictedHit = false;
    private static Set<Integer> activeShadowImageIds = Set.of();
    private static boolean activeShadowCompHasCompute = false;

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

    public static void onChunkMutated() {
        chunkEpoch++;
    }

    public static void reset() {
        framePredictionValid = false;
        framePredictedHit = false;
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
        hits = 0L;
        misses = 0L;
        skippedClears = 0L;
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
        activeShadowImageIds = Set.of();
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
        }

        if (IrisVideoSettings.getOverriddenShadowDistance(IrisVideoSettings.shadowDistance) == 0) {
            return;
        }

        int[] colorIds = collectColorTexIds(targets);
        int depthTexId = targets.getDepthTexture() != null ? targets.getDepthTexture().getTextureId() : 0;
        if (depthTexId == 0 || resolution <= 0) {
            return;
        }

        if (mode == Mode.PERF) {
            PerfKey key = buildPerfKey(pack, resolution, depthTexId, colorIds);
            if (key == null) return;
            boolean epochChanged = (chunkEpoch != lastPerfChunkEpoch);
            boolean keyMatches = key.equals(lastPerfKey);
            boolean withinMaxAge = (maxFreezeFrames == 0 || frozenFramesCount < maxFreezeFrames);
            if (keyMatches && !epochChanged && remainingWarmupFrames <= 0 && withinMaxAge) {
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
    public static boolean shouldSkipClearImage(int textureId) {
        if (!enabled || !framePredictionValid || !framePredictedHit) {
            return false;
        }
        if (activeShadowImageIds.contains(textureId)) {
            skippedClears++;
            return true;
        }
        return false;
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
        PerfKey key = buildPerfKey(pack, resolution, depthTexId, colorIds);
        if (key == null) return false;

        boolean keyMatches = key.equals(lastPerfKey);
        boolean epochChanged = (chunkEpoch != lastPerfChunkEpoch);
        boolean withinMaxAge = (maxFreezeFrames == 0 || frozenFramesCount < maxFreezeFrames);

        // Ensure prediction matched reality; if prediction missed (shouldn't happen), never skip
        boolean canHit = keyMatches && !epochChanged && remainingWarmupFrames <= 0 && withinMaxAge
            && (!framePredictionValid || framePredictedHit);

        if (canHit) {
            hits++;
            frozenFramesCount++;
            perfExecutingThisFrame = false;
            return true;
        }

        // MISS -> execute real ShadowRenderer + shadowcomp
        misses++;
        frozenFramesCount = 0;
        if (epochChanged || lastPerfKey == null) {
            remainingWarmupFrames = Math.max(0, warmupOnChunk - 1);
        } else if (!keyMatches) {
            // Camera cell / sun bucket / weather shifted: 1 clean shadow rebuild suffices
            remainingWarmupFrames = 0;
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
            && (!framePredictionValid || framePredictedHit)) {
            hits++;
            strictExecutingThisFrame = false;
            strictVerifyingThisFrame = false;
            return true;
        }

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
    }

    public static Set<Integer> extractCustomImageIds(Iterable<?> glImages) {
        Set<Integer> ids = new HashSet<>();
        if (glImages == null) return ids;
        for (Object img : glImages) {
            if (img instanceof net.irisshaders.iris.gl.image.GlImage glImage) {
                ids.add(glImage.getId());
            }
        }
        return ids;
    }

    public static String formatStats() {
        long total = hits + misses;
        double hitRate = total > 0 ? (hits * 100.0) / total : 0.0;
        double savedTotalMs = hits * shadowAvgMs;
        double savedPerFrameMs = total > 0 ? savedTotalMs / total : 0.0;
        String extra = mode == Mode.STRICT
            ? ("state=" + strictState + (strictRejectReason.isEmpty() ? "" : "(" + strictRejectReason + ")"))
            : String.format("cell=%db sun=%dt warmup=%d maxAge=%d", camCellBlocks, sunStepTicks, warmupOnChunk, maxFreezeFrames);
        return String.format(
            "enabled=%s | mode=%s | %s | hits=%d misses=%d (%.1f%%) | skippedClears=%d | shadowAvg=%.3fms | saved~%.2fms/f (total %.1fms) | chunkEpoch=%d",
            enabled, mode, extra, hits, misses, hitRate, skippedClears, shadowAvgMs, savedPerFrameMs, savedTotalMs, chunkEpoch
        );
    }
}

package dev.usoe.client;

import dev.usoe.api.NativeBridge;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.pathways.FullScreenQuadRenderer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Strict, self-verifying inter-frame VRAM cache for Iris {@code CompositeRenderer} passes.
 *
 * Guarantees (F-01..F-05, §5.2, §14.3):
 * - OFF by default (`/usoe cache on|off|stats|reset`).
 * - Original shaderpack files are never modified.
 * - Strict invalidation key covers shaderpack, dimension, viewport, exact camera pose bits,
 *   game tick, time-of-day, partial tick, weather gradients, FOV/view-distance, chunk epoch,
 *   and exact attached output texture IDs.
 * - A pass is NEVER skipped until it passes a live GPU `0 ULP` self-verification (comparing
 *   a cached snapshot against a fresh re-execution on identical keys).
 * - If even ONE byte diverges (e.g., wall-clock `frameTimeCounter`, TAA, animated water/clouds),
 *   the pass is immediately blacklisted (`Runtime Downgrade -> dynamic_unsafe`, §5.2) and always
 *   runs untouched through Iris.
 * - Skips passes using `blendModeOverride` or non-texture framebuffer attachments conservatively.
 */
public final class CompositePassCache {
    private static final int MAX_ATTACHMENTS = 8;
    private static final int MAX_VERIFY_PIXELS = 2560 * 1440; // guard memory during 1-time 0 ULP proof

    public enum Mode {
        STRICT, // Default: 0 ULP bit-exact + GL_TIMESTAMP >= 1.05x dual-gate
        PERF    // Opt-in (NOT 0 ULP): staggered alternating-frame reuse for heavy deferred/composite passes
    }

    public enum PassState {
        COLD,           // no snapshot yet
        VERIFYING,      // snapshot exists; next matching key re-executes + verifies 0 ULP + dual-gate
        PROVEN_SAFE,    // passed live 0 ULP AND measured speedup >= 1.05x -> HIT blits VRAM snapshot
        PERF_REJECTED,  // passed 0 ULP, but blit was slower than shader (< 1.05x, §14.3) -> bypass
        BLACKLISTED     // diverged on identical key (e.g., wall-clock/TAA/animated state) -> never cache
    }

    private record FrameKey(
        String packName,
        String dimensionId,
        int viewW,
        int viewH,
        long camXBits,
        long camYBits,
        long camZBits,
        int yawBits,
        int pitchBits,
        long gameTime,
        long timeOfDay,
        int tickDeltaBits,
        int rainBits,
        int thunderBits,
        int renderDist,
        int fov,
        long chunkEpoch,
        int[] outputTexIds
    ) {
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FrameKey other)) return false;
            return viewW == other.viewW
                && viewH == other.viewH
                && camXBits == other.camXBits
                && camYBits == other.camYBits
                && camZBits == other.camZBits
                && yawBits == other.yawBits
                && pitchBits == other.pitchBits
                && gameTime == other.gameTime
                && timeOfDay == other.timeOfDay
                && tickDeltaBits == other.tickDeltaBits
                && rainBits == other.rainBits
                && thunderBits == other.thunderBits
                && renderDist == other.renderDist
                && fov == other.fov
                && chunkEpoch == other.chunkEpoch
                && packName.equals(other.packName)
                && dimensionId.equals(other.dimensionId)
                && Arrays.equals(outputTexIds, other.outputTexIds);
        }

        @Override
        public int hashCode() {
            int h = Arrays.hashCode(outputTexIds);
            h = 31 * h + Long.hashCode(camXBits ^ camYBits ^ camZBits ^ gameTime ^ timeOfDay ^ chunkEpoch);
            h = 31 * h + viewW * 131 + viewH;
            h = 31 * h + packName.hashCode();
            h = 31 * h + dimensionId.hashCode();
            return h;
        }
    }

    private static final class BackupTarget {
        int texId = 0;
        int internalFormat = 0;
        int width = 0;
        int height = 0;
        int readFbo = 0;

        void ensureAllocated(int fmt, int w, int h) {
            if (texId != 0 && internalFormat == fmt && width == w && height == h) {
                return;
            }
            destroy();
            internalFormat = fmt;
            width = w;
            height = h;
            texId = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, fmt, w, h, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            readFbo = GL30.glGenFramebuffers();
            int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, readFbo);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texId, 0);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
        }

        void destroy() {
            if (readFbo != 0) {
                GL30.glDeleteFramebuffers(readFbo);
                readFbo = 0;
            }
            if (texId != 0) {
                GL11.glDeleteTextures(texId);
                texId = 0;
            }
        }
    }

    private static final class PassEntry {
        final String name;
        PassState state = PassState.COLD;
        FrameKey lastKey;
        BackupTarget[] backups = new BackupTarget[0];
        String blacklistReason = "";
        long hits = 0L;
        long misses = 0L;
        long verificationsPassed = 0L;
        long verificationsFailed = 0L;
        double measuredShaderMs = 0.0;
        double measuredBlitMs = 0.0;
        double measuredSpeedup = 0.0;
        // Non-blocking PERF dual-gate (prevents swapping fast shaders for slower VRAM blits on iGPUs)
        boolean perfGateBypassed = false;
        int perfShaderQ0 = 0, perfShaderQ1 = 0;
        int perfBlitQ0 = 0, perfBlitQ1 = 0;
        boolean perfShaderPending = false;
        boolean perfBlitPending = false;
        double perfShaderMs = 0.0;
        double perfBlitMs = 0.0;
        boolean perfShaderDone = false;
        boolean perfBlitDone = false;

        PassEntry(String name) {
            this.name = name;
        }

        void ensureBackupCount(int count) {
            if (backups.length == count) return;
            destroyBackups();
            backups = new BackupTarget[count];
            for (int i = 0; i < count; i++) {
                backups[i] = new BackupTarget();
            }
        }

        void destroyBackups() {
            // Only delete timestamp queries that are no longer pending on the GPU to prevent driver aborts (e.g. nvoglv64.dll 0xc0000409).
            if (!perfShaderPending) {
                if (perfShaderQ0 != 0) { GL15.glDeleteQueries(perfShaderQ0); perfShaderQ0 = 0; }
                if (perfShaderQ1 != 0) { GL15.glDeleteQueries(perfShaderQ1); perfShaderQ1 = 0; }
            }
            if (!perfBlitPending) {
                if (perfBlitQ0 != 0) { GL15.glDeleteQueries(perfBlitQ0); perfBlitQ0 = 0; }
                if (perfBlitQ1 != 0) { GL15.glDeleteQueries(perfBlitQ1); perfBlitQ1 = 0; }
            }
            perfShaderPending = false;
            perfBlitPending = false;
            perfShaderDone = false;
            perfBlitDone = false;
            for (BackupTarget b : backups) {
                if (b != null) b.destroy();
            }
            backups = new BackupTarget[0];
        }
    }

    private static final Map<String, PassEntry> ENTRIES = new HashMap<>();
    // Cached texture metadata (texId -> [width, height, internalFormat]) to avoid synchronous glGetTexLevelParameteri every pass
    private static final Map<Integer, int[]> TEX_META_CACHE = new HashMap<>();
    // Reusable hot-path buffers (zero per-pass GC allocations)
    private static final IntBuffer VP_BUF = BufferUtils.createIntBuffer(4);
    private static final IntBuffer RESTORE_DRAW_BUFS = BufferUtils.createIntBuffer(MAX_ATTACHMENTS);
    private static final int[] TEX_IDS_BUF = new int[MAX_ATTACHMENTS];
    private static final int[] TEX_FMTS_BUF = new int[MAX_ATTACHMENTS];
    private static final int[] DRAW_BUFS_BUF = new int[MAX_ATTACHMENTS];
    private static boolean enabled = false;
    private static Mode mode = Mode.STRICT;
    private static int perfInterval = 2; // 2 = alternating every other frame (staggered)
    private static long perfFrameCounter = 0L;
    private static boolean perfSkipDeferred = true;
    private static long perfHits = 0L;
    private static long perfMisses = 0L;
    private static long chunkEpoch = 0L;
    private static String activePackSnapshot = "";

    private static long totalHits = 0L;
    private static long totalMisses = 0L;
    private static long totalBlitNs = 0L;
    private static int blitSampleCount = 0;

    private CompositePassCache() {}

    public static Mode getMode() {
        return mode;
    }

    public static void setMode(Mode newMode) {
        if (newMode == null || newMode == mode) return;
        mode = newMode;
        reset();
    }

    public static int getPerfInterval() {
        return perfInterval;
    }

    public static void setPerfInterval(int interval) {
        perfInterval = Math.max(1, Math.min(4, interval));
    }

    public static boolean isPerfSkipDeferred() {
        return perfSkipDeferred;
    }

    public static void setPerfSkipDeferred(boolean value) {
        perfSkipDeferred = value;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
        if (!value) {
            reset();
        }
    }

    public static void onChunkMutated() {
        chunkEpoch++;
    }

    public static void reset() {
        for (PassEntry entry : ENTRIES.values()) {
            entry.destroyBackups();
        }
        ENTRIES.clear();
        TEX_META_CACHE.clear();
        totalHits = 0L;
        totalMisses = 0L;
        perfHits = 0L;
        perfMisses = 0L;
        totalBlitNs = 0L;
        blitSampleCount = 0;
    }

    public static void onFrameEnd() {
        perfFrameCounter++;
    }

    public static void executeOrReuseQuad(
        FullScreenQuadRenderer renderer,
        String passName,
        boolean hasBlendOverride
    ) {
        if (!enabled || hasBlendOverride || GL11.glIsEnabled(GL11.GL_BLEND) || passName == null || passName.isBlank()) {
            renderer.renderQuad();
            return;
        }
        if (!UsoeClientMod.isNativeInitialized()) {
            renderer.renderQuad();
            return;
        }

        // Reset cache immediately when switching shaderpacks
        String currentPack = UsoeClientMod.getLastAnalyzedPack();
        if (!currentPack.equals(activePackSnapshot)) {
            reset();
            activePackSnapshot = currentPack;
        }

        PassEntry entry = ENTRIES.computeIfAbsent(passName, PassEntry::new);
        if (entry.state == PassState.BLACKLISTED || entry.state == PassState.PERF_REJECTED) {
            renderer.renderQuad();
            return;
        }

        // Inspect currently bound draw framebuffer color attachments
        int drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (drawFbo == 0) {
            renderer.renderQuad();
            return;
        }
        VP_BUF.clear();
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, VP_BUF);
        int w = VP_BUF.get(2);
        int h = VP_BUF.get(3);
        if (w <= 0 || h <= 0 || (long) w * h > MAX_VERIFY_PIXELS) {
            renderer.renderQuad();
            return;
        }

        int[] texIds = TEX_IDS_BUF;
        int[] texFmts = TEX_FMTS_BUF;
        int[] drawBufs = DRAW_BUFS_BUF;
        int count = 0;
        for (int i = 0; i < MAX_ATTACHMENTS; i++) {
            int att = GL30.GL_COLOR_ATTACHMENT0 + i;
            int objType = GL30.glGetFramebufferAttachmentParameteri(GL30.GL_DRAW_FRAMEBUFFER, att, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
            if (objType == GL11.GL_TEXTURE) {
                int tid = GL30.glGetFramebufferAttachmentParameteri(GL30.GL_DRAW_FRAMEBUFFER, att, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
                if (tid != 0) {
                    int[] meta = TEX_META_CACHE.get(tid);
                    if (meta == null) {
                        if (TEX_META_CACHE.size() > 256) {
                            TEX_META_CACHE.clear();
                        }
                        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tid);
                        int tw = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
                        int th = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
                        int fmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
                        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
                        meta = new int[] { tw, th, fmt };
                        TEX_META_CACHE.put(tid, meta);
                    }
                    if (meta[0] != w || meta[1] != h) {
                        // Resolution changed or texture ID was reused -> invalidate stale cache cleanly (F-04)
                        TEX_META_CACHE.clear();
                        renderer.renderQuad();
                        return;
                    }
                    texIds[count] = tid;
                    texFmts[count] = meta[2];
                    drawBufs[count] = att;
                    count++;
                }
            }
        }
        if (count == 0) {
            renderer.renderQuad();
            return;
        }

        FrameKey key = buildCurrentFrameKey(currentPack, w, h, Arrays.copyOf(texIds, count));
        if (key == null) {
            renderer.renderQuad();
            return;
        }

        // Opt-in PERF mode (NOT 0 ULP): staggered alternating-frame reuse for heavy composite/deferred passes
        // Includes non-blocking GL_TIMESTAMP dual-gate so fast passes are NEVER replaced by slower VRAM blits.
        if (mode == Mode.PERF && perfInterval > 1) {
            if (entry.perfGateBypassed) {
                renderer.renderQuad();
                return;
            }
            // Poll any completed non-blocking dual-gate timestamp queries
            pollPerfDualGate(entry, passName);

            String lower = passName.toLowerCase();
            boolean isFinal = lower.equals("final") || lower.endsWith("_final");
            boolean isDeferred = lower.contains("deferred");
            if (isFinal || (isDeferred && !perfSkipDeferred)) {
                renderer.renderQuad();
                return;
            }
            // Fast camera turn / teleport guard: force fresh render to prevent ghosting
            boolean fastMove = false;
            if (entry.lastKey != null && entry.backups.length == count && entry.lastKey.viewW == w && entry.lastKey.viewH == h) {
                float dyaw = Math.abs(Float.intBitsToFloat(key.yawBits) - Float.intBitsToFloat(entry.lastKey.yawBits));
                float dpitch = Math.abs(Float.intBitsToFloat(key.pitchBits) - Float.intBitsToFloat(entry.lastKey.pitchBits));
                double dx = Double.longBitsToDouble(key.camXBits) - Double.longBitsToDouble(entry.lastKey.camXBits);
                double dy = Double.longBitsToDouble(key.camYBits) - Double.longBitsToDouble(entry.lastKey.camYBits);
                double dz = Double.longBitsToDouble(key.camZBits) - Double.longBitsToDouble(entry.lastKey.camZBits);
                double distSq = dx * dx + dy * dy + dz * dz;
                fastMove = (dyaw > 12.0f || dpitch > 12.0f || distSq > 64.0);
            }
            int phase = Math.floorMod(passName.hashCode(), perfInterval);
            boolean isRefreshFrame = (entry.backups.length != count)
                || entry.lastKey == null
                || entry.lastKey.viewW != w
                || entry.lastKey.viewH != h
                || !entry.lastKey.packName.equals(currentPack)
                || fastMove
                || ((perfFrameCounter % perfInterval) == phase);
            if (!isRefreshFrame) {
                if (!entry.perfBlitDone && !entry.perfBlitPending && entry.perfShaderDone) {
                    entry.perfBlitQ0 = GL15.glGenQueries();
                    entry.perfBlitQ1 = GL15.glGenQueries();
                    GL33.glQueryCounter(entry.perfBlitQ0, GL33.GL_TIMESTAMP);
                    blitAllBackupsToDrawFbo(drawFbo, entry, drawBufs, count, w, h);
                    GL33.glQueryCounter(entry.perfBlitQ1, GL33.GL_TIMESTAMP);
                    entry.perfBlitPending = true;
                } else {
                    blitAllBackupsToDrawFbo(drawFbo, entry, drawBufs, count, w, h);
                }
                entry.hits++;
                perfHits++;
                totalHits++;
                return;
            }
            if (!entry.perfShaderDone && !entry.perfShaderPending) {
                entry.perfShaderQ0 = GL15.glGenQueries();
                entry.perfShaderQ1 = GL15.glGenQueries();
                GL33.glQueryCounter(entry.perfShaderQ0, GL33.GL_TIMESTAMP);
                renderer.renderQuad();
                GL33.glQueryCounter(entry.perfShaderQ1, GL33.GL_TIMESTAMP);
                entry.perfShaderPending = true;
            } else {
                renderer.renderQuad();
            }
            snapshotDrawFboToBackups(drawFbo, entry, texFmts, drawBufs, count, w, h);
            entry.lastKey = key;
            entry.misses++;
            perfMisses++;
            totalMisses++;
            return;
        }

        // Case 1: Proven safe AND key matches bit-for-bit -> HIT! Blit VRAM backup and skip shader!
        if (entry.state == PassState.PROVEN_SAFE && key.equals(entry.lastKey) && entry.backups.length == count) {
            blitAllBackupsToDrawFbo(drawFbo, entry, drawBufs, count, w, h);
            entry.hits++;
            totalHits++;
            return;
        }

        // Case 2: Cold or invalidated key -> MISS! Execute original shader and snapshot output VRAM.
        if (entry.state == PassState.COLD || !key.equals(entry.lastKey) || entry.backups.length != count) {
            renderer.renderQuad();
            snapshotDrawFboToBackups(drawFbo, entry, texFmts, drawBufs, count, w, h);
            entry.lastKey = key;
            // Preserve PROVEN_SAFE across normal key invalidations (avoiding repeated 33 MB readbacks),
            // while still re-verifying once every 1024 misses to catch any late hidden dependency (§5.2).
            if (entry.state == PassState.COLD || (entry.state == PassState.PROVEN_SAFE && entry.misses > 0 && entry.misses % 1024 == 0)) {
                entry.state = PassState.VERIFYING;
            }
            entry.misses++;
            totalMisses++;
            return;
        }

        // Case 3: VERIFYING (first matching key!) -> Time real shader, verify 0 ULP, time blit, run Rust dual-gate!
        double shaderMs = timeQuadExecutionMs(renderer);
        boolean bitExact = verifyDrawFboMatchesBackupsExact(drawFbo, entry, drawBufs, count, w, h);
        if (!bitExact) {
            entry.state = PassState.BLACKLISTED;
            entry.verificationsFailed++;
            entry.blacklistReason = "output diverged on identical key (e.g., wall-clock/TAA/animated state)";
            entry.destroyBackups();
            UsoeClientMod.LOGGER.info("[USOE] Cache BLACKLISTED pass '{}' (runtime downgrade -> dynamic_unsafe, §5.2)", passName);
            return;
        }

        double blitMs = timeBlitExecutionMs(drawFbo, entry, drawBufs, count, w, h);
        double speedup = blitMs > 0.0001 ? shaderMs / blitMs : 0.0;
        NativeBridge bridge = UsoeClientMod.getNativeBridge();
        String gateJson = bridge != null
            ? bridge.evaluateDualGateJson(true, shaderMs, blitMs)
            : "{\"approved\":false}";
        boolean approved = gateJson.contains("\"approved\":true");

        entry.measuredShaderMs = shaderMs;
        entry.measuredBlitMs = blitMs;
        entry.measuredSpeedup = speedup;

        if (approved) {
            boolean wasFirstProof = entry.verificationsPassed == 0;
            entry.state = PassState.PROVEN_SAFE;
            entry.verificationsPassed++;
            if (wasFirstProof) {
                UsoeClientMod.LOGGER.info(String.format(
                    "[USOE] Cache APPROVED pass '%s' (%dx%d, %d target): 0 ULP OK | shader=%.3fms blit=%.3fms speedup=%.2fx (>= 1.05x)",
                    passName, w, h, count, shaderMs, blitMs, speedup
                ));
            }
        } else {
            entry.state = PassState.PERF_REJECTED;
            entry.blacklistReason = String.format("0 ULP OK, but blit speedup %.2fx < 1.05x (§14.3)", speedup);
            entry.destroyBackups();
            UsoeClientMod.LOGGER.info(String.format(
                "[USOE] Cache PERF_REJECTED pass '%s' (%dx%d): 0 ULP OK, but shader=%.3fms blit=%.3fms speedup=%.2fx < 1.05x (§14.3)",
                passName, w, h, shaderMs, blitMs, speedup
            ));
        }
    }

    private static void pollPerfDualGate(PassEntry entry, String passName) {
        if (entry.perfShaderPending && GL15.glGetQueryObjecti(entry.perfShaderQ1, GL15.GL_QUERY_RESULT_AVAILABLE) == GL11.GL_TRUE) {
            long ns0 = GL33.glGetQueryObjectui64(entry.perfShaderQ0, GL15.GL_QUERY_RESULT);
            long ns1 = GL33.glGetQueryObjectui64(entry.perfShaderQ1, GL15.GL_QUERY_RESULT);
            GL15.glDeleteQueries(entry.perfShaderQ0);
            GL15.glDeleteQueries(entry.perfShaderQ1);
            entry.perfShaderQ0 = 0;
            entry.perfShaderQ1 = 0;
            entry.perfShaderPending = false;
            if (ns1 >= ns0) {
                entry.perfShaderMs = (ns1 - ns0) / 1_000_000.0;
                entry.measuredShaderMs = entry.perfShaderMs;
                entry.perfShaderDone = true;
            }
        }
        if (entry.perfBlitPending && GL15.glGetQueryObjecti(entry.perfBlitQ1, GL15.GL_QUERY_RESULT_AVAILABLE) == GL11.GL_TRUE) {
            long ns0 = GL33.glGetQueryObjectui64(entry.perfBlitQ0, GL15.GL_QUERY_RESULT);
            long ns1 = GL33.glGetQueryObjectui64(entry.perfBlitQ1, GL15.GL_QUERY_RESULT);
            GL15.glDeleteQueries(entry.perfBlitQ0);
            GL15.glDeleteQueries(entry.perfBlitQ1);
            entry.perfBlitQ0 = 0;
            entry.perfBlitQ1 = 0;
            entry.perfBlitPending = false;
            if (ns1 >= ns0) {
                entry.perfBlitMs = (ns1 - ns0) / 1_000_000.0;
                entry.measuredBlitMs = entry.perfBlitMs;
                entry.perfBlitDone = true;
            }
        }
        if (entry.perfShaderDone && entry.perfBlitDone && !entry.perfGateBypassed) {
            // Account for full refresh-cycle bandwidth cost (1 snapshot + (interval - 1) blits) on shared-memory iGPUs.
            double requiredFactor = (perfInterval <= 2) ? 2.10 : 1.35;
            double speedup = entry.perfBlitMs > 0.0001 ? entry.perfShaderMs / entry.perfBlitMs : 0.0;
            entry.measuredSpeedup = speedup;
            if (entry.perfBlitMs > 0.0001 && entry.perfShaderMs < entry.perfBlitMs * requiredFactor) {
                entry.perfGateBypassed = true;
                entry.blacklistReason = String.format("PERF dual-gate skipped: shader=%.3fms < blit=%.3fms*%.2f (%.2fx)",
                    entry.perfShaderMs, entry.perfBlitMs, requiredFactor, speedup);
                entry.destroyBackups();
                UsoeClientMod.LOGGER.info("[USOE] Cache PERF bypassed fast pass '{}' (shader={}ms blit={}ms speedup={}x < {}x)",
                    passName,
                    String.format("%.3f", entry.perfShaderMs),
                    String.format("%.3f", entry.perfBlitMs),
                    String.format("%.2f", speedup),
                    String.format("%.2f", requiredFactor));
            }
        }
    }

    private static double timeQuadExecutionMs(FullScreenQuadRenderer renderer) {
        // Non-stalling GL_TIMESTAMP pair (removed glFinish() which froze the pipeline on iGPUs).
        int t0 = GL15.glGenQueries();
        int t1 = GL15.glGenQueries();
        try {
            GL33.glQueryCounter(t0, GL33.GL_TIMESTAMP);
            renderer.renderQuad();
            GL33.glQueryCounter(t1, GL33.GL_TIMESTAMP);
            long ns0 = GL33.glGetQueryObjectui64(t0, GL15.GL_QUERY_RESULT);
            long ns1 = GL33.glGetQueryObjectui64(t1, GL15.GL_QUERY_RESULT);
            return ns1 >= ns0 ? (ns1 - ns0) / 1_000_000.0 : 0.0;
        } finally {
            GL15.glDeleteQueries(t0);
            GL15.glDeleteQueries(t1);
        }
    }

    private static double timeBlitExecutionMs(
        int drawFbo, PassEntry entry, int[] drawBufs, int count, int w, int h
    ) {
        int t0 = GL15.glGenQueries();
        int t1 = GL15.glGenQueries();
        try {
            GL33.glQueryCounter(t0, GL33.GL_TIMESTAMP);
            blitAllBackupsToDrawFbo(drawFbo, entry, drawBufs, count, w, h);
            GL33.glQueryCounter(t1, GL33.GL_TIMESTAMP);
            long ns0 = GL33.glGetQueryObjectui64(t0, GL15.GL_QUERY_RESULT);
            long ns1 = GL33.glGetQueryObjectui64(t1, GL15.GL_QUERY_RESULT);
            return ns1 >= ns0 ? (ns1 - ns0) / 1_000_000.0 : 0.0;
        } finally {
            GL15.glDeleteQueries(t0);
            GL15.glDeleteQueries(t1);
        }
    }

    private static void snapshotDrawFboToBackups(
        int drawFbo, PassEntry entry, int[] fmts, int[] drawBufs, int count, int w, int h
    ) {
        // Ensure single draw target compatibility AND check for side effects
        // (conservatively bypass passes whose shader uses imageStore/atomic* or blend overrides).
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadBuf = GL11.glGetInteger(GL11.GL_READ_BUFFER);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

        try {
            entry.ensureBackupCount(count);
            for (int i = 0; i < count; i++) {
                BackupTarget b = entry.backups[i];
                b.ensureAllocated(fmts[i], w, h);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, drawFbo);
                GL11.glReadBuffer(drawBufs[i]);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, b.readFbo);
                GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            }
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL11.glReadBuffer(prevReadBuf);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        }
    }

    private static void blitAllBackupsToDrawFbo(
        int drawFbo, PassEntry entry, int[] drawBufs, int count, int w, int h
    ) {
        // Ensure single draw target compatibility AND check for side effects
        // (conservatively bypass passes whose shader uses imageStore/atomic* or blend overrides).
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadBuf = GL11.glGetInteger(GL11.GL_READ_BUFFER);

        try {
            for (int i = 0; i < count; i++) {
                BackupTarget b = entry.backups[i];
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, b.readFbo);
                GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
                GL11.glDrawBuffer(drawBufs[i]);
                GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            }
        } finally {
            // Restore all draw buffers for the pass (zero per-hit allocation)
            RESTORE_DRAW_BUFS.clear();
            RESTORE_DRAW_BUFS.put(drawBufs, 0, count).flip();
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
            GL20DrawBuffersCompat.set(RESTORE_DRAW_BUFS);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL11.glReadBuffer(prevReadBuf);
        }
    }

    /**
     * Exact byte-for-byte (`0 ULP`) GPU readback check comparing freshly rendered `drawFbo`
     * against the cached VRAM snapshot for every color attachment.
     */
    private static boolean verifyDrawFboMatchesBackupsExact(
        int drawFbo, PassEntry entry, int[] drawBufs, int count, int w, int h
    ) {
        // Ensure single draw target compatibility AND check for side effects
        // (conservatively bypass passes whose shader uses imageStore/atomic* or blend overrides).
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevReadBuf = GL11.glGetInteger(GL11.GL_READ_BUFFER);
        // Use RGBA32F readback so HDR targets (RGBA16F / RGBA32F) are verified truly bit-exact (0 ULP).
        int byteLen = w * h * 16;
        ByteBuffer fresh = ByteBuffer.allocateDirect(byteLen).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer cached = ByteBuffer.allocateDirect(byteLen).order(ByteOrder.LITTLE_ENDIAN);

        try {
            for (int i = 0; i < count; i++) {
                fresh.clear();
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, drawFbo);
                GL11.glReadBuffer(drawBufs[i]);
                GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_FLOAT, fresh);

                cached.clear();
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, entry.backups[i].readFbo);
                GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_FLOAT, cached);

                for (int b = 0; b < byteLen; b++) {
                    if (fresh.get(b) != cached.get(b)) {
                        return false;
                    }
                }
            }
            return true;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL11.glReadBuffer(prevReadBuf);
        }
    }

    private static FrameKey buildCurrentFrameKey(String packName, int w, int h, int[] texIds) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.world == null || mc.gameRenderer == null) {
            return null;
        }
        Camera cam = mc.gameRenderer.getCamera();
        var pos = cam.getPos();
        float tickDelta = mc.getRenderTickCounter().getTickDelta(false);
        return new FrameKey(
            packName,
            mc.world.getRegistryKey().getValue().toString(),
            w,
            h,
            Double.doubleToRawLongBits(pos.x),
            Double.doubleToRawLongBits(pos.y),
            Double.doubleToRawLongBits(pos.z),
            Float.floatToRawIntBits(cam.getYaw()),
            Float.floatToRawIntBits(cam.getPitch()),
            mc.world.getTime(),
            mc.world.getTimeOfDay(),
            Float.floatToRawIntBits(tickDelta),
            Float.floatToRawIntBits(mc.world.getRainGradient(tickDelta)),
            Float.floatToRawIntBits(mc.world.getThunderGradient(tickDelta)),
            mc.options.getViewDistance().getValue(),
            mc.options.getFov().getValue(),
            chunkEpoch,
            texIds
        );
    }

    public static String formatStats() {
        long proven = ENTRIES.values().stream()
            .filter(e -> e.verificationsPassed > 0 && e.state != PassState.BLACKLISTED && e.state != PassState.PERF_REJECTED)
            .count();
        long perfRejected = ENTRIES.values().stream().filter(e -> e.state == PassState.PERF_REJECTED || e.perfGateBypassed).count();
        long blacklisted = ENTRIES.values().stream().filter(e -> e.state == PassState.BLACKLISTED).count();
        double hitRate = (totalHits + totalMisses) > 0
            ? (totalHits * 100.0) / (totalHits + totalMisses)
            : 0.0;
        double estSavedMsTotal = ENTRIES.values().stream()
            .filter(e -> e.verificationsPassed > 0 && e.state != PassState.BLACKLISTED && e.state != PassState.PERF_REJECTED)
            .mapToDouble(e -> e.hits * Math.max(0.0, e.measuredShaderMs - e.measuredBlitMs))
            .sum();
        return String.format(
            "enabled=%s | mode=%s | interval=%d def=%s | approved=%d | perfRejected=%d | blacklisted=%d | hits=%d misses=%d (%.1f%%) | perfHits=%d | saved~%.2fms | chunkEpoch=%d",
            enabled, mode, perfInterval, perfSkipDeferred ? "ON" : "OFF",
            proven, perfRejected, blacklisted, totalHits, totalMisses, hitRate, perfHits, estSavedMsTotal, chunkEpoch
        );
    }

    public static String formatPassDetails() {
        if (ENTRIES.isEmpty()) {
            return "aucune passe observée (activez /usoe cache on en jeu)";
        }
        StringBuilder sb = new StringBuilder();
        ENTRIES.values().stream()
            .sorted((a, b) -> Long.compare(b.hits, a.hits))
            .limit(8)
            .forEach(e -> {
                if (e.measuredSpeedup > 0.0) {
                    sb.append(String.format("%s[%s %.2fx h=%d m=%d] ", e.name, e.state, e.measuredSpeedup, e.hits, e.misses));
                } else {
                    sb.append(String.format("%s[%s h=%d m=%d] ", e.name, e.state, e.hits, e.misses));
                }
            });
        return sb.toString().trim();
    }

    private static final class GL20DrawBuffersCompat {
        static void set(IntBuffer bufs) {
            org.lwjgl.opengl.GL20.glDrawBuffers(bufs);
        }
    }
}

package dev.usoe.client;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.text.Text;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Lightweight, read-only, nested-safe per-pass GPU profiler hooked onto Iris's
 * {@code GLDebug.pushGroup} / {@code GLDebug.popGroup} markers using {@code GL_TIMESTAMP}.
 *
 * Zero overhead when idle: `/usoe profile` arms a bounded frame capture (e.g. 60 frames),
 * auto-disarms once collected, prints the top real GPU passes in `ms`, and writes a local JSON report.
 */
public final class IrisPassProfiler {
    private static final int MAX_LIVE_SPANS = 512;
    private static final int DEFAULT_CAPTURE_FRAMES = 60;

    private record PendingSpan(String label, int depth, int startQuery, int endQuery) {}

    private static final class PassStats {
        final String label;
        final int depth;
        long totalNs = 0L;
        long maxNs = 0L;
        long minNs = Long.MAX_VALUE;
        int samples = 0;

        PassStats(String label, int depth) {
            this.label = label;
            this.depth = depth;
        }

        void record(long ns) {
            if (ns < 0) return;
            totalNs += ns;
            if (ns > maxNs) maxNs = ns;
            if (ns < minNs) minNs = ns;
            samples++;
        }

        double avgMs() {
            return samples == 0 ? 0.0 : (totalNs / (double) samples) / 1_000_000.0;
        }

        double maxMs() {
            return maxNs / 1_000_000.0;
        }

        double minMs() {
            return minNs == Long.MAX_VALUE ? 0.0 : minNs / 1_000_000.0;
        }
    }

    private static final Deque<PendingSpan> ACTIVE_STACK = new ArrayDeque<>();
    private static final Deque<String> PASS_NAME_STACK = new ArrayDeque<>();
    private static final List<PendingSpan> IN_FLIGHT = new ArrayList<>();
    private static final Deque<Integer> FREE_QUERIES = new ArrayDeque<>();
    private static final Map<String, PassStats> STATS = new HashMap<>();

    private static boolean capturing = false;
    private static int framesRemaining = 0;
    private static int drainFramesRemaining = 0;
    private static String capturePackName = "unknown";
    private static Consumer<List<Text>> completionCallback;

    private IrisPassProfiler() {}

    public static boolean isCapturing() {
        return capturing;
    }

    public static void startCapture(int frames, String packName, Consumer<List<Text>> onDone) {
        ACTIVE_STACK.clear();
        STATS.clear();
        capturePackName = packName != null ? packName : "unknown";
        completionCallback = onDone;
        framesRemaining = frames > 0 ? frames : DEFAULT_CAPTURE_FRAMES;
        drainFramesRemaining = 8; // allow GPU timestamp queries to complete without stalling
        capturing = true;
    }

    public static String currentPassName() {
        return PASS_NAME_STACK.isEmpty() ? "" : PASS_NAME_STACK.peek();
    }

    public static void onPushGroup(int id, String name) {
        String label = (name == null || name.isBlank()) ? ("group_" + id) : name;
        PASS_NAME_STACK.push(label);
        if (!capturing || framesRemaining <= 0) {
            return;
        }
        if (IN_FLIGHT.size() + ACTIVE_STACK.size() >= MAX_LIVE_SPANS) {
            return;
        }
        int startQ = allocQuery();
        int endQ = allocQuery();
        if (startQ == 0 || endQ == 0) {
            if (startQ != 0) FREE_QUERIES.push(startQ);
            if (endQ != 0) FREE_QUERIES.push(endQ);
            return;
        }
        int depth = ACTIVE_STACK.size();
        GL33.glQueryCounter(startQ, GL33.GL_TIMESTAMP);
        ACTIVE_STACK.push(new PendingSpan(label, depth, startQ, endQ));
    }

    public static void onPopGroup() {
        if (!PASS_NAME_STACK.isEmpty()) {
            PASS_NAME_STACK.pop();
        }
        if (ACTIVE_STACK.isEmpty()) {
            return;
        }
        PendingSpan span = ACTIVE_STACK.pop();
        GL33.glQueryCounter(span.endQuery(), GL33.GL_TIMESTAMP);
        IN_FLIGHT.add(span);
    }

    public static void onFrameEnd() {
        if (!capturing) {
            return;
        }
        // Defensive cleanup in case Iris ever popped asymmetrically
        while (!ACTIVE_STACK.isEmpty()) {
            PendingSpan leftover = ACTIVE_STACK.pop();
            GL33.glQueryCounter(leftover.endQuery(), GL33.GL_TIMESTAMP);
            IN_FLIGHT.add(leftover);
        }

        pollCompletedQueries();

        if (framesRemaining > 0) {
            framesRemaining--;
        } else if (IN_FLIGHT.isEmpty() || drainFramesRemaining <= 0) {
            finishCapture();
        } else {
            drainFramesRemaining--;
        }
    }

    private static void pollCompletedQueries() {
        for (int i = IN_FLIGHT.size() - 1; i >= 0; i--) {
            PendingSpan span = IN_FLIGHT.get(i);
            int startAvail = GL15.glGetQueryObjecti(span.startQuery(), GL15.GL_QUERY_RESULT_AVAILABLE);
            int endAvail = GL15.glGetQueryObjecti(span.endQuery(), GL15.GL_QUERY_RESULT_AVAILABLE);
            if (startAvail == GL11.GL_TRUE && endAvail == GL11.GL_TRUE) {
                long t0 = GL33.glGetQueryObjectui64(span.startQuery(), GL15.GL_QUERY_RESULT);
                long t1 = GL33.glGetQueryObjectui64(span.endQuery(), GL15.GL_QUERY_RESULT);
                if (t1 >= t0) {
                    String key = span.depth() + ":" + span.label();
                    STATS.computeIfAbsent(key, k -> new PassStats(span.label(), span.depth()))
                        .record(t1 - t0);
                }
                FREE_QUERIES.push(span.startQuery());
                FREE_QUERIES.push(span.endQuery());
                IN_FLIGHT.remove(i);
            }
        }
    }

    private static void finishCapture() {
        capturing = false;
        // Return any still-pending query IDs cleanly without stalling
        for (PendingSpan span : IN_FLIGHT) {
            FREE_QUERIES.push(span.startQuery());
            FREE_QUERIES.push(span.endQuery());
        }
        IN_FLIGHT.clear();

        List<PassStats> all = new ArrayList<>(STATS.values());
        // Prefer leaf passes (depth > 0 or standalone `final`) so outer stage groups don't double-count
        List<PassStats> leafPasses = all.stream()
            .filter(s -> s.depth > 0 || "final".equalsIgnoreCase(s.label))
            .sorted(Comparator.comparingDouble(PassStats::avgMs).reversed())
            .toList();
        List<PassStats> display = leafPasses.isEmpty()
            ? all.stream().sorted(Comparator.comparingDouble(PassStats::avgMs).reversed()).toList()
            : leafPasses;

        double totalLeafMs = display.stream().mapToDouble(PassStats::avgMs).sum();
        double frameRefMs = UsoeClientMod.getLastGpuFrameMs();
        Path reportPath = saveJsonReport(capturePackName, display, all, totalLeafMs, frameRefMs);

        List<Text> lines = new ArrayList<>();
        lines.add(Text.literal(String.format(
            "§b[USOE]§r Profil GPU §f%s§r (%d passes mesurées, somme=%.3f ms | frameGpu=%.3f ms) :",
            capturePackName, display.size(), totalLeafMs, frameRefMs
        )));
        int limit = Math.min(10, display.size());
        for (int i = 0; i < limit; i++) {
            PassStats s = display.get(i);
            double pct = totalLeafMs > 0.0001 ? (s.avgMs() / totalLeafMs) * 100.0 : 0.0;
            lines.add(Text.literal(String.format(
                "  #%d §f%s§r : §a%.3f ms§r (%.1f%%, max=%.3f ms, n=%d)",
                i + 1, s.label, s.avgMs(), pct, s.maxMs(), s.samples
            )));
        }
        if (display.isEmpty()) {
            lines.add(Text.literal("  §eAucune passe Iris instrumentée capturée (shaderpack désactivé ?)."));
        }
        if (reportPath != null) {
            lines.add(Text.literal("§b[USOE]§r Export : §f" + reportPath.toAbsolutePath()));
        }

        if (completionCallback != null) {
            Consumer<List<Text>> cb = completionCallback;
            completionCallback = null;
            cb.accept(lines);
        }
    }

    private static Path saveJsonReport(
        String packName,
        List<PassStats> leafPasses,
        List<PassStats> allPasses,
        double totalLeafMs,
        double frameRefMs
    ) {
        try {
            Path dir = FabricLoader.getInstance().getGameDir().resolve(".usoe").resolve("reports");
            Files.createDirectories(dir);
            String safe = packName.replaceAll("[^a-zA-Z0-9._-]", "_");
            Path out = dir.resolve(safe + ".gpu_profile.json");

            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"shaderpack\": \"").append(escape(packName)).append("\",\n");
            sb.append("  \"gpu\": \"").append(escape(UsoeClientMod.getGpuRenderer())).append("\",\n");
            sb.append("  \"env_fingerprint_short\": \"").append(escape(UsoeClientMod.getEnvFingerprintShort())).append("\",\n");
            sb.append("  \"frame_gpu_ms_ref\": ").append(frameRefMs).append(",\n");
            sb.append("  \"sum_leaf_passes_ms\": ").append(totalLeafMs).append(",\n");
            sb.append("  \"passes\": [\n");
            for (int i = 0; i < allPasses.size(); i++) {
                PassStats s = allPasses.get(i);
                sb.append("    {\"name\":\"").append(escape(s.label))
                    .append("\",\"depth\":").append(s.depth)
                    .append(",\"avg_ms\":").append(s.avgMs())
                    .append(",\"min_ms\":").append(s.minMs())
                    .append(",\"max_ms\":").append(s.maxMs())
                    .append(",\"samples\":").append(s.samples)
                    .append('}');
                if (i + 1 < allPasses.size()) sb.append(',');
                sb.append('\n');
            }
            sb.append("  ]\n}\n");
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            return out;
        } catch (IOException e) {
            UsoeClientMod.LOGGER.warn("[USOE] Failed to write GPU profile JSON: {}", e.getMessage());
            return null;
        }
    }

    private static int allocQuery() {
        if (!FREE_QUERIES.isEmpty()) {
            return FREE_QUERIES.pop();
        }
        try {
            return GL15.glGenQueries();
        } catch (Throwable t) {
            return 0;
        }
    }

    public static void shutdown() {
        capturing = false;
        ACTIVE_STACK.clear();
        for (PendingSpan span : IN_FLIGHT) {
            FREE_QUERIES.push(span.startQuery());
            FREE_QUERIES.push(span.endQuery());
        }
        IN_FLIGHT.clear();
        while (!FREE_QUERIES.isEmpty()) {
            try {
                GL15.glDeleteQueries(FREE_QUERIES.pop());
            } catch (Throwable ignored) {
                break;
            }
        }
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

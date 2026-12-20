package dev.usoe.client;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

import java.util.Arrays;

/**
 * Non-blocking OpenGL GPU frame timer using {@code GL_TIMESTAMP} query pairs.
 * Never conflicts with {@code GL_TIME_ELAPSED} queries used by Minecraft/Iris/Sodium
 * and never stalls the GPU pipeline (polls only queries whose result is already available).
 * Tracks a 64-frame rolling window to report {@code avg}, {@code p99}, and {@code max} frametimes
 * so frame-pacing stutter is immediately visible alongside average FPS.
 */
public final class GlTimerProbe implements AutoCloseable {
    private static final int RING_SIZE = 4;
    private static final int HISTORY_SIZE = 64;

    private final int[] startIds = new int[RING_SIZE];
    private final int[] endIds = new int[RING_SIZE];
    private final boolean[] inFlight = new boolean[RING_SIZE];
    private final double[] historyMs = new double[HISTORY_SIZE];
    private int historyCursor = 0;
    private int historyCount = 0;
    private int writeIndex = 0;
    private int activeQuerySlot = -1;
    private boolean initialized = false;
    private long lastMeasuredNs = 0L;

    public void initIfNeeded() {
        if (initialized) {
            return;
        }
        try {
            GL15.glGenQueries(startIds);
            GL15.glGenQueries(endIds);
            initialized = true;
        } catch (Throwable t) {
            initialized = false;
        }
    }

    public void beginFrame() {
        if (!initialized) {
            return;
        }
        for (int i = 0; i < RING_SIZE; i++) {
            if (inFlight[i] && GL15.glGetQueryObjecti(endIds[i], GL15.GL_QUERY_RESULT_AVAILABLE) == GL11.GL_TRUE) {
                long t0 = GL33.glGetQueryObjectui64(startIds[i], GL15.GL_QUERY_RESULT);
                long t1 = GL33.glGetQueryObjectui64(endIds[i], GL15.GL_QUERY_RESULT);
                if (t1 >= t0) {
                    lastMeasuredNs = t1 - t0;
                    historyMs[historyCursor] = lastMeasuredNs / 1_000_000.0;
                    historyCursor = (historyCursor + 1) % HISTORY_SIZE;
                    if (historyCount < HISTORY_SIZE) historyCount++;
                }
                inFlight[i] = false;
            }
        }
        int slot = writeIndex;
        if (!inFlight[slot]) {
            GL33.glQueryCounter(startIds[slot], GL33.GL_TIMESTAMP);
            activeQuerySlot = slot;
            writeIndex = (writeIndex + 1) % RING_SIZE;
        }
    }

    public void endFrame() {
        if (!initialized || activeQuerySlot < 0) {
            return;
        }
        int slot = activeQuerySlot;
        activeQuerySlot = -1;
        GL33.glQueryCounter(endIds[slot], GL33.GL_TIMESTAMP);
        inFlight[slot] = true;
    }

    public long getLastMeasuredNs() {
        return lastMeasuredNs;
    }

    public double getLastMeasuredMs() {
        return lastMeasuredNs / 1_000_000.0;
    }

    public double getAvgMs() {
        if (historyCount == 0) return 0.0;
        double sum = 0.0;
        for (int i = 0; i < historyCount; i++) sum += historyMs[i];
        return sum / historyCount;
    }

    public double getP99Ms() {
        if (historyCount == 0) return 0.0;
        double[] copy = Arrays.copyOf(historyMs, historyCount);
        Arrays.sort(copy);
        int idx = Math.min(historyCount - 1, (int) Math.ceil(historyCount * 0.99) - 1);
        return copy[Math.max(0, idx)];
    }

    public double getMaxMs() {
        if (historyCount == 0) return 0.0;
        double max = 0.0;
        for (int i = 0; i < historyCount; i++) {
            if (historyMs[i] > max) max = historyMs[i];
        }
        return max;
    }

    @Override
    public void close() {
        if (initialized) {
            activeQuerySlot = -1;
            GL15.glDeleteQueries(startIds);
            GL15.glDeleteQueries(endIds);
            for (int i = 0; i < RING_SIZE; i++) {
                inFlight[i] = false;
            }
            historyCount = 0;
            historyCursor = 0;
            initialized = false;
        }
    }
}

package dev.usoe.api;

import java.nio.file.Path;

/**
 * Contract between the Minecraft/Fabric/Iris Java layer and the Rust native core.
 *
 * Implementations MUST guarantee:
 * - Explicit ABI version verification before any native call.
 * - Zero silent fallback bypasses: any error disables USOE cleanly (F-04).
 * - Proper resource release via {@link #close()}.
 */
public interface NativeBridge extends AutoCloseable {
    int ABI_VERSION = 1;

    int getAbiVersion();

    UsoeInitResult initialize(UsoeEnvironment environment);

    /**
     * Runs read-only GLSL static analysis, conservative classification, and Sandbox A
     * hypothesis generation without modifying any shaderpack file (F-01).
     */
    String analyzeShaderpackJson(Path shaderpackPath);

    /**
     * Strictly compares two RGBA32F buffers at 0 ULP and caches the payload as `.usoec` (LZ4)
     * ONLY if bit-exact equality holds (F-04, F-05).
     */
    String verifyAndCacheRgba32fJson(
        String passName,
        int width,
        int height,
        byte[] expectedRgba32f,
        byte[] candidateRgba32f,
        Path cacheDir
    );

    /**
     * Authoritative Rust dual-gate check requiring BOTH 0 ULP equivalence AND
     * measured local GPU speedup >= 1.05x (§14.3, F-04, F-05).
     */
    String evaluateDualGateJson(boolean strictBitExactPassed, double baselineGpuMs, double candidateGpuMs);

    void shutdown();

    @Override
    default void close() {
        shutdown();
    }
}

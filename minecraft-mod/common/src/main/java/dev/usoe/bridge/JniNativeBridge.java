package dev.usoe.bridge;

import dev.usoe.api.NativeBridge;
import dev.usoe.api.UsoeEnvironment;
import dev.usoe.api.UsoeInitResult;

import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JNI implementation of {@link NativeBridge}.
 * Compatible with Java 17 (MC 1.20.x) through Java 25+ (MC 26.2) with no preview flags.
 */
public final class JniNativeBridge implements NativeBridge {
    private static final Pattern STRING_FIELD = Pattern.compile("\"%s\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"");
    private static final Pattern INT_FIELD = Pattern.compile("\"%s\"\\s*:\\s*(\\d+)");

    private final boolean loaded;
    private boolean initialized;

    private JniNativeBridge(boolean loaded) {
        this.loaded = loaded;
    }

    /**
     * Loads the native library from an explicit path (verified by caller before loading).
     */
    public static JniNativeBridge loadFrom(Path libraryPath) {
        System.load(libraryPath.toAbsolutePath().toString());
        return new JniNativeBridge(true);
    }

    @Override
    public int getAbiVersion() {
        if (!loaded) return -1;
        return nativeGetAbiVersion();
    }

    @Override
    public UsoeInitResult initialize(UsoeEnvironment environment) {
        if (!loaded) {
            return UsoeInitResult.disabled("Native library not loaded");
        }
        int nativeAbi = nativeGetAbiVersion();
        if (nativeAbi != ABI_VERSION) {
            return new UsoeInitResult(
                "AbiMismatch",
                nativeAbi,
                "",
                "",
                "ABI mismatch: Java expects " + ABI_VERSION + ", native library reports " + nativeAbi
            );
        }
        String rawJson = nativeInitialize(environment.toJson());
        UsoeInitResult result = parseInitResult(rawJson);
        this.initialized = result.isOk();
        return result;
    }

    @Override
    public String analyzeShaderpackJson(Path shaderpackPath) {
        if (!loaded || !initialized) {
            return "{\"status\":\"Disabled\",\"message\":\"Native core not initialized\",\"analysis\":null,\"classification\":null,\"synthetic_hypotheses\":[]}";
        }
        String raw = nativeAnalyzeShaderpack(shaderpackPath.toAbsolutePath().toString());
        return raw != null ? raw : "{\"status\":\"InternalPanic\",\"message\":\"null JNI response\",\"analysis\":null,\"classification\":null,\"synthetic_hypotheses\":[]}";
    }

    @Override
    public String verifyAndCacheRgba32fJson(
        String passName,
        int width,
        int height,
        byte[] expectedRgba32f,
        byte[] candidateRgba32f,
        Path cacheDir
    ) {
        if (!loaded || !initialized) {
            return "{\"status\":\"Disabled\",\"matched\":false,\"cached\":false,\"message\":\"Native core not initialized\"}";
        }
        String raw = nativeVerifyAndCacheBuffer(
            passName, width, height, expectedRgba32f, candidateRgba32f, cacheDir.toAbsolutePath().toString()
        );
        return raw != null ? raw : "{\"status\":\"InternalPanic\",\"matched\":false,\"cached\":false,\"message\":\"null JNI response\"}";
    }

    @Override
    public String evaluateDualGateJson(boolean strictBitExactPassed, double baselineGpuMs, double candidateGpuMs) {
        if (!loaded || !initialized) {
            return "{\"approved\":false,\"reason\":\"Native core not initialized\"}";
        }
        String raw = nativeEvaluateDualGate(strictBitExactPassed, baselineGpuMs, candidateGpuMs);
        return raw != null ? raw : "{\"approved\":false,\"reason\":\"null JNI response\"}";
    }

    @Override
    public void shutdown() {
        if (loaded && initialized) {
            nativeShutdown();
            initialized = false;
        }
    }

    private static UsoeInitResult parseInitResult(String json) {
        if (json == null || json.isBlank()) {
            return UsoeInitResult.disabled("Empty response from native core");
        }
        String status = extractString(json, "status");
        int abi = extractInt(json, "abi_version", -1);
        String coreVersion = extractString(json, "core_version");
        String fingerprint = extractString(json, "env_fingerprint_hex");
        String message = extractString(json, "message");
        return new UsoeInitResult(status, abi, coreVersion, fingerprint, message);
    }

    private static String extractString(String json, String field) {
        Pattern p = Pattern.compile(STRING_FIELD.pattern().formatted(field));
        Matcher m = p.matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static int extractInt(String json, String field, int fallback) {
        Pattern p = Pattern.compile(INT_FIELD.pattern().formatted(field));
        Matcher m = p.matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : fallback;
    }

    private static native int nativeGetAbiVersion();

    private static native String nativeInitialize(String envJson);

    private static native String nativeAnalyzeShaderpack(String shaderpackPath);

    private static native String nativeVerifyAndCacheBuffer(
        String passName,
        int width,
        int height,
        byte[] expected,
        byte[] candidate,
        String cacheDir
    );

    private static native String nativeEvaluateDualGate(
        boolean strictBitExactPassed,
        double baselineGpuMs,
        double candidateGpuMs
    );

    private static native int nativeShutdown();
}

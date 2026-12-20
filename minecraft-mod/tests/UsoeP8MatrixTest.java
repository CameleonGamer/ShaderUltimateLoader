package dev.usoe.bridge;

import dev.usoe.adapter.Mc1204IrisAdapter;
import dev.usoe.adapter.Mc1214IrisAdapter;
import dev.usoe.adapter.Mc262IrisAdapter;
import dev.usoe.api.IrisPipelineAdapter;
import dev.usoe.api.UsoeEnvironment;
import dev.usoe.api.UsoeInitResult;

import java.nio.file.Path;
import java.util.List;

/**
 * P8 compatibility matrix verification across all three Stonecutter target branches
 * (`1.20.4`, `1.21.4`, `26.2`), including SHA-256 native verification and MC 26.2 Vulkan fallback.
 */
public final class UsoeP8MatrixTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: UsoeP8MatrixTest <dll-path> <micro-shaderpack-path>");
        }
        Path libPath = Path.of(args[0]);
        Path packPath = Path.of(args[1]);

        // 1. Verify SHA-256 tamper check blocks altered or untrusted native library
        String realSha = NativeLibraryLoader.sha256Hex(libPath);
        boolean rejectedBadHash = false;
        try {
            NativeLibraryLoader.loadVerified(libPath, "0".repeat(64));
        } catch (SecurityException expected) {
            rejectedBadHash = true;
        }
        if (!rejectedBadHash) {
            throw new AssertionError("NativeLibraryLoader MUST reject SHA-256 mismatch");
        }

        // 2. Verify MC 26.2 Vulkan backend cleanly reports incompatible (F-04 fallback)
        IrisPipelineAdapter vulkan262 = new Mc262IrisAdapter(
            IrisPipelineAdapter.GraphicsBackend.VULKAN, true, "iris-26.2", packPath
        );
        if (vulkan262.isCompatibleRuntime()) {
            throw new AssertionError("MC 26.2 Vulkan backend MUST disable USOE cleanly until Vulkan backend exists");
        }

        // 3. Verify missing Iris disables cleanly across branches
        IrisPipelineAdapter noIris = new Mc1204IrisAdapter(false, null, null);
        if (noIris.isCompatibleRuntime()) {
            throw new AssertionError("Missing Iris MUST disable USOE cleanly");
        }

        // 4. Verify all three compatible OpenGL adapters negotiate ABI v1 and produce distinct env fingerprints
        List<IrisPipelineAdapter> matrix = List.of(
            new Mc1204IrisAdapter(true, "1.7.2+1.20.4", packPath),
            new Mc1214IrisAdapter(true, "1.8.8+1.21.4", packPath),
            new Mc262IrisAdapter(IrisPipelineAdapter.GraphicsBackend.OPENGL, true, "iris-26.2", packPath)
        );

        try (JniNativeBridge bridge = NativeLibraryLoader.loadVerified(libPath, realSha)) {
            String prevFp = null;
            for (IrisPipelineAdapter adapter : matrix) {
                if (!adapter.isCompatibleRuntime()) {
                    throw new AssertionError("Expected compatible OpenGL adapter for " + adapter.targetMinecraftBranch());
                }
                UsoeEnvironment env = adapter.captureEnvironment(
                    "0.19.3", "0.1.0", "TestVendor", "TestGPU", "4.6", "1.0.0"
                );
                UsoeInitResult res = bridge.initialize(env);
                if (!res.isOk()) {
                    throw new AssertionError("Init failed for " + adapter.targetMinecraftBranch() + ": " + res);
                }
                if (res.envFingerprintHex().equals(prevFp)) {
                    throw new AssertionError("Different MC branches MUST yield distinct env fingerprints");
                }
                prevFp = res.envFingerprintHex();
            }
        }

        System.out.println("USOE P8 matrix test PASSED (SHA-256 verified, Vulkan fallback OK, 1.20.4/1.21.4/26.2 OpenGL distinct fingerprints OK)");
    }
}

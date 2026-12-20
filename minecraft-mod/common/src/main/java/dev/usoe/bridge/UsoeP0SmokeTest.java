package dev.usoe.bridge;

import dev.usoe.api.NativeBridge;
import dev.usoe.api.UsoeEnvironment;
import dev.usoe.api.UsoeInitResult;
import dev.usoe.config.UsoeConfig;

import java.nio.file.Path;

/**
 * P0 end-to-end smoke test verifying real JVM <-> Rust JNI interoperability.
 */
public final class UsoeP0SmokeTest {
    public static void main(String[] args) {
        if (args.length != 1) {
            throw new IllegalArgumentException("Usage: UsoeP0SmokeTest <path-to-usoe_ffi.dll>");
        }
        Path libPath = Path.of(args[0]);

        UsoeConfig defaults = UsoeConfig.defaults();
        if (defaults.canLaunchSandboxB()) {
            throw new AssertionError("Sandbox B MUST require explicit user consent by default");
        }
        if (!defaults.strictBitExactMode()) {
            throw new AssertionError("Strict bit-exact mode MUST be enabled by default");
        }

        try (JniNativeBridge bridge = JniNativeBridge.loadFrom(libPath)) {
            int abi = bridge.getAbiVersion();
            if (abi != NativeBridge.ABI_VERSION) {
                throw new AssertionError("Expected ABI " + NativeBridge.ABI_VERSION + ", got " + abi);
            }

            UsoeEnvironment env = new UsoeEnvironment(
                NativeBridge.ABI_VERSION,
                "1.21.4",
                "0.16.10",
                "1.8.8",
                "0.1.0",
                System.getProperty("java.version"),
                "TestVendor",
                "TestRenderer",
                "4.6",
                "1.0.0"
            );

            UsoeInitResult ok = bridge.initialize(env);
            if (!ok.isOk()) {
                throw new AssertionError("Expected Ok init, got: " + ok);
            }
            if (ok.envFingerprintHex().length() != 64) {
                throw new AssertionError("Expected 64-char BLAKE3 hex fingerprint, got: " + ok.envFingerprintHex());
            }

            // Verify determinism of env fingerprint
            UsoeInitResult ok2 = bridge.initialize(env);
            if (!ok.envFingerprintHex().equals(ok2.envFingerprintHex())) {
                throw new AssertionError("Environment fingerprint is not deterministic");
            }

            System.out.println("USOE P0 JNI smoke test PASSED: " + ok.message()
                + " | abi=" + abi
                + " | fp=" + ok.envFingerprintHex().substring(0, 16) + "...");
        }
    }
}

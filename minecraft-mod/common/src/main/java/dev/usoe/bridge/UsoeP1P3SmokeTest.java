package dev.usoe.bridge;

import dev.usoe.api.NativeBridge;
import dev.usoe.api.UsoeEnvironment;
import dev.usoe.api.UsoeInitResult;
import dev.usoe.config.ConsentManager;
import dev.usoe.config.UsoeConfig;
import dev.usoe.telemetry.CaptureRetentionPolicy;

import java.nio.file.Path;

/**
 * P1-P3 end-to-end verification across JVM <-> Rust JNI.
 */
public final class UsoeP1P3SmokeTest {
    public static void main(String[] args) {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: UsoeP1P3SmokeTest <dll-path> <micro-shaderpack-path>");
        }
        Path libPath = Path.of(args[0]);
        Path packPath = Path.of(args[1]);

        UsoeConfig defaults = UsoeConfig.defaults();
        ConsentManager consent = new ConsentManager(defaults);
        if (consent.canLaunchSandboxB(defaults.enabled())) {
            throw new AssertionError("Sandbox B MUST be blocked before explicit consent");
        }
        consent.grantSandboxBConsent();
        if (!consent.canLaunchSandboxB(defaults.enabled())) {
            throw new AssertionError("Sandbox B should be allowed after explicit consent");
        }
        consent.revokeSandboxBConsent();
        if (consent.canLaunchSandboxB(defaults.enabled())) {
            throw new AssertionError("Sandbox B MUST be blocked after revoking consent");
        }

        CaptureRetentionPolicy retention = new CaptureRetentionPolicy(defaults);
        if (!retention.shouldDeleteAfterValidation(true)) {
            throw new AssertionError("PASS raw captures should be auto-deleted by default");
        }
        if (retention.shouldDeleteAfterValidation(false)) {
            throw new AssertionError("FAIL raw captures should be kept for debugging");
        }

        try (JniNativeBridge bridge = JniNativeBridge.loadFrom(libPath)) {
            UsoeInitResult init = bridge.initialize(new UsoeEnvironment(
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
            ));
            if (!init.isOk()) {
                throw new AssertionError("init failed: " + init);
            }

            String json = bridge.analyzeShaderpackJson(packPath);
            if (!json.contains("\"status\":\"Ok\"")) {
                throw new AssertionError("Expected Ok analysis, got: " + json);
            }
            if (!json.contains("\"pass_name\":\"composite\",\"class\":\"exact_static\"")) {
                throw new AssertionError("composite should be exact_static: " + json);
            }
            if (!json.contains("\"pass_name\":\"composite1\",\"class\":\"conditional\"")) {
                throw new AssertionError("composite1 should be conditional: " + json);
            }
            if (!json.contains("\"pass_name\":\"final\",\"class\":\"dynamic_unsafe\"")) {
                throw new AssertionError("final should be dynamic_unsafe: " + json);
            }
            if (!json.contains("\"hypothesis_only\":true")) {
                throw new AssertionError("Sandbox A outputs must remain hypothesis_only: " + json);
            }

            System.out.println("USOE P1-P3 JNI analysis smoke test PASSED (3 passes classified, consent & retention verified)");
        }
    }
}

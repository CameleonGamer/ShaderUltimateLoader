package dev.usoe.config;

/**
 * Local configuration for USOE.
 * Enforces strict-mode defaults, explicit user consent for heavy Sandbox B, and zero network telemetry.
 */
public record UsoeConfig(
    boolean enabled,
    boolean strictBitExactMode,
    boolean lightInGameObservationEnabled,
    boolean sandboxBConsentGranted,
    boolean retainDebugCaptures,
    long captureQuotaBytes,
    long cpuCacheBudgetBytes,
    long gpuCacheBudgetBytes
) {
    public static UsoeConfig defaults() {
        return new UsoeConfig(
            true,
            true,                     // 0 ULP on same GPU/driver
            true,                     // lightweight observation toggleable
            false,                    // NEVER launch heavy Sandbox B without explicit consent
            false,                    // auto-delete raw captures after validation
            256L * 1024L * 1024L,     // 256 MiB rolling capture quota
            256L * 1024L * 1024L,     // 256 MiB CPU cache budget
            512L * 1024L * 1024L      // 512 MiB GPU cache budget
        );
    }

    public boolean canLaunchSandboxB() {
        return enabled && sandboxBConsentGranted;
    }
}

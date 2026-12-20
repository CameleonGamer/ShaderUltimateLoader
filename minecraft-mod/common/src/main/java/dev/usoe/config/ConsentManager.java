package dev.usoe.config;

import java.util.Objects;

/**
 * Explicit user-consent gate for heavy Sandbox B execution or external profile downloads.
 *
 * Static analysis and lightweight Sandbox A may run automatically;
 * Sandbox B (isolated Minecraft/Iris process) MUST wait for explicit user approval.
 */
public final class ConsentManager {
    private boolean sandboxBConsentGranted;
    private boolean profileDownloadConsentGranted;

    public ConsentManager(UsoeConfig config) {
        Objects.requireNonNull(config, "config must not be null");
        this.sandboxBConsentGranted = config.sandboxBConsentGranted();
        this.profileDownloadConsentGranted = false;
    }

    public boolean canLaunchSandboxB(boolean usoeEnabled) {
        return usoeEnabled && sandboxBConsentGranted;
    }

    public void grantSandboxBConsent() {
        this.sandboxBConsentGranted = true;
    }

    public void revokeSandboxBConsent() {
        this.sandboxBConsentGranted = false;
    }

    public boolean canDownloadProfiles() {
        return profileDownloadConsentGranted;
    }

    public void grantProfileDownloadConsent() {
        this.profileDownloadConsentGranted = true;
    }

    public void revokeProfileDownloadConsent() {
        this.profileDownloadConsentGranted = false;
    }
}

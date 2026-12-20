package dev.usoe.api;

/**
 * Structured initialization response returned by the Rust core across JNI.
 */
public record UsoeInitResult(
    String status,
    int abiVersion,
    String coreVersion,
    String envFingerprintHex,
    String message
) {
    public boolean isOk() {
        return "Ok".equals(status);
    }

    public static UsoeInitResult disabled(String reason) {
        return new UsoeInitResult("Disabled", NativeBridge.ABI_VERSION, "0.1.0", "", reason);
    }
}

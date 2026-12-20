package dev.usoe.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Safe loader for the USOE native library (`usoe_ffi.dll` / `.so` / `.dylib`).
 * Verifies the SHA-256 digest before calling {@code System.load} (zero implicit trust).
 */
public final class NativeLibraryLoader {
    private NativeLibraryLoader() {}

    public static String sha256Hex(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file);
                 DigestInputStream din = new DigestInputStream(in, md)) {
                byte[] buf = new byte[8192];
                while (din.read(buf) != -1) {
                    // consume stream
                }
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", e);
        }
    }

    public static JniNativeBridge loadVerified(Path libraryPath, String expectedSha256Hex) throws IOException {
        if (!Files.isRegularFile(libraryPath)) {
            throw new IOException("Native library missing: " + libraryPath);
        }
        String actual = sha256Hex(libraryPath);
        if (expectedSha256Hex == null || !actual.equalsIgnoreCase(expectedSha256Hex)) {
            throw new SecurityException(
                "Native library SHA-256 mismatch (expected=" + expectedSha256Hex + ", actual=" + actual + ")"
            );
        }
        return JniNativeBridge.loadFrom(libraryPath);
    }

    public static String platformLibraryFileName() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) return "usoe_ffi.dll";
        if (os.contains("mac")) return "libusoe_ffi.dylib";
        return "libusoe_ffi.so";
    }
}

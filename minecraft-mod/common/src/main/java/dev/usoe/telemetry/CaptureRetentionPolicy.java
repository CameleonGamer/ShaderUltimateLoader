package dev.usoe.telemetry;

import dev.usoe.config.UsoeConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 100% local capture retention policy (zero network telemetry).
 *
 * - Raw captures from PASS validations are deleted automatically unless debug retention is enabled.
 * - Failed/debug captures are pruned oldest-first to stay within the configured disk quota.
 */
public final class CaptureRetentionPolicy {
    private final boolean retainDebugCaptures;
    private final long quotaBytes;

    public CaptureRetentionPolicy(UsoeConfig config) {
        this.retainDebugCaptures = config.retainDebugCaptures();
        this.quotaBytes = Math.max(0L, config.captureQuotaBytes());
    }

    public boolean shouldDeleteAfterValidation(boolean validationPassed) {
        return validationPassed && !retainDebugCaptures;
    }

    public void onValidationFinished(Path rawCapturePath, boolean validationPassed) throws IOException {
        if (rawCapturePath == null || !Files.exists(rawCapturePath)) {
            return;
        }
        if (shouldDeleteAfterValidation(validationPassed)) {
            Files.deleteIfExists(rawCapturePath);
        }
    }

    public long enforceQuota(Path captureDir) throws IOException {
        if (captureDir == null || !Files.isDirectory(captureDir)) {
            return 0L;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(captureDir)) {
            files = stream.filter(Files::isRegularFile)
                .sorted(Comparator.comparingLong(CaptureRetentionPolicy::lastModifiedMillis))
                .toList();
        }
        long total = 0L;
        for (Path f : files) {
            total += Files.size(f);
        }
        long deletedBytes = 0L;
        for (Path f : files) {
            if (total <= quotaBytes) {
                break;
            }
            long sz = Files.size(f);
            if (Files.deleteIfExists(f)) {
                total -= sz;
                deletedBytes += sz;
            }
        }
        return deletedBytes;
    }

    private static long lastModifiedMillis(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}

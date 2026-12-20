package dev.usoe.client;

import dev.usoe.config.UsoeConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal, dependency-free local JSON persistence for {@link UsoeConfig} (`config/usoe.json`).
 */
public final class UsoeConfigStore {
    private static final Pattern BOOL_FIELD = Pattern.compile("\"%s\"\\s*:\\s*(true|false)");
    private static final Pattern LONG_FIELD = Pattern.compile("\"%s\"\\s*:\\s*(\\d+)");

    private UsoeConfigStore() {}

    public static UsoeConfig loadOrCreate(Path configPath) {
        UsoeConfig defaults = UsoeConfig.defaults();
        if (!Files.isRegularFile(configPath)) {
            saveQuietly(configPath, defaults);
            return defaults;
        }
        try {
            String json = Files.readString(configPath, StandardCharsets.UTF_8);
            return new UsoeConfig(
                getBool(json, "enabled", defaults.enabled()),
                getBool(json, "strictBitExactMode", defaults.strictBitExactMode()),
                getBool(json, "lightInGameObservationEnabled", defaults.lightInGameObservationEnabled()),
                getBool(json, "sandboxBConsentGranted", defaults.sandboxBConsentGranted()),
                getBool(json, "retainDebugCaptures", defaults.retainDebugCaptures()),
                getLong(json, "captureQuotaBytes", defaults.captureQuotaBytes()),
                getLong(json, "cpuCacheBudgetBytes", defaults.cpuCacheBudgetBytes()),
                getLong(json, "gpuCacheBudgetBytes", defaults.gpuCacheBudgetBytes())
            );
        } catch (IOException e) {
            return defaults;
        }
    }

    public static void save(Path configPath, UsoeConfig cfg) throws IOException {
        if (configPath.getParent() != null) {
            Files.createDirectories(configPath.getParent());
        }
        String json = "{\n"
            + "  \"enabled\": " + cfg.enabled() + ",\n"
            + "  \"strictBitExactMode\": " + cfg.strictBitExactMode() + ",\n"
            + "  \"lightInGameObservationEnabled\": " + cfg.lightInGameObservationEnabled() + ",\n"
            + "  \"sandboxBConsentGranted\": " + cfg.sandboxBConsentGranted() + ",\n"
            + "  \"retainDebugCaptures\": " + cfg.retainDebugCaptures() + ",\n"
            + "  \"captureQuotaBytes\": " + cfg.captureQuotaBytes() + ",\n"
            + "  \"cpuCacheBudgetBytes\": " + cfg.cpuCacheBudgetBytes() + ",\n"
            + "  \"gpuCacheBudgetBytes\": " + cfg.gpuCacheBudgetBytes() + "\n"
            + "}\n";
        Files.writeString(configPath, json, StandardCharsets.UTF_8);
    }

    public static void saveQuietly(Path configPath, UsoeConfig cfg) {
        try {
            save(configPath, cfg);
        } catch (IOException ignored) {
            // Best-effort local persistence
        }
    }

    private static boolean getBool(String json, String field, boolean fallback) {
        Matcher m = Pattern.compile(BOOL_FIELD.pattern().formatted(field)).matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : fallback;
    }

    private static long getLong(String json, String field, long fallback) {
        Matcher m = Pattern.compile(LONG_FIELD.pattern().formatted(field)).matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : fallback;
    }
}

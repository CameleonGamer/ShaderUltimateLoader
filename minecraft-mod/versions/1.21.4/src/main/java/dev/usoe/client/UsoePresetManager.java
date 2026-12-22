package dev.usoe.client;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One-click optimization presets and persistent per-(GPU, shaderpack) profiles
 * stored under {@code <gameDir>/.usoe/profiles/}.
 *
 * Guarantees:
 * - Zero modification to original shaderpack files on disk (F-01).
 * - {@link Preset#STRICT} restores exact 0 ULP defaults (F-07).
 * - {@code balanced} and {@code lowend} keep 100% native resolution sharpness ({@code res=OFF}).
 */
public final class UsoePresetManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("usoe");

    public enum Preset {
        STRICT,
        BALANCED,
        LOWEND,
        TURBO
    }

    private static final Pattern STR_FIELD = Pattern.compile("\"%s\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern BOOL_FIELD = Pattern.compile("\"%s\"\\s*:\\s*(true|false)");
    private static final Pattern INT_FIELD = Pattern.compile("\"%s\"\\s*:\\s*(-?\\d+)");

    private UsoePresetManager() {}

    /**
     * Applies a one-click preset across all USOE subsystems.
     * Returns {@code true} if the GLSL optimizer mode/scale changed (suggesting {@code F3+R}).
     */
    public static boolean applyPreset(Preset preset) {
        if (preset == null) return false;
        GlslMemoryOptimizer.Mode prevGlsl = GlslMemoryOptimizer.getMode();
        int prevLoops = GlslMemoryOptimizer.getLoopScalePct();

        switch (preset) {
            case STRICT -> {
                CompositePassCache.setMode(CompositePassCache.Mode.STRICT);
                CompositePassCache.setEnabled(false);
                ShadowPassCache.setMode(ShadowPassCache.Mode.STRICT);
                ShadowPassCache.setAmortizeShadowCompInterval(1);
                ShadowPassCache.setEnabled(false);
                ShaderLodController.setMode(ShaderLodController.Mode.OFF);
                GlslMemoryOptimizer.setMode(GlslMemoryOptimizer.Mode.OFF);
                DynamicResController.setMode(DynamicResController.Mode.OFF);
            }
            case BALANCED -> {
                CompositePassCache.setMode(CompositePassCache.Mode.PERF);
                CompositePassCache.setPerfInterval(2);
                CompositePassCache.setPerfSkipDeferred(true);
                CompositePassCache.setEnabled(true);

                ShadowPassCache.setMode(ShadowPassCache.Mode.PERF);
                ShadowPassCache.setLiveEntitiesMode(true);
                ShadowPassCache.setCamCellBlocks(2);
                ShadowPassCache.setWarmupOnChunk(2);
                ShadowPassCache.setRefreshCooldownFrames(1);
                ShadowPassCache.setAmortizeShadowCompInterval(2);
                ShadowPassCache.setEnabled(true);

                ShaderLodController.setMode(ShaderLodController.Mode.MEDIUM);
                ShaderLodController.setCullBehindCamera(true);
                ShaderLodController.setCullOccludedEntities(true);
                ShaderLodController.setSkySkipEnabled(true);

                GlslMemoryOptimizer.setLoopScalePct(70);
                GlslMemoryOptimizer.setMode(GlslMemoryOptimizer.Mode.PERF);

                DynamicResController.setMode(DynamicResController.Mode.OFF);
            }
            case LOWEND -> {
                CompositePassCache.setMode(CompositePassCache.Mode.PERF);
                CompositePassCache.setPerfInterval(2);
                CompositePassCache.setPerfSkipDeferred(true);
                CompositePassCache.setEnabled(true);

                ShadowPassCache.setMode(ShadowPassCache.Mode.PERF);
                ShadowPassCache.setLiveEntitiesMode(true);
                ShadowPassCache.setCamCellBlocks(4);
                ShadowPassCache.setSunStepTicks(30);
                ShadowPassCache.setWarmupOnChunk(2);
                ShadowPassCache.setRefreshCooldownFrames(1);
                ShadowPassCache.setAmortizeShadowCompInterval(3);
                ShadowPassCache.setEnabled(true);

                ShaderLodController.setMode(ShaderLodController.Mode.HIGH);
                ShaderLodController.setCullBehindCamera(true);
                ShaderLodController.setCullOccludedEntities(true);
                ShaderLodController.setSkySkipEnabled(true);

                GlslMemoryOptimizer.setLoopScalePct(50);
                GlslMemoryOptimizer.setMode(GlslMemoryOptimizer.Mode.PERF);

                DynamicResController.setMode(DynamicResController.Mode.OFF);
            }
            case TURBO -> {
                CompositePassCache.setMode(CompositePassCache.Mode.PERF);
                CompositePassCache.setPerfInterval(3);
                CompositePassCache.setPerfSkipDeferred(true);
                CompositePassCache.setEnabled(true);

                ShadowPassCache.setMode(ShadowPassCache.Mode.PERF);
                ShadowPassCache.setLiveEntitiesMode(false);
                ShadowPassCache.setCamCellBlocks(6);
                ShadowPassCache.setSunStepTicks(40);
                ShadowPassCache.setWarmupOnChunk(1);
                ShadowPassCache.setRefreshCooldownFrames(0);
                ShadowPassCache.setAmortizeShadowCompInterval(4);
                ShadowPassCache.setEnabled(true);

                ShaderLodController.setMode(ShaderLodController.Mode.HIGH);
                ShaderLodController.setCullBehindCamera(true);
                ShaderLodController.setCullOccludedEntities(true);
                ShaderLodController.setSkySkipEnabled(true);

                GlslMemoryOptimizer.setLoopScalePct(40);
                GlslMemoryOptimizer.setMode(GlslMemoryOptimizer.Mode.PERF);

                DynamicResController.setSharpness(0.75f);
                DynamicResController.setMode(DynamicResController.Mode.BALANCED);
            }
        }

        return prevGlsl != GlslMemoryOptimizer.getMode() || prevLoops != GlslMemoryOptimizer.getLoopScalePct();
    }

    public static Path getActiveProfilePath() {
        Path dir = FabricLoader.getInstance().getGameDir().resolve(".usoe").resolve("profiles");
        String gpu = sanitize(UsoeClientMod.getGpuRenderer());
        String pack = sanitize(UsoeClientMod.getLastAnalyzedPack());
        if (pack.isEmpty()) pack = "global";
        if (gpu.isEmpty()) gpu = "unknown_gpu";
        return dir.resolve(gpu + "__" + pack + ".json");
    }

    public static Path saveCurrentProfile() throws IOException {
        Path path = getActiveProfilePath();
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        String json = "{\n"
            + "  \"gpu\": \"" + escape(UsoeClientMod.getGpuRenderer()) + "\",\n"
            + "  \"pack\": \"" + escape(UsoeClientMod.getLastAnalyzedPack()) + "\",\n"
            + "  \"cacheEnabled\": " + CompositePassCache.isEnabled() + ",\n"
            + "  \"cacheMode\": \"" + CompositePassCache.getMode().name() + "\",\n"
            + "  \"cacheInterval\": " + CompositePassCache.getPerfInterval() + ",\n"
            + "  \"cacheDeferred\": " + CompositePassCache.isPerfSkipDeferred() + ",\n"
            + "  \"shadowEnabled\": " + ShadowPassCache.isEnabled() + ",\n"
            + "  \"shadowMode\": \"" + ShadowPassCache.getMode().name() + "\",\n"
            + "  \"shadowEntitiesLive\": " + ShadowPassCache.isLiveEntitiesMode() + ",\n"
            + "  \"shadowCell\": " + ShadowPassCache.getCamCellBlocks() + ",\n"
            + "  \"shadowSunStep\": " + ShadowPassCache.getSunStepTicks() + ",\n"
            + "  \"shadowWarmup\": " + ShadowPassCache.getWarmupOnChunk() + ",\n"
            + "  \"shadowCooldown\": " + ShadowPassCache.getRefreshCooldownFrames() + ",\n"
            + "  \"shadowAmortize\": " + ShadowPassCache.getAmortizeShadowCompInterval() + ",\n"
            + "  \"lodMode\": \"" + ShaderLodController.getMode().name() + "\",\n"
            + "  \"lodBehind\": " + ShaderLodController.isCullBehindCameraEnabled() + ",\n"
            + "  \"lodOcclusion\": " + ShaderLodController.isCullOccludedEntitiesEnabled() + ",\n"
            + "  \"lodSkySkip\": " + ShaderLodController.isSkySkipEnabled() + ",\n"
            + "  \"glslMode\": \"" + GlslMemoryOptimizer.getMode().name() + "\",\n"
            + "  \"glslLoopScale\": " + GlslMemoryOptimizer.getLoopScalePct() + ",\n"
            + "  \"resMode\": \"" + DynamicResController.getMode().name() + "\",\n"
            + "  \"resSharp\": " + Math.round(DynamicResController.getSharpness() * 100.0f) + "\n"
            + "}\n";
        Files.writeString(path, json, StandardCharsets.UTF_8);
        LOGGER.info("[USOE] Saved profile to {}", path.toAbsolutePath());
        return path;
    }

    public static boolean loadActiveProfile() {
        Path path = getActiveProfilePath();
        if (!Files.isRegularFile(path)) {
            return false;
        }
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            CompositePassCache.setMode(parseEnum(CompositePassCache.Mode.class, getStr(json, "cacheMode"), CompositePassCache.Mode.STRICT));
            CompositePassCache.setPerfInterval(getInt(json, "cacheInterval", 2));
            CompositePassCache.setPerfSkipDeferred(getBool(json, "cacheDeferred", true));
            CompositePassCache.setEnabled(getBool(json, "cacheEnabled", false));

            ShadowPassCache.setMode(parseEnum(ShadowPassCache.Mode.class, getStr(json, "shadowMode"), ShadowPassCache.Mode.STRICT));
            ShadowPassCache.setLiveEntitiesMode(getBool(json, "shadowEntitiesLive", true));
            ShadowPassCache.setCamCellBlocks(getInt(json, "shadowCell", 1));
            ShadowPassCache.setSunStepTicks(getInt(json, "shadowSunStep", 20));
            ShadowPassCache.setWarmupOnChunk(getInt(json, "shadowWarmup", 4));
            ShadowPassCache.setRefreshCooldownFrames(getInt(json, "shadowCooldown", 2));
            ShadowPassCache.setAmortizeShadowCompInterval(getInt(json, "shadowAmortize", 1));
            ShadowPassCache.setEnabled(getBool(json, "shadowEnabled", false));

            ShaderLodController.setMode(parseEnum(ShaderLodController.Mode.class, getStr(json, "lodMode"), ShaderLodController.Mode.OFF));
            ShaderLodController.setCullBehindCamera(getBool(json, "lodBehind", true));
            ShaderLodController.setCullOccludedEntities(getBool(json, "lodOcclusion", true));
            ShaderLodController.setSkySkipEnabled(getBool(json, "lodSkySkip", true));

            GlslMemoryOptimizer.setLoopScalePct(getInt(json, "glslLoopScale", 65));
            GlslMemoryOptimizer.setMode(parseEnum(GlslMemoryOptimizer.Mode.class, getStr(json, "glslMode"), GlslMemoryOptimizer.Mode.OFF));

            DynamicResController.setSharpness(getInt(json, "resSharp", 60) / 100.0f);
            DynamicResController.setMode(parseEnum(DynamicResController.Mode.class, getStr(json, "resMode"), DynamicResController.Mode.OFF));

            LOGGER.info("[USOE] Loaded profile from {}", path.toAbsolutePath());
            return true;
        } catch (IOException e) {
            LOGGER.warn("[USOE] Failed to load profile '{}': {}", path, e.getMessage());
            return false;
        }
    }

    public static boolean deleteActiveProfile() {
        Path path = getActiveProfilePath();
        try {
            return Files.deleteIfExists(path);
        } catch (IOException e) {
            return false;
        }
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("_+", "_").trim();
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String getStr(String json, String field) {
        Matcher m = Pattern.compile(STR_FIELD.pattern().formatted(field)).matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static boolean getBool(String json, String field, boolean fallback) {
        Matcher m = Pattern.compile(BOOL_FIELD.pattern().formatted(field)).matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : fallback;
    }

    private static int getInt(String json, String field, int fallback) {
        Matcher m = Pattern.compile(INT_FIELD.pattern().formatted(field)).matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : fallback;
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> cls, String val, E fallback) {
        if (val == null) return fallback;
        try {
            return Enum.valueOf(cls, val);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}

package dev.usoe.client;

import dev.usoe.adapter.Mc1214IrisAdapter;
import dev.usoe.api.IrisPipelineAdapter;
import dev.usoe.api.NativeBridge;
import dev.usoe.api.UsoeEnvironment;
import dev.usoe.api.UsoeInitResult;
import dev.usoe.bridge.JniNativeBridge;
import dev.usoe.bridge.NativeLibraryLoader;
import dev.usoe.config.ConsentManager;
import dev.usoe.config.UsoeConfig;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL11;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;

/**
 * Real Fabric 1.21.4 client entrypoint for USOE (Universal Shader Optimization Engine).
 *
 * Guarantees:
 * - Zero modification to original shaderpack files (F-01).
 * - Verified SHA-256 extraction and loading of the native Rust core (`usoe_ffi.dll`).
 * - Clean automatic fallback (disables USOE) on any error, ABI mismatch, or missing Iris (F-04).
 * - Explicit user consent required before launching heavy Sandbox B.
 */
public final class UsoeClientMod implements ClientModInitializer {
    public static final String MOD_ID = "usoe";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static Path configPath;
    private static UsoeConfig config = UsoeConfig.defaults();
    private static ConsentManager consentManager = new ConsentManager(config);
    private static JniNativeBridge nativeBridge;
    private static boolean nativeInitialized = false;
    private static String lastAnalyzedPack = "";
    private static String lastAnalysisJson = "";
    private static Path lastReportPath;
    private static String gpuRendererName = "unknown";
    private static String envFingerprintShort = "none";
    private static final GlTimerProbe TIMER_PROBE = new GlTimerProbe();
    private static KeyBinding openUiKey;

    @Override
    public void onInitializeClient() {
        configPath = FabricLoader.getInstance().getConfigDir().resolve("usoe.json");
        config = UsoeConfigStore.loadOrCreate(configPath);
        consentManager = new ConsentManager(config);

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            UsoeCommands.register(dispatcher)
        );

        openUiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.usoe.open_ui",
            InputUtil.Type.KEYSYM,
            GLFW.GLFW_KEY_U,
            "category.usoe"
        ));

        LOGGER.info("[USOE] Initializing client mod (strict bit-exact mode = {}, sandboxB consent = {})",
            config.strictBitExactMode(), config.sandboxBConsentGranted());

        if (!config.enabled()) {
            LOGGER.info("[USOE] Disabled by configuration; original shader pipeline runs untouched.");
            return;
        }

        if (!FabricLoader.getInstance().isModLoaded("iris")) {
            LOGGER.warn("[USOE] Iris not detected; disabling USOE cleanly (F-04).");
            return;
        }

        // Defer native GL initialization until the OpenGL context is created on the first client tick.
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (!nativeInitialized && client.getWindow() != null) {
                initializeNativeAndGl();
            }
            if (nativeInitialized && config.lightInGameObservationEnabled()) {
                observeActiveShaderpack();
            }
            if (nativeInitialized) {
                ShaderLodController.onClientTick();
                DynamicResController.onClientTick();
            }
            while (openUiKey != null && openUiKey.wasPressed()) {
                if (client.currentScreen == null) {
                    client.setScreen(new UsoeConfigScreen(null));
                }
            }
        });

        ClientChunkEvents.CHUNK_LOAD.register((world, chunk) -> {
            CompositePassCache.onChunkMutated();
            ShadowPassCache.onChunkMutated();
        });
        ClientChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> {
            CompositePassCache.onChunkMutated();
            ShadowPassCache.onChunkMutated();
        });

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            DynamicResController.shutdown();
            ShadowPassCache.shutdown();
            CompositePassCache.reset();
            IrisPassProfiler.shutdown();
            TIMER_PROBE.close();
            if (nativeBridge != null) {
                nativeBridge.close();
                nativeBridge = null;
                nativeInitialized = false;
            }
            LOGGER.info("[USOE] Cleanly shut down.");
        });
    }

    private void initializeNativeAndGl() {
        try {
            String irisVersion = FabricLoader.getInstance().getModContainer("iris")
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
            String loaderVersion = FabricLoader.getInstance().getModContainer("fabricloader")
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
            String usoeVersion = FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(ModContainer::getMetadata)
                .map(m -> m.getVersion().getFriendlyString())
                .orElse("0.1.0");

            IrisPipelineAdapter adapter = new Mc1214IrisAdapter(true, irisVersion, null);
            if (!adapter.isCompatibleRuntime()) {
                LOGGER.warn("[USOE] Incompatible runtime backend ({}); disabling cleanly (F-04).",
                    adapter.detectActiveBackend());
                config = new UsoeConfig(false, config.strictBitExactMode(), false, false, false,
                    config.captureQuotaBytes(), config.cpuCacheBudgetBytes(), config.gpuCacheBudgetBytes());
                return;
            }

            Path stagedDll = extractAndVerifyNativeLibrary(usoeVersion);
            String expectedSha = readBundledSha256();
            nativeBridge = NativeLibraryLoader.loadVerified(stagedDll, expectedSha);

            String gpuVendor = safeGlString(GL11.GL_VENDOR);
            String gpuRenderer = safeGlString(GL11.GL_RENDERER);
            String glVersion = safeGlString(GL11.GL_VERSION);

            UsoeEnvironment env = adapter.captureEnvironment(
                loaderVersion, usoeVersion, gpuVendor, gpuRenderer, glVersion, glVersion
            );
            UsoeInitResult result = nativeBridge.initialize(env);
            if (!result.isOk()) {
                LOGGER.error("[USOE] Native core init rejected ({}); disabling cleanly (F-04): {}",
                    result.status(), result.message());
                nativeBridge.close();
                nativeBridge = null;
                nativeInitialized = false;
                config = new UsoeConfig(false, config.strictBitExactMode(), false, false, false,
                    config.captureQuotaBytes(), config.cpuCacheBudgetBytes(), config.gpuCacheBudgetBytes());
                return;
            }

            TIMER_PROBE.initIfNeeded();
            nativeInitialized = true;
            gpuRendererName = gpuRenderer;
            envFingerprintShort = result.envFingerprintHex().substring(0, Math.min(16, result.envFingerprintHex().length()));
            LOGGER.info("[USOE] Active! {} | GPU='{}' | GL='{}' | envFp={}...",
                result.message(), gpuRenderer, glVersion, envFingerprintShort);
        } catch (Throwable t) {
            LOGGER.error("[USOE] Initialization failed; disabling cleanly and falling back to original shader (F-04).", t);
            nativeInitialized = false;
            if (nativeBridge != null) {
                nativeBridge.close();
                nativeBridge = null;
            }
            config = new UsoeConfig(false, config.strictBitExactMode(), false, false, false,
                config.captureQuotaBytes(), config.cpuCacheBudgetBytes(), config.gpuCacheBudgetBytes());
        }
    }

    private void observeActiveShaderpack() {
        try {
            if (!IrisApi.getInstance().isShaderPackInUse()) {
                lastAnalyzedPack = "";
                return;
            }
            Optional<String> packNameOpt = Iris.getIrisConfig().getShaderPackName();
            if (packNameOpt.isEmpty()) {
                return;
            }
            String packName = packNameOpt.get();
            if (packName.equals(lastAnalyzedPack)) {
                return;
            }
            lastAnalyzedPack = packName;
            // Auto-load saved user profile for this (GPU, shaderpack) pair if one exists (keeps STRICT default otherwise, F-07).
            if (UsoePresetManager.loadActiveProfile()) {
                LOGGER.info("[USOE] Auto-loaded saved profile for '{}' on '{}'", packName, gpuRendererName);
                var mc = net.minecraft.client.MinecraftClient.getInstance();
                if (mc != null && mc.player != null && GlslMemoryOptimizer.isEnabled()) {
                    mc.player.sendMessage(net.minecraft.text.Text.literal(
                        "§a[USOE]§r Profil auto-chargé pour §f" + packName + "§r — appuyez sur §fF3+R§r pour appliquer GLSL=" + GlslMemoryOptimizer.getMode() + "."
                    ), false);
                }
            }
            Path packPath = Iris.getShaderpacksDirectory().resolve(packName);
            boolean isZip = Files.isRegularFile(packPath) && packName.toLowerCase().endsWith(".zip");
            if ((Files.isDirectory(packPath) || isZip) && nativeBridge != null) {
                String analysisJson = nativeBridge.analyzeShaderpackJson(packPath);
                lastAnalysisJson = analysisJson;
                lastReportPath = saveAnalysisReport(packName, analysisJson);
                boolean ok = analysisJson.contains("\"status\":\"Ok\"");
                if (ok) {
                    LOGGER.info("[USOE] Read-only analysis completed for '{}' (type={}, length={} chars, report={}, sandboxBConsentGranted={})",
                        packName, isZip ? "zip" : "dir", analysisJson.length(),
                        lastReportPath != null ? lastReportPath.getFileName() : "unsaved",
                        consentManager.canLaunchSandboxB(config.enabled()));
                } else {
                    LOGGER.warn("[USOE] Read-only analysis REJECTED for '{}' (type={}, report={}): {}",
                        packName, isZip ? "zip" : "dir",
                        lastReportPath != null ? lastReportPath.getFileName() : "unsaved",
                        analysisJson);
                }
            } else {
                LOGGER.info("[USOE] Detected shaderpack '{}' (unsupported container type; original shader runs untouched)", packName);
            }
        } catch (Throwable t) {
            LOGGER.warn("[USOE] Lightweight shaderpack observation skipped: {}", t.getMessage());
        }
    }

    public static void onFrameBegin() {
        if (nativeInitialized) {
            TIMER_PROBE.beginFrame();
        }
    }

    public static void onFrameEnd() {
        if (nativeInitialized) {
            CompositePassCache.onFrameEnd();
            IrisPassProfiler.onFrameEnd();
            TIMER_PROBE.endFrame();
        }
    }

    public static double getLastGpuFrameMs() {
        return TIMER_PROBE.getLastMeasuredMs();
    }

    public static double getGpuFrameAvgMs() {
        return TIMER_PROBE.getAvgMs();
    }

    public static double getGpuFrameP99Ms() {
        return TIMER_PROBE.getP99Ms();
    }

    public static double getGpuFrameMaxMs() {
        return TIMER_PROBE.getMaxMs();
    }

    public static boolean isMoreCullingLoaded() {
        return FabricLoader.getInstance().isModLoaded("moreculling");
    }

    public static boolean isNativeInitialized() {
        return nativeInitialized;
    }

    public static String getGpuRenderer() {
        return gpuRendererName;
    }

    public static String getEnvFingerprintShort() {
        return envFingerprintShort;
    }

    public static String getLastAnalyzedPack() {
        return lastAnalyzedPack.isEmpty() ? "none" : lastAnalyzedPack;
    }

    public static String getLastAnalysisJson() {
        return lastAnalysisJson;
    }

    public static Path getLastReportPath() {
        return lastReportPath;
    }

    public static void setSandboxBConsent(boolean granted) {
        if (granted) {
            consentManager.grantSandboxBConsent();
        } else {
            consentManager.revokeSandboxBConsent();
        }
        config = new UsoeConfig(
            config.enabled(),
            config.strictBitExactMode(),
            config.lightInGameObservationEnabled(),
            granted,
            config.retainDebugCaptures(),
            config.captureQuotaBytes(),
            config.cpuCacheBudgetBytes(),
            config.gpuCacheBudgetBytes()
        );
        if (configPath != null) {
            UsoeConfigStore.saveQuietly(configPath, config);
        }
    }

    private static Path saveAnalysisReport(String packName, String json) {
        try {
            Path reportsDir = FabricLoader.getInstance().getGameDir()
                .resolve(".usoe").resolve("reports");
            Files.createDirectories(reportsDir);
            String safeName = packName.replaceAll("[^a-zA-Z0-9._-]", "_");
            Path reportFile = reportsDir.resolve(safeName + ".json");
            Files.writeString(reportFile, json, StandardCharsets.UTF_8);
            return reportFile;
        } catch (IOException e) {
            LOGGER.warn("[USOE] Failed to write local analysis report: {}", e.getMessage());
            return null;
        }
    }

    public static NativeBridge getNativeBridge() {
        return nativeBridge;
    }

    public static ConsentManager getConsentManager() {
        return consentManager;
    }

    public static UsoeConfig getConfig() {
        return config;
    }

    private static Path extractAndVerifyNativeLibrary(String usoeVersion) throws IOException {
        String libName = NativeLibraryLoader.platformLibraryFileName();
        String resourcePath = "/natives/win32-x86_64/" + libName;
        Path targetDir = FabricLoader.getInstance().getGameDir()
            .resolve(".usoe").resolve("natives").resolve(usoeVersion);
        Files.createDirectories(targetDir);
        Path targetFile = targetDir.resolve(libName);
        try (InputStream in = UsoeClientMod.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IOException("Bundled native library missing from JAR: " + resourcePath);
            }
            Files.copy(in, targetFile, StandardCopyOption.REPLACE_EXISTING);
        }
        return targetFile;
    }

    private static String readBundledSha256() throws IOException {
        String libName = NativeLibraryLoader.platformLibraryFileName();
        String shaPath = "/natives/win32-x86_64/" + libName + ".sha256";
        try (InputStream in = UsoeClientMod.class.getResourceAsStream(shaPath)) {
            if (in == null) {
                throw new IOException("Bundled SHA-256 checksum missing from JAR: " + shaPath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
    }

    private static String safeGlString(int name) {
        try {
            String value = GL11.glGetString(name);
            return value != null ? value : "unknown";
        } catch (Throwable t) {
            return "unknown";
        }
    }
}

package dev.usoe.client;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import dev.usoe.api.NativeBridge;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Client-side `/usoe` command tree for inspecting live GPU timing, read-only shader analysis,
 * saved report paths, and managing explicit Sandbox B user consent.
 */
public final class UsoeCommands {
    private static final Pattern PASS_ENTRY = Pattern.compile(
        "\\{\"pass_id\":\\d+,\"pass_name\":\"([^\"]+)\",\"class\":\"([^\"]+)\""
    );
    private static final Pattern COMPLEXITY_ENTRY = Pattern.compile(
        "\"pass_name\":\"([^\"]+)\".*?\"complexity\":\\{\"texture_samples\":(\\d+),\"expensive_math_calls\":(\\d+),\"loop_count\":(\\d+),\"preprocessor_branches\":(\\d+),\"image_or_atomic_ops\":(\\d+)\\}"
    );
    private static final Pattern PURE_FUNC_ENTRY = Pattern.compile(
        "\"name\":\"([^\"]+)\",\"return_type\":\"[^\"]+\",\"pure_candidate\":true"
    );
    private static final Pattern MSG_FIELD = Pattern.compile("\"message\":\"((?:\\\\.|[^\"])*)\"");
    private static final Pattern REASON_FIELD = Pattern.compile("\"reason\":\"((?:\\\\.|[^\"])*)\"");

    private static String extractField(Pattern pattern, String json) {
        Matcher m = pattern.matcher(json);
        return m.find() ? m.group(1) : "raison inconnue";
    }

    private static String extractMessage(String json) {
        return extractField(MSG_FIELD, json);
    }

    private static String extractReason(String json) {
        return extractField(REASON_FIELD, json);
    }

    private UsoeCommands() {}

    public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(ClientCommandManager.literal("usoe")
            .then(ClientCommandManager.literal("status")
                .executes(ctx -> {
                    FabricClientCommandSource src = ctx.getSource();
                    double gpuMs = UsoeClientMod.getLastGpuFrameMs();
                    String fpsEst = gpuMs > 0.001 ? String.format("%.1f", 1000.0 / gpuMs) : "n/a";
                    src.sendFeedback(Text.literal("§b[USOE]§r active=" + UsoeClientMod.isNativeInitialized()
                        + " | strict0ULP=" + UsoeClientMod.getConfig().strictBitExactMode()
                        + " | sandboxBConsent=" + UsoeClientMod.getConsentManager().canLaunchSandboxB(UsoeClientMod.getConfig().enabled())));
                    src.sendFeedback(Text.literal("§b[USOE]§r GPU=" + UsoeClientMod.getGpuRenderer()
                        + " | frameGpu=" + String.format("%.3f ms", gpuMs) + " (~" + fpsEst + " GPU-FPS)"
                        + " | envFp=" + UsoeClientMod.getEnvFingerprintShort()));
                    src.sendFeedback(Text.literal("§b[USOE]§r pack=" + UsoeClientMod.getLastAnalyzedPack()
                        + " | compositeCache=" + CompositePassCache.isEnabled()
                        + " | shadowCache=" + ShadowPassCache.isEnabled() + "(" + ShadowPassCache.getMode() + ")"));
                    return 1;
                }))
            .then(ClientCommandManager.literal("passes")
                .executes(ctx -> {
                    FabricClientCommandSource src = ctx.getSource();
                    String json = UsoeClientMod.getLastAnalysisJson();
                    if (json == null || json.isBlank()) {
                        src.sendFeedback(Text.literal("§e[USOE]§r Aucune analyse en mémoire. Activez un shaderpack dans Iris."));
                        return 0;
                    }
                    if (!json.contains("\"status\":\"Ok\"")) {
                        src.sendFeedback(Text.literal("§c[USOE]§r Analyse refusée pour §f" + UsoeClientMod.getLastAnalyzedPack() + "§r : " + extractMessage(json)));
                        return 0;
                    }
                    List<String> exact = new ArrayList<>();
                    List<String> cond = new ArrayList<>();
                    List<String> dyn = new ArrayList<>();

                    Matcher m = PASS_ENTRY.matcher(json);
                    while (m.find()) {
                        String name = m.group(1);
                        String cls = m.group(2);
                        switch (cls) {
                            case "exact_static" -> exact.add(name);
                            case "conditional" -> cond.add(name);
                            default -> dyn.add(name);
                        }
                    }
                    src.sendFeedback(Text.literal("§b[USOE]§r Passes de §f" + UsoeClientMod.getLastAnalyzedPack() + "§r :"));
                    src.sendFeedback(Text.literal("  §aexact_static (" + exact.size() + ")§r : " + formatList(exact)));
                    src.sendFeedback(Text.literal("  §econditional (" + cond.size() + ")§r : " + formatList(cond)));
                    src.sendFeedback(Text.literal("  §cdynamic_unsafe (" + dyn.size() + ")§r : " + formatList(dyn)));
                    return 1;
                }))
            .then(ClientCommandManager.literal("report")
                .executes(ctx -> {
                    FabricClientCommandSource src = ctx.getSource();
                    Path path = UsoeClientMod.getLastReportPath();
                    if (path == null) {
                        src.sendFeedback(Text.literal("§e[USOE]§r Aucun rapport généré pour l'instant."));
                        return 0;
                    }
                    src.sendFeedback(Text.literal("§b[USOE]§r Rapport JSON sauvegardé : §f" + path.toAbsolutePath()));
                    return 1;
                }))
            .then(ClientCommandManager.literal("hotspots")
                .executes(ctx -> {
                    FabricClientCommandSource src = ctx.getSource();
                    String json = UsoeClientMod.getLastAnalysisJson();
                    if (json == null || json.isBlank()) {
                        src.sendFeedback(Text.literal("§e[USOE]§r Aucune analyse en mémoire. Activez un shaderpack dans Iris."));
                        return 0;
                    }
                    if (!json.contains("\"status\":\"Ok\"")) {
                        src.sendFeedback(Text.literal("§c[USOE]§r Analyse refusée pour §f" + UsoeClientMod.getLastAnalyzedPack() + "§r : " + extractMessage(json)));
                        return 0;
                    }
                    int cut = json.indexOf("\"classification\"");
                    String analysisSlice = cut > 0 ? json.substring(0, cut) : json;
                    Set<String> pureNames = new HashSet<>();
                    Matcher pm = PURE_FUNC_ENTRY.matcher(analysisSlice);
                    while (pm.find()) {
                        pureNames.add(pm.group(1));
                    }
                    record HotPass(String name, int score, int tex, int math, int loops, int img) {}
                    List<HotPass> hot = new ArrayList<>();
                    Matcher cm = COMPLEXITY_ENTRY.matcher(analysisSlice);
                    while (cm.find()) {
                        int tex = Integer.parseInt(cm.group(2));
                        int math = Integer.parseInt(cm.group(3));
                        int loops = Integer.parseInt(cm.group(4));
                        int img = Integer.parseInt(cm.group(6));
                        int score = tex * 3 + math + loops * 4 + img * 5;
                        hot.add(new HotPass(cm.group(1), score, tex, math, loops, img));
                    }
                    hot.sort(Comparator.comparingInt(HotPass::score).reversed());
                    src.sendFeedback(Text.literal("§b[USOE]§r Hotspots de §f" + UsoeClientMod.getLastAnalyzedPack()
                        + "§r | fonctions pures candidates (uniques) : §a" + pureNames.size()));
                    int shown = Math.min(5, hot.size());
                    for (int i = 0; i < shown; i++) {
                        HotPass h = hot.get(i);
                        src.sendFeedback(Text.literal("  #" + (i + 1) + " §f" + h.name
                            + "§r (tex=" + h.tex + ", math=" + h.math + ", loops=" + h.loops + ", img=" + h.img + ")"));
                    }
                    return 1;
                }))
            .then(ClientCommandManager.literal("cache")
                .then(ClientCommandManager.literal("on")
                    .executes(ctx -> {
                        CompositePassCache.setEnabled(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Cache inter-frames CompositeRenderer ACTIVÉ (auto-vérification 0 ULP stricte + liste noire auto si divergence)."));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("off")
                    .executes(ctx -> {
                        CompositePassCache.setEnabled(false);
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r Cache inter-frames DÉSACTIVÉ et vidé."));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("reset")
                    .executes(ctx -> {
                        CompositePassCache.reset();
                        ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Cache inter-frames vidé (passes ré-évaluées au prochain frame)."));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("stats")
                    .executes(ctx -> {
                        ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Cache: " + CompositePassCache.formatStats()));
                        ctx.getSource().sendFeedback(Text.literal("  " + CompositePassCache.formatPassDetails()));
                        return 1;
                    }))
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Cache: " + CompositePassCache.formatStats() + " (usage: /usoe cache on|off|stats|reset)"));
                    return 1;
                }))
            .then(ClientCommandManager.literal("shadow")
                .then(ClientCommandManager.literal("on")
                    .executes(ctx -> {
                        ShadowPassCache.setEnabled(true);
                        ShadowPassCache.Mode m = ShadowPassCache.getMode();
                        String note = m == ShadowPassCache.Mode.STRICT
                            ? "§aSTRICT (0 ULP bit-exact)§r"
                            : "§ePERF (opt-in non-0-ULP : cell=" + ShadowPassCache.getCamCellBlocks() + "b, sun=" + ShadowPassCache.getSunStepTicks() + "t, warmup=" + ShadowPassCache.getWarmupOnChunk() + ")§r";
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Cache ombres/shadowcomp ACTIVÉ en mode " + note));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("off")
                    .executes(ctx -> {
                        ShadowPassCache.setEnabled(false);
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r Cache ombres/shadowcomp DÉSACTIVÉ et vidé."));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("mode")
                    .then(ClientCommandManager.literal("strict")
                        .executes(ctx -> {
                            ShadowPassCache.setMode(ShadowPassCache.Mode.STRICT);
                            ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShadowCache mode = §aSTRICT (0 ULP)§r. Les shadowcomp compute/imageStore sont ignorés prudemment (F-04)."));
                            return 1;
                        }))
                    .then(ClientCommandManager.literal("perf")
                        .executes(ctx -> {
                            ShadowPassCache.setMode(ShadowPassCache.Mode.PERF);
                            ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShadowCache mode = §ePERF (opt-in, NON 0-ULP)§r. Réutilise ombres + volumes voxel (shadowcomp) tant que chunkEpoch, cellule caméra (" + ShadowPassCache.getCamCellBlocks() + "b), palier solaire (" + ShadowPassCache.getSunStepTicks() + "t) et météo ne changent pas."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("cell")
                    .then(ClientCommandManager.argument("blocks", IntegerArgumentType.integer(1, 16))
                        .executes(ctx -> {
                            int b = IntegerArgumentType.getInteger(ctx, "blocks");
                            ShadowPassCache.setCamCellBlocks(b);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShadowCache PERF cell=" + b + " bloc(s)."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("sunstep")
                    .then(ClientCommandManager.argument("ticks", IntegerArgumentType.integer(1, 200))
                        .executes(ctx -> {
                            int t = IntegerArgumentType.getInteger(ctx, "ticks");
                            ShadowPassCache.setSunStepTicks(t);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShadowCache PERF sunstep=" + t + " tick(s)."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("warmup")
                    .then(ClientCommandManager.argument("frames", IntegerArgumentType.integer(1, 16))
                        .executes(ctx -> {
                            int f = IntegerArgumentType.getInteger(ctx, "frames");
                            ShadowPassCache.setWarmupOnChunk(f);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShadowCache PERF warmup=" + f + " frame(s) après modif chunk/bloc."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("maxage")
                    .then(ClientCommandManager.argument("frames", IntegerArgumentType.integer(0, 600))
                        .executes(ctx -> {
                            int f = IntegerArgumentType.getInteger(ctx, "frames");
                            ShadowPassCache.setMaxFreezeFrames(f);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShadowCache PERF maxage=" + f + " frame(s) (0 = illimité tant que scène inchangée)."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("reset")
                    .executes(ctx -> {
                        ShadowPassCache.reset();
                        ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Cache ombres/shadowcomp vidé."));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("stats")
                    .executes(ctx -> {
                        ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Shadow: " + ShadowPassCache.formatStats()));
                        return 1;
                    }))
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Shadow: " + ShadowPassCache.formatStats()));
                    ctx.getSource().sendFeedback(Text.literal("  Usage: /usoe shadow on|off|stats|reset | mode strict|perf | cell <1-16> | sunstep <1-200> | warmup <1-16> | maxage <0-600>"));
                    return 1;
                }))
            .then(ClientCommandManager.literal("profile")
                .executes(ctx -> {
                    FabricClientCommandSource src = ctx.getSource();
                    if (!UsoeClientMod.isNativeInitialized()) {
                        src.sendFeedback(Text.literal("§c[USOE]§r Cœur natif non initialisé."));
                        return 0;
                    }
                    if (IrisPassProfiler.isCapturing()) {
                        src.sendFeedback(Text.literal("§e[USOE]§r Capture de profil GPU déjà en cours..."));
                        return 0;
                    }
                    String pack = UsoeClientMod.getLastAnalyzedPack();
                    src.sendFeedback(Text.literal("§b[USOE]§r Capture GL_TIMESTAMP par passe sur 60 frames pour §f" + pack + "§r..."));
                    IrisPassProfiler.startCapture(60, pack, lines -> {
                        for (Text line : lines) {
                            src.sendFeedback(line);
                            UsoeClientMod.LOGGER.info(line.getString().replaceAll("§.", ""));
                        }
                    });
                    return 1;
                }))
            .then(ClientCommandManager.literal("verify")
                .executes(ctx -> {
                    FabricClientCommandSource src = ctx.getSource();
                    NativeBridge bridge = UsoeClientMod.getNativeBridge();
                    if (!UsoeClientMod.isNativeInitialized() || bridge == null) {
                        src.sendFeedback(Text.literal("§c[USOE]§r Cœur natif non initialisé."));
                        return 0;
                    }
                    src.sendFeedback(Text.literal("§b[USOE]§r Exécution double-porte (0 ULP + speedup >= 1.05x) sur GPU..."));
                    MinecraftClient.getInstance().execute(() -> {
                        try {
                            GpuLutVerifier.VerificationSummary s = GpuLutVerifier.runFullDualGateVerification(bridge);
                            src.sendFeedback(Text.literal("§b[USOE]§r [blackbody LUT] "
                                + String.format("direct=%.3f ms | LUT=%.3f ms | %.2fx -> ", s.directGpuMs(), s.lutGpuMs(), s.blackbodySpeedup())
                                + "§c" + extractReason(s.blackbodyDualGateJson())));
                            src.sendFeedback(Text.literal("§b[USOE]§r [Test B linear] " + extractMessage(s.linearApproxResultJson())));
                            src.sendFeedback(Text.literal("§b[USOE]§r [Test C CPU/GPU] " + extractMessage(s.cpuVsGpuResultJson())));
                            src.sendFeedback(Text.literal("§a[USOE]§r [Test D Cache inter-frames 64-step] "
                                + String.format("direct=%.3f ms | hit=%.3f ms | %.2fx -> ", s.heavyDirectMs(), s.heavyCacheHitMs(), s.heavySpeedup())
                                + "§a" + extractReason(s.heavyDualGateJson())));
                            src.sendFeedback(Text.literal("§e[USOE]§r [Test D Invalidation sunAngle] " + extractMessage(s.heavyInvalidationResultJson())));
                            src.sendFeedback(Text.literal("§b[USOE]§r Preuve : §f" + s.profilePath().toAbsolutePath()));
                            UsoeClientMod.LOGGER.info("[USOE] /usoe verify complete: blackbody={}x ({}) | heavyCache={}x ({}) | profile={}",
                                s.blackbodySpeedup(), extractReason(s.blackbodyDualGateJson()),
                                s.heavySpeedup(), extractReason(s.heavyDualGateJson()),
                                s.profilePath());
                        } catch (Throwable t) {
                            UsoeClientMod.LOGGER.error("[USOE] /usoe verify failed", t);
                            src.sendFeedback(Text.literal("§c[USOE]§r Échec vérification GPU : " + t.getMessage()));
                        }
                    });
                    return 1;
                }))
            .then(ClientCommandManager.literal("consent")
                .then(ClientCommandManager.literal("grant")
                    .executes(ctx -> {
                        UsoeClientMod.setSandboxBConsent(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Consentement Sandbox B ACCORDÉ et sauvegardé dans config/usoe.json."));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("revoke")
                    .executes(ctx -> {
                        UsoeClientMod.setSandboxBConsent(false);
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r Consentement Sandbox B RÉVOQUÉ et sauvegardé dans config/usoe.json."));
                        return 1;
                    }))
                .executes(ctx -> {
                    boolean granted = UsoeClientMod.getConsentManager().canLaunchSandboxB(UsoeClientMod.getConfig().enabled());
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r sandboxBConsent=" + granted + " (usage: /usoe consent grant|revoke)"));
                    return 1;
                }))
        );
    }

    private static String formatList(List<String> items) {
        if (items.isEmpty()) {
            return "aucune";
        }
        int limit = 12;
        if (items.size() <= limit) {
            return String.join(", ", items);
        }
        return String.join(", ", items.subList(0, limit)) + " ... (+" + (items.size() - limit) + ")";
    }
}

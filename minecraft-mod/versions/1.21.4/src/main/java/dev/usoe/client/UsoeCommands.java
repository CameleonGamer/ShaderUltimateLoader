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
                    double avgMs = UsoeClientMod.getGpuFrameAvgMs();
                    double p99Ms = UsoeClientMod.getGpuFrameP99Ms();
                    String fpsEst = avgMs > 0.001 ? String.format("%.1f", 1000.0 / avgMs) : (gpuMs > 0.001 ? String.format("%.1f", 1000.0 / gpuMs) : "n/a");
                    src.sendFeedback(Text.literal("§b[USOE]§r active=" + UsoeClientMod.isNativeInitialized()
                        + " | strict0ULP=" + UsoeClientMod.getConfig().strictBitExactMode()
                        + " | moreCulling=" + UsoeClientMod.isMoreCullingLoaded()
                        + " | sandboxBConsent=" + UsoeClientMod.getConsentManager().canLaunchSandboxB(UsoeClientMod.getConfig().enabled())));
                    src.sendFeedback(Text.literal("§b[USOE]§r GPU=" + UsoeClientMod.getGpuRenderer()
                        + String.format(" | frame=%.2fms (avg=%.2fms p99=%.2fms ~%s GPU-FPS)", gpuMs, avgMs, p99Ms, fpsEst)
                        + " | envFp=" + UsoeClientMod.getEnvFingerprintShort()));
                    src.sendFeedback(Text.literal("§b[USOE]§r pack=" + UsoeClientMod.getLastAnalyzedPack()
                        + " | compositeCache=" + CompositePassCache.isEnabled()
                        + " | shadowCache=" + ShadowPassCache.isEnabled() + "(" + ShadowPassCache.getMode() + ")"
                        + " | lod=" + ShaderLodController.getMode() + "(" + ShaderLodController.getActiveTier() + ")"
                        + " | res=" + DynamicResController.getMode() + "(" + Math.round(DynamicResController.getActiveScale() * 100.0f) + "%)"
                        + " | glsl=" + GlslMemoryOptimizer.getMode()));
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
                        String note = CompositePassCache.getMode() == CompositePassCache.Mode.PERF
                            ? "§ePERF (réutilisation alternée staggered, interval=" + CompositePassCache.getPerfInterval() + ", non 0-ULP)§r"
                            : "§aSTRICT (auto-vérification 0 ULP + dual-gate >= 1.05x)§r";
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Cache inter-frames CompositeRenderer ACTIVÉ en mode " + note));
                        return 1;
                    }))
                .then(ClientCommandManager.literal("mode")
                    .then(ClientCommandManager.literal("strict").executes(ctx -> {
                        CompositePassCache.setMode(CompositePassCache.Mode.STRICT);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Cache mode = §aSTRICT (0 ULP)§r."));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("perf").executes(ctx -> {
                        CompositePassCache.setMode(CompositePassCache.Mode.PERF);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r Cache mode = §ePERF (opt-in non 0-ULP, interval=" + CompositePassCache.getPerfInterval() + ", staggered)§r."));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("interval")
                    .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 4))
                        .executes(ctx -> {
                            int n = IntegerArgumentType.getInteger(ctx, "n");
                            CompositePassCache.setPerfInterval(n);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Cache PERF interval=" + n + " (1 = chaque frame, 2 = 1/2 staggered, 3-4 = plus agressif)."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("deferred")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        CompositePassCache.setPerfSkipDeferred(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Cache PERF inclut les passes deferred = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        CompositePassCache.setPerfSkipDeferred(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r Cache PERF inclut les passes deferred = OFF"));
                        return 1;
                    })))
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
                        if (m == ShadowPassCache.Mode.PERF && ShadowPassCache.isCurrentPackAutoBypassed()) {
                            ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r Info : ce pack (SDF/voxel-GI) est en §eAUTO_SKIP§r pour protéger l'éclairage (F-04). Testez §fphoton/BSL/Complementary/iterationT§r ou §f/usoe cache on§r (0 ULP), ou forcez avec §f/usoe shadow unsafe on§r."));
                        }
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
                .then(ClientCommandManager.literal("cooldown")
                    .then(ClientCommandManager.argument("frames", IntegerArgumentType.integer(0, 30))
                        .executes(ctx -> {
                            int f = IntegerArgumentType.getInteger(ctx, "frames");
                            ShadowPassCache.setRefreshCooldownFrames(f);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShadowCache PERF cooldown=" + f + " frame(s) (lisse les 1% lows en déplacement)."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("amortize")
                    .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 8))
                        .executes(ctx -> {
                            int n = IntegerArgumentType.getInteger(ctx, "n");
                            ShadowPassCache.setAmortizeShadowCompInterval(n);
                            ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShadowComp amortize = §e1/" + n + "§r" + (n == 1 ? " (OFF, chaque frame)." : " (compute GI exécuté 1 frame sur " + n + ", sans clear intermédiaire — idéal rethinking-voxels).")));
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
                .then(ClientCommandManager.literal("entities")
                    .then(ClientCommandManager.literal("live").executes(ctx -> {
                        ShadowPassCache.setLiveEntitiesMode(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShadowCache entities = §aLIVE§r (terrain statique caché, entités/joueur/coffres fluides chaque frame !)."));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("cached").executes(ctx -> {
                        ShadowPassCache.setLiveEntitiesMode(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShadowCache entities = §eCACHED§r (FPS max, ombres d'entités figées entre deux rafraîchissements)."));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("matrixfix")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShadowPassCache.setMatrixFixEnabled(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShadowCache matrixfix = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShadowPassCache.setMatrixFixEnabled(false);
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r ShadowCache matrixfix = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("sdfmirror")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShadowPassCache.setSdfMirrorEnabled(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShadowCache sdfmirror = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShadowPassCache.setSdfMirrorEnabled(false);
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r ShadowCache sdfmirror = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("skipclear")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShadowPassCache.setSkipClearEnabled(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShadowCache skipclear = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShadowPassCache.setSkipClearEnabled(false);
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r ShadowCache skipclear = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("unsafe")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShadowPassCache.setAllowUnsafeVoxelGi(true);
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r ShadowCache voxelGi = §cUNSAFE_ON§r (expérimental : force le cache sur packs SDF/GI comme rethinking-voxels)."));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShadowPassCache.setAllowUnsafeVoxelGi(false);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShadowCache voxelGi = §aAUTO_SKIP§r (protège automatiquement les packs SDF/GI à état temporel, F-04)."));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("skipcomp")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShadowPassCache.setSkipShadowCompOnHit(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShadowCache skipcomp = ON (saute shadowcomp selon compmask sur HIT)."));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShadowPassCache.setSkipShadowCompOnHit(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShadowCache skipcomp = OFF (laisse tourner shadowcomp chaque frame, cache uniquement Shadow Terrain)."));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("compmask")
                    .then(ClientCommandManager.argument("mask", IntegerArgumentType.integer(0, 255))
                        .executes(ctx -> {
                            int m = IntegerArgumentType.getInteger(ctx, "mask");
                            ShadowPassCache.setSkipShadowCompMask(m);
                            ctx.getSource().sendFeedback(Text.literal(String.format("§b[USOE]§r ShadowCache compmask = %d (0x%02x : bit0=shadowcomp, bit1=shadowcomp1, bit2=shadowcomp2).", m, m)));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("debug")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShadowPassCache.setDebugEnabled(true);
                        ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShadowCache debug = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShadowPassCache.setDebugEnabled(false);
                        ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShadowCache debug = OFF"));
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
            .then(ClientCommandManager.literal("lod")
                .then(ClientCommandManager.literal("off").executes(ctx -> {
                    ShaderLodController.setMode(ShaderLodController.Mode.OFF);
                    ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r ShaderLOD DÉSACTIVÉ (qualité originale du shaderpack)."));
                    return 1;
                }))
                .then(ClientCommandManager.literal("low").executes(ctx -> {
                    ShaderLodController.setMode(ShaderLodController.Mode.LOW);
                    ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShaderLOD = §aLOW§r (" + ShaderLodController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("medium").executes(ctx -> {
                    ShaderLodController.setMode(ShaderLodController.Mode.MEDIUM);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShaderLOD = §eMEDIUM§r (" + ShaderLodController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("high").executes(ctx -> {
                    ShaderLodController.setMode(ShaderLodController.Mode.HIGH);
                    ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r ShaderLOD = §cHIGH§r (" + ShaderLodController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("auto").executes(ctx -> {
                    ShaderLodController.setMode(ShaderLodController.Mode.AUTO);
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShaderLOD = §bAUTO§r (cible=" + ShaderLodController.getTargetFps() + " FPS, adaptation auto avec hystérésis)."));
                    return 1;
                }))
                .then(ClientCommandManager.literal("target")
                    .then(ClientCommandManager.argument("fps", IntegerArgumentType.integer(24, 240))
                        .executes(ctx -> {
                            int fps = IntegerArgumentType.getInteger(ctx, "fps");
                            ShaderLodController.setTargetFps(fps);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShaderLOD target=" + fps + " FPS."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("shadowchunks")
                    .then(ClientCommandManager.argument("chunks", IntegerArgumentType.integer(0, 32))
                        .executes(ctx -> {
                            int c = IntegerArgumentType.getInteger(ctx, "chunks");
                            ShaderLodController.setOverrideShadowChunks(c);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShaderLOD shadowChunks=" + (c == 0 ? "pack" : c + "ch") + "."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("entitydist")
                    .then(ClientCommandManager.argument("blocks", IntegerArgumentType.integer(0, 128))
                        .executes(ctx -> {
                            int d = IntegerArgumentType.getInteger(ctx, "blocks");
                            ShaderLodController.setOverrideEntityDist(d);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r ShaderLOD entityDist=" + (d == 0 ? "pack" : d + "m") + "."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("cutout")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShaderLodController.setOverrideCutout(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShaderLOD cutout shadows = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShaderLodController.setOverrideCutout(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShaderLOD cutout shadows = OFF (feuillages/herbe ignorés en ombre)"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("translucent")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShaderLodController.setOverrideTranslucent(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShaderLOD translucent shadows = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShaderLodController.setOverrideTranslucent(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShaderLOD translucent shadows = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("blockentities")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShaderLodController.setOverrideBlockEntities(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShaderLOD blockEntity shadows = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShaderLodController.setOverrideBlockEntities(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShaderLOD blockEntity shadows = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("behind")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShaderLodController.setCullBehindCamera(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShaderLOD behind-camera entity shadow culling = ON (bulle de sécurité 12m)."));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShaderLodController.setCullBehindCamera(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShaderLOD behind-camera entity shadow culling = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("occlusion")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShaderLodController.setCullOccludedEntities(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShaderLOD raycast d'occlusion des ombres d'entités = ON (bulle 6m)."));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShaderLodController.setCullOccludedEntities(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShaderLOD raycast d'occlusion = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("skyskip")
                    .then(ClientCommandManager.literal("on").executes(ctx -> {
                        ShaderLodController.setSkySkipEnabled(true);
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ShaderLOD skySkip (coupe ShadowRenderer en grotte/intérieur sans ciel) = ON"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        ShaderLodController.setSkySkipEnabled(false);
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ShaderLOD skySkip = OFF"));
                        return 1;
                    })))
                .then(ClientCommandManager.literal("status").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r LOD: " + ShaderLodController.formatStatus()));
                    return 1;
                }))
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r LOD: " + ShaderLodController.formatStatus()));
                    ctx.getSource().sendFeedback(Text.literal("  Usage: /usoe lod off|low|medium|high|auto|status | target <24-240> | shadowchunks <0-32> | entitydist <0-128> | cutout|translucent|blockentities on|off"));
                    return 1;
                }))
            .then(ClientCommandManager.literal("res")
                .then(ClientCommandManager.literal("off").executes(ctx -> {
                    DynamicResController.setMode(DynamicResController.Mode.OFF);
                    ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r DynamicRes = §aOFF§r (résolution native 100%, 0 ULP)."));
                    return 1;
                }))
                .then(ClientCommandManager.literal("quality").executes(ctx -> {
                    DynamicResController.setMode(DynamicResController.Mode.QUALITY);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r DynamicRes = §eQUALITY§r (" + DynamicResController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("balanced").executes(ctx -> {
                    DynamicResController.setMode(DynamicResController.Mode.BALANCED);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r DynamicRes = §eBALANCED§r (" + DynamicResController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("perf").executes(ctx -> {
                    DynamicResController.setMode(DynamicResController.Mode.PERF);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r DynamicRes = §ePERF§r (" + DynamicResController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("ultra").executes(ctx -> {
                    DynamicResController.setMode(DynamicResController.Mode.ULTRA);
                    ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r DynamicRes = §cULTRA§r (" + DynamicResController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("auto").executes(ctx -> {
                    DynamicResController.setMode(DynamicResController.Mode.AUTO);
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r DynamicRes = §bAUTO§r (" + DynamicResController.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("scale")
                    .then(ClientCommandManager.argument("pct", IntegerArgumentType.integer(35, 100))
                        .executes(ctx -> {
                            int pct = IntegerArgumentType.getInteger(ctx, "pct");
                            DynamicResController.setManualScale(pct / 100.0f);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r DynamicRes = " + DynamicResController.formatStatus()));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("target")
                    .then(ClientCommandManager.argument("fps", IntegerArgumentType.integer(24, 240))
                        .executes(ctx -> {
                            int fps = IntegerArgumentType.getInteger(ctx, "fps");
                            DynamicResController.setTargetFps(fps);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r DynamicRes target=" + fps + " FPS (" + DynamicResController.formatStatus() + ")"));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("sharp")
                    .then(ClientCommandManager.argument("pct", IntegerArgumentType.integer(0, 100))
                        .executes(ctx -> {
                            int pct = IntegerArgumentType.getInteger(ctx, "pct");
                            DynamicResController.setSharpness(pct / 100.0f);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r DynamicRes CAS sharpness=" + pct + "% (" + DynamicResController.formatStatus() + ")"));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("status").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r DynamicRes: " + DynamicResController.formatStatus()));
                    return 1;
                }))
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r DynamicRes: " + DynamicResController.formatStatus()));
                    ctx.getSource().sendFeedback(Text.literal("  Usage: /usoe res off|quality|balanced|perf|ultra|auto|status | scale <35-100> | sharp <0-100> | target <24-240>"));
                    return 1;
                }))
            .then(ClientCommandManager.literal("glsl")
                .then(ClientCommandManager.literal("off").executes(ctx -> {
                    GlslMemoryOptimizer.setMode(GlslMemoryOptimizer.Mode.OFF);
                    ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r GLSL Optimizer = §aOFF§r (0 ULP strict). Rechargez le shader (F3+R) pour appliquer."));
                    return 1;
                }))
                .then(ClientCommandManager.literal("safe").executes(ctx -> {
                    GlslMemoryOptimizer.setMode(GlslMemoryOptimizer.Mode.SAFE);
                    ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r GLSL Optimizer = §aSAFE§r (pow/sqrt/inversesqrt algébriques en mémoire, zéro modif .zip). Appuyez sur §fF3+R§r pour recompiler."));
                    return 1;
                }))
                .then(ClientCommandManager.literal("perf").executes(ctx -> {
                    GlslMemoryOptimizer.setMode(GlslMemoryOptimizer.Mode.PERF);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r GLSL Optimizer = §ePERF§r (SAFE + cap boucles ray/volumetric/AO à " + GlslMemoryOptimizer.getLoopScalePct() + "% en mémoire, résolution native nette !). Appuyez sur §fF3+R§r pour recompiler."));
                    return 1;
                }))
                .then(ClientCommandManager.literal("loops")
                    .then(ClientCommandManager.argument("pct", IntegerArgumentType.integer(30, 100))
                        .executes(ctx -> {
                            int pct = IntegerArgumentType.getInteger(ctx, "pct");
                            GlslMemoryOptimizer.setLoopScalePct(pct);
                            ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r GLSL Optimizer loopScale=" + pct + "%. Appuyez sur §fF3+R§r pour recompiler."));
                            return 1;
                        })))
                .then(ClientCommandManager.literal("status").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r GLSL: " + GlslMemoryOptimizer.formatStatus()));
                    return 1;
                }))
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r GLSL: " + GlslMemoryOptimizer.formatStatus()));
                    ctx.getSource().sendFeedback(Text.literal("  Usage: /usoe glsl off|safe|perf|status | loops <30-100>  (puis F3+R pour recompiler)"));
                    return 1;
                }))
            .then(ClientCommandManager.literal("ui").executes(ctx -> {
                MinecraftClient mc = MinecraftClient.getInstance();
                mc.execute(() -> mc.setScreen(new UsoeConfigScreen(mc.currentScreen)));
                return 1;
            }))
            .then(ClientCommandManager.literal("gui").executes(ctx -> {
                MinecraftClient mc = MinecraftClient.getInstance();
                mc.execute(() -> mc.setScreen(new UsoeConfigScreen(mc.currentScreen)));
                return 1;
            }))
            .then(ClientCommandManager.literal("menu").executes(ctx -> {
                MinecraftClient mc = MinecraftClient.getInstance();
                mc.execute(() -> mc.setScreen(new UsoeConfigScreen(mc.currentScreen)));
                return 1;
            }))
            .then(ClientCommandManager.literal("preset")
                .then(ClientCommandManager.literal("strict").executes(ctx -> {
                    boolean needReload = UsoePresetManager.applyPreset(UsoePresetManager.Preset.STRICT);
                    ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Preset = §aSTRICT (0 ULP par défaut)§r" + (needReload ? " — appuyez sur §fF3+R§r pour recompiler." : ".")));
                    return 1;
                }))
                .then(ClientCommandManager.literal("balanced").executes(ctx -> {
                    boolean needReload = UsoePresetManager.applyPreset(UsoePresetManager.Preset.BALANCED);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r Preset = §eBALANCED§r (100% net, cache/shadow/lod/glsl=70%)" + (needReload ? " — appuyez sur §fF3+R§r pour recompiler." : ".")));
                    return 1;
                }))
                .then(ClientCommandManager.literal("lowend").executes(ctx -> {
                    boolean needReload = UsoePresetManager.applyPreset(UsoePresetManager.Preset.LOWEND);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r Preset = §eLOWEND§r (optimisé iGPU Vega 8 / Intel UHD, 100% net, glsl=50%, lod=HIGH, cache=PERF)" + (needReload ? " — appuyez sur §fF3+R§r pour recompiler." : ".")));
                    return 1;
                }))
                .then(ClientCommandManager.literal("turbo").executes(ctx -> {
                    boolean needReload = UsoePresetManager.applyPreset(UsoePresetManager.Preset.TURBO);
                    ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r Preset = §cTURBO§r (FPS max : cache=3, shadow=cached, glsl=40%, res=75% CAS)" + (needReload ? " — appuyez sur §fF3+R§r pour recompiler." : ".")));
                    return 1;
                }))
                .then(ClientCommandManager.literal("save").executes(ctx -> {
                    try {
                        Path p = UsoePresetManager.saveCurrentProfile();
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Profil sauvegardé : §f" + p.getFileName()));
                    } catch (Throwable t) {
                        ctx.getSource().sendFeedback(Text.literal("§c[USOE]§r Erreur sauvegarde profil : " + t.getMessage()));
                    }
                    return 1;
                }))
                .then(ClientCommandManager.literal("load").executes(ctx -> {
                    if (UsoePresetManager.loadActiveProfile()) {
                        ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r Profil rechargé depuis §f" + UsoePresetManager.getActiveProfilePath().getFileName() + "§r (appuyez sur §fF3+R§r si glsl a changé)."));
                    } else {
                        ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r Aucun profil sauvegardé pour ce (GPU, shaderpack)."));
                    }
                    return 1;
                }))
                .then(ClientCommandManager.literal("clear").executes(ctx -> {
                    boolean del = UsoePresetManager.deleteActiveProfile();
                    ctx.getSource().sendFeedback(Text.literal(del ? "§b[USOE]§r Profil supprimé." : "§e[USOE]§r Aucun profil à supprimer."));
                    return 1;
                }))
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Presets: /usoe preset strict|balanced|lowend|turbo | save|load|clear"));
                    return 1;
                }))
            .then(ClientCommandManager.literal("bincache")
                .then(ClientCommandManager.literal("on").executes(ctx -> {
                    GlProgramBinaryCache.setEnabled(true);
                    ctx.getSource().sendFeedback(Text.literal("§a[USOE]§r ProgramBinaryCache = ON (" + GlProgramBinaryCache.formatStatus() + ")"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("off").executes(ctx -> {
                    GlProgramBinaryCache.setEnabled(false);
                    ctx.getSource().sendFeedback(Text.literal("§e[USOE]§r ProgramBinaryCache = OFF"));
                    return 1;
                }))
                .then(ClientCommandManager.literal("clear").executes(ctx -> {
                    GlProgramBinaryCache.clearDiskCache();
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r Cache binaire GPU (.usoe/shader_cache/) vidé."));
                    return 1;
                }))
                .then(ClientCommandManager.literal("status").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r BinaryCache: " + GlProgramBinaryCache.formatStatus()));
                    return 1;
                }))
                .executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("§b[USOE]§r BinaryCache: " + GlProgramBinaryCache.formatStatus() + " (usage: /usoe bincache on|off|clear|status)"));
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

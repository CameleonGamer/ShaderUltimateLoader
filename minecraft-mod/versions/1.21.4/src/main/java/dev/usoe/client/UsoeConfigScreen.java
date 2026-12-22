package dev.usoe.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

/**
 * Clean, modern in-game configuration screen for USOE.
 * Opened with keybind {@code U} (configurable in Controls) or {@code /usoe ui}.
 *
 * Allows one-click preset application, live subsystem toggling, profile persistence,
 * GPU profiling, and immediate shader reload ({@code F3+R} equivalent) without memorizing commands.
 */
public final class UsoeConfigScreen extends Screen {
    private static final int PANEL_W = 420;
    private static final int PANEL_H = 268;
    private static final int BG_DARK = 0xD8101622;
    private static final int BG_CARD = 0xCC182233;
    private static final int ACCENT_CYAN = 0xFF00D4FF;
    private static final int ACCENT_GREEN = 0xFF39E58C;
    private static final int ACCENT_AMBER = 0xFFFFC857;
    private static final int BORDER_SUBTLE = 0x663B4D6B;
    private static final int TEXT_MUTED = 0xFFA5B4CC;

    private final Screen parent;
    private boolean reloadNeeded = false;
    private String feedbackMessage = "";
    private int feedbackColor = ACCENT_GREEN;

    public UsoeConfigScreen(Screen parent) {
        super(Text.literal("USOE — Universal Shader Optimization Engine"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        super.clearChildren();
        int left = (this.width - PANEL_W) / 2;
        int top = (this.height - PANEL_H) / 2;

        // Row 1: 4 One-Click Presets
        int presetY = top + 58;
        int presetGap = 6;
        int presetW = (PANEL_W - 28 - presetGap * 3) / 4;
        int px = left + 14;

        addDrawableChild(ButtonWidget.builder(Text.literal("Strict 0 ULP"), b -> applyPreset(UsoePresetManager.Preset.STRICT, "Mode Strict 0 ULP appliqué"))
            .dimensions(px, presetY, presetW, 22).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Balanced"), b -> applyPreset(UsoePresetManager.Preset.BALANCED, "Preset Balanced (100% net) appliqué"))
            .dimensions(px + (presetW + presetGap), presetY, presetW, 22).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Low-End"), b -> applyPreset(UsoePresetManager.Preset.LOWEND, "Preset Low-End iGPU (100% net) appliqué"))
            .dimensions(px + (presetW + presetGap) * 2, presetY, presetW, 22).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Turbo"), b -> applyPreset(UsoePresetManager.Preset.TURBO, "Preset Turbo (FPS max) appliqué"))
            .dimensions(px + (presetW + presetGap) * 3, presetY, presetW, 22).build());

        // Rows 2-5: 2-Column Live Toggle Grid
        int gridY = top + 98;
        int rowStep = 25;
        int colGap = 10;
        int btnW = (PANEL_W - 28 - colGap) / 2;
        int col1 = left + 14;
        int col2 = col1 + btnW + colGap;

        addDrawableChild(ButtonWidget.builder(Text.literal(labelComposite()), b -> {
            cycleComposite();
            rebuild();
        }).dimensions(col1, gridY, btnW, 20).build());

        addDrawableChild(ButtonWidget.builder(Text.literal(labelShadow()), b -> {
            cycleShadow();
            rebuild();
        }).dimensions(col2, gridY, btnW, 20).build());

        addDrawableChild(ButtonWidget.builder(Text.literal(labelEntities()), b -> {
            ShadowPassCache.setLiveEntitiesMode(!ShadowPassCache.isLiveEntitiesMode());
            setFeedback("Ombres entités = " + (ShadowPassCache.isLiveEntitiesMode() ? "LIVE" : "CACHED"), ACCENT_CYAN);
            rebuild();
        }).dimensions(col1, gridY + rowStep, btnW, 20).build());

        addDrawableChild(ButtonWidget.builder(Text.literal(labelLod()), b -> {
            cycleLod();
            rebuild();
        }).dimensions(col2, gridY + rowStep, btnW, 20).build());

        addDrawableChild(ButtonWidget.builder(Text.literal(labelGlsl()), b -> {
            cycleGlsl();
            reloadNeeded = true;
            rebuild();
        }).dimensions(col1, gridY + rowStep * 2, btnW, 20).build());

        addDrawableChild(ButtonWidget.builder(Text.literal(labelRes()), b -> {
            cycleRes();
            rebuild();
        }).dimensions(col2, gridY + rowStep * 2, btnW, 20).build());

        addDrawableChild(ButtonWidget.builder(Text.literal(labelSkySkip()), b -> {
            ShaderLodController.setSkySkipEnabled(!ShaderLodController.isSkySkipEnabled());
            setFeedback("SkySkip grottes/intérieurs = " + (ShaderLodController.isSkySkipEnabled() ? "ON" : "OFF"), ACCENT_CYAN);
            rebuild();
        }).dimensions(col1, gridY + rowStep * 3, btnW, 20).build());

        addDrawableChild(ButtonWidget.builder(Text.literal(labelOcclusion()), b -> {
            ShaderLodController.setCullOccludedEntities(!ShaderLodController.isCullOccludedEntitiesEnabled());
            setFeedback("Occlusion ombres entités = " + (ShaderLodController.isCullOccludedEntitiesEnabled() ? "ON" : "OFF"), ACCENT_CYAN);
            rebuild();
        }).dimensions(col2, gridY + rowStep * 3, btnW, 20).build());

        // Bottom Action Row
        int bottomY = top + PANEL_H - 34;
        int actGap = 6;
        int actW = (PANEL_W - 28 - actGap * 3) / 4;

        addDrawableChild(ButtonWidget.builder(
            Text.literal(reloadNeeded ? "§eAppliquer (F3+R)" : "Recharger"),
            b -> reloadShaders()
        ).dimensions(px, bottomY, actW, 22).build());

        addDrawableChild(ButtonWidget.builder(Text.literal("Sauver Profil"), b -> saveProfile())
            .dimensions(px + (actW + actGap), bottomY, actW, 22).build());

        addDrawableChild(ButtonWidget.builder(Text.literal("Mesurer GPU"), b -> triggerProfile())
            .dimensions(px + (actW + actGap) * 2, bottomY, actW, 22).build());

        addDrawableChild(ButtonWidget.builder(Text.literal("Fermer"), b -> close())
            .dimensions(px + (actW + actGap) * 3, bottomY, actW, 22).build());
    }

    private void rebuild() {
        this.init(this.client, this.width, this.height);
    }

    private void applyPreset(UsoePresetManager.Preset preset, String msg) {
        if (UsoePresetManager.applyPreset(preset)) {
            reloadNeeded = true;
        }
        setFeedback(msg + (reloadNeeded ? " — cliquez Appliquer (F3+R)" : ""), reloadNeeded ? ACCENT_AMBER : ACCENT_GREEN);
        rebuild();
    }

    private void cycleComposite() {
        if (!CompositePassCache.isEnabled()) {
            CompositePassCache.setMode(CompositePassCache.Mode.STRICT);
            CompositePassCache.setEnabled(true);
            setFeedback("Cache Composite = STRICT (0 ULP)", ACCENT_GREEN);
        } else if (CompositePassCache.getMode() == CompositePassCache.Mode.STRICT) {
            CompositePassCache.setMode(CompositePassCache.Mode.PERF);
            CompositePassCache.setPerfInterval(2);
            CompositePassCache.setPerfSkipDeferred(true);
            setFeedback("Cache Composite = PERF (alterné staggered)", ACCENT_AMBER);
        } else {
            CompositePassCache.setEnabled(false);
            setFeedback("Cache Composite = OFF", TEXT_MUTED);
        }
    }

    private void cycleShadow() {
        if (!ShadowPassCache.isEnabled()) {
            ShadowPassCache.setMode(ShadowPassCache.Mode.STRICT);
            ShadowPassCache.setEnabled(true);
            setFeedback("Cache Ombres = STRICT (0 ULP)", ACCENT_GREEN);
        } else if (ShadowPassCache.getMode() == ShadowPassCache.Mode.STRICT) {
            ShadowPassCache.setMode(ShadowPassCache.Mode.PERF);
            setFeedback("Cache Ombres = PERF (opt-in)", ACCENT_AMBER);
        } else {
            ShadowPassCache.setEnabled(false);
            setFeedback("Cache Ombres = OFF", TEXT_MUTED);
        }
    }

    private void cycleLod() {
        ShaderLodController.Mode[] values = ShaderLodController.Mode.values();
        ShaderLodController.Mode next = values[(ShaderLodController.getMode().ordinal() + 1) % values.length];
        ShaderLodController.setMode(next);
        setFeedback("Shader LOD = " + next, next == ShaderLodController.Mode.OFF ? TEXT_MUTED : ACCENT_CYAN);
    }

    private void cycleGlsl() {
        GlslMemoryOptimizer.Mode[] values = GlslMemoryOptimizer.Mode.values();
        GlslMemoryOptimizer.Mode next = values[(GlslMemoryOptimizer.getMode().ordinal() + 1) % values.length];
        GlslMemoryOptimizer.setMode(next);
        setFeedback("GLSL Optimizer = " + next + " (cliquez Appliquer pour recompiler)", ACCENT_AMBER);
    }

    private void cycleRes() {
        DynamicResController.Mode[] values = {
            DynamicResController.Mode.OFF,
            DynamicResController.Mode.QUALITY,
            DynamicResController.Mode.BALANCED,
            DynamicResController.Mode.PERF,
            DynamicResController.Mode.ULTRA
        };
        int cur = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == DynamicResController.getMode()) {
                cur = i;
                break;
            }
        }
        DynamicResController.Mode next = values[(cur + 1) % values.length];
        DynamicResController.setMode(next);
        setFeedback("Résolution interne = " + next + " (" + Math.round(DynamicResController.getActiveScale() * 100.0f) + "%)",
            next == DynamicResController.Mode.OFF ? TEXT_MUTED : ACCENT_CYAN);
    }

    private void reloadShaders() {
        try {
            if (this.client != null && this.client.worldRenderer != null) {
                this.client.worldRenderer.reload();
            }
            reloadNeeded = false;
            setFeedback("Rechargement du shader lancé !", ACCENT_GREEN);
        } catch (Throwable t) {
            setFeedback("Erreur reload : " + t.getMessage(), 0xFFFF5E5B);
        }
        rebuild();
    }

    private void saveProfile() {
        try {
            var p = UsoePresetManager.saveCurrentProfile();
            setFeedback("Profil sauvegardé : " + p.getFileName(), ACCENT_GREEN);
        } catch (Throwable t) {
            setFeedback("Erreur sauvegarde : " + t.getMessage(), 0xFFFF5E5B);
        }
    }

    private void triggerProfile() {
        if (!UsoeClientMod.isNativeInitialized()) {
            setFeedback("Cœur natif non initialisé", 0xFFFF5E5B);
            return;
        }
        if (IrisPassProfiler.isCapturing()) {
            setFeedback("Mesure GPU déjà en cours...", ACCENT_AMBER);
            return;
        }
        String pack = UsoeClientMod.getLastAnalyzedPack();
        IrisPassProfiler.startCapture(60, pack, lines -> {
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc != null && mc.player != null) {
                for (Text line : lines) {
                    mc.player.sendMessage(line, false);
                }
            }
        });
        setFeedback("Capture GL_TIMESTAMP (60 frames) lancée — résultat dans le chat !", ACCENT_CYAN);
        this.close();
    }

    private void setFeedback(String msg, int color) {
        this.feedbackMessage = msg;
        this.feedbackColor = color;
    }

    private String labelComposite() {
        if (!CompositePassCache.isEnabled()) return "Composite: §7OFF";
        return CompositePassCache.getMode() == CompositePassCache.Mode.PERF
            ? "Composite: §ePERF(" + CompositePassCache.getPerfInterval() + ")"
            : "Composite: §aSTRICT";
    }

    private String labelShadow() {
        if (!ShadowPassCache.isEnabled()) return "Ombres: §7OFF";
        return ShadowPassCache.getMode() == ShadowPassCache.Mode.PERF
            ? "Ombres: §ePERF"
            : "Ombres: §aSTRICT";
    }

    private String labelEntities() {
        return ShadowPassCache.isLiveEntitiesMode() ? "Entités: §aLIVE" : "Entités: §eCACHED";
    }

    private String labelLod() {
        return "Shader LOD: §b" + ShaderLodController.getMode();
    }

    private String labelGlsl() {
        return "GLSL Opt: §b" + GlslMemoryOptimizer.getMode()
            + (GlslMemoryOptimizer.getMode() == GlslMemoryOptimizer.Mode.PERF ? " (" + GlslMemoryOptimizer.getLoopScalePct() + "%)" : "");
    }

    private String labelRes() {
        int pct = Math.round(DynamicResController.getActiveScale() * 100.0f);
        return "Résolution: " + (DynamicResController.getMode() == DynamicResController.Mode.OFF ? "§a100%" : "§e" + pct + "% CAS");
    }

    private String labelSkySkip() {
        return "SkySkip grotte: " + (ShaderLodController.isSkySkipEnabled() ? "§aON" : "§7OFF");
    }

    private String labelOcclusion() {
        return "Occlusion ent.: " + (ShaderLodController.isCullOccludedEntitiesEnabled() ? "§aON" : "§7OFF");
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        this.renderBackground(context, mouseX, mouseY, delta);

        int left = (this.width - PANEL_W) / 2;
        int top = (this.height - PANEL_H) / 2;

        // Outer translucent glass panel + subtle cyan top accent bar
        context.fill(left, top, left + PANEL_W, top + PANEL_H, BG_DARK);
        context.fill(left, top, left + PANEL_W, top + 2, ACCENT_CYAN);
        context.drawBorder(left, top, PANEL_W, PANEL_H, BORDER_SUBTLE);

        // Header
        context.drawCenteredTextWithShadow(this.textRenderer, "§b§lUSOE §r— Optimisation Shaders", this.width / 2, top + 11, 0xFFFFFFFF);

        // Live telemetry strip
        double avgMs = UsoeClientMod.getGpuFrameAvgMs();
        double p99Ms = UsoeClientMod.getGpuFrameP99Ms();
        String fpsEst = avgMs > 0.1 ? String.format("%.1f GPU-FPS", 1000.0 / avgMs) : "en attente";
        String gpuShort = UsoeClientMod.getGpuRenderer();
        if (gpuShort.length() > 30) gpuShort = gpuShort.substring(0, 30) + "...";
        String packShort = UsoeClientMod.getLastAnalyzedPack();
        if (packShort == null || packShort.isEmpty()) packShort = "(aucun shader)";
        if (packShort.length() > 28) packShort = packShort.substring(0, 28) + "...";

        context.fill(left + 14, top + 27, left + PANEL_W - 14, top + 48, BG_CARD);
        context.drawCenteredTextWithShadow(
            this.textRenderer,
            String.format("%s  |  %s  |  %.1fms (p99 %.1fms, %s)", gpuShort, packShort, avgMs, p99Ms, fpsEst),
            this.width / 2, top + 34, TEXT_MUTED
        );

        // Section labels
        context.drawTextWithShadow(this.textRenderer, "Presets 1-clic :", left + 14, top + 49, TEXT_MUTED);
        context.drawTextWithShadow(this.textRenderer, "Réglages rapides :", left + 14, top + 86, TEXT_MUTED);

        // Feedback / reload reminder line
        if (!feedbackMessage.isEmpty()) {
            context.drawCenteredTextWithShadow(this.textRenderer, feedbackMessage, this.width / 2, top + PANEL_H - 52, feedbackColor);
        } else if (reloadNeeded) {
            context.drawCenteredTextWithShadow(this.textRenderer, "⟳ Cliquez sur « Appliquer (F3+R) » pour recompiler le shader", this.width / 2, top + PANEL_H - 52, ACCENT_AMBER);
        } else {
            context.drawCenteredTextWithShadow(this.textRenderer, "Touche §fU§r pour ouvrir ce menu  •  Zéro modification des fichiers .zip", this.width / 2, top + PANEL_H - 52, TEXT_MUTED);
        }

        super.render(context, mouseX, mouseY, delta);
    }

    @Override
    public void close() {
        if (this.client != null) {
            this.client.setScreen(this.parent);
        }
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}

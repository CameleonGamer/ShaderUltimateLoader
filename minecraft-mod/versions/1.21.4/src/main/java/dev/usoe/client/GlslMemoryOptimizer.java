package dev.usoe.client;

import net.irisshaders.iris.gl.shader.ShaderType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-memory GLSL shader optimizer hooked at Iris's {@code GlShader.createShader}.
 *
 * Guarantees:
 * - Zero modification to original shaderpack files on disk (F-01).
 * - OFF by default so strict 0 ULP fidelity is untouched without explicit opt-in (F-07).
 * - Automatic compile-time fallback to the untouched original source if any rewritten
 *   shader ever fails to compile on the active GPU driver (F-04).
 *
 * Modes:
 * - {@link Mode#SAFE}: algebraic GPU micro-optimizations on simple side-effect-free atoms
 *   ({@code pow(x, 1.0/2.0/3.0/4.0/0.5)}, {@code 1.0 / sqrt(x)}).
 * - {@link Mode#PERF}: {@code SAFE} + proportional capping of expensive ray-march, volumetric,
 *   cloud, shadow, AO, SSR, GI, and blur step counts across:
 *   1. {@code const int ... = N;} declarations
 *   2. {@code #define ... N} integer quality macros (strictly filtered against buffer/version names)
 *   3. Hardcoded {@code for (int i = 0; i < N; ...)} loops with {@code N >= 12} (fragment/compute only)
 *   Keeps full native 1080p sharpness (no resolution downgrade)!
 */
public final class GlslMemoryOptimizer {
    private static final Logger LOGGER = LoggerFactory.getLogger("usoe");

    public enum Mode {
        OFF,
        SAFE,
        PERF
    }

    // Simple side-effect-free GLSL atom (identifier, number, or member/swizzle access — no commas/calls)
    private static final String ATOM = "[A-Za-z_][A-Za-z0-9_.]*";

    private static final Pattern POW_1 = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*1(?:\\.0+)?f?\\s*\\)");
    private static final Pattern POW_2 = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*2(?:\\.0+)?f?\\s*\\)");
    private static final Pattern POW_3 = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*3(?:\\.0+)?f?\\s*\\)");
    private static final Pattern POW_4 = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*4(?:\\.0+)?f?\\s*\\)");
    private static final Pattern POW_HALF = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*0?\\.50*f?\\s*\\)");
    private static final Pattern INV_SQRT = Pattern.compile("\\b1(?:\\.0+)?f?\\s*/\\s*sqrt\\s*\\(\\s*(" + ATOM + ")\\s*\\)");
    private static final Pattern EXP2_LOG2 = Pattern.compile("\\bexp2\\s*\\(\\s*log2\\s*\\(\\s*(" + ATOM + ")\\s*\\)\\s*\\)");
    private static final Pattern SQRT_SQR = Pattern.compile("\\bsqrt\\s*\\(\\s*(" + ATOM + ")\\s*\\*\\s*\\1\\s*\\)");

    // Shared heavy quality keywords (case-insensitive) for const int & #define capping
    private static final String QUALITY_KEYWORDS =
        "(?:STEPS|SAMPLES|TRACE_COUNT|MAX_TRACE|ITERATIONS|BOUNCES|RAYS|RAY_COUNT|TAPS|BLUR_PASSES|VL_STEPS|CLOUD_STEPS|SHADOW_STEPS|SHADOW_SAMPLES|AO_SAMPLES|SSR_STEPS|GI_SAMPLES|RT_STEPS|VOLUMETRIC|BLOCKLIGHT_STEPS)";

    private static final Pattern CONST_STEPS = Pattern.compile(
        "(const\\s+int\\s+[A-Za-z0-9_]*" + QUALITY_KEYWORDS + "[A-Za-z0-9_]*\\s*=\\s*)(\\d+)(\\s*;)",
        Pattern.CASE_INSENSITIVE
    );

    // #define quality integer macros (single line only, avoids touching version/resolution/buffer macros)
    private static final Pattern DEFINE_STEPS = Pattern.compile(
        "(?m)^([ \\t]*#define[ \\t]+)([A-Za-z_][A-Za-z0-9_]*" + QUALITY_KEYWORDS + "[A-Za-z0-9_]*)([ \\t]+)(\\d+)([ \\t]*)$",
        Pattern.CASE_INSENSITIVE
    );

    // Hardcoded expensive loops: for (int i = 0; i < N; ...) or (i <= N) where N >= 12
    private static final Pattern HARD_FOR_LOOP = Pattern.compile(
        "(for\\s*\\(\\s*(?:int|uint)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*0\\s*;\\s*\\2\\s*<=?\\s*)(\\d+)(\\s*;)"
    );

    private static Mode mode = Mode.OFF;
    private static int loopScalePct = 65; // 30..100%

    private static long shadersVisited = 0L;
    private static long shadersModified = 0L;
    private static long powRewrites = 0L;
    private static long sqrtRewrites = 0L;
    private static long constCaps = 0L;
    private static long defineCaps = 0L;
    private static long forLoopCaps = 0L;
    private static long fallbacks = 0L;

    private GlslMemoryOptimizer() {}

    public static Mode getMode() {
        return mode;
    }

    public static void setMode(Mode newMode) {
        if (newMode == null) return;
        mode = newMode;
        resetStats();
    }

    public static int getLoopScalePct() {
        return loopScalePct;
    }

    public static void setLoopScalePct(int pct) {
        loopScalePct = Math.max(30, Math.min(100, pct));
    }

    public static boolean isEnabled() {
        return mode != Mode.OFF;
    }

    public static void resetStats() {
        shadersVisited = 0L;
        shadersModified = 0L;
        powRewrites = 0L;
        sqrtRewrites = 0L;
        constCaps = 0L;
        defineCaps = 0L;
        forLoopCaps = 0L;
        fallbacks = 0L;
    }

    public static void recordFallback(String name) {
        fallbacks++;
        LOGGER.warn("[USOE] GLSL optimizer fallback to original source for '{}' (F-04).", name);
    }

    private static boolean isExcludedMacroName(String macroName) {
        String u = macroName.toUpperCase(Locale.ROOT);
        return u.startsWith("GL_")
            || u.startsWith("MC_")
            || u.startsWith("IS_")
            || u.contains("BUFFER")
            || u.contains("RESOLUTION")
            || u.contains("WIDTH")
            || u.contains("HEIGHT")
            || u.contains("SIZE")
            || u.contains("VERSION")
            || u.contains("FORMAT")
            || u.contains("FILTER")
            || u.contains("MIPMAP");
    }

    /**
     * Returns an optimized copy of {@code source}, or {@code source} itself if disabled,
     * ineligible (e.g. vertex shader), or unchanged.
     */
    public static String optimize(ShaderType type, String name, String source) {
        if (mode == Mode.OFF || source == null || source.isEmpty()) {
            return source;
        }
        // Only optimize fragment & compute shaders (where GPU fill/ALU/raymarch cost lives)
        if (type != ShaderType.FRAGMENT && type != ShaderType.COMPUTE) {
            return source;
        }
        shadersVisited++;

        String out = stripCommentsPreservingLines(source);
        long localPow = 0;
        long localSqrt = 0;
        long localConst = 0;
        long localDefine = 0;
        long localFor = 0;

        // 1. Algebraic micro-optimizations (SAFE + PERF)
        Matcher m = POW_1.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                m.appendReplacement(sb, Matcher.quoteReplacement("(" + m.group(1) + ")"));
                localPow++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        m = POW_2.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                String a = m.group(1);
                m.appendReplacement(sb, Matcher.quoteReplacement("((" + a + ")*(" + a + "))"));
                localPow++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        m = POW_3.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                String a = m.group(1);
                m.appendReplacement(sb, Matcher.quoteReplacement("(((" + a + ")*(" + a + "))*(" + a + "))"));
                localPow++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        m = POW_4.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                String a = m.group(1);
                m.appendReplacement(sb, Matcher.quoteReplacement("(((" + a + ")*(" + a + "))*((" + a + ")*(" + a + ")))"));
                localPow++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        m = POW_HALF.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                String a = m.group(1);
                m.appendReplacement(sb, Matcher.quoteReplacement("sqrt(" + a + ")"));
                localSqrt++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        m = INV_SQRT.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                String a = m.group(1);
                m.appendReplacement(sb, Matcher.quoteReplacement("inversesqrt(" + a + ")"));
                localSqrt++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        m = EXP2_LOG2.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                m.appendReplacement(sb, Matcher.quoteReplacement("(" + m.group(1) + ")"));
                localPow++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        m = SQRT_SQR.matcher(out);
        if (m.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                m.appendReplacement(sb, Matcher.quoteReplacement("abs(" + m.group(1) + ")"));
                localSqrt++;
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }

        // 2. Proportional step capping for heavy ray-marching / volumetric / AO / blur loops (PERF only)
        if (mode == Mode.PERF && loopScalePct < 100) {
            float scale = loopScalePct / 100.0f;

            // 2a. const int ... = N;
            Matcher cm = CONST_STEPS.matcher(out);
            if (cm.find()) {
                StringBuffer sb = new StringBuffer();
                do {
                    String prefix = cm.group(1);
                    int orig = Integer.parseInt(cm.group(2));
                    String suffix = cm.group(3);
                    int capped = orig > 4 ? Math.max(4, Math.round(orig * scale)) : orig;
                    if (capped < orig) {
                        localConst++;
                    }
                    cm.appendReplacement(sb, Matcher.quoteReplacement(prefix + capped + suffix));
                } while (cm.find());
                cm.appendTail(sb);
                out = sb.toString();
            }

            // 2b. #define ..._STEPS / ..._SAMPLES / ... N
            Matcher dm = DEFINE_STEPS.matcher(out);
            if (dm.find()) {
                StringBuffer sb = new StringBuffer();
                do {
                    String p1 = dm.group(1);
                    String macro = dm.group(2);
                    String p2 = dm.group(3);
                    int orig = Integer.parseInt(dm.group(4));
                    String tail = dm.group(5);
                    if (!isExcludedMacroName(macro) && orig > 4 && orig <= 512) {
                        int capped = Math.max(4, Math.round(orig * scale));
                        if (capped < orig) {
                            localDefine++;
                        }
                        dm.appendReplacement(sb, Matcher.quoteReplacement(p1 + macro + p2 + capped + tail));
                    } else {
                        dm.appendReplacement(sb, Matcher.quoteReplacement(dm.group(0)));
                    }
                } while (dm.find());
                dm.appendTail(sb);
                out = sb.toString();
            }

            // 2c. Hardcoded for (int i = 0; i < N; ...) loops with N >= 12 (and <= 256)
            Matcher fm = HARD_FOR_LOOP.matcher(out);
            if (fm.find()) {
                StringBuffer sb = new StringBuffer();
                do {
                    String prefix = fm.group(1);
                    int orig = Integer.parseInt(fm.group(3));
                    String suffix = fm.group(4);
                    if (orig >= 12 && orig <= 256) {
                        int capped = Math.max(6, Math.round(orig * scale));
                        if (capped < orig) {
                            localFor++;
                        }
                        fm.appendReplacement(sb, Matcher.quoteReplacement(prefix + capped + suffix));
                    } else {
                        fm.appendReplacement(sb, Matcher.quoteReplacement(fm.group(0)));
                    }
                } while (fm.find());
                fm.appendTail(sb);
                out = sb.toString();
            }
        }

        if (localPow > 0 || localSqrt > 0 || localConst > 0 || localDefine > 0 || localFor > 0) {
            shadersModified++;
            powRewrites += localPow;
            sqrtRewrites += localSqrt;
            constCaps += localConst;
            defineCaps += localDefine;
            forLoopCaps += localFor;
            LOGGER.info("[USOE] GLSL opt [{}] '{}': pow={} sqrt={} const={} def={} for={}",
                mode, name, localPow, localSqrt, localConst, localDefine, localFor);
            return out;
        }
        return source;
    }

    /**
     * Removes {@code //} and {@code /* ... *\/} comments while preserving newlines so regex
     * rewrites never match commented-out code and GLSL driver line numbers stay accurate.
     */
    private static String stripCommentsPreservingLines(String src) {
        int n = src.length();
        StringBuilder sb = new StringBuilder(n);
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i += 2;
                    while (i < n && src.charAt(i) != '\n') {
                        i++;
                    }
                    continue;
                } else if (next == '*') {
                    i += 2;
                    sb.append(' ');
                    while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                        if (src.charAt(i) == '\n') {
                            sb.append('\n');
                        }
                        i++;
                    }
                    i += 2;
                    continue;
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    public static String formatStatus() {
        return String.format(
            "mode=%s | loopScale=%d%% | shaders=%d/%d | pow=%d sqrt=%d const=%d def=%d for=%d | fallbacks=%d",
            mode, loopScalePct, shadersModified, shadersVisited,
            powRewrites, sqrtRewrites, constCaps, defineCaps, forLoopCaps, fallbacks
        );
    }
}

package dev.usoe.client;

import net.irisshaders.iris.gl.shader.ShaderType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 *   ({@code pow(x, 2.0)} -> {@code ((x)*(x))}, {@code pow(x, 0.5)} -> {@code sqrt(x)},
 *   {@code 1.0 / sqrt(x)} -> {@code inversesqrt(x)}).
 * - {@link Mode#PERF}: {@code SAFE} + proportional capping of expensive ray-march / volumetric /
 *   shadow / AO {@code const int} step counts by {@code loopScalePct} (default {@code 65%}).
 *   Keeps full native 1080p sharpness (unlike resolution scaling)!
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

    private static final Pattern POW_2 = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*2(?:\\.0+)?f?\\s*\\)");
    private static final Pattern POW_3 = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*3(?:\\.0+)?f?\\s*\\)");
    private static final Pattern POW_HALF = Pattern.compile("\\bpow\\s*\\(\\s*(" + ATOM + ")\\s*,\\s*0?\\.50*f?\\s*\\)");
    private static final Pattern INV_SQRT = Pattern.compile("\\b1(?:\\.0+)?f?\\s*/\\s*sqrt\\s*\\(\\s*(" + ATOM + ")\\s*\\)");

    // Expensive ray-marching / volumetric / AO / trace step counts in fragment & compute shaders
    private static final Pattern CONST_STEPS = Pattern.compile(
        "(const\\s+int\\s+(?:MAX_TRACE_COUNT|RT_STEPS|RAY_STEPS|VOLUMETRIC_STEPS|CLOUD_STEPS|SHADOW_STEPS|SHADOW_SAMPLES|AO_SAMPLES|SSR_STEPS|GI_SAMPLES|VL_SAMPLES|BLOCKLIGHT_STEPS)\\s*=\\s*)(\\d+)(\\s*;)"
    );

    private static Mode mode = Mode.OFF;
    private static int loopScalePct = 65; // 30..100%

    private static long shadersVisited = 0L;
    private static long shadersModified = 0L;
    private static long powRewrites = 0L;
    private static long sqrtRewrites = 0L;
    private static long loopCaps = 0L;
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
        loopCaps = 0L;
        fallbacks = 0L;
    }

    public static void recordFallback(String name) {
        fallbacks++;
        LOGGER.warn("[USOE] GLSL optimizer fallback to original source for '{}' (F-04).", name);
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

        String out = source;
        long localPow = 0;
        long localSqrt = 0;
        long localLoops = 0;

        // 1. Algebraic micro-optimizations (SAFE + PERF)
        Matcher m = POW_2.matcher(out);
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

        // 2. Proportional step capping for heavy ray-marching / volumetric / AO loops (PERF only)
        if (mode == Mode.PERF && loopScalePct < 100) {
            Matcher lm = CONST_STEPS.matcher(out);
            if (lm.find()) {
                StringBuffer sb = new StringBuffer();
                do {
                    String prefix = lm.group(1);
                    int orig = Integer.parseInt(lm.group(2));
                    String suffix = lm.group(3);
                    int capped = orig > 4 ? Math.max(4, Math.round(orig * (loopScalePct / 100.0f))) : orig;
                    if (capped < orig) {
                        localLoops++;
                    }
                    lm.appendReplacement(sb, Matcher.quoteReplacement(prefix + capped + suffix));
                } while (lm.find());
                lm.appendTail(sb);
                out = sb.toString();
            }
        }

        if (localPow > 0 || localSqrt > 0 || localLoops > 0) {
            shadersModified++;
            powRewrites += localPow;
            sqrtRewrites += localSqrt;
            loopCaps += localLoops;
            LOGGER.info("[USOE] GLSL opt [{}] '{}': pow={} sqrt={} loopCaps={}",
                mode, name, localPow, localSqrt, localLoops);
            return out;
        }
        return source;
    }

    public static String formatStatus() {
        return String.format(
            "mode=%s | loopScale=%d%% | shaders=%d/%d | pow=%d sqrt=%d loops=%d | fallbacks=%d",
            mode, loopScalePct, shadersModified, shadersVisited, powRewrites, sqrtRewrites, loopCaps, fallbacks
        );
    }
}

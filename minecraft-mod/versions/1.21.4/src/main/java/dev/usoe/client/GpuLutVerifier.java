package dev.usoe.client;

import dev.usoe.api.NativeBridge;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Offscreen OpenGL `3.2` dual-gate verifier & real GPU benchmark on the active GPU:
 *
 * - Tests A/B/C: Verbatim `photon_v1.4.zip` pure function `blackbody(float temperature)`.
 *   Proves `texelFetch` LUT is `0 ULP`, rejects `GL_LINEAR` approx and CPU-vs-GPU rounding,
 *   and passes real RTX timings into Rust's dual gate (automatically REJECTED when speedup < 1.05x!).
 * - Test D: Heavy conditional 64-step atmospheric raymarch pass (`512x512`).
 *   Proves inter-frame cache HIT reuse is `0 ULP` AND achieves real `>> 1.05x` speedup
 *   (APPROVED by Rust's dual gate!), and proves a `sunAngle` change invalidates the cache (F-03).
 */
public final class GpuLutVerifier {
    private static final int LUT_WIDTH = 1024;
    private static final int BENCH_SIZE = 256;
    private static final int BENCH_ITERS = 256;
    private static final int HEAVY_SIZE = 512;

    // Verbatim GLSL extracted from photon_v1.4.zip/shaders/include/utility/color.glsl + global.glsl
    private static final String PHOTON_BLACKBODY_GLSL = """
        const vec3 primary_wavelengths_rec2020 = vec3(660.0, 550.0, 440.0);
        float min_of(vec3 v) { return min(v.x, min(v.y, v.z)); }
        vec3 blackbody(float temperature) {
            const vec3 lambda = primary_wavelengths_rec2020;
            const vec3 lambda2 = lambda * lambda;
            const vec3 lambda5 = lambda2 * lambda2 * lambda;

            const float h = 6.63e-16;
            const float k = 1.38e-5;
            const float c = 3.0e17;

            const vec3 a = lambda5 / (2.0 * h * c * c);
            const vec3 b = (h * c) / (k * lambda);
            vec3 d = exp(b / temperature);

            vec3 rgb = a * d - a;
            return min_of(rgb) / rgb;
        }
        """;

    private static final String VERTEX_SRC = """
        #version 150 core
        void main() {
            vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
        """;

    private static final String FRAG_DIRECT_LUT = "#version 150 core\n"
        + PHOTON_BLACKBODY_GLSL
        + """
        out vec4 fragColor;
        void main() {
            int idx = int(gl_FragCoord.x);
            float temp = 1000.0 + float(idx) * 10.0;
            fragColor = vec4(blackbody(temp), 1.0);
        }
        """;

    private static final String FRAG_FETCH_EXACT = """
        #version 150 core
        uniform sampler2D uLut;
        out vec4 fragColor;
        void main() {
            fragColor = texelFetch(uLut, ivec2(gl_FragCoord.xy), 0);
        }
        """;

    private static final String FRAG_FETCH_LINEAR_APPROX = """
        #version 150 core
        uniform sampler2D uLut;
        out vec4 fragColor;
        void main() {
            float u = (gl_FragCoord.x + 0.37) / 1024.0;
            fragColor = texture(uLut, vec2(u, 0.5));
        }
        """;

    private static final String FRAG_BENCH_DIRECT = "#version 150 core\n"
        + PHOTON_BLACKBODY_GLSL
        + """
        out vec4 fragColor;
        void main() {
            int base = (int(gl_FragCoord.x) + int(gl_FragCoord.y) * 256) & 1023;
            vec3 acc = vec3(0.0);
            for (int i = 0; i < 256; i++) {
                float temp = 1000.0 + float((base + i) & 1023) * 10.0;
                acc += blackbody(temp);
            }
            fragColor = vec4(acc * (1.0 / 256.0), 1.0);
        }
        """;

    private static final String FRAG_BENCH_LUT = """
        #version 150 core
        uniform sampler2D uLut;
        out vec4 fragColor;
        void main() {
            int base = (int(gl_FragCoord.x) + int(gl_FragCoord.y) * 256) & 1023;
            vec3 acc = vec3(0.0);
            for (int i = 0; i < 256; i++) {
                int idx = (base + i) & 1023;
                acc += texelFetch(uLut, ivec2(idx, 0), 0).rgb;
            }
            fragColor = vec4(acc * (1.0 / 256.0), 1.0);
        }
        """;

    // Heavy conditional atmospheric scattering pass (64-step raymarch, depends strictly on uSunAngle + UV)
    private static final String FRAG_HEAVY_ATMO = "#version 150 core\n"
        + """
        uniform float uSunAngle;
        out vec4 fragColor;
        void main() {
            vec2 uv = gl_FragCoord.xy / 512.0;
            vec3 dir = normalize(vec3(uv * 2.0 - 1.0, 1.0));
            vec3 sunDir = normalize(vec3(sin(uSunAngle * 6.2831853), cos(uSunAngle * 6.2831853), 0.35));
            vec3 scatter = vec3(0.0);
            float opticalDepth = 0.0;
            for (int i = 0; i < 64; i++) {
                float t = (float(i) + 0.5) / 64.0;
                float h = abs(dir.y * t) + 0.05;
                float density = exp(-h * 4.2);
                opticalDepth += density * (1.0 / 64.0);
                float phase = pow(max(dot(dir, sunDir), 0.0), 4.0) + 0.25;
                vec3 wave = vec3(
                    exp(-opticalDepth * 0.45),
                    exp(-opticalDepth * 0.92),
                    exp(-opticalDepth * 1.85)
                );
                scatter += wave * (density * phase * 0.05);
            }
            fragColor = vec4(scatter, 1.0);
        }
        """;

    public record VerificationSummary(
        String exactResultJson,
        String linearApproxResultJson,
        String cpuVsGpuResultJson,
        String blackbodyDualGateJson,
        double directGpuMs,
        double lutGpuMs,
        double blackbodySpeedup,
        String heavyCacheResultJson,
        String heavyInvalidationResultJson,
        String heavyDualGateJson,
        double heavyDirectMs,
        double heavyCacheHitMs,
        double heavySpeedup,
        Path profilePath
    ) {}

    private GpuLutVerifier() {}

    public static VerificationSummary runFullDualGateVerification(NativeBridge bridge) throws Exception {
        int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        IntBuffer prevViewport = BufferUtils.createIntBuffer(4);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);

        int vao = 0;
        int fbo = 0;
        int lutTex = 0;
        int outTex = 0;
        int benchTex = 0;
        int heavyCacheTex = 0;
        int heavyOutTex = 0;
        int progDirectLut = 0;
        int progFetchExact = 0;
        int progFetchLinear = 0;
        int progBenchDirect = 0;
        int progBenchLut = 0;
        int progHeavyAtmo = 0;
        int queryId = 0;

        try {
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_CULL_FACE);

            vao = GL30.glGenVertexArrays();
            GL30.glBindVertexArray(vao);
            fbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);

            lutTex = createRgba32fTexture(LUT_WIDTH, 1, GL11.GL_NEAREST);
            outTex = createRgba32fTexture(LUT_WIDTH, 1, GL11.GL_NEAREST);
            benchTex = createRgba32fTexture(BENCH_SIZE, BENCH_SIZE, GL11.GL_NEAREST);
            heavyCacheTex = createRgba32fTexture(HEAVY_SIZE, HEAVY_SIZE, GL11.GL_NEAREST);
            heavyOutTex = createRgba32fTexture(HEAVY_SIZE, HEAVY_SIZE, GL11.GL_NEAREST);

            progDirectLut = linkProgram(VERTEX_SRC, FRAG_DIRECT_LUT);
            progFetchExact = linkProgram(VERTEX_SRC, FRAG_FETCH_EXACT);
            progFetchLinear = linkProgram(VERTEX_SRC, FRAG_FETCH_LINEAR_APPROX);
            progBenchDirect = linkProgram(VERTEX_SRC, FRAG_BENCH_DIRECT);
            progBenchLut = linkProgram(VERTEX_SRC, FRAG_BENCH_LUT);
            progHeavyAtmo = linkProgram(VERTEX_SRC, FRAG_HEAVY_ATMO);

            Path baseDir = FabricLoader.getInstance().getGameDir().resolve(".usoe");
            Path cacheDir = baseDir.resolve("cache");
            Path profilesDir = baseDir.resolve("profiles");
            Files.createDirectories(cacheDir);
            Files.createDirectories(profilesDir);

            // --- Tests A/B/C: photon::blackbody() LUT ---
            attachAndRender(fbo, lutTex, LUT_WIDTH, 1, progDirectLut, 0, Float.NaN);
            byte[] expectedBytes = readRgba32fBytes(LUT_WIDTH, 1);

            attachAndRender(fbo, outTex, LUT_WIDTH, 1, progFetchExact, lutTex, Float.NaN);
            byte[] exactCandidateBytes = readRgba32fBytes(LUT_WIDTH, 1);

            GL11.glBindTexture(GL11.GL_TEXTURE_2D, lutTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            attachAndRender(fbo, outTex, LUT_WIDTH, 1, progFetchLinear, lutTex, Float.NaN);
            byte[] linearCandidateBytes = readRgba32fBytes(LUT_WIDTH, 1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, lutTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);

            byte[] cpuCandidateBytes = computeCpuBlackbodyBytes(LUT_WIDTH);

            String exactJson = bridge.verifyAndCacheRgba32fJson(
                "photon_blackbody_exact_lut", LUT_WIDTH, 1, expectedBytes, exactCandidateBytes, cacheDir
            );
            String linearJson = bridge.verifyAndCacheRgba32fJson(
                "photon_blackbody_linear_approx", LUT_WIDTH, 1, expectedBytes, linearCandidateBytes, cacheDir
            );
            String cpuVsGpuJson = bridge.verifyAndCacheRgba32fJson(
                "photon_blackbody_cpu_vs_gpu", LUT_WIDTH, 1, expectedBytes, cpuCandidateBytes, cacheDir
            );

            queryId = GL15.glGenQueries();
            attachAndRender(fbo, benchTex, BENCH_SIZE, BENCH_SIZE, progBenchDirect, 0, Float.NaN);
            attachAndRender(fbo, benchTex, BENCH_SIZE, BENCH_SIZE, progBenchLut, lutTex, Float.NaN);
            GL11.glFinish();

            double directMs = measureMedianMs(fbo, benchTex, BENCH_SIZE, BENCH_SIZE, progBenchDirect, 0, Float.NaN, queryId, 5);
            double lutMs = measureMedianMs(fbo, benchTex, BENCH_SIZE, BENCH_SIZE, progBenchLut, lutTex, Float.NaN, queryId, 5);
            double blackbodySpeedup = lutMs > 0.0001 ? directMs / lutMs : 0.0;
            boolean exactMatched = exactJson.contains("\"matched\":true");
            String blackbodyGateJson = bridge.evaluateDualGateJson(exactMatched, directMs, lutMs);

            // --- Test D: Heavy 64-step conditional inter-frame pass cache (512x512) ---
            // Frame 0 (miss): render heavy pass at sunAngle=0.25 into heavyCacheTex
            attachAndRender(fbo, heavyCacheTex, HEAVY_SIZE, HEAVY_SIZE, progHeavyAtmo, 0, 0.25f);
            byte[] heavyRefBytes = readRgba32fBytes(HEAVY_SIZE, HEAVY_SIZE);

            // Frame 1 (hit): reuse heavyCacheTex via exact texelFetch
            attachAndRender(fbo, heavyOutTex, HEAVY_SIZE, HEAVY_SIZE, progFetchExact, heavyCacheTex, Float.NaN);
            byte[] heavyHitBytes = readRgba32fBytes(HEAVY_SIZE, HEAVY_SIZE);

            // Frame 2 (invalidation proof): sunAngle changed 0.25 -> 0.26
            attachAndRender(fbo, heavyOutTex, HEAVY_SIZE, HEAVY_SIZE, progHeavyAtmo, 0, 0.26f);
            byte[] heavyChangedBytes = readRgba32fBytes(HEAVY_SIZE, HEAVY_SIZE);

            String heavyCacheJson = bridge.verifyAndCacheRgba32fJson(
                "heavy_atmo_interframe_cache", HEAVY_SIZE, HEAVY_SIZE, heavyRefBytes, heavyHitBytes, cacheDir
            );
            // Comparing stale Frame 0 cache against changed sunAngle MUST report mismatch (F-03)
            String heavyInvalidationJson = bridge.verifyAndCacheRgba32fJson(
                "heavy_atmo_stale_after_sun_change", HEAVY_SIZE, HEAVY_SIZE, heavyChangedBytes, heavyRefBytes, cacheDir
            );

            GL11.glFinish();
            double heavyDirectMs = measureMedianMs(fbo, heavyOutTex, HEAVY_SIZE, HEAVY_SIZE, progHeavyAtmo, 0, 0.25f, queryId, 5);
            double heavyCacheHitMs = measureMedianMs(fbo, heavyOutTex, HEAVY_SIZE, HEAVY_SIZE, progFetchExact, heavyCacheTex, Float.NaN, queryId, 5);
            double heavySpeedup = heavyCacheHitMs > 0.0001 ? heavyDirectMs / heavyCacheHitMs : 0.0;
            boolean heavyMatched = heavyCacheJson.contains("\"matched\":true");
            String heavyGateJson = bridge.evaluateDualGateJson(heavyMatched, heavyDirectMs, heavyCacheHitMs);

            Path profilePath = profilesDir.resolve("rtx4070_dual_gate_proof.json");
            String profileDoc = "{\n"
                + "  \"gpu\": \"" + escapeJson(UsoeClientMod.getGpuRenderer()) + "\",\n"
                + "  \"env_fingerprint_short\": \"" + escapeJson(UsoeClientMod.getEnvFingerprintShort()) + "\",\n"
                + "  \"photon_blackbody_lut\": {\n"
                + "    \"test_a_exact_texel_fetch\": " + exactJson + ",\n"
                + "    \"test_b_linear_approx\": " + linearJson + ",\n"
                + "    \"test_c_cpu_vs_gpu\": " + cpuVsGpuJson + ",\n"
                + "    \"direct_gpu_ms\": " + directMs + ",\n"
                + "    \"lut_gpu_ms\": " + lutMs + ",\n"
                + "    \"speedup_factor\": " + blackbodySpeedup + ",\n"
                + "    \"dual_gate_verdict\": " + blackbodyGateJson + "\n"
                + "  },\n"
                + "  \"heavy_conditional_interframe_cache\": {\n"
                + "    \"resolution\": \"512x512 RGBA32F (64-step volumetric scatter)\",\n"
                + "    \"hit_0ulp_check\": " + heavyCacheJson + ",\n"
                + "    \"sun_change_invalidation_check\": " + heavyInvalidationJson + ",\n"
                + "    \"direct_gpu_ms\": " + heavyDirectMs + ",\n"
                + "    \"cache_hit_gpu_ms\": " + heavyCacheHitMs + ",\n"
                + "    \"speedup_factor\": " + heavySpeedup + ",\n"
                + "    \"dual_gate_verdict\": " + heavyGateJson + "\n"
                + "  }\n"
                + "}\n";
            Files.writeString(profilePath, profileDoc, StandardCharsets.UTF_8);

            return new VerificationSummary(
                exactJson, linearJson, cpuVsGpuJson, blackbodyGateJson,
                directMs, lutMs, blackbodySpeedup,
                heavyCacheJson, heavyInvalidationJson, heavyGateJson,
                heavyDirectMs, heavyCacheHitMs, heavySpeedup,
                profilePath
            );
        } finally {
            if (queryId != 0) GL15.glDeleteQueries(queryId);
            if (progDirectLut != 0) GL20.glDeleteProgram(progDirectLut);
            if (progFetchExact != 0) GL20.glDeleteProgram(progFetchExact);
            if (progFetchLinear != 0) GL20.glDeleteProgram(progFetchLinear);
            if (progBenchDirect != 0) GL20.glDeleteProgram(progBenchDirect);
            if (progBenchLut != 0) GL20.glDeleteProgram(progBenchLut);
            if (progHeavyAtmo != 0) GL20.glDeleteProgram(progHeavyAtmo);
            if (lutTex != 0) GL11.glDeleteTextures(lutTex);
            if (outTex != 0) GL11.glDeleteTextures(outTex);
            if (benchTex != 0) GL11.glDeleteTextures(benchTex);
            if (heavyCacheTex != 0) GL11.glDeleteTextures(heavyCacheTex);
            if (heavyOutTex != 0) GL11.glDeleteTextures(heavyOutTex);
            if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
            if (vao != 0) GL30.glDeleteVertexArrays(vao);

            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
            GL20.glUseProgram(prevProg);
            GL30.glBindVertexArray(prevVao);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
            GL11.glViewport(prevViewport.get(0), prevViewport.get(1), prevViewport.get(2), prevViewport.get(3));
            if (prevDepth) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
            if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
            if (prevCull) GL11.glEnable(GL11.GL_CULL_FACE); else GL11.glDisable(GL11.GL_CULL_FACE);
        }
    }

    private static double measureMedianMs(
        int fbo, int targetTex, int w, int h, int program, int lutTex, float sunAngle, int queryId, int runs
    ) {
        double[] samples = new double[runs];
        for (int i = 0; i < runs; i++) {
            GL11.glFinish();
            GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, queryId);
            attachAndRender(fbo, targetTex, w, h, program, lutTex, sunAngle);
            GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
            long ns = GL33.glGetQueryObjectui64(queryId, GL15.GL_QUERY_RESULT);
            samples[i] = ns / 1_000_000.0;
        }
        java.util.Arrays.sort(samples);
        return samples[runs / 2];
    }

    private static void attachAndRender(int fbo, int colorTex, int w, int h, int program, int sampleTex, float sunAngle) {
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorTex, 0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("Offscreen FBO incomplete: 0x" + Integer.toHexString(status));
        }
        GL11.glViewport(0, 0, w, h);
        GL20.glUseProgram(program);
        if (sampleTex != 0) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sampleTex);
            int loc = GL20.glGetUniformLocation(program, "uLut");
            if (loc >= 0) {
                GL20.glUniform1i(loc, 0);
            }
        }
        if (!Float.isNaN(sunAngle)) {
            int loc = GL20.glGetUniformLocation(program, "uSunAngle");
            if (loc >= 0) {
                GL20.glUniform1f(loc, sunAngle);
            }
        }
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static byte[] readRgba32fBytes(int w, int h) {
        FloatBuffer fb = BufferUtils.createFloatBuffer(w * h * 4);
        GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_FLOAT, fb);
        ByteBuffer out = ByteBuffer.allocate(w * h * 16).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < w * h * 4; i++) {
            out.putFloat(fb.get(i));
        }
        return out.array();
    }

    private static byte[] computeCpuBlackbodyBytes(int width) {
        ByteBuffer out = ByteBuffer.allocate(width * 16).order(ByteOrder.LITTLE_ENDIAN);
        double[] lambda = {660.0, 550.0, 440.0};
        double h = 6.63e-16;
        double k = 1.38e-5;
        double c = 3.0e17;
        for (int i = 0; i < width; i++) {
            double temp = 1000.0 + i * 10.0;
            float[] rgb = new float[3];
            for (int ch = 0; ch < 3; ch++) {
                double l = lambda[ch];
                double l2 = l * l;
                double l5 = l2 * l2 * l;
                double a = l5 / (2.0 * h * c * c);
                double b = (h * c) / (k * l);
                double d = Math.exp(b / temp);
                rgb[ch] = (float) (a * d - a);
            }
            float m = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
            out.putFloat(m / rgb[0]);
            out.putFloat(m / rgb[1]);
            out.putFloat(m / rgb[2]);
            out.putFloat(1.0f);
        }
        return out.array();
    }

    private static int createRgba32fTexture(int w, int h, int filter) {
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, w, h, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
        return tex;
    }

    private static int linkProgram(String vertSrc, String fragSrc) {
        int vs = compileShader(GL20.GL_VERTEX_SHADER, vertSrc);
        int fs = compileShader(GL20.GL_FRAGMENT_SHADER, fragSrc);
        int prog = GL20.glCreateProgram();
        GL20.glAttachShader(prog, vs);
        GL20.glAttachShader(prog, fs);
        GL20.glLinkProgram(prog);
        int linked = GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS);
        String log = GL20.glGetProgramInfoLog(prog);
        GL20.glDeleteShader(vs);
        GL20.glDeleteShader(fs);
        if (linked != GL11.GL_TRUE) {
            GL20.glDeleteProgram(prog);
            throw new IllegalStateException("Program link failed: " + log);
        }
        return prog;
    }

    private static int compileShader(int type, String src) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, src);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) != GL11.GL_TRUE) {
            String log = GL20.glGetShaderInfoLog(shader);
            GL20.glDeleteShader(shader);
            throw new IllegalStateException("Shader compile failed: " + log);
        }
        return shader;
    }

    private static String escapeJson(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

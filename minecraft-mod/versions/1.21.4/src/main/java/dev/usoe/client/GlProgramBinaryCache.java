package dev.usoe.client;

import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.gl.shader.GlShader;
import org.lwjgl.opengl.ARBGetProgramBinary;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL41;
import org.lwjgl.opengl.GLCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * Persistent GPU shader program binary cache using OpenGL 4.1 / {@code GL_ARB_get_program_binary}.
 *
 * Guarantees:
 * - Zero modification to original shaderpack files on disk (F-01).
 * - Compatible with AMD, NVIDIA, and Intel drivers; automatically disabled if unsupported.
 * - Keyed by GPU renderer, GL driver version, active shaderpack, GLSL optimizer mode/scale,
 *   program name, and attached shader names.
 * - Strict F-04 fallback: any missing, corrupted, or driver-rejected binary is deleted and
 *   linked normally via Iris's standard {@code glLinkProgram}.
 */
public final class GlProgramBinaryCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("usoe");
    private static final int MAGIC = 0x55534F45; // "USOE"

    private static boolean enabled = true;
    private static Boolean supported = null;
    private static boolean useCore41 = false;

    private static long cacheHits = 0L;
    private static long cacheMisses = 0L;
    private static long cacheSaved = 0L;
    private static long cacheRejected = 0L;

    private GlProgramBinaryCache() {}

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isSupported() {
        if (supported != null) {
            return supported;
        }
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps == null) {
                supported = false;
                return false;
            }
            if (caps.OpenGL41) {
                int numFmts = GL11.glGetInteger(GL41.GL_NUM_PROGRAM_BINARY_FORMATS);
                useCore41 = true;
                supported = numFmts > 0;
            } else if (caps.GL_ARB_get_program_binary) {
                int numFmts = GL11.glGetInteger(ARBGetProgramBinary.GL_NUM_PROGRAM_BINARY_FORMATS);
                useCore41 = false;
                supported = numFmts > 0;
            } else {
                supported = false;
            }
            LOGGER.info("[USOE] ProgramBinaryCache supported={} (core41={})", supported, useCore41);
        } catch (Throwable t) {
            supported = false;
        }
        return supported;
    }

    private static Path cachePathFor(String programName, GlShader[] shaders) {
        StringBuilder key = new StringBuilder(256);
        key.append(UsoeClientMod.getGpuRenderer()).append('|')
            .append(UsoeClientMod.getEnvFingerprintShort()).append('|')
            .append(UsoeClientMod.getLastAnalyzedPack()).append('|')
            .append(GlslMemoryOptimizer.getMode()).append('|')
            .append(GlslMemoryOptimizer.getLoopScalePct()).append('|')
            .append(programName);
        if (shaders != null) {
            for (GlShader s : shaders) {
                if (s != null) {
                    key.append('|').append(s.getName());
                }
            }
        }
        String hash = sha256Hex(key.toString()).substring(0, 24);
        String safeName = programName.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safeName.length() > 48) safeName = safeName.substring(0, 48);
        return FabricLoader.getInstance().getGameDir()
            .resolve(".usoe").resolve("shader_cache")
            .resolve(safeName + "_" + hash + ".bin");
    }

    /**
     * Attempts to load a cached GPU program binary directly into {@code program}.
     * Returns {@code true} on verified {@code GL_LINK_STATUS == GL_TRUE} hit.
     */
    public static boolean tryLoadBinary(int program, String programName, GlShader[] shaders) {
        if (!enabled || !isSupported()) {
            return false;
        }
        Path file = cachePathFor(programName, shaders);
        if (!Files.isRegularFile(file)) {
            cacheMisses++;
            return false;
        }
        try {
            byte[] raw = Files.readAllBytes(file);
            if (raw.length <= 12) {
                Files.deleteIfExists(file);
                cacheRejected++;
                return false;
            }
            ByteBuffer header = ByteBuffer.wrap(raw, 0, 12).order(ByteOrder.LITTLE_ENDIAN);
            int magic = header.getInt();
            int binaryFormat = header.getInt();
            int len = header.getInt();
            if (magic != MAGIC || len <= 0 || len != raw.length - 12) {
                Files.deleteIfExists(file);
                cacheRejected++;
                return false;
            }
            ByteBuffer binBuf = ByteBuffer.allocateDirect(len);
            binBuf.put(raw, 12, len).flip();

            if (useCore41) {
                GL41.glProgramBinary(program, binaryFormat, binBuf);
            } else {
                ARBGetProgramBinary.glProgramBinary(program, binaryFormat, binBuf);
            }

            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_TRUE) {
                cacheHits++;
                return true;
            }
            // Driver rejected binary (e.g., driver update) -> delete stale entry and link normally (F-04).
            Files.deleteIfExists(file);
            cacheRejected++;
            return false;
        } catch (Throwable t) {
            try { Files.deleteIfExists(file); } catch (Throwable ignored) {}
            cacheRejected++;
            return false;
        }
    }

    /**
     * Requests a retrievable binary from the driver before {@code glLinkProgram}.
     */
    public static void prepareRetrievableHint(int program) {
        if (!enabled || !isSupported()) {
            return;
        }
        try {
            if (useCore41) {
                GL41.glProgramParameteri(program, GL41.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GL11.GL_TRUE);
            } else {
                ARBGetProgramBinary.glProgramParameteri(program, ARBGetProgramBinary.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GL11.GL_TRUE);
            }
        } catch (Throwable ignored) {
            // Optional driver hint
        }
    }

    /**
     * Saves a freshly linked GPU program binary to disk for instant future loads / reloads.
     */
    public static void saveBinary(int program, String programName, GlShader[] shaders) {
        if (!enabled || !isSupported()) {
            return;
        }
        if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) != GL11.GL_TRUE) {
            return;
        }
        try {
            // Query program-specific binary length
            int progLen = useCore41
                ? GL20.glGetProgrami(program, GL41.GL_PROGRAM_BINARY_LENGTH)
                : GL20.glGetProgrami(program, ARBGetProgramBinary.GL_PROGRAM_BINARY_LENGTH);
            if (progLen <= 0 || progLen > 16 * 1024 * 1024) {
                return;
            }
            ByteBuffer binBuf = ByteBuffer.allocateDirect(progLen);
            int[] outLen = new int[1];
            int[] outFmt = new int[1];
            if (useCore41) {
                GL41.glGetProgramBinary(program, outLen, outFmt, binBuf);
            } else {
                ARBGetProgramBinary.glGetProgramBinary(program, outLen, outFmt, binBuf);
            }
            int actualLen = outLen[0];
            if (actualLen <= 0 || actualLen > progLen) {
                return;
            }
            byte[] data = new byte[12 + actualLen];
            ByteBuffer header = ByteBuffer.wrap(data, 0, 12).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(MAGIC).putInt(outFmt[0]).putInt(actualLen);
            binBuf.position(0).limit(actualLen);
            binBuf.get(data, 12, actualLen);

            Path file = cachePathFor(programName, shaders);
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.write(file, data);
            cacheSaved++;
        } catch (Throwable ignored) {
            // Best-effort disk cache (F-04)
        }
    }

    public static void clearDiskCache() {
        Path dir = FabricLoader.getInstance().getGameDir().resolve(".usoe").resolve("shader_cache");
        try {
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    stream.filter(p -> p.toString().endsWith(".bin")).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Throwable ignored) {}
                    });
                }
            }
        } catch (Throwable ignored) {}
        cacheHits = 0L;
        cacheMisses = 0L;
        cacheSaved = 0L;
        cacheRejected = 0L;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Throwable t) {
            return Integer.toHexString(input.hashCode());
        }
    }

    public static String formatStatus() {
        return String.format("enabled=%s | supported=%s | hits=%d misses=%d saved=%d rejected=%d",
            enabled, isSupported(), cacheHits, cacheMisses, cacheSaved, cacheRejected);
    }
}

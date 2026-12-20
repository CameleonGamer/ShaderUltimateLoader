package dev.usoe.api;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Thin per-version Minecraft/Fabric/Iris adapter contract.
 * Keeps `common` 100% independent of obfuscated or version-specific MC/Iris classes.
 */
public interface IrisPipelineAdapter {
    enum GraphicsBackend {
        OPENGL,
        VULKAN,
        UNKNOWN
    }

    String targetMinecraftBranch();

    int minimumJavaVersion();

    GraphicsBackend detectActiveBackend();

    boolean isIrisLoaded();

    Optional<String> getIrisVersion();

    Optional<Path> getActiveShaderpackPath();

    /**
     * Returns true ONLY if this adapter can safely hook the active pipeline.
     * In MC 26.2+, Vulkan or unknown backends MUST return false so USOE disables cleanly (F-04).
     */
    default boolean isCompatibleRuntime() {
        return isIrisLoaded() && detectActiveBackend() == GraphicsBackend.OPENGL;
    }

    /**
     * Builds the environment metadata snapshot sent to Rust during initialization.
     */
    UsoeEnvironment captureEnvironment(
        String fabricLoaderVersion,
        String usoeVersion,
        String gpuVendor,
        String gpuRenderer,
        String glVersion,
        String glDriver
    );
}

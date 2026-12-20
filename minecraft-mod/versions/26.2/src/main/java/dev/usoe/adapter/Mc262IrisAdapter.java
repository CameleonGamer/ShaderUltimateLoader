package dev.usoe.adapter;

import dev.usoe.api.IrisPipelineAdapter;
import dev.usoe.api.NativeBridge;
import dev.usoe.api.UsoeEnvironment;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Thin Fabric/Iris adapter for Minecraft 26.2 (Java 25+, un-obfuscated Mojang mappings).
 *
 * CRITICAL 26.2 NOTE: Minecraft 26.2 adds an experimental Vulkan backend alongside OpenGL.
 * Because USOE's initial backend is strictly OpenGL (Spec §10.1), Vulkan or unknown backends
 * MUST report incompatible so USOE cleanly disables itself (F-04).
 */
public final class Mc262IrisAdapter implements IrisPipelineAdapter {
    private final GraphicsBackend activeBackend;
    private final boolean irisLoaded;
    private final String irisVersion;
    private final Path activeShaderpack;

    public Mc262IrisAdapter(
        GraphicsBackend activeBackend,
        boolean irisLoaded,
        String irisVersion,
        Path activeShaderpack
    ) {
        this.activeBackend = activeBackend != null ? activeBackend : GraphicsBackend.UNKNOWN;
        this.irisLoaded = irisLoaded;
        this.irisVersion = irisVersion;
        this.activeShaderpack = activeShaderpack;
    }

    @Override
    public String targetMinecraftBranch() {
        return "26.2";
    }

    @Override
    public int minimumJavaVersion() {
        return 25;
    }

    @Override
    public GraphicsBackend detectActiveBackend() {
        return activeBackend;
    }

    @Override
    public boolean isIrisLoaded() {
        return irisLoaded;
    }

    @Override
    public Optional<String> getIrisVersion() {
        return Optional.ofNullable(irisVersion);
    }

    @Override
    public Optional<Path> getActiveShaderpackPath() {
        return Optional.ofNullable(activeShaderpack);
    }

    @Override
    public UsoeEnvironment captureEnvironment(
        String fabricLoaderVersion,
        String usoeVersion,
        String gpuVendor,
        String gpuRenderer,
        String glVersion,
        String glDriver
    ) {
        return new UsoeEnvironment(
            NativeBridge.ABI_VERSION,
            targetMinecraftBranch(),
            fabricLoaderVersion,
            irisVersion != null ? irisVersion : "none",
            usoeVersion,
            System.getProperty("java.version"),
            gpuVendor,
            gpuRenderer,
            glVersion,
            glDriver
        );
    }
}

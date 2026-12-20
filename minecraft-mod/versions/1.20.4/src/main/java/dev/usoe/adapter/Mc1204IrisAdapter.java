package dev.usoe.adapter;

import dev.usoe.api.IrisPipelineAdapter;
import dev.usoe.api.NativeBridge;
import dev.usoe.api.UsoeEnvironment;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Thin Fabric/Iris adapter for Minecraft 1.20.4 (Java 17, OpenGL, Iris 1.7.x).
 */
public final class Mc1204IrisAdapter implements IrisPipelineAdapter {
    private final boolean irisLoaded;
    private final String irisVersion;
    private final Path activeShaderpack;

    public Mc1204IrisAdapter(boolean irisLoaded, String irisVersion, Path activeShaderpack) {
        this.irisLoaded = irisLoaded;
        this.irisVersion = irisVersion;
        this.activeShaderpack = activeShaderpack;
    }

    @Override
    public String targetMinecraftBranch() {
        return "1.20.4";
    }

    @Override
    public int minimumJavaVersion() {
        return 17;
    }

    @Override
    public GraphicsBackend detectActiveBackend() {
        return GraphicsBackend.OPENGL;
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

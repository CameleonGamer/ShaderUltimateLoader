package dev.usoe.api;

/**
 * Execution environment metadata sent to Rust for profile/cache fingerprinting.
 */
public record UsoeEnvironment(
    int abiVersion,
    String minecraftVersion,
    String fabricLoaderVersion,
    String irisVersion,
    String usoeVersion,
    String javaVersion,
    String gpuVendor,
    String gpuRenderer,
    String glVersion,
    String glDriver
) {
    public String toJson() {
        return "{"
            + "\"abi_version\":" + abiVersion + ","
            + "\"minecraft_version\":\"" + escape(minecraftVersion) + "\","
            + "\"fabric_loader_version\":\"" + escape(fabricLoaderVersion) + "\","
            + "\"iris_version\":\"" + escape(irisVersion) + "\","
            + "\"usoe_version\":\"" + escape(usoeVersion) + "\","
            + "\"java_version\":\"" + escape(javaVersion) + "\","
            + "\"gpu_vendor\":\"" + escape(gpuVendor) + "\","
            + "\"gpu_renderer\":\"" + escape(gpuRenderer) + "\","
            + "\"gl_version\":\"" + escape(glVersion) + "\","
            + "\"gl_driver\":\"" + escape(glDriver) + "\""
            + "}";
    }

    private static String escape(String value) {
        if (value == null) return "";
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t");
    }
}

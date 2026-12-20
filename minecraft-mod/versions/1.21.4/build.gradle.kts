import java.security.MessageDigest

plugins {
    id("fabric-loom")
}

val minecraftVersion = project.property("minecraft_version") as String
val yarnMappings = project.property("yarn_mappings") as String
val fabricLoaderVersion = project.property("fabric_loader_version") as String
val fabricApiVersion = project.property("fabric_api_version") as String
val irisModrinthCoord = project.property("iris_modrinth_coord") as String
val sodiumModrinthCoord = project.property("sodium_modrinth_coord") as String
val modVersion = rootProject.property("mod_version") as String

version = "$modVersion+mc$minecraftVersion"
group = "dev.usoe"

base {
    archivesName.set("usoe-fabric")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
}

dependencies {
    minecraft("com.mojang:minecraft:$minecraftVersion")
    mappings("net.fabricmc:yarn:$yarnMappings:v2")
    modImplementation("net.fabricmc:fabric-loader:$fabricLoaderVersion")
    modImplementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    modImplementation(sodiumModrinthCoord)
    modImplementation(irisModrinthCoord)

    // Transitive Jar-in-Jar runtime dependencies required by Iris 1.8.8 in dev runClient
    localRuntime("org.anarres:jcpp:1.4.14")
    localRuntime("io.github.douira:glsl-transformer:2.0.1")
    localRuntime("org.antlr:antlr4-runtime:4.13.1")

    // Bundle common USOE API/JNI classes directly into the shaded mod jar
    implementation(project(":minecraft-mod:common"))
}

// Stage the compiled Rust native library (usoe_ffi.dll) + its SHA-256 digest inside the JAR.
val nativeStagingDir = layout.buildDirectory.dir("generated-natives")

val stageNativeLibrary by tasks.registering {
    dependsOn(rootProject.tasks.named("buildRustCoreRelease"))
    val dllFile = rootProject.layout.projectDirectory.file("target/release/usoe_ffi.dll")
    inputs.file(dllFile)
    outputs.dir(nativeStagingDir)
    doLast {
        val outDir = nativeStagingDir.get().asFile.resolve("natives/win32-x86_64")
        outDir.mkdirs()
        val src = dllFile.asFile
        val dst = outDir.resolve("usoe_ffi.dll")
        src.copyTo(dst, overwrite = true)

        val md = MessageDigest.getInstance("SHA-256")
        src.inputStream().use { input ->
            val buf = ByteArray(8192)
            var n = input.read(buf)
            while (n != -1) {
                md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        val shaHex = md.digest().joinToString("") { "%02x".format(it) }
        outDir.resolve("usoe_ffi.dll.sha256").writeText(shaHex)
    }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(stageNativeLibrary)
    from(nativeStagingDir)
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}

tasks.named<org.gradle.jvm.tasks.Jar>("jar") {
    // Include compiled classes from :minecraft-mod:common inside the final mod jar
    from(project(":minecraft-mod:common").sourceSets.main.get().output)
    exclude("dev/usoe/bridge/UsoeP0SmokeTest.class", "dev/usoe/bridge/UsoeP1P3SmokeTest.class")
}

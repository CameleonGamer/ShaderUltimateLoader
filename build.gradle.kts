plugins {
    id("fabric-loom") version "1.10.5" apply false
}

group = "dev.usoe"
version = "0.1.0"

allprojects {
    repositories {
        mavenCentral()
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
        exclusiveContent {
            forRepository {
                maven("https://api.modrinth.com/maven") { name = "Modrinth" }
            }
            filter {
                includeGroup("maven.modrinth")
            }
        }
    }
}

val buildRustCoreRelease by tasks.registering(Exec::class) {
    workingDir = rootDir
    commandLine("cargo", "build", "--release", "-p", "usoe-ffi")
    onlyIf {
        val skip = (project.findProperty("skipRustBuild") as String?)?.toBoolean() == true
        val prebuilt = rootProject.layout.projectDirectory.file("target/release/usoe_ffi.dll").asFile
        if (skip && prebuilt.exists()) {
            logger.lifecycle("[USOE] Skipping cargo build (using prebuilt target/release/usoe_ffi.dll).")
            false
        } else {
            true
        }
    }
}

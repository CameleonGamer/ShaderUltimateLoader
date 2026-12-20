pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "usoe"

include("minecraft-mod:common")
include("minecraft-mod:versions:1.21.4")

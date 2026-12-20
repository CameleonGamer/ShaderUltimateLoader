plugins {
    `java-library`
}

java {
    // No strict JDK-17 toolchain requirement: JDK 17/21/23/25 can all cross-compile
    // strictly valid Java 17 bytecode via options.release = 17 below.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}

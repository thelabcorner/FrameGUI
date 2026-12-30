plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
}

// Standalone pins (kept identical to the Crash integration this library was
// extracted from; the Paper 26.3 build is the tested/support surface, with
// 26.4.1 spot-checked at runtime).
val paperApiVersion = "26.3.build.278-stable"
val javaToolchainVersion = 25

group = "com.thelabcorner.svgstream"
version = "1.1.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") { name = "papermc-repo" }
    maven("https://repo.loohpjames.com/repository") { name = "loohp-repo" }
    maven("https://jitpack.io/") { name = "jitpack" }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    // HARD dependency: this library is an ImageFrame add-on and cannot work
    // without it (declared required:true in paper-plugin.yml). Non-transitive:
    // all other ImageFrame modules are shaded inside ImageFrame's own jar.
    compileOnly("com.loohp:ImageFrame:2026.1.7.0") {
        isTransitive = false
    }
    // Batik (pinned 1.19): SVG static rasterization + SMIL animation engine.
    // Relocated in the shadow jar below; no external-resource loading at runtime.
    implementation("org.apache.xmlgraphics:batik-transcoder:1.19")
    implementation("org.apache.xmlgraphics:batik-codec:1.19")
    implementation("org.apache.xmlgraphics:batik-bridge:1.19")
    implementation("org.apache.xmlgraphics:batik-anim:1.19")

    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testImplementation("com.loohp:ImageFrame:2026.1.7.0") {
        isTransitive = false
    }
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(javaToolchainVersion))
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("java.awt.headless", "true")
}

tasks.shadowJar {
    relocate("org.apache.xmlgraphics", "com.thelabcorner.svgstream.libs.xmlgraphics")
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    exclude("META-INF/LICENSE*", "META-INF/NOTICE*", "license/**")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
}

tasks.build {
    dependsOn("shadowJar")
}

tasks.processResources {
    val props = mapOf("version" to version)
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("paper-plugin.yml") {
        expand(props)
    }
}

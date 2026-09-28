plugins {
    kotlin("jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "org.vidbg"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    testImplementation(kotlin("test"))
    intellijPlatform {
        intellijIdea("2026.2.3")
        bundledPlugin("com.intellij.java")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        name = "ViDBG"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "262"
        }
    }
}

// Sandboxes of other JetBrains IDEs, to check the plugin where there's no Java: the same build,
// loaded without its optional JVM part. The installed CLion (2026.2.3, build 262 — the same
// platform the plugin is compiled against), so nothing is downloaded.
intellijPlatformTesting {
    runIde {
        register("runCLion") {
            localPath = file("D:/JetBrains/CLion")
        }
    }
}

kotlin {
    jvmToolchain(25)
}

tasks.test {
    useJUnitPlatform()
}
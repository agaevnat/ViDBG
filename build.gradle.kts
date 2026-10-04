plugins {
    kotlin("jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

/** The installed CLion: runCLion's IDE and the source of the native debugger's API. */
val clionPath = "D:/JetBrains/CLion"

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
    // The native debugger's API, for the CIDR adapter only: compiled against, never bundled — at
    // run time it comes from the IDE, and only where the IDE has it (see vidbg-cidr.xml).
    compileOnly(files(
        "$clionPath/plugins/nativeDebug-plugin/lib/modules/intellij.cidr.debugger.core.jar",
        "$clionPath/plugins/nativeDebug-plugin/lib/modules/intellij.cidr.debugger.backend.jar",
        "$clionPath/plugins/nativeDebug-plugin/lib/modules/intellij.cidr.runner.jar",
    ))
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
            localPath = file(clionPath)
        }
        // No Go adapter: the plain XDebugger path, as in any IDE without one.
        register("runGoLand") {
            localPath = file("D:/JetBrains/GoLand")
        }
        register("runPhpStorm") {
            localPath = file("D:/JetBrains/PhpStorm")
        }
        register("runPyCharm") {
            localPath = file("D:/JetBrains/PyCharm")
        }
        register("runRider") {
            localPath = file("D:/JetBrains/Rider")
        }
        register("runRubyMine") {
            localPath = file("D:/JetBrains/RubyMine")
        }
        // The native debugger, as in CLion: the CIDR adapter applies.
        register("runRustRover") {
            localPath = file("D:/JetBrains/RustRover")
        }
        register("runWebStorm") {
            localPath = file("D:/JetBrains/WebStorm")
        }
    }
}

kotlin {
    jvmToolchain(25)
}

tasks.test {
    useJUnitPlatform()
}
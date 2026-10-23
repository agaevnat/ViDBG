plugins {
    kotlin("jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

/** The installed CLion: runCLion's IDE and the source of the native debugger's API. */
val clionPath = "D:/JetBrains/CLion"

/** The installed GoLand: runGoLand's IDE and the source of Delve's API. */
val golandPath = "D:/JetBrains/GoLand"

/** The installed PhpStorm: runPhpStorm's IDE and the source of the PHP debugger's API. */
val phpstormPath = "D:/JetBrains/PhpStorm"

/** The installed PyCharm: runPyCharm's IDE and the source of the Python debugger's API. */
val pycharmPath = "D:/JetBrains/PyCharm"

/** The installed Rider: runRider's IDE and the source of the .NET debugger's API. */
val riderPath = "D:/JetBrains/Rider"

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
    // Delve's API (GoLand), for the Go adapter only — likewise never bundled (see vidbg-go.xml).
    compileOnly(files("$golandPath/plugins/go-plugin/lib/intellij.go.impl.jar"))
    // The PHP debugger's API (PhpStorm), for the PHP adapter only — likewise (see vidbg-php.xml).
    compileOnly(files("$phpstormPath/plugins/php-impl/lib/php.jar", "$phpstormPath/plugins/php-impl/lib/php-openapi.jar"))
    // The Python debugger's API (PyCharm), for the Python adapter only — likewise (see vidbg-python.xml).
    compileOnly(files(
        "$pycharmPath/plugins/python-ce/lib/modules/intellij.python.pydev.jar",
        "$pycharmPath/plugins/python-ce/lib/modules/intellij.python.community.impl.jar",
        "$pycharmPath/plugins/python-ce/lib/modules/intellij.python.psi.jar",
        "$pycharmPath/plugins/python-ce/lib/modules/intellij.python.ast.jar",
        "$pycharmPath/plugins/python-dap/lib/intellij.python.dap.jar",
        "$pycharmPath/lib/intellij.platform.dap.jar",
    ))
    // Rider's .NET debugger API, for the .NET adapter only — likewise (see vidbg-dotnet.xml).
    compileOnly(files(
        "$riderPath/lib/intellij.rider.jar",
        "$riderPath/lib/intellij.rider.model.generated.jar",
        "$riderPath/lib/intellij.rd.ide.model.generated.jar",
        "$riderPath/lib/intellij.rd.client.jar",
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
        register("runGoLand") {
            localPath = file(golandPath)
        }
        register("runPhpStorm") {
            localPath = file(phpstormPath)
        }
        register("runPyCharm") {
            localPath = file(pycharmPath)
        }
        register("runRider") {
            localPath = file(riderPath)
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
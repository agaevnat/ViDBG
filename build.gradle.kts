import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

/** The installed IntelliJ IDEA: the platform compiled against. Local, like the IDEs below, so their
 *  debugger jars and the platform they extend are always one version — an update moves them together. */
val ideaPath = "D:/JetBrains/IntelliJ IDEA"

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

/** The installed RubyMine: runRubyMine's IDE and the source of the Ruby debugger's API. */
val rubyminePath = "D:/JetBrains/RubyMine"

/** The installed WebStorm: runWebStorm's IDE and the source of the JavaScript debugger's API. */
val webstormPath = "D:/JetBrains/WebStorm"

group = "org.vidbg"
// The one place the version is set: the plugin's descriptor, the panel's label and bug reports all read it from here.
version = "1.0.1-alpha"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    testImplementation(kotlin("test"))
    intellijPlatform {
        local(ideaPath)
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
    compileOnly(files("$golandPath/plugins/go-plugin/lib/modules/intellij.go.impl.jar"))
    // The PHP debugger's API (PhpStorm), for the PHP adapter only — likewise (see vidbg-php.xml).
    compileOnly(files(
        "$phpstormPath/plugins/php-impl/lib/php.jar",
        "$phpstormPath/plugins/php-impl/lib/php-openapi.jar",
        "$phpstormPath/plugins/php-impl/lib/modules/intellij.php.backend.jar",
    ))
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
        "$riderPath/lib/intellij.rd.client.debugger.jar",
    ))
    // The Ruby debugger's API (RubyMine), for the Ruby adapter only — likewise (see vidbg-ruby.xml).
    compileOnly(files(
        "$rubyminePath/plugins/ruby/lib/modules/intellij.ruby.backend.jar",
        "$rubyminePath/plugins/ruby/lib/modules/intellij.ruby.debugIntermediate.jar",
    ))
    // The JavaScript debugger's API (WebStorm), for the JS adapter only — likewise (see vidbg-js.xml).
    compileOnly(files(
        "$webstormPath/plugins/javascript-debugger/lib/modules/intellij.javascript.debugger.backend.jar",
        "$webstormPath/plugins/javascript-debugger/lib/modules/intellij.javascript.debugger.ui.jar",
        "$webstormPath/plugins/javascript-debugger/lib/modules/intellij.javascript.wip.backend.jar",
        "$webstormPath/plugins/javascript-debugger/lib/modules/intellij.javascript.wip.protocol.jar",
        "$webstormPath/lib/intellij.platform.scriptDebugger.backend.jar",
        "$webstormPath/lib/intellij.platform.scriptDebugger.protocolReaderRuntime.jar",
    ))
}

intellijPlatform {
    pluginConfiguration {
        name = "ViDBG"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "253"
        }
        changeNotes = """
            <p><b>1.0.1-alpha</b></p>
            <ul>
              <li>Runs on 2025.3 and newer, including the last Community editions, and on 2026.3.</li>
              <li>Watch expressions are ViDBG's own: typed in above the pool, kept per project.</li>
              <li>Public platform API only: the PHP adapter and thread handling rewritten on it.</li>
            </ul>
            <p><b>1.0.0-alpha</b> — first public release.</p>
            <ul>
              <li>Variables pool and canvas: drag variables in and out; placement kept per function.</li>
              <li>Adapters for the JVM, native (GDB/LLDB), Go, Python, PHP, Ruby, .NET and JavaScript debuggers.</li>
              <li>Report problems straight to GitHub from the tool window.</li>
            </ul>
        """.trimIndent()
    }
    // `verifyPlugin`: checked against the IDEs installed here — nothing downloaded — for API it
    // uses that an IDE lacks, internal or deprecated API, and anything the Marketplace would flag.
    // Fails on what would break: a class or method an IDE lacks, an invalid descriptor. Internal and
    // experimental API is reported, not failed on: the debuggers' own (watches, JDI threads, DAP
    // values, JS scopes) has no public equivalent — each use is guarded, and goes quiet if it changes.
    pluginVerification {
        failureLevel = listOf(VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS, VerifyPluginTask.FailureLevel.INVALID_PLUGIN)
        ides {
            for (path in listOf(ideaPath, clionPath, golandPath, phpstormPath, pycharmPath, riderPath, rubyminePath, webstormPath, "D:/JetBrains/RustRover")) {
                local(file(path))
            }
        }
    }
    // `publishPlugin` (every release after the first, which is uploaded by hand): the Marketplace
    // token, and the signing key if there is one — from the environment, never written here.
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
}

// Sandboxes of other JetBrains IDEs, to check the plugin where there's no Java: the same build,
// loaded without its optional JVM part. The installed CLion, so nothing is downloaded.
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
            localPath = file(rubyminePath)
        }
        // The native debugger, as in CLion: the CIDR adapter applies.
        register("runRustRover") {
            localPath = file("D:/JetBrains/RustRover")
        }
        register("runWebStorm") {
            localPath = file(webstormPath)
        }
    }
}

// Built by JDK 25, but to Java 21 bytecode and API: 2025.3 and 2026.1 run on JBR 21 and can't load class version 69.
kotlin { jvmToolchain(25) }

java { targetCompatibility = JavaVersion.VERSION_21 }

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

// The version into the one resource that carries it (see pluginVersion): only that file is expanded.
tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("vidbg-version.txt") { expand("version" to version) }
}

tasks.test {
    useJUnitPlatform()
}
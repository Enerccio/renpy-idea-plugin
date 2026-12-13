import java.util.Properties
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

// Optional, untracked: local.properties may point at an installed IDE (platformLocalPath=...)
// so builds use it instead of downloading the platform.
val localProperties = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
val platformLocalPath: String? = localProperties.getProperty("platformLocalPath")
    ?: providers.gradleProperty("platformLocalPath").orNull

kotlin {
    jvmToolchain(21)
}

// UI tests drive a running sandbox IDE (runIdeForUiTests) through the Robot Server plugin.
// They are a separate source set so ./gradlew test never needs a running IDE.
val uiTest: SourceSet by sourceSets.creating
val uiTestImplementation: Configuration by configurations.getting

repositories {
    mavenCentral()
    maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies") // Remote Robot
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    uiTestImplementation("junit:junit:4.13.2")
    uiTestImplementation("com.intellij.remoterobot:remote-robot:0.11.23")
    uiTestImplementation(kotlin("stdlib")) // the plugin itself uses the IDE's bundled stdlib

    intellijPlatform {
        if (platformLocalPath != null) {
            local(platformLocalPath)
        } else {
            create(
                providers.gradleProperty("platformType"),
                providers.gradleProperty("platformVersion"),
            )
        }
        bundledPlugin("PythonCore")
        // Spelling (Grazie) runs the plugin's spellchecking strategy; tests use its inspection.
        bundledPlugin("tanvd.grazi")
        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
        // The change notes are this version's section of CHANGELOG.md.
        val version = providers.gradleProperty("pluginVersion").get()
        changeNotes = providers.fileContents(layout.projectDirectory.file("CHANGELOG.md")).asText.map { changelog ->
            val section = changelog.substringAfter("## $version\n", "").substringBefore("\n## ").trim()
            val items = section.split(Regex("\n(?=- )")).map { it.removePrefix("- ").replace(Regex("\\s+"), " ").trim() }
                .filter { it.isNotEmpty() }
                .map { it.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace(Regex("`([^`]*)`"), "<code>$1</code>") }
            items.joinToString("", "<ul>", "</ul>") { "<li>$it</li>" }
        }
    }
    buildSearchableOptions = false

    // Signing and publishing read their secrets from the environment; nothing is set here.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    // ./gradlew verifyPlugin: against the local IDE when local.properties names one, else the target release.
    pluginVerification {
        ides {
            if (platformLocalPath != null) local(file(platformLocalPath)) else recommended()
        }
        // Deprecated and experimental API is reported without failing the build; internal API fails it.
        failureLevel = listOf(
            VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            VerifyPluginTask.FailureLevel.INTERNAL_API_USAGES,
            VerifyPluginTask.FailureLevel.INVALID_PLUGIN,
            VerifyPluginTask.FailureLevel.SCHEDULED_FOR_REMOVAL_API_USAGES,
            VerifyPluginTask.FailureLevel.OVERRIDE_ONLY_API_USAGES,
            VerifyPluginTask.FailureLevel.NON_EXTENDABLE_API_USAGES,
            VerifyPluginTask.FailureLevel.PLUGIN_STRUCTURE_WARNINGS,
        )
    }
}

val robotPort = providers.gradleProperty("robotPort").orElse("8082")

// On macOS the UI tests' IDE and the games it starts run as background apps, so they do not take
// the screen's focus from whatever is being worked on (-PuiBackground=false turns this off).
val uiBackground = providers.gradleProperty("uiBackground").orNull?.toBoolean() ?: true

intellijPlatformTesting {
    runIde {
        // ./gradlew runIdeForUiTests -PopenProject=/path/to/game
        register("runIdeForUiTests") {
            task {
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Drobot-server.port=${robotPort.get()}",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                        // A fresh sandbox shows the "Meet the Islands Theme" welcome; while that modal
                        // dialog is open the IDE does not index, so the tests would wait forever.
                        "-Dide.experimental.ui.onboarding=false",
                        "-Didea.trust.all.projects=true",
                        "-Dide.show.tips.on.startup.default.value=false",
                    ) + if (uiBackground) listOf("-Dapple.awt.UIElement=true") else emptyList()
                }
                if (uiBackground) environment("SDL_MAC_BACKGROUND_APP", "1")
                // Tests are silent: the games they run and the assets view's player.
                environment("SDL_AUDIODRIVER", "dummy")
                providers.gradleProperty("openProject").orNull?.let { args(it) }
            }
            plugins {
                robotServerPlugin()
            }
        }
    }
}

tasks {
    test {
        // The audio player's tests are silent.
        environment("SDL_AUDIODRIVER", "dummy")
    }

    // ./gradlew runIde -PopenProject=/path/to/game opens that folder in the sandbox IDE.
    runIde {
        providers.gradleProperty("openProject").orNull?.let { args(it) }
    }

    // ./gradlew uiTest -PopenProject=... -PrenpySdkHome=...  (with runIdeForUiTests already running)
    register<Test>("uiTest") {
        description = "Runs the UI tests against a running runIdeForUiTests IDE."
        group = "verification"
        testClassesDirs = uiTest.output.classesDirs
        classpath = uiTest.runtimeClasspath
        jvmArgs("--add-opens", "java.base/java.lang=ALL-UNNAMED") // Remote Robot's Gson reads Throwable fields
        systemProperty("robot.url", "http://127.0.0.1:${robotPort.get()}")
        providers.gradleProperty("openProject").orNull?.let { systemProperty("ui.project", it) }
        providers.gradleProperty("renpySdkHome").orNull?.let { systemProperty("ui.sdkHome", it) }
        // CPython's source tarball of the SDK's Python; without it the stdlib test downloads one.
        providers.gradleProperty("cpythonTgz").orNull?.let { systemProperty("ui.cpythonTgz", it) }
        if (uiBackground) environment("SDL_MAC_BACKGROUND_APP", "1") // games a test starts itself
        outputs.upToDateWhen { false }
        testLogging { events("passed", "failed", "skipped"); showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }
}

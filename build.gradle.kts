import java.util.Properties
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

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
    }
    buildSearchableOptions = false
}

val robotPort = providers.gradleProperty("robotPort").orElse("8082")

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
                        "-Didea.trust.all.projects=true",
                        "-Dide.show.tips.on.startup.default.value=false",
                    )
                }
                providers.gradleProperty("openProject").orNull?.let { args(it) }
            }
            plugins {
                robotServerPlugin()
            }
        }
    }
}

tasks {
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
        outputs.upToDateWhen { false }
        testLogging { events("passed", "failed", "skipped"); showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }
}

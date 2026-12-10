package com.github.enerccio.renpy

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.run.RenpyCommand
import com.github.enerccio.renpy.run.RenpyRunConfiguration
import com.github.enerccio.renpy.run.RenpyRunConfigurationType
import com.github.enerccio.renpy.run.RenpyRunState
import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs against a real, extracted Ren'Py SDK. Skipped unless RENPY_SDK_HOME points at one, e.g.
 * `RENPY_SDK_HOME=~/.renpy-sdks/renpy-8.6.2-sdk ./gradlew test`.
 */
class RenpySdkIntegrationTest : BasePlatformTestCase() {
    private val sdkHome: Path? = System.getenv("RENPY_SDK_HOME")?.let { Path.of(it) }
    private var sdk: RenpySdk? = null

    override fun setUp() {
        super.setUp()
        if (sdkHome != null) {
            VfsRootAccess.allowRootAccess(testRootDisposable, sdkHome.toRealPath().toString(), sdkHome.toString())
            sdk = RenpySdkRegistry.getInstance().add(sdkHome, managed = false)
        }
    }

    override fun tearDown() {
        try {
            sdk?.let {
                RenpyPythonSdkBridge.remove(it)
                RenpySdkRegistry.getInstance().remove(it.name)
            }
            RenpyProjectSettings.getInstance(project).sdkName = null
        } finally {
            super.tearDown()
        }
    }

    private fun configuration(command: RenpyCommand, base: Path): RenpyRunConfiguration {
        val settings = RunManager.getInstance(project)
            .createConfiguration("test", RenpyRunConfigurationType.getInstance().factory)
        return (settings.configuration as RenpyRunConfiguration).also {
            it.command = command
            it.gameBase = base.toString()
        }
    }

    fun testRegistryReadsVersion() {
        val sdk = sdk ?: return
        assertTrue(sdk.isValid)
        assertTrue(sdk.version, sdk.version.matches(Regex("""\d+\.\d+\.\d+""")))
        assertEquals("Ren'Py ${sdk.version}", sdk.name)
    }

    fun testConfigurationNeedsAnSdk() {
        val base = (sdkHome ?: return).resolve("the_question")
        RenpyProjectSettings.getInstance(project).sdkName = null
        assertThrows(RuntimeConfigurationError::class.java) { configuration(RenpyCommand.LINT, base).checkConfiguration() }
        RenpyProjectSettings.getInstance(project).sdkName = sdk!!.name
        configuration(RenpyCommand.LINT, base).checkConfiguration()
    }

    fun testLintTheQuestionThroughTheRunConfiguration() {
        val sdk = sdk ?: return
        // Lint a copy, so the SDK folder is not modified.
        val base = Files.createTempDirectory("the_question")
        sdk.home.resolve("the_question").toFile().copyRecursively(base.toFile(), overwrite = true)
        try {
            RenpyProjectSettings.getInstance(project).sdkName = sdk.name
            val config = configuration(RenpyCommand.LINT, base)
            val env = ExecutionEnvironmentBuilder.create(project, DefaultRunExecutor.getRunExecutorInstance(), config).build()
            val cmd = (config.getState(env.executor, env) as RenpyRunState).buildCommandLine()
            assertEquals(sdk.launcher.toString(), cmd.exePath)
            assertEquals(listOf(base.toString(), "lint"), cmd.parametersList.list)

            val output = CapturingProcessHandler(cmd).runProcess(180_000)
            assertFalse("lint timed out", output.isTimeout)
            assertEquals(output.stdout + output.stderr, 0, output.exitCode)
            assertTrue(output.stdout, output.stdout.contains("Statistics") || Files.exists(base.resolve("lint.txt")))
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    fun testWarpIsPassedToRun() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        val config = configuration(RenpyCommand.RUN, sdk.home.resolve("the_question")).also { it.warp = "game/script.rpy:10" }
        config.checkConfiguration()
        val env = ExecutionEnvironmentBuilder.create(project, DefaultRunExecutor.getRunExecutorInstance(), config).build()
        val cmd = (config.getState(env.executor, env) as RenpyRunState).buildCommandLine()
        assertEquals(listOf(sdk.home.resolve("the_question").toString(), "run", "--warp", "game/script.rpy:10"), cmd.parametersList.list)
    }

    fun testDistributeRunsTheLauncherCommand() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        val base = sdk.home.resolve("the_question")
        val config = configuration(RenpyCommand.DISTRIBUTE, base).also {
            it.packages = "pc, mac"
            it.destination = "/tmp/out"
        }
        config.checkConfiguration()
        val env = ExecutionEnvironmentBuilder.create(project, DefaultRunExecutor.getRunExecutorInstance(), config).build()
        val cmd = (config.getState(env.executor, env) as RenpyRunState).buildCommandLine()
        assertEquals(
            listOf(sdk.home.resolve("launcher").toString(), "distribute", base.toString(), "--package", "pc", "--package", "mac", "--destination", "/tmp/out"),
            cmd.parametersList.list,
        )
    }

    /**
     * Ren'Py's own `translate` command, run on a copy of The Question, writes a block for every
     * dialogue line, under exactly the identifiers the plugin computes for them.
     */
    fun testGeneratedTranslationsUseTheComputedIdentifiers() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        val copy = java.nio.file.Files.createTempDirectory("renpy-tl")
        try {
            val source = sdk.home.resolve("the_question/game").toFile()
            val game = copy.resolve("game").toFile()
            source.listFiles()!!.filter { it.extension == "rpy" || it.name == "gui" || it.name == "images" }
                .forEach { it.copyRecursively(java.io.File(game, it.name)) }
            val base = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(copy)!!
            val cmd = com.github.enerccio.renpy.translation.RenpyTranslationGenerator.commandLine(
                project, base, com.github.enerccio.renpy.translation.RenpyTranslateOptions("testlang"),
            )!!
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            assertEquals(output.stderr + output.stdout, 0, output.exitCode)
            val generated = java.io.File(game, "tl/testlang/script.rpy").readText()
            val translated = Regex("""(?m)^translate testlang (\w+):""").findAll(generated).map { it.groupValues[1] }.toSet() - "strings"
            val script = myFixture.configureByText("script.rpy", java.io.File(game, "script.rpy").readText())
            val ids = com.github.enerccio.renpy.translation.RenpyTranslationIds.ids(script).values.toSet()
            assertTrue("${ids.size} ids", ids.size > 50)
            assertEquals(translated, ids)
        } finally {
            copy.toFile().deleteRecursively()
        }
    }

    /**
     * The plugin's dialogue statistics of The Question, with its twelve translations, are the
     * ones Ren'Py's own `lint --by-character` reports.
     */
    fun testDialogueStatisticsMatchLint() {
        val sdk = sdk ?: return
        val copy = java.nio.file.Files.createTempDirectory("renpy-lint")
        try {
            java.io.File(sdk.home.toFile(), "the_question/game").copyRecursively(copy.resolve("game").toFile())
            copy.toFile().walk().filter { it.extension == "rpyc" }.forEach { it.delete() }
            val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), copy.toString(), "lint", "--by-character")
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            // lint wraps its lines; join them back.
            val text = (output.stdout + output.stderr).replace(Regex("\\n\\s*(?=[a-z0-9,])"), " ").replace(Regex(" +"), " ")
            fun num(s: String) = s.replace(",", "").toInt()
            val expected = mutableMapOf<String, Triple<Int, Int, Int>>()
            Regex("""The (game|\w+ translation) contains ([\d,]+) dialogue blocks, containing ([\d,]+) words and ([\d,]+) characters""").findAll(text).forEach {
                expected[it.groupValues[1].removeSuffix(" translation")] = Triple(num(it.groupValues[2]), num(it.groupValues[3]), num(it.groupValues[4]))
            }
            Regex("""\* (\w+) has ([\d,]+) blocks? of dialogue, containing ([\d,]+) words and ([\d,]+) characters""").findAll(text).forEach {
                expected["speaker " + it.groupValues[1]] = Triple(num(it.groupValues[2]), num(it.groupValues[3]), num(it.groupValues[4]))
            }
            assertTrue(text.takeLast(3000), expected.size > 10)

            copy.resolve("game").toFile().walk().filter { it.extension == "rpy" }.forEach {
                myFixture.addFileToProject(copy.relativize(it.toPath()).toString(), it.readText())
            }
            val stats = com.github.enerccio.renpy.stats.RenpyDialogueStats.compute(project)
            val actual = mutableMapOf<String, Triple<Int, Int, Int>>()
            actual["game"] = stats.total.let { Triple(it.blocks, it.words, it.characters) }
            stats.languages.forEach { actual[it.language] = Triple(it.count.blocks, it.count.words, it.count.characters) }
            stats.speakers.forEach { actual["speaker " + it.who] = Triple(it.count.blocks, it.count.words, it.count.characters) }
            assertEquals(expected.toSortedMap().toString(), actual.toSortedMap().toString())
            assertEquals(2, stats.menus)
            assertTrue(stats.languages.all { it.translatedLines == 70 && it.unusedBlocks == 0 })
        } finally {
            copy.toFile().deleteRecursively()
        }
    }

    // RenpyPythonSdkBridge is not covered here: in unit tests PyCharm cannot locate its Python
    // helpers ("python-ce/lib/modules should be lib directory"), so no interpreter can be
    // introspected. It is checked in a sandbox IDE (./gradlew runIde) instead.
}

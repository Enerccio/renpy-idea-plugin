package com.github.enerccio.renpy

import com.github.enerccio.renpy.editor.RenpyIndentation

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
import kotlin.io.path.invariantSeparatorsPathString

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
            val ids = com.github.enerccio.renpy.translation.RenpyTranslationIds.ids(script).values.flatten().toSet()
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
                myFixture.addFileToProject(copy.relativize(it.toPath()).invariantSeparatorsPathString, it.readText())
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

    /** Runs lint on a copy of [games] (SDK folders' `game`, by name) plus [extra] files; returns its output. */
    private fun lintCopy(sdk: com.github.enerccio.renpy.sdk.RenpySdk, game: String, extra: Map<String, String>, body: (Path, String) -> Unit) {
        val copy = java.nio.file.Files.createTempDirectory("renpy-lint")
        try {
            java.io.File(sdk.home.toFile(), "$game/game").copyRecursively(copy.resolve("game").toFile())
            copy.toFile().walk().filter { it.extension == "rpyc" }.forEach { it.delete() }
            extra.forEach { (path, text) -> copy.resolve(path).toFile().writeText(text) }
            // Without --all-problems lint lists only four unreachable lines a file.
            val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), copy.toString(), "lint", "--all-problems")
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            body(copy, output.stdout + output.stderr)
        } finally {
            copy.toFile().deleteRecursively()
        }
    }

    /** Lint's "Unreachable Statements" section: file → lines. */
    private fun lintUnreachable(output: String): Map<String, Set<Int>> {
        val section = output.substringAfter("Unreachable Statements:", "").substringBefore("Statistics:")
        val result = mutableMapOf<String, MutableSet<Int>>()
        var file: String? = null
        for (line in section.lines()) {
            Regex("""^(\S.*):\s*$""").find(line)?.let { file = it.groupValues[1] }
            Regex("""\* line\s+(\d+)""").find(line)?.let { result.getOrPut(file!!) { mutableSetOf() } += it.groupValues[1].toInt() }
        }
        return result
    }

    /** The inspection's reports in [path]: start line and line range of each unreachable statement. */
    private fun ourUnreachable(path: String): List<IntRange> {
        val file = myFixture.findFileInTempDir(path)!!.let { psiManager.findFile(it)!! }
        val doc = file.viewProvider.document!!
        val found = com.github.enerccio.renpy.inspection.RenpyUnreachableStatementInspection()
            .checkFile(file, com.intellij.codeInspection.InspectionManager.getInstance(project), false).orEmpty()
        return found.map { val r = it.psiElement.textRange; (doc.getLineNumber(r.startOffset) + 1)..(doc.getLineNumber(r.endOffset - 1) + 1) }
    }

    private fun assertSameUnreachable(lint: Set<Int>, ours: List<IntRange>, where: String) {
        // Every statement lint finds is in one we report, and each we report starts where lint finds one.
        val missed = lint.filter { l -> ours.none { l in it } }
        val extra = ours.filter { it.first !in lint }
        assertTrue("$where: lint=${lint.sorted()} ours=$ours missed=$missed extra=$extra", missed.isEmpty() && extra.isEmpty())
    }

    fun testUnreachableStatementsMatchLint() {
        val sdk = sdk ?: return
        val cases = javaClass.getResource("/flowcases.rpy")!!.readText()
        lintCopy(sdk, "the_question", mapOf("game/flowcases.rpy" to cases)) { _, output ->
            assertFalse(output, output.contains("File \"game/flowcases.rpy\""))
            val lint = lintUnreachable(output)
            assertEquals(output.takeLast(2000), setOf("game/flowcases.rpy"), lint.keys)
            myFixture.addFileToProject("game/flowcases.rpy", cases)
            assertSameUnreachable(lint.getValue("game/flowcases.rpy"), ourUnreachable("game/flowcases.rpy"), "flowcases")
        }
    }

    fun testUnreachableStatementsOfTheTutorialMatchLint() {
        val sdk = sdk ?: return
        lintCopy(sdk, "tutorial", emptyMap()) { copy, output ->
            val lint = lintUnreachable(output)
            val files = copy.resolve("game").toFile().walk().filter { it.extension == "rpy" && !it.invariantSeparatorsPath.contains("/tl/") }.toList()
            files.forEach { myFixture.addFileToProject(copy.relativize(it.toPath()).invariantSeparatorsPathString, it.readText()) }
            var checked = 0
            for (f in files) {
                val path = copy.relativize(f.toPath()).invariantSeparatorsPathString
                // The tutorial's own `example` statement says what it reaches (lint's answer for it even
                // changes from run to run); the inspection leaves it alone.
                val lines = f.readLines()
                val judged = lint[path].orEmpty().filterTo(HashSet()) { !lines[it - 1].removePrefix("\uFEFF").trimStart().startsWith("example") }
                assertSameUnreachable(judged, ourUnreachable(path), path)
                checked++
            }
            println("tutorial: $checked files, lint unreachable: $lint")
        }
    }

    fun testTextTagsMatchRenpy() {
        val sdk = sdk ?: return
        val samples = listOf(
            "{b}x{/b}", "{/}", "{a{b}x", "{b}x", "{b}{i}x{/b}{/i}", "{wiggle}x", "{w=.5}x", "{p}x", "{nw}", "{fast}x", "{#x}y",
            "{size=+10}x{/size}", "{b}x{/b}{/b}", "{", "{b", "{}x{/}", "{{b}}", "a}b", "{=style}x{/=style}", "{color=#f00}r{/color}",
            "{a=https://x.y}link{/a}", "{b}{i}x", "{image=heart.png}", "{ b}x{/ b}", "{art:x=1}y{/art}", "{alt}x{/alt}{noalt}y{/noalt}",
            "{rt}x{/rt}{rb}y{/rb}", "{k=1}x{/k}", "{cps=20}x{/cps}", "{space=10}{vspace=5}", "{done}x", "{u}x{/u}{s}y{/s}{plain}z{/plain}",
            "{outlinecolor=#000}x{/outlinecolor}", "{font=a.ttf}x{/font}", "{shader=wave}x{/shader}", "it's {b}x", "{i}\"q\"",
        )
        val script = java.nio.file.Files.createTempFile("tags", ".py")
        val input = java.nio.file.Files.createTempFile("tags", ".json")
        try {
            input.toFile().writeText(com.google.gson.Gson().toJson(samples))
            script.toFile().writeText(
                "import sys, json\nsys.path.insert(0, '.')\nimport renpy\nrenpy.import_all()\n" +
                    "from renpy.text.extras import check_text_tags as c\n" +
                    "print(json.dumps([[c(s), c(s, True)] for s in json.load(open(sys.argv[1], encoding='utf-8'))]))\n",
            )
            val python = sdk.launcher.parent.resolve("python").toString()
            val cmd = com.intellij.execution.configurations.GeneralCommandLine(python, script.toString(), input.toString()).withWorkDirectory(sdk.home.toFile())
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 120_000)
            val expected = com.google.gson.Gson().fromJson(output.stdout.lines().last { it.startsWith("[") }, Array<Array<String?>>::class.java)
            val known = com.github.enerccio.renpy.completion.RenpyVocabularyService.getInstance().forProject(project).text_tags + ("" to true)
            samples.forEachIndexed { i, s ->
                assertEquals(s, expected[i][0], com.github.enerccio.renpy.inspection.RenpyTextTags.check(s, known))
                assertEquals(s, expected[i][1], com.github.enerccio.renpy.inspection.RenpyTextTags.check(s, known, checkUnclosed = true))
            }
        } finally {
            java.nio.file.Files.deleteIfExists(script)
            java.nio.file.Files.deleteIfExists(input)
        }
    }

    fun testLintOutputIsShownByLine() {
        val sdk = sdk ?: return
        val planted = "\nlabel lintcheck:\n    show sylvie purple\n    \"Unknown {wiggle}tag.\"\n    jump nowhere_at_all\n"
        lintCopy(sdk, "the_question", emptyMap()) { copy, _ ->
            copy.resolve("game/planted.rpy").toFile().writeText(planted)
            val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), copy.toString(), "lint")
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            val base = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(copy)!!
            com.intellij.openapi.vfs.VfsUtil.markDirtyAndRefresh(false, true, true, base)
            val found = com.github.enerccio.renpy.inspection.RenpyLintService.parse(output.stdout + output.stderr, base)
            val planted = found.entries.single { it.key.endsWith("game/planted.rpy") }.value
            // The image is lint's alone; the text tag and the label are the plugin's own checks.
            assertEquals(listOf(com.github.enerccio.renpy.inspection.RenpyLintProblem(3, "'sylvie purple' is not an image.", false)), planted)

            copy.resolve("game/planted.rpy").toFile().writeText("label broken:\n    show sylvie at:\n")
            val broken = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            com.intellij.openapi.vfs.VfsUtil.markDirtyAndRefresh(false, true, true, base)
            val errors = com.github.enerccio.renpy.inspection.RenpyLintService.parse(broken.stdout + broken.stderr, base)
            assertEquals(listOf(com.github.enerccio.renpy.inspection.RenpyLintProblem(2, "expected 'simple_expression' not found.", true)),
                errors.entries.single { it.key.endsWith("game/planted.rpy") }.value)
        }
    }

    /**
     * Normalizing indentation does not change how Ren'Py reads a game: re-indented to three spaces a
     * block, the sample games give the same `translate` output (every dialogue line and string,
     * with the same lines) and, for The Question, the same lint report.
     */
    fun testNormalizedIndentationReadsTheSame() {
        val sdk = sdk ?: return
        for (game in listOf("the_question", "tutorial")) {
            val original = java.nio.file.Files.createTempDirectory("renpy-indent-a")
            val reindented = java.nio.file.Files.createTempDirectory("renpy-indent-b")
            try {
                for (copy in listOf(original, reindented)) {
                    java.io.File(sdk.home.toFile(), "$game/game").copyRecursively(copy.resolve("game").toFile())
                    copy.toFile().walk().filter { it.extension == "rpyc" || it.extension == "rpymc" }.forEach { it.delete() }
                    copy.resolve("game/tl").toFile().deleteRecursively()
                }
                var changed = 0
                reindented.resolve("game").toFile().walk().filter { it.isFile && (it.extension == "rpy" || it.extension == "rpym") }.forEach { f ->
                    val text = f.readText()
                    val three = RenpyIndentation.normalize(text, 3)
                    assertTrue("${f.name}: ${(three as? RenpyIndentation.Result.Problem)?.message}", three is RenpyIndentation.Result.Normalized)
                    val threeText = (three as RenpyIndentation.Result.Normalized).text
                    // Normalizing twice changes nothing more.
                    val four = (RenpyIndentation.normalize(text) as RenpyIndentation.Result.Normalized).text
                    assertEquals(f.name, four, (RenpyIndentation.normalize(four) as RenpyIndentation.Result.Normalized).text)
                    if (threeText != text) changed++
                    f.writeText(threeText)
                }
                assertTrue("$game: $changed files re-indented", changed > 3)
                fun run(base: Path, vararg args: String): String {
                    val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), base.toString(), *args)
                    val out = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
                    return (out.stdout + out.stderr).lines().filterNot { it.contains("generated at") || it.contains(base.toString()) }.joinToString("\n")
                }
                fun translations(base: Path) = base.resolve("game/tl/zzcheck").toFile().walk().filter { it.isFile }
                    .sortedBy { it.name }.joinToString("\n") { it.name + "\n" + it.readText().lines().filterNot { l -> l.startsWith("# TODO") }.joinToString("\n") }
                run(original, "translate", "zzcheck")
                run(reindented, "translate", "zzcheck")
                val expected = translations(original)
                assertTrue(expected.length > 1000)
                assertEquals(game, expected, translations(reindented))
                if (game == "the_question") assertEquals(run(original, "lint"), run(reindented, "lint"))
            } finally {
                original.toFile().deleteRecursively()
                reindented.toFile().deleteRecursively()
            }
        }
    }

    /** The `audio.` names the assets view shows are the ones Ren'Py's own scan of game/audio makes. */
    fun testAudioNamesMatchRenpy() {
        val sdk = sdk ?: return
        val base = java.nio.file.Files.createTempDirectory("renpy-audio")
        try {
            val game = base.resolve("game")
            val files = listOf("audio/Theme.ogg", "audio/sfx/click.WAV", "audio/x/theme.opus", "audio/my song.mp3", "audio/zz.flac", "music/other.ogg", "audio/notes.txt")
            for (f in files) {
                java.nio.file.Files.createDirectories(game.resolve(f).parent)
                java.nio.file.Files.writeString(game.resolve(f), "x")
            }
            // After _scan_audio_directory (init 1900): write what audio holds that came from files.
            java.nio.file.Files.writeString(
                game.resolve("script.rpy"),
                "init 1999 python:\n    import io\n    with io.open(config.basedir + '/names.txt', 'w', encoding='utf-8') as _f:\n" +
                    "        for _k in sorted(audio.__dict__):\n            _v = audio.__dict__[_k]\n" +
                    "            if isinstance(_v, str) and '/' in _v:\n                _f.write(_k + '=' + _v + '\\n')\n" +
                    "label start:\n    return\n",
            )
            val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), base.toString(), "lint")
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            val names = base.resolve("names.txt").toFile()
            assertTrue(output.stdout + output.stderr, names.isFile)
            val expected = names.readLines().filter { it.isNotBlank() }.sorted()

            for (f in files) myFixture.addFileToProject("game/$f", "x")
            myFixture.addFileToProject("game/script.rpy", "label start:\n    return\n")
            val ours = com.github.enerccio.renpy.assets.RenpyAssets.audio(project).filter { it.audioName != null }.map { "${it.audioName}=${it.path}" }.sorted()
            assertEquals(expected, ours)
            assertTrue(expected.size >= 4)
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    /** With an SDK, `renpy.show("x")` naming no image is reported; `renpy.hide` only asks about a tag. */
    fun testUndefinedImageStrings() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        // The Python registration of the inspection, as the IDE runs it on Python code.
        val ep = com.intellij.codeInspection.LocalInspectionEP.LOCAL_INSPECTION.extensionList.single { it.shortName == "RenpyUndefinedLabelStringPython" }
        com.intellij.testFramework.enableInspectionTool(project, com.intellij.codeInspection.ex.LocalInspectionToolWrapper(ep), testRootDisposable)
        myFixture.addFileToProject("game/script.rpy", "image bg room = \"room.png\"\nlabel start:\n    return\n")
        val module = myFixture.addFileToProject(
            "game/scenes.py",
            "import renpy\ndef scene():\n    renpy.show(\"nobody here\")\n    renpy.show(\"bg room\")\n    renpy.hide(\"anything\")\n",
        )
        myFixture.configureFromExistingVirtualFile(module.virtualFile)
        val problems = myFixture.doHighlighting().mapNotNull { it.description }.filter { "is not defined" in it }
        assertEquals(listOf("Image 'nobody here' is not defined"), problems)
    }

    /** A lint report the plugin's own inspection already shows on that line is not shown again. */
    fun testLintDoesNotRepeatThePluginsReports() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        myFixture.enableInspections(com.github.enerccio.renpy.inspection.RenpyUndefinedReferenceInspection())
        val file = myFixture.configureByText(
            "script.rpy",
            "image known = \"known.png\"\nlabel x:\n    show sylvie purple\n    show known\n    scene black with fade2\n",
        )
        val document = myFixture.editor.document
        fun line(n: Int) = com.intellij.openapi.util.TextRange(document.getLineStartOffset(n - 1), document.getLineEndOffset(n - 1))
        val shown = com.github.enerccio.renpy.inspection.RenpyLintAnnotator.Companion::shownByPlugin
        assertTrue(shown(file, line(3), "'sylvie purple' is not an image."))
        assertTrue(shown(file, line(5), "Could not evaluate 'fade2', in a with statement."))
        // Lint alone knows these: the plugin has nothing on the line, or says something else.
        assertFalse(shown(file, line(4), "'known' is not an image."))
        assertFalse(shown(file, line(3), "Uses layer 'x', which is not defined."))
    }

    /** Ren'Py's own list of a game's strings (`translate` into a new language) against the plugin's. */
    private fun assertStringsMatchRenpy(sdk: com.github.enerccio.renpy.sdk.RenpySdk, game: String) {
        val copy = java.nio.file.Files.createTempDirectory("renpy-strings")
        try {
            java.io.File(sdk.home.toFile(), "$game/game").copyRecursively(copy.resolve("game").toFile())
            copy.toFile().walk().filter { it.extension == "rpyc" }.forEach { it.delete() }
            val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), copy.toString(), "translate", "zzcheck")
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            val generated = copy.resolve("game/tl/zzcheck").toFile()
            assertTrue(output.stdout + output.stderr, generated.isDirectory)
            val expected = generated.walk().filter { it.isFile && it.extension == "rpy" }
                .flatMap { com.github.enerccio.renpy.translation.RenpyStrings.translations(it.readText()).map { t -> t.text } }.toSet()

            val ours = ourStrings(sdk, copy)
            val missing = expected - ours
            val extra = ours - expected
            assertTrue("$game: ${expected.size} strings; missing=${missing.take(20)} extra=${extra.take(20)}", missing.isEmpty() && extra.isEmpty())
            println("$game strings: ${expected.size}")
        } finally {
            copy.toFile().deleteRecursively()
        }
    }

    /** The strings the plugin finds in the game at [base] and in renpy/common, as `translate` would write them. */
    private fun ourStrings(sdk: com.github.enerccio.renpy.sdk.RenpySdk, base: Path): Set<String> {
        val factory = com.intellij.psi.PsiFileFactory.getInstance(project)
        fun scan(f: java.io.File) = com.github.enerccio.renpy.translation.RenpyStrings.scan(
            factory.createFileFromText(f.name, com.github.enerccio.renpy.lang.RenpyLanguage, f.readText().removePrefix("\uFEFF")),
        ).map { it.text }
        val gameFiles = base.resolve("game").toFile().walk()
            .filter { it.isFile && (it.extension == "rpy" || it.extension == "rpym") && !it.invariantSeparatorsPath.contains("/tl/") }
        // renpy/common, but not what scanstrings ranks above priority 299 (developer, console, obsolete).
        val common = sdk.home.resolve("renpy/common").toFile()
        val commonFiles = common.walk().filter { f ->
            val rel = f.relativeTo(common).invariantSeparatorsPath
            f.isFile && (f.extension == "rpy" || f.extension == "rpym") &&
                listOf("_compat/", "_layout/", "00layout.rpy", "00console.rpy", "_developer/").none { rel.startsWith(it) }
        }
        return (gameFiles + commonFiles).flatMap { scan(it) }.toSet()
    }

    /** Ren'Py's own count of a language's missing string translations against the plugin's. */
    fun testMissingStringTranslationsMatchRenpysCount() {
        val sdk = sdk ?: return
        val copy = java.nio.file.Files.createTempDirectory("renpy-count")
        try {
            java.io.File(sdk.home.toFile(), "the_question/game").copyRecursively(copy.resolve("game").toFile())
            copy.toFile().walk().filter { it.extension == "rpyc" }.forEach { it.delete() }
            val strings = ourStrings(sdk, copy)
            for (language in listOf("french", "czech", "japanese")) {
                val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), copy.toString(), "translate", language, "--count")
                val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
                val counted = Regex("""(\d+) missing string translations""").find(output.stdout)?.groupValues?.get(1)?.toInt()
                assertNotNull(output.stdout + output.stderr, counted)
                val translated = copy.resolve("game/tl/$language").toFile().walk().filter { it.isFile && it.extension == "rpy" }
                    .flatMap { com.github.enerccio.renpy.translation.RenpyStrings.translations(it.readText()) }
                    .filter { it.language == language }.mapTo(HashSet()) { it.text }
                assertEquals(language + ": " + (strings - translated).take(12).map { com.github.enerccio.renpy.translation.RenpyStringTranslations.shown(it) }, counted, (strings - translated).size)
            }
        } finally {
            copy.toFile().deleteRecursively()
        }
    }

    /** Monologue strings in every `rpy monologue` mode: Ren'Py's identifiers and lines for each paragraph. */
    fun testMonologueIdentifiersMatchRenpy() {
        val sdk = sdk ?: return
        val copy = java.nio.file.Files.createTempDirectory("renpy-monologue")
        try {
            val text = javaClass.getResource("/monologue/script.rpy")!!.readText()
            java.nio.file.Files.createDirectories(copy.resolve("game"))
            java.nio.file.Files.writeString(copy.resolve("game/script.rpy"), text)
            val cmd = com.intellij.execution.configurations.GeneralCommandLine(sdk.launcher.toString(), copy.toString(), "translate", "zz")
            val output = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd, 5 * 60 * 1000)
            val generated = copy.resolve("game/tl/zz/script.rpy").toFile()
            assertTrue(output.stdout + output.stderr, generated.isFile)
            val expected = Regex("""(?m)^# game/script\.rpy:(\d+)\r?\ntranslate zz (\w+):""").findAll(generated.readText())
                .map { "${it.groupValues[1]} ${it.groupValues[2]}" }.toList()

            val file = myFixture.configureByText("script.rpy", text)
            val document = myFixture.editor.document
            val ours = com.github.enerccio.renpy.translation.RenpyTranslationIds.ids(file).flatMap { (say, ids) ->
                    val line = document.getLineNumber(say.textRange.startOffset) + 1
                ids.map { id -> "${line + com.github.enerccio.renpy.translation.RenpyTranslationIds.lineOffset(file, id)} $id" }
            }
            assertTrue(expected.size > 20)
            assertEquals(expected, ours)
        } finally {
            copy.toFile().deleteRecursively()
        }
    }

    fun testTranslatableStringsOfTheQuestionMatchRenpy() {
        assertStringsMatchRenpy(sdk ?: return, "the_question")
    }

    fun testTranslatableStringsOfTheTutorialMatchRenpy() {
        assertStringsMatchRenpy(sdk ?: return, "tutorial")
    }

    // RenpyPythonSdkBridge is not covered here: in unit tests PyCharm cannot locate its Python
    // helpers ("python-ce/lib/modules should be lib directory"), so no interpreter can be
    // introspected. It is checked in a sandbox IDE (./gradlew runIde) instead.
}

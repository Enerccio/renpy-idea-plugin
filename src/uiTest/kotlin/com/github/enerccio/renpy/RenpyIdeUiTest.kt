package com.github.enerccio.renpy

import com.intellij.remoterobot.RemoteRobot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * Drives a real sandbox PyCharm (`./gradlew runIdeForUiTests -PopenProject=<game>`) through the
 * Robot Server. Steps run as scripts inside the IDE and call the plugin's real settings page,
 * run manager and actions; no OS-level mouse or keyboard input (and so no macOS permissions)
 * is needed.
 *
 * Run: `./gradlew uiTest -PopenProject=<same game folder> -PrenpySdkHome=<Ren'Py SDK>`.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RenpyIdeUiTest {

    companion object {
        private val robotUrl = System.getProperty("robot.url", "http://127.0.0.1:8082")
        private val projectDir: Path? = System.getProperty("ui.project")?.let { Path.of(it) }
        private val sdkHome: Path? = System.getProperty("ui.sdkHome")?.let { Path.of(it) }
        private lateinit var robot: RemoteRobot

        private const val PLUGIN_ID = "com.github.enerccio.renpy"
        private const val WARP_LINE = 110 // `m "It's a kind of videogame..."` in The Question's script.rpy

        /** Helpers available to every script: our plugin's classes and the open project. */
        private val PRELUDE = """
            var pid = com.intellij.openapi.extensions.PluginId.getId("$PLUGIN_ID");
            var cl = com.intellij.ide.plugins.PluginManagerCore.getPlugin(pid).getPluginClassLoader();
            function K(name) { return java.lang.Class.forName(name, true, cl); }
            var app = com.intellij.openapi.application.ApplicationManager.getApplication();
            var project = com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects()[0];
            function running() {
                var all = com.intellij.execution.ExecutionManager.getInstance(project).getRunningProcesses();
                var out = [];
                for (var i = 0; i < all.length; i++) if (!all[i].isProcessTerminated()) out.push(all[i]);
                return out;
            }
        """.trimIndent()

        fun js(body: String, edt: Boolean = false): String =
            robot.callJs<String>(PRELUDE + "\n" + body, edt)

        /** Polls [check] until it returns non-null or [timeoutMs] passes. */
        fun <T> waitFor(what: String, timeoutMs: Long = 120_000, check: () -> T?): T {
            val end = System.currentTimeMillis() + timeoutMs
            var last: Throwable? = null
            while (System.currentTimeMillis() < end) {
                try {
                    check()?.let { return it }
                } catch (t: Throwable) {
                    last = t
                }
                Thread.sleep(1000)
            }
            throw AssertionError("Timed out waiting for: $what", last)
        }

        @BeforeClass
        @JvmStatic
        fun connect() {
            assumeTrue("set -PopenProject and -PrenpySdkHome", projectDir != null && sdkHome != null)
            waitFor("robot server at $robotUrl", 180_000) {
                (URI(robotUrl).toURL().openConnection() as HttpURLConnection).run {
                    connectTimeout = 1000
                    responseCode.takeIf { it in 200..499 }
                }
            }
            robot = RemoteRobot(robotUrl)
            waitFor("project open and indexed", 300_000) {
                js(
                    """
                    var ps = com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects();
                    (ps.length > 0 && ps[0].isInitialized() && !com.intellij.openapi.project.DumbService.isDumb(ps[0])) ? "ready" : "";
                    """.trimIndent(),
                ).takeIf { it == "ready" }
            }
        }

        fun gameProcesses(): List<String> {
            val p = ProcessBuilder("pgrep", "-fl", "${projectDir} run").redirectErrorStream(true).start()
            return p.inputStream.bufferedReader().readLines().filter { it.isNotBlank() }
        }
    }

    @Test
    fun t1_settingsPageSelectsSdkAndBundledPython() {
        // Register the SDK, then use the real settings page: pick the SDK in its combo box and Apply.
        val result = js(
            """
            var registry = app.getService(K("com.github.enerccio.renpy.sdk.RenpySdkRegistry"));
            var sdk = registry.add(new java.io.File("${sdkHome}").toPath(), false);
            // Start from "no SDK selected", so the run is repeatable against the same IDE.
            project.getService(K("com.github.enerccio.renpy.project.RenpyProjectSettings")).setSdkName(null);
            var configurable = K("com.github.enerccio.renpy.settings.RenpyConfigurable")
                .getConstructor(com.intellij.openapi.project.Project).newInstance(project);
            var panel = configurable.createComponent();
            configurable.reset();
            var combos = com.intellij.util.ui.UIUtil.findComponentsOfType(panel, javax.swing.JComboBox);
            var picked = null;
            for (var i = 0; i < combos.size(); i++) {
                var c = combos.get(i);
                for (var j = 0; j < c.getItemCount(); j++) if (String(c.getItemAt(j)) == String(sdk.getName())) { c.setSelectedIndex(j); picked = c; }
            }
            var modified = configurable.isModified();
            configurable.apply();
            configurable.disposeUIResources();
            var settings = project.getService(K("com.github.enerccio.renpy.project.RenpyProjectSettings"));
            "picked=" + (picked != null) + ";modified=" + modified + ";sdkName=" + settings.getSdkName();
            """.trimIndent(),
            edt = true,
        )
        println("settings page: $result")
        assertTrue(result, result.contains("picked=true"))
        assertTrue(result, result.contains("modified=true"))
        assertTrue(result, result.contains("sdkName=Ren'Py 8.6.2"))

        // The project interpreter becomes the SDK's bundled Python.
        val interpreter = waitFor("project interpreter set", 120_000) {
            js(
                """
                var s = com.intellij.openapi.roots.ProjectRootManager.getInstance(project).getProjectSdk();
                s == null ? "" : (s.getName() + "|" + s.getHomePath() + "|" + s.getVersionString());
                """.trimIndent(),
            ).takeIf { it.contains("bundled Python") && it.contains("3.12") }
        }
        println("interpreter: $interpreter")
        assertTrue(interpreter, interpreter.startsWith("Ren'Py 8.6.2 (bundled Python)|"))
        assertTrue(interpreter, interpreter.contains("/lib/py3-"))
    }

    @Test
    fun t2_importRenpyResolves() {
        val probe = projectDir!!.resolve("ui_probe.py")
        Files.writeString(probe, "import renpy\nimport renpy.ast\n")
        try {
            val resolved = waitFor("`import renpy` resolves", 240_000) {
                js(
                    """
                    var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${probe}");
                    var out = "";
                    if (vf != null && !com.intellij.openapi.project.DumbService.isDumb(project)) {
                        var psi = com.intellij.openapi.application.ReadAction.compute(function () {
                            return com.intellij.psi.PsiManager.getInstance(project).findFile(vf);
                        });
                        out = com.intellij.openapi.application.ReadAction.compute(function () {
                            var ref = psi.findReferenceAt(8);
                            var target = ref == null ? null : ref.resolve();
                            return target == null ? "" : String(target.getContainingFile().getVirtualFile().getPath());
                        });
                    }
                    out;
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
            println("import renpy resolves to: $resolved")
            assertEquals(sdkHome!!.resolve("renpy/__init__.py").toRealPath().toString(), Path.of(resolved).toRealPath().toString())
        } finally {
            Files.deleteIfExists(probe)
        }
    }

    @Test
    fun t3_runAndStopTheGame() {
        js(
            """
            var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.run.RenpyRunConfigurationType"));
            var rm = com.intellij.execution.RunManager.getInstance(project);
            var settings = rm.createConfiguration("UI test: run", type.getFactory());
            settings.getConfiguration().setCommand(K("com.github.enerccio.renpy.run.RenpyCommand").getField("RUN").get(null));
            rm.addConfiguration(settings);
            rm.setSelectedConfiguration(settings);
            com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultRunExecutor.getRunExecutorInstance());
            "ok";
            """.trimIndent(),
            edt = true,
        )
        val cmd = waitFor("game process started", 60_000) {
            js("""var r = running(); r.length > 0 ? String(r[0].getCommandLine()) : "";""").takeIf { it.isNotEmpty() }
        }
        println("run command: $cmd")
        assertTrue(cmd, cmd.contains("/lib/py3-") && cmd.endsWith(" run"))
        Thread.sleep(8000)
        assertTrue("game should still be running", gameProcesses().isNotEmpty())
        assertFalse("no traceback.txt", Files.exists(projectDir!!.resolve("traceback.txt")))

        stopAll()
    }

    @Test
    fun t4_warpHere() {
        val result = js(
            """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir}/game/script.rpy");
            var editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openTextEditor(
                new com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vf, ${WARP_LINE - 1}, 4), true);
            var action = com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("Renpy.WarpHere");
            var ctx = com.intellij.ide.DataManager.getInstance().getDataContext(editor.getContentComponent());
            com.intellij.openapi.actionSystem.ex.ActionUtil.invokeAction(action, ctx, "EditorPopup", null, null);
            String(editor.getDocument().getText().split("\n")[${WARP_LINE - 1}]);
            """.trimIndent(),
            edt = true,
        )
        println("warping to line $WARP_LINE: $result")
        val cmd = waitFor("warped game started", 60_000) {
            js("""var r = running(); r.length > 0 ? String(r[0].getCommandLine()) : "";""").takeIf { it.isNotEmpty() }
        }
        println("warp command: $cmd")
        assertTrue(cmd, cmd.endsWith(" run --warp game/script.rpy:$WARP_LINE"))
        val selected = js("""String(com.intellij.execution.RunManager.getInstance(project).getSelectedConfiguration().getName());""")
        assertEquals("Warp to game/script.rpy:$WARP_LINE", selected)
        Thread.sleep(8000)
        assertTrue("warped game should still be running", gameProcesses().isNotEmpty())
        assertFalse("no traceback.txt", Files.exists(projectDir!!.resolve("traceback.txt")))

        stopAll()
    }

    /** Presses Stop on everything (destroyProcess, as the Stop button does) and checks the game is gone. */
    private fun stopAll() {
        js("""var r = running(); for (var i = 0; i < r.length; i++) r[i].destroyProcess(); "ok";""", edt = true)
        waitFor("game process gone", 20_000) { gameProcesses().isEmpty().takeIf { it } }
        assertEquals("0", js("""String(running().length);"""))
    }
}

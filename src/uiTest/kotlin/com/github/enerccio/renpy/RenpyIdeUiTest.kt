package com.github.enerccio.renpy

import com.intellij.remoterobot.RemoteRobot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

        /** A path as it can be pasted into the robot's JavaScript: forward slashes, which Java and the IDE take on Windows too. */
        fun Any?.js(): String = toString().replace('\\', '/')

        private const val PLUGIN_ID = "com.github.enerccio.renpy"
        private const val SERVER_PORT = 5677
        private const val GUI_INIT_LINE = 12 // `gui.init(1280, 720)` in an `init python` block of gui.rpy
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
            // The project model is reloaded from the project files a few seconds after opening;
            // settings changed before that are lost, so wait for it before any test changes them.
            waitFor("project files loaded", 300_000) {
                js(
                    """
                    var ps = com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects();
                    if (ps.length > 0 && java.lang.System.getProperty("renpy.ui.jpsLoaded") == null) {
                        java.lang.System.setProperty("renpy.ui.jpsLoaded", "pending");
                        com.intellij.workspaceModel.ide.JpsProjectLoadingManager.Companion.getInstance(ps[0]).jpsProjectLoaded(
                            new java.lang.Runnable({ run: function () { java.lang.System.setProperty("renpy.ui.jpsLoaded", "yes"); } }));
                    }
                    String(java.lang.System.getProperty("renpy.ui.jpsLoaded"));
                    """.trimIndent(),
                ).takeIf { it == "yes" }
            }
            waitFor("project open and indexed", 300_000) {
                js(
                    """
                    var ps = com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects();
                    // Startup activities done: by then PyCharm has loaded its saved SDK table, which
                    // would otherwise replace an SDK added before it.
                    (ps.length > 0 && ps[0].isInitialized() && !com.intellij.openapi.project.DumbService.isDumb(ps[0])
                        && com.intellij.ide.startup.StartupManagerEx.getInstanceEx(ps[0]).postStartupActivityPassed()) ? "ready" : "";
                    """.trimIndent(),
                ).takeIf { it == "ready" }
            }
        }

        private val isWindows = System.getProperty("os.name").startsWith("Windows")

        /**
         * Running games of the test project. On macOS and Linux their command lines name the project
         * folder and `run`; Windows does not give other processes' arguments to Java, so there it is
         * any running `renpy.exe` of the test SDK (only the tests start games there).
         */
        fun gameProcesses(): List<String> {
            if (!isWindows) {
                val p = ProcessBuilder("pgrep", "-fl", "${projectDir} run").redirectErrorStream(true).start()
                return p.inputStream.bufferedReader().readLines().filter { it.isNotBlank() }
            }
            val launcher = sdkHome!!.resolve("lib/py3-windows-x86_64/renpy.exe").toString()
            return ProcessHandle.allProcesses().filter { h -> h.info().command().map { it.equals(launcher, ignoreCase = true) }.orElse(false) }
                .map { "${it.pid()} $launcher" }.toList()
        }
    }

    @Test
    fun t1_settingsPageSelectsSdkAndBundledPython() {
        // Register the SDK, then use the real settings page: pick the SDK in its combo box and Apply.
        // Runs on the EDT the way the Settings dialog does (invokeAndWait with a non-modal state);
        // the robot's own EDT calls run in a context where model changes are not allowed.
        val result = js(
            """
            var holder = [""];
            app.invokeAndWait(new java.lang.Runnable({ run: function () {
            var registry = app.getService(K("com.github.enerccio.renpy.sdk.RenpySdkRegistry"));
            var sdk = registry.add(new java.io.File("${sdkHome.js()}").toPath(), false);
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
            holder[0] = "picked=" + (picked != null) + ";modified=" + modified + ";sdkName=" + settings.getSdkName();
            }}), com.intellij.openapi.application.ModalityState.nonModal());
            holder[0];
            """.trimIndent(),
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
                    var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${probe.js()}");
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
        // Only a crash of this run counts: a report an earlier run left is removed first.
        Files.deleteIfExists(projectDir!!.resolve("traceback.txt"))
        js(
            """
            var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.run.RenpyRunConfigurationType"));
            var rm = com.intellij.execution.RunManager.getInstance(project);
            var settings = rm.createConfiguration("UI test: run", type.getFactory());
            settings.getConfiguration().setCommand(K("com.github.enerccio.renpy.run.RenpyCommand").getField("RUN").get(null));
            rm.addConfiguration(settings);
            rm.setSelectedConfiguration(settings);
            // A configuration that fails its check opens its dialog and waits: fail here instead.
            var problem = null; app.runReadAction(new java.lang.Runnable({ run: function () { try { settings.getConfiguration().checkConfiguration(); } catch (e) { if (e.javaException instanceof com.intellij.execution.configurations.RuntimeConfigurationError) problem = String(e.javaException.getMessage()); } } }));
            if (problem != null) throw new Error("The run configuration is not valid: " + problem);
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
        Files.deleteIfExists(projectDir!!.resolve("traceback.txt"))
        val result = js(
            """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir.js()}/game/script.rpy");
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

    /**
     * With the SDK selected (t1), the SDK's renpy/common is indexed, and the game's whole script
     * passes both inspections: no undefined names and no duplicates. Also checks a few
     * resolutions into the game and into the SDK.
     */
    @Test
    fun t5_gameScriptResolvesWithoutProblems() {
        val result = waitFor("inspections over the game", 240_000) {
            js(
                """
                var out = "";
                if (!com.intellij.openapi.project.DumbService.isDumb(project)) {
                    // Inspections must run under a progress indicator.
                    out = com.intellij.openapi.progress.ProgressManager.getInstance().runProcess(new com.intellij.openapi.util.Computable({ compute: function () {
                      return com.intellij.openapi.application.ReadAction.compute(function () {
                        var base = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir.js()}/game");
                        var files = [];
                        com.intellij.openapi.vfs.VfsUtilCore.iterateChildrenRecursively(base, null, function (f) {
                            if (!f.isDirectory() && (f.getExtension() == "rpy")) files.push(f);
                            return true;
                        });
                        var refClass = K("com.github.enerccio.renpy.psi.RenpyReferenceElement");
                        var resolver = K("com.github.enerccio.renpy.resolve.RenpyResolver").getField("INSTANCE").get(null);
                        var tools = [K("com.github.enerccio.renpy.inspection.RenpyUndefinedReferenceInspection").newInstance(),
                                     K("com.github.enerccio.renpy.inspection.RenpyDuplicateDeclarationInspection").newInstance(),
                                     K("com.github.enerccio.renpy.resolve.RenpyUndefinedNameStringInspection").newInstance(),
                                     K("com.github.enerccio.renpy.inspection.RenpyUnreachableStatementInspection").newInstance(),
                                     K("com.github.enerccio.renpy.inspection.RenpyTextTagInspection").newInstance()];
                        var im = com.intellij.codeInspection.InspectionManager.getInstance(project);
                        var problems = [], refs = 0, samples = {}, nameStrings = 0, unresolvedStrings = [];
                        var nameStringClass = K("com.github.enerccio.renpy.resolve.RenpyNameString");
                        for (var i = 0; i < files.length; i++) {
                            var psi = com.intellij.psi.PsiManager.getInstance(project).findFile(files[i]);
                            var all = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(psi, refClass).toArray();
                            refs += all.length;
                            var ns = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(psi, nameStringClass).toArray();
                            for (var n = 0; n < ns.length; n++) {
                                nameStrings++;
                                var r = ns[n].getReference();
                                if (r == null || r.multiResolve(false).length == 0) unresolvedStrings.push(ns[n].getText());
                            }
                            for (var j = 0; j < all.length; j++) {
                                var key = all[j].getKind() + ":" + all[j].getRefName();
                                if (samples[key] === undefined) {
                                    var targets = resolver.resolve(all[j]);
                                    samples[key] = targets.isEmpty() ? "-" : String(targets.get(0).getContainingFile().getVirtualFile().getPath()).replace("${sdkHome.js()}", "SDK").replace("${projectDir.js()}", "GAME");
                                }
                            }
                            for (var t = 0; t < tools.length; t++) {
                                var ps = tools[t].processFile(psi, im);
                                for (var p = 0; p < ps.size(); p++) problems.push(files[i].getName() + ":" + (ps.get(p).getLineNumber() + 1) + " " + ps.get(p).getDescriptionTemplate());
                            }
                        }
                        var picks = ["TRANSITION:dissolve", "CHARACTER:s", "LABEL:rightaway", "IMAGE:sylvie green smile", "IMAGE:bg meadow"];
                        var shown = picks.map(function (k) { return k + "=" + samples[k]; }).join(", ");
                        return "files=" + files.length + "; refs=" + refs + "; nameStrings=" + nameStrings + " unresolved=[" + unresolvedStrings.join(",") + "]; problems=[" + problems.join(" | ") + "]; " + shown;
                      });
                    }}), new com.intellij.openapi.progress.EmptyProgressIndicator());
                }
                out;
                """.trimIndent(),
            ).takeIf { it.isNotEmpty() }
        }
        println("game script check: $result")
        assertTrue(result, result.contains("problems=[]"))
        // ShowMenu("history"), ShowMenu("save"), ... in the game's own screens all lead to their screens.
        assertTrue(result, Regex("nameStrings=([1-9]\\d*) unresolved=\\[]").containsMatchIn(result))
        assertTrue(result, result.contains("TRANSITION:dissolve=SDK/renpy/common/"))
        assertTrue(result, result.contains("CHARACTER:s=GAME/game/script.rpy"))
        assertTrue(result, result.contains("IMAGE:sylvie green smile=GAME/game/images/sylvie green smile.png"))
    }

    /**
     * PyCharm's skeleton generator runs on Ren'Py's Python thanks to the shim the plugin adds to
     * the interpreter's paths: skeletons appear for Ren'Py's compiled modules (`_renpy`).
     */
    @Test
    fun t6_skeletonsGenerateForBundledPython() {
        val result = waitFor("skeletons for _renpy", 480_000) {
            js(
                """
                var s = com.intellij.openapi.roots.ProjectRootManager.getInstance(project).getProjectSdk();
                if (s == null) throw "no project SDK";
                var data = s.getSdkAdditionalData();
                var paths = [];
                var it = data.getAddedPathFiles().iterator();
                while (it.hasNext()) paths.push(String(it.next().getPath()));
                var skelPath = K("com.jetbrains.python.sdk.legacy.PythonSdkUtil")
                    .getMethod("getSkeletonsPath", com.intellij.openapi.projectRoots.Sdk).invoke(null, s);
                var skel = new java.io.File(skelPath, "_renpy.py");
                // Reflection returns a java.lang.Boolean, which is always truthy in JS: compare its text.
                var generating = String(K("com.jetbrains.python.sdk.skeletons.PySkeletonRefresher")
                    .getMethod("isGeneratingSkeletons").invoke(null)) == "true";
                var renpyStub = new java.io.File(skelPath, "renpy").exists();
                (!generating && skel.isFile()) ? ("paths=" + paths.join(",") + "; skeleton=" + skel.getPath() + "; renpyStub=" + renpyStub) : "";
                """.trimIndent(),
            ).takeIf { it.isNotEmpty() }
        }
        println("skeletons: $result")
        assertTrue(result, result.contains("generator-shim"))
        // A skeleton `renpy` package would hide the real one (see the shim): none is made.
        assertTrue(result, result.endsWith("renpyStub=false"))
    }

    @Test
    fun t7_debugStopsOnPythonAndStatementBreakpoints() {
        // A Python breakpoint in an init block of gui.rpy (hit during startup, right after the hook
        // connects) and a statement breakpoint on the say line the game is warped to.
        js(
            """
            var util = com.intellij.xdebugger.XDebuggerUtil.getInstance();
            var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
            var lfs = com.intellij.openapi.vfs.LocalFileSystem.getInstance();
            app.runWriteAction(new java.lang.Runnable({ run: function () {
                var all = bm.getAllBreakpoints();
                for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                bm.addLineBreakpoint(util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyPythonBreakpointType")),
                    lfs.refreshAndFindFileByPath("${projectDir.js()}/game/gui.rpy").getUrl(), ${GUI_INIT_LINE - 1}, null);
                bm.addLineBreakpoint(util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyStatementBreakpointType")),
                    lfs.refreshAndFindFileByPath("${projectDir.js()}/game/script.rpy").getUrl(), ${WARP_LINE - 1}, null);
            } }));
            var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.run.RenpyRunConfigurationType"));
            var rm = com.intellij.execution.RunManager.getInstance(project);
            var settings = rm.createConfiguration("UI test: debug", type.getFactory());
            settings.getConfiguration().setCommand(K("com.github.enerccio.renpy.run.RenpyCommand").getField("RUN").get(null));
            settings.getConfiguration().setWarp("game/script.rpy:$WARP_LINE");
            rm.addConfiguration(settings);
            // A configuration that fails its check opens its dialog and waits: fail here instead.
            var problem = null; app.runReadAction(new java.lang.Runnable({ run: function () { try { settings.getConfiguration().checkConfiguration(); } catch (e) { if (e.javaException instanceof com.intellij.execution.configurations.RuntimeConfigurationError) problem = String(e.javaException.getMessage()); } } }));
            if (problem != null) throw new Error("The run configuration is not valid: " + problem);
            com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance());
            "ok";
            """.trimIndent(),
            edt = true,
        )
        val first = waitForStop("Python breakpoint in gui.rpy")
        assertEquals("gui.rpy:$GUI_INIT_LINE", first)
        // At a Python breakpoint the views are one watch away.
        val watch = js(
            """
            var p = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().getDebugProcess();
            String(p.evaluate("type(renpy_ide_debug.variables()).__name__ + ',' + type(renpy_ide_debug.persistent()).__name__", false, false).getValue());
            """.trimIndent(),
        )
        assertEquals("dict,dict", watch)
        js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().resume(); "ok";""", edt = true)

        val second = waitForStop("statement breakpoint in script.rpy")
        assertEquals("script.rpy:$WARP_LINE", second)
        val statement = js(
            """
            var s = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession();
            var p = s.getDebugProcess();
            String(p.evaluate("renpy_statement", false, false).getValue()) + " | " + String(p.evaluate("book", false, false).getValue());
            """.trimIndent(),
        )
        println("statement stop: $statement")
        assertTrue(statement, statement.startsWith("say game/script.rpy:$WARP_LINE"))
        // `book` is a `default` of the game: the store is the frame's globals.
        assertTrue(statement, statement.endsWith("| False"))

        // The Variable Viewer's list: what the game has set since it started (`default`s, not
        // `define`s), the bubble store included; Ren'Py's own names left out.
        val views = js(
            """
            var p = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().getDebugProcess();
            String(p.evaluate("repr([k for k in renpy_variables if '.' not in k]) + ' | ' + repr(renpy_variables['book']) + ' | ' + " +
                "repr(sorted(set(k.split('.')[0] for k in renpy_variables if '.' in k))) + ' | ' + repr('Character' in renpy_variables or 'renpy' in renpy_variables) + ' | ' + " +
                "type(renpy_persistent).__name__", false, false).getValue());
            """.trimIndent(),
        )
        println("variables at statement stop: $views")
        assertEquals("['book', 'quick_menu'] | False | ['bubble'] | False | dict", views)

        js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().stop(); "ok";""", edt = true)
        waitFor("game process gone", 30_000) { gameProcesses().isEmpty().takeIf { it } }
        // Nothing of the debugger was written into the game.
        val leftovers = Files.walk(projectDir!!.resolve("game")).use { s -> s.filter { it.fileName.toString().contains("ide_debug") }.toList() }
        assertEquals(emptyList<Path>(), leftovers)
    }

    /**
     * Breakpoints in ATL: a statement breakpoint on an ATL line stops when that statement starts
     * (with the transform's properties and the time into its block in view), and a Python
     * breakpoint in a function ATL calls (`function`) stops in it.
     */
    @Test
    fun t7a_debugStopsInAtl() {
        val test = projectDir!!.resolve("game/ide_atl_test.rpy")
        Files.writeString(
            test,
            """
            init python:
                def ide_atl_tick(trans, st, at):
                    ide_atl_seen = trans.xalign
                    return None

            transform ide_atl_slide:
                xalign 0.0
                function ide_atl_tick
                linear 0.5 xalign 1.0

            label ide_atl_test:
                scene bg uni
                show sylvie green normal at ide_atl_slide
                "ATL test."
            """.trimIndent() + "\n",
        )
        val lines = Files.readString(test).lines()
        fun lineOf(text: String) = lines.indexOfFirst { it.trim() == text } + 1
        val tick = lineOf("ide_atl_seen = trans.xalign")
        val function = lineOf("function ide_atl_tick")
        val linear = lineOf("linear 0.5 xalign 1.0")
        val say = lineOf("\"ATL test.\"")
        // A new file: the IDE learns of it off the EDT (a refresh there needs the write lock).
        js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${test.js()}"); "ok";""")
        try {
            js(
                """
                var util = com.intellij.xdebugger.XDebuggerUtil.getInstance();
                var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
                var lfs = com.intellij.openapi.vfs.LocalFileSystem.getInstance();
                var url = lfs.findFileByPath("${test.js()}").getUrl();
                app.runWriteAction(new java.lang.Runnable({ run: function () {
                    var all = bm.getAllBreakpoints();
                    for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                    var statement = util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyStatementBreakpointType"));
                    bm.addLineBreakpoint(statement, url, ${function - 1}, null);
                    bm.addLineBreakpoint(statement, url, ${linear - 1}, null);
                    bm.addLineBreakpoint(util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyPythonBreakpointType")), url, ${tick - 1}, null);
                } }));
                var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.run.RenpyRunConfigurationType"));
                var rm = com.intellij.execution.RunManager.getInstance(project);
                var settings = rm.createConfiguration("UI test: debug ATL", type.getFactory());
                settings.getConfiguration().setCommand(K("com.github.enerccio.renpy.run.RenpyCommand").getField("RUN").get(null));
                settings.getConfiguration().setWarp("game/ide_atl_test.rpy:$say");
                rm.addConfiguration(settings);
                // A configuration that fails its check opens its dialog and waits: fail here instead.
                var problem = null; app.runReadAction(new java.lang.Runnable({ run: function () { try { settings.getConfiguration().checkConfiguration(); } catch (e) { if (e.javaException instanceof com.intellij.execution.configurations.RuntimeConfigurationError) problem = String(e.javaException.getMessage()); } } }));
            if (problem != null) throw new Error("The run configuration is not valid: " + problem);
                com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance());
                "ok";
                """.trimIndent(),
                edt = true,
            )
            fun evaluate(expression: String) = js(
                """
                var p = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().getDebugProcess();
                String(p.evaluate("${expression.replace("\"", "\\\"")}", false, false).getValue());
                """.trimIndent(),
            )
            fun resume() = js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().resume(); "ok";""", edt = true)

            // The `function` statement starts: the transform is at the left, as the line before set it.
            assertEquals("ide_atl_test.rpy:$function", waitForStop("ATL function statement"))
            assertEquals("ATL game/ide_atl_test.rpy:$function", evaluate("renpy_statement"))
            assertEquals("0.0", evaluate("atl_transform['xalign']"))
            assertEquals("0.0", evaluate("atl_time"))
            resume()

            // The function it calls, at a Python breakpoint, with the transform as its argument.
            assertEquals("ide_atl_test.rpy:$tick", waitForStop("Python breakpoint in the ATL function"))
            // Ren'Py's own value: 0 or 0.0, as the line before wrote it.
            assertEquals("0.0", evaluate("float(trans.xalign)"))
            resume()

            // Then the interpolation starts.
            assertEquals("ide_atl_test.rpy:$linear", waitForStop("ATL linear statement"))
            assertEquals("ATL game/ide_atl_test.rpy:$linear", evaluate("renpy_statement"))
            js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().stop(); "ok";""", edt = true)
            waitFor("game process gone", 30_000) { gameProcesses().isEmpty().takeIf { it } }
        } finally {
            // A failure above leaves the game suspended: it must not wait for later tests' debuggers.
            stopDebugSessions()
            js(
                """
                var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
                app.invokeAndWait(new java.lang.Runnable({ run: function () { app.runWriteAction(new java.lang.Runnable({ run: function () {
                    var all = bm.getAllBreakpoints();
                    for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                } })); } }));
                "ok";
                """.trimIndent(),
            )
            Files.deleteIfExists(test)
            Files.deleteIfExists(projectDir!!.resolve("game/ide_atl_test.rpyc"))
            js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir.js()}/game").refresh(false, true); "ok";""")
        }
    }

    @Test
    fun t8_distributeBuildsAPackage() {
        val dest = Files.createTempDirectory("renpy-dist")
        js(
            """
            var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.run.RenpyRunConfigurationType"));
            var rm = com.intellij.execution.RunManager.getInstance(project);
            var settings = rm.createConfiguration("UI test: distribute", type.getFactory());
            var c = settings.getConfiguration();
            c.setCommand(K("com.github.enerccio.renpy.run.RenpyCommand").getField("DISTRIBUTE").get(null));
            c.setPackages("pc");
            c.setDestination("${dest.js()}");
            rm.addConfiguration(settings);
            // A configuration that fails its check opens its dialog and waits: fail here instead.
            var problem = null; app.runReadAction(new java.lang.Runnable({ run: function () { try { settings.getConfiguration().checkConfiguration(); } catch (e) { if (e.javaException instanceof com.intellij.execution.configurations.RuntimeConfigurationError) problem = String(e.javaException.getMessage()); } } }));
            if (problem != null) throw new Error("The run configuration is not valid: " + problem);
            com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultRunExecutor.getRunExecutorInstance());
            "ok";
            """.trimIndent(),
            edt = true,
        )
        val zip = waitFor("pc package in $dest", 300_000) {
            Files.list(dest).use { s -> s.filter { it.fileName.toString().endsWith("-pc.zip") }.findFirst().orElse(null) }
                ?.takeIf { js("""String(running().length);""") == "0" }
        }
        println("distribute: $zip (${Files.size(zip)} bytes)")
        assertTrue(Files.size(zip) > 1_000_000)
        dest.toFile().deleteRecursively()
    }

    @Test
    fun t9_debugServerAttachesToAGameStartedElsewhere() {
        js(
            """
            var util = com.intellij.xdebugger.XDebuggerUtil.getInstance();
            var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
            app.runWriteAction(new java.lang.Runnable({ run: function () {
                var all = bm.getAllBreakpoints();
                for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                bm.addLineBreakpoint(util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyStatementBreakpointType")),
                    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir.js()}/game/script.rpy").getUrl(), ${WARP_LINE - 1}, null);
            } }));
            var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.debug.RenpyDebugServerConfigurationType"));
            var rm = com.intellij.execution.RunManager.getInstance(project);
            var settings = rm.createConfiguration("UI test: debug server", type.getFactory());
            settings.getConfiguration().setPort($SERVER_PORT);
            settings.getConfiguration().setStartLauncher(false);
            rm.addConfiguration(settings);
            // A configuration that fails its check opens its dialog and waits: fail here instead.
            var problem = null; app.runReadAction(new java.lang.Runnable({ run: function () { try { settings.getConfiguration().checkConfiguration(); } catch (e) { if (e.javaException instanceof com.intellij.execution.configurations.RuntimeConfigurationError) problem = String(e.javaException.getMessage()); } } }));
            if (problem != null) throw new Error("The run configuration is not valid: " + problem);
            com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance());
            "ok";
            """.trimIndent(),
            edt = true,
        )
        waitFor("debug server session", 60_000) {
            js("""String(com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession() != null);""").takeIf { it == "true" }
        }
        // The environment the server's console shows, as a user would copy it.
        val env = js(
            """
            var files = K("com.github.enerccio.renpy.debug.RenpyDebugFiles").getField("INSTANCE").get(null);
            var m = files.environment($SERVER_PORT, true);
            var out = []; var it = m.entrySet().iterator();
            while (it.hasNext()) { var e = it.next(); out.push(e.getKey() + "\u0001" + e.getValue()); }
            out.join("\u0002");
            """.trimIndent(),
        ).split('\u0002').associate { it.substringBefore('\u0001') to it.substringAfter('\u0001') }
        assertEquals(setOf("RENPY_SEARCHPATH", "RENPY_IDE_DEBUG"), env.keys)

        // Started outside the IDE, from another working directory.
        val gameLog = Files.createTempFile("attach-game", ".log")
        val os = System.getProperty("os.name")
        val arm = System.getProperty("os.arch").let { it == "aarch64" || it == "arm64" }
        val platform = when {
            os.startsWith("Mac") -> "py3-mac-universal"
            os.startsWith("Windows") -> "py3-windows-x86_64"
            arm -> "py3-linux-aarch64"
            else -> "py3-linux-x86_64"
        }
        val launcher = sdkHome!!.resolve("lib").resolve(platform).resolve(if (os.startsWith("Windows")) "renpy.exe" else "renpy")
        val game = ProcessBuilder(launcher.toString(), projectDir.toString(), "run", "--warp", "game/script.rpy:$WARP_LINE")
            .directory(Files.createTempDirectory("elsewhere").toFile())
            .redirectErrorStream(true)
            .redirectOutput(gameLog.toFile())
            .apply { environment().putAll(env) }
            .start()
        try {
            val stop = try {
                waitForStop("statement breakpoint, game started elsewhere")
            } catch (e: AssertionError) {
                println("game alive=${game.isAlive}; output:\n" + Files.readString(gameLog))
                println("session: " + js(
                    """
                    var s = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession();
                    s == null ? "none" : ("suspended=" + s.isSuspended() + " connected=" + s.getDebugProcess().isConnected());
                    """.trimIndent(),
                ))
                throw e
            }
            assertEquals("script.rpy:$WARP_LINE", stop)
        } finally {
            js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().stop(); "ok";""", edt = true)
            game.destroyForcibly()
            game.waitFor()
        }
    }

    @Test
    fun ta_completionVocabularyAndPythonNames() {
        // The vocabulary is listed from the project's own SDK in the background.
        val vocabulary = waitFor("vocabulary from the SDK", 120_000) {
            js(
                """
                var sdk = project.getService(K("com.github.enerccio.renpy.project.RenpyProjectSettings")).getSdk();
                var v = app.getService(K("com.github.enerccio.renpy.completion.RenpyVocabularyService")).forSdk(sdk);
                v == null ? "" : (v.getVersion() + " screen=" + v.getScreen().size() + " textbutton=" + v.getScreen().containsKey("textbutton") + " warpers=" + v.getAtl_warpers().size());
                """.trimIndent(),
            ).takeIf { it.isNotEmpty() }
        }
        println("vocabulary: $vocabulary")
        assertTrue(vocabulary, vocabulary.startsWith("8.6.2 ") && vocabulary.contains("textbutton=true"))

        val attributes = js(
            """
            var holder = [""];
            app.runReadAction(new java.lang.Runnable({ run: function () {
                holder[0] = String(K("com.github.enerccio.renpy.completion.RenpyCompletionContributor").getField("Companion").get(null)
                    .imageAttributes("sylvie", project));
            } }));
            holder[0];
            """.trimIndent(),
        )
        println("sylvie attributes: $attributes")
        assertTrue(attributes, attributes.contains("smile") && attributes.contains("green"))

        // Names in the game's Python (blocks, $ lines, define/default values) that resolve nowhere.
        val unresolved = js(
            """
            var holder = [""];
            app.runReadAction(new java.lang.Runnable({ run: function () {
                var ilm = com.intellij.lang.injection.InjectedLanguageManager.getInstance(project);
                var base = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${projectDir.js()}/game");
                var out = new java.util.TreeSet();
                var kids = base.getChildren();
                for (var i = 0; i < kids.length; i++) {
                    if (!String(kids[i].getName()).endsWith(".rpy")) continue;
                    var file = com.intellij.psi.PsiManager.getInstance(project).findFile(kids[i]);
                    var hosts = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(file, K("com.github.enerccio.renpy.psi.RenpyPythonCode"));
                    var seen = new java.util.HashSet();
                    var it = hosts.iterator();
                    while (it.hasNext()) {
                        var files = ilm.getInjectedPsiFiles(it.next());
                        if (files == null) continue;
                        for (var j = 0; j < files.size(); j++) {
                            var py = files.get(j).getFirst();
                            if (!seen.add(py)) continue;
                            var refs = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(py, K("com.jetbrains.python.psi.PyReferenceExpression"));
                            var r = refs.iterator();
                            while (r.hasNext()) {
                                var ref = r.next();
                                if (ref.isQualified()) continue;
                                if (ref.getReference().multiResolve(false).length == 0) out.add(kids[i].getName() + ":" + ref.getName());
                            }
                        }
                    }
                }
                holder[0] = String(out);
            } }));
            holder[0];
            """.trimIndent(),
        )
        println("unresolved Python names: $unresolved")
        assertEquals("[]", unresolved)
    }

    @Test
    fun tb_translationsLinkAndGenerate() {
        // The Question ships translations: every dialogue line of script.rpy has one per language.
        val report = js(
            """
            var holder = [""];
            app.runReadAction(new java.lang.Runnable({ run: function () {
                var tr = K("com.github.enerccio.renpy.translation.RenpyTranslations").getField("INSTANCE").get(null);
                var ids = K("com.github.enerccio.renpy.translation.RenpyTranslationIds").getField("INSTANCE").get(null);
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${projectDir.js()}/game/script.rpy");
                var psi = com.intellij.psi.PsiManager.getInstance(project).findFile(vf);
                var languages = tr.languages(project);
                var all = [];
                var lists = ids.ids(psi).values().toArray();
                for (var k = 0; k < lists.length; k++) { var l = lists[k].toArray(); for (var m = 0; m < l.length; m++) all.push(l[m]); }
                var missing = 0;
                for (var i = 0; i < all.length; i++) {
                    var have = new java.util.HashSet();
                    var list = tr.translations(project, all[i]);
                    for (var j = 0; j < list.size(); j++) have.add(list.get(j).getLanguage());
                    if (!have.containsAll(languages)) missing++;
                }
                var source = tr.source(project, "start_915cb944");
                holder[0] = "languages=" + languages + " lines=" + all.length + " untranslated=" + missing +
                    " source=" + (source == null ? null : source.getText().substring(0, 20));
            } }));
            holder[0];
            """.trimIndent(),
        )
        println("translations: $report")
        assertTrue(report, report.contains("french") && report.contains("untranslated=0") && report.contains("source=\"It's only when"))

        // Generate a new language with the SDK, as the Tools menu action does.
        val tl = projectDir!!.resolve("game/tl/testlang")
        try {
            js(
                """
                var base = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${projectDir.js()}");
                var gen = K("com.github.enerccio.renpy.translation.RenpyTranslationGenerator").getField("INSTANCE").get(null);
                var options = K("com.github.enerccio.renpy.translation.RenpyTranslateOptions").getConstructor(java.lang.String, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE).newInstance("testlang", true, false);
                gen.generate(project, base, options);
                "";
                """.trimIndent(),
                edt = true,
            )
            val seen = waitFor("testlang in the index", 300_000) {
                js(
                    """
                    var holder = [""];
                    app.runReadAction(new java.lang.Runnable({ run: function () {
                        if (com.intellij.openapi.project.DumbService.isDumb(project)) return;
                        var tr = K("com.github.enerccio.renpy.translation.RenpyTranslations").getField("INSTANCE").get(null);
                        var list = tr.translations(project, "start_915cb944");
                        var langs = [];
                        for (var j = 0; j < list.size(); j++) langs.push(list.get(j).getLanguage());
                        holder[0] = String(langs);
                    } }));
                    holder[0];
                    """.trimIndent(),
                ).takeIf { it.contains("testlang") }
            }
            println("start_915cb944 translated into: $seen")
            assertTrue(java.nio.file.Files.isRegularFile(tl.resolve("script.rpy")))
        } finally {
            tl.toFile().deleteRecursively()
            js("com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(\"${projectDir.js()}/game\").refresh(false, true); \"\";")
        }
    }

    /** The Question's menu choices and `_()` strings, and its `translate … strings:` blocks. */
    @Test
    fun tba_stringTranslations() {
        val report = js(
            """
            var holder = [""];
            app.runReadAction(new java.lang.Runnable({ run: function () {
                var st = K("com.github.enerccio.renpy.translation.RenpyStringTranslations").getField("INSTANCE").get(null);
                var base = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${projectDir.js()}/game");
                var languages = st.languages(project);
                var strings = 0, untranslated = [], olds = 0, stale = [];
                com.intellij.openapi.vfs.VfsUtilCore.iterateChildrenRecursively(base, null, function (f) {
                    if (f.isDirectory() || f.getExtension() != "rpy") return true;
                    var psi = com.intellij.psi.PsiManager.getInstance(project).findFile(f);
                    if (String(f.getPath()).indexOf("/game/tl/") < 0) {
                        var it = st.stringsOf(psi).values().iterator();
                        while (it.hasNext()) {
                            var text = it.next(); strings++;
                            var have = new java.util.HashSet();
                            var list = st.translations(project, text);
                            for (var j = 0; j < list.size(); j++) have.add(list.get(j).getLanguage());
                            if (!have.containsAll(languages)) untranslated.push(text);
                        }
                    } else {
                        var ot = st.translationsOf(psi).values().iterator();
                        while (ot.hasNext()) {
                            var o = ot.next(); olds++;
                            if (!st.isUsed(project, o.getText())) stale.push(o.getLanguage() + ":" + o.getText());
                        }
                    }
                    return true;
                });
                var history = st.translations(project, "History");
                var langs = new java.util.TreeSet();
                for (var j = 0; j < history.size(); j++) langs.add(history.get(j).getLanguage());
                holder[0] = "strings=" + strings + " untranslated=" + untranslated.length + " " + untranslated.slice(0, 5) +
                    " olds=" + olds + " stale=" + stale.length + " " + stale.slice(0, 8) +
                    " historyIn=" + langs + " historySources=" + st.sources(project, "History").size();
            } }));
            holder[0];
            """.trimIndent(),
        )
        println("string translations: $report")
        assertTrue(report, report.contains("historyIn=[czech, danish, french, italian, japanese, korean, malay, russian, schinese, spanish, tchinese, ukrainian]"))
        assertTrue(report, Regex("historySources=[1-9]").containsMatchIn(report))
    }

    @Test
    fun tc_storyGraphToolWindow() {
        js(
            """
            com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py Story").show();
            "";
            """.trimIndent(),
            edt = true,
        )
        val summary = waitFor("story graph", 120_000) {
            js(
                """
                var view = K("com.github.enerccio.renpy.flow.RenpyFlowToolWindowFactory").getField("Companion").get(null).view(project);
                var g = view == null ? null : view.getGraph();
                var out = "";
                if (g != null) {
                    var edges = [];
                    var it = g.getEdges().iterator();
                    while (it.hasNext()) {
                        var e = it.next();
                        edges.push(e.getFrom().getName() + "->" + e.getTo().getName() + ":" + e.getKind().name() + (e.getCaption() == null ? "" : "[" + e.getCaption() + "]"));
                    }
                    var start = g.label("start");
                    out = "nodes=" + g.getNodes().size() + " startLines=" + (start == null ? -1 : start.getDialogueLines()) + " unreached=" + g.unreached() + " edges=" + edges.sort().join(", ");
                }
                out;
                """.trimIndent(),
                edt = true,
            ).takeIf { it.isNotEmpty() }
        }
        println("story: $summary")
        assertTrue(summary, summary.contains("start->rightaway:CHOICE[To ask her right away.]") && summary.contains("start->later:CHOICE[To ask her later.]"))
        assertTrue(summary, summary.contains("unreached=[]"))

        // Select a label as "Show in Story Graph" does, and save a picture of the graph.
        // Next to the test project, outside it.
        val image = projectDir!!.parent.resolve("story.png")
        val picture = js(
            """
            var view = K("com.github.enerccio.renpy.flow.RenpyFlowToolWindowFactory").getField("Companion").get(null).view(project);
            var selected = view.select("marry");
            var panel = view.getPanel();
            panel.setZoom(1.0, null);
            var size = panel.getPreferredSize();
            panel.setSize(size);
            var img = new java.awt.image.BufferedImage(size.width, size.height, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var g = img.createGraphics();
            panel.paint(g);
            g.dispose();
            javax.imageio.ImageIO.write(img, "png", new java.io.File("${image.js()}"));
            "selected=" + selected + " size=" + size.width + "x" + size.height;
            """.trimIndent(),
            edt = true,
        )
        println("story picture: $picture -> $image")
        assertTrue(picture, picture.startsWith("selected=true"))
    }

    @Test
    fun td_dialogueStatistics() {
        js(
            """
            var window = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py Story");
            window.show();
            window.getContentManager().setSelectedContent(window.getContentManager().findContent("Statistics"));
            "";
            """.trimIndent(),
            edt = true,
        )
        val numbers = waitFor("statistics", 120_000) {
            js(
                """
                var view = K("com.github.enerccio.renpy.flow.RenpyFlowToolWindowFactory").getField("Companion").get(null).statsView(project);
                var s = view == null ? null : view.getStats();
                var out = "";
                if (s != null) {
                    var sp = [];
                    var it = s.getSpeakers().iterator();
                    while (it.hasNext()) { var x = it.next(); sp.push(x.getWho() + "/" + x.getDisplayName() + "=" + x.getCount().getWords()); }
                    out = "blocks=" + s.getTotal().getBlocks() + " words=" + s.getTotal().getWords() + " chars=" + s.getTotal().getCharacters() +
                        " languages=" + s.getLanguages().size() + " labels=" + s.getLabels().size() + " speakers=" + sp.join(",");
                }
                out;
                """.trimIndent(),
                edt = true,
            ).takeIf { it.isNotEmpty() }
        }
        println("statistics: $numbers")
        // The numbers Ren'Py's lint reports for The Question.
        assertTrue(numbers, numbers.startsWith("blocks=70 words=743 chars=3919 languages=12"))
        assertTrue(numbers, numbers.contains("s/Sylvie=163") && numbers.contains("m/Me=209") && numbers.contains("narrator/null=371"))

        val image = projectDir!!.parent.resolve("statistics.png")
        js(
            """
            var view = K("com.github.enerccio.renpy.flow.RenpyFlowToolWindowFactory").getField("Companion").get(null).statsView(project);
            var w = Math.max(view.getWidth(), 700), h = Math.max(view.getHeight(), 420);
            view.setSize(w, h);
            view.doLayout();
            view.validate();
            var img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var g = img.createGraphics();
            view.printAll(g);
            g.dispose();
            javax.imageio.ImageIO.write(img, "png", new java.io.File("${image.js()}"));
            "";
            """.trimIndent(),
            edt = true,
        )
        println("statistics picture: $image")
    }

    /**
     * A script saved with mistakes: the plugin's own checks mark them as the file is edited, and
     * Ren'Py's lint, run in the background after the save, adds what it finds.
     */
    @Test
    fun te_inspectionsAndLintInTheEditor() {
        val script = "define zz_flag = 1\n\nlabel zz_checks:\n    \$ zz_flag = 2\n    \"Bad {b}tags{/i}.\"\n    show sylvie purple\n    show sylvie green smile onlayer zz_nolayer\n    jump zz_checks\n    \"lost\"\n"
        val file = projectDir!!.resolve("game/zz_checks.rpy")
        // Written as an editor outside the IDE would: the IDE learns of it from the file system.
        Files.writeString(file, script)
        js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${file.js()}"); "";""")
        js(
            """
            var f = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${file.js()}");
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openTextEditor(
                new com.intellij.openapi.fileEditor.OpenFileDescriptor(project, f, 0), true);
            "";
            """.trimIndent(),
            edt = true,
        )
        try {
            val lint = waitFor("lint results", 120_000) {
                js(
                    """
                    var f = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${projectDir.js()}/game/zz_checks.rpy");
                    var ps = K("com.github.enerccio.renpy.inspection.RenpyLintService").getMethod("getInstance", com.intellij.openapi.project.Project).invoke(null, project).problems(f);
                    var out = [];
                    for (var i = 0; i < ps.size(); i++) out.push(ps.get(i).getLine() + " " + ps.get(i).getMessage());
                    out.join(" | ");
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
            println("lint: $lint")
            assertEquals("6 'sylvie purple' is not an image. | 7 Uses layer 'zz_nolayer', which is not defined.", lint)

            // The missing image shows once, as the plugin's own warning; lint adds the layer, which only it checks.
            val expected = listOf(
                "4 'zz_flag' is declared with define",
                "5 Close text tag '{/i}' does not match open text tag '{b}'.",
                "6 No image of tag 'sylvie' matches; image 'sylvie purple' is not defined",
                "7 Ren'Py lint: Uses layer 'zz_nolayer', which is not defined.",
                "9 Unreachable statement",
            )
            val shown = waitFor("highlighting", 120_000) {
                val text = js(
                    """
                    app.runReadAction(new com.intellij.openapi.util.Computable({ compute: function () {
                        var f = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${projectDir.js()}/game/zz_checks.rpy");
                        var doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(f);
                        var hs = com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl.getHighlights(doc, com.intellij.lang.annotation.HighlightSeverity.WEAK_WARNING, project);
                        var out = [];
                        for (var i = 0; i < hs.size(); i++) {
                            var h = hs.get(i);
                            if (h.getDescription() != null) out.push((doc.getLineNumber(h.getStartOffset()) + 1) + " " + h.getDescription());
                        }
                        return out.sort().join(" | ");
                    }}));
                    """.trimIndent(),
                    edt = true,
                )
                text.takeIf { t -> expected.all { t.contains(it) } && !t.contains("Ren'Py lint: 'sylvie purple'") }
            }
            println("highlights: $shown")
            // Lint left nothing of its own in the game's folder.
            assertFalse(Files.exists(projectDir!!.resolve("errors.txt")))
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(projectDir!!.resolve("game/zz_checks.rpyc"))
            js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir.js()}/game").refresh(false, true); "";""")
        }
    }

    /** Code | Normalize Ren'Py Indentation re-indents the open script, in one undoable step. */
    @Test
    fun tf_normalizeIndentation() {
        val file = projectDir!!.resolve("game/zz_indent.rpy")
        Files.writeString(file, "label zz_indent:\n  menu:\n      \"A\":\n         return\n")
        try {
            js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${file.js()}"); "";""")
            // Opened and run from a write-safe event, as a menu click would.
            js(
                """
                var f = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${file.js()}");
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(new java.lang.Runnable({ run: function () {
                    var editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openTextEditor(
                        new com.intellij.openapi.fileEditor.OpenFileDescriptor(project, f, 0), true);
                    var action = com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("Renpy.NormalizeIndentation");
                    var context = com.intellij.openapi.actionSystem.impl.SimpleDataContext.builder()
                        .add(com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT, project)
                        .add(com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR, editor)
                        .add(com.intellij.openapi.actionSystem.CommonDataKeys.PSI_FILE, com.intellij.psi.PsiDocumentManager.getInstance(project).getPsiFile(editor.getDocument()))
                        .build();
                    com.intellij.openapi.actionSystem.ex.ActionUtil.invokeAction(action, context, "test", null, null);
                } }), com.intellij.openapi.application.ModalityState.nonModal());
                "";
                """.trimIndent(),
            )
            val result = waitFor("normalized text", 30_000) {
                js(
                    """
                    var am = com.intellij.openapi.actionSystem.ActionManager.getInstance();
                    var children = am.getAction("CodeFormatGroup").getChildActionsOrStubs();
                    var inGroup = false;
                    for (var i = 0; i < children.length; i++) if (am.getId(children[i]) == "Renpy.NormalizeIndentation") inGroup = true;
                    var f = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${file.js()}");
                    var text = app.runReadAction(new com.intellij.openapi.util.Computable({ compute: function () {
                        return com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(f).getText();
                    }}));
                    "inGroup=" + inGroup + " text=" + String(text).split("\n").join("|");
                    """.trimIndent(),
                ).takeIf { it.contains("    menu:") }
            }
            println("normalize: $result")
            assertEquals("inGroup=true text=label zz_indent:|    menu:|        \"A\":|            return|", result)
        } finally {
            js(
                """
                var f = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${file.js()}");
                if (f != null) com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(f);
                "";
                """.trimIndent(),
                edt = true,
            )
            Files.deleteIfExists(file)
            js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir.js()}/game").refresh(false, true); "";""")
        }
    }

    /**
     * The Audio tab plays The Question's music with Ren'Py's own player (silent: the test IDE has
     * SDL's dummy audio driver): the position advances, pause holds it, stop ends it.
     */
    @Test
    fun tga_assetsAudioPlays() {
        val view = """
            var f = K("com.github.enerccio.renpy.assets.RenpyAssetsToolWindowFactory").getField("Companion").get(null);
            var audio = f.audioView(project);
            function state() { var s = audio == null ? null : audio.getPlayerState(); return s == null ? "none" : (s.getError() != null ? "error " + s.getError() : (s.getFile() == null ? "stopped" : (s.getPaused() ? "paused " : "playing ") + s.getPosition() + " " + s.getDuration())); }
        """.trimIndent()
        js(
            """
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(new java.lang.Runnable({ run: function () {
                com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py Assets").activate(null);
            } }), com.intellij.openapi.application.ModalityState.nonModal());
            "";
            """.trimIndent(),
        )
        waitFor("the audio list", 60_000) {
            js("$view\n(audio != null && audio.items().size() > 0) ? 'ok' : '';", edt = true).takeIf { it == "ok" }
        }
        try {
            // Space on the selected track plays it.
            js(
                """
                $view
                var items = audio.items(); var i = 0;
                for (var k = 0; k < items.size(); k++) if (String(items.get(k).getPath()).indexOf("illurock.opus") >= 0) i = k;
                audio.getList().setSelectedIndex(i);
                audio.togglePlay();
                'ok';
                """.trimIndent(),
                edt = true,
            )
            val playing = waitFor("playing", 90_000) {
                js("$view\nstate();", edt = true).takeIf { it.startsWith("playing") && it.split(" ")[1].toDouble() > 0.5 || it.startsWith("error") }
            }
            assertTrue(playing, playing.startsWith("playing"))
            assertEquals(28, playing.split(" ")[2].toDouble().toInt())

            js("$view\naudio.togglePlay(); 'ok';", edt = true)
            val paused = waitFor("paused", 30_000) { js("$view\nstate();", edt = true).takeIf { it.startsWith("paused") } }
            Thread.sleep(700)
            assertEquals(paused, js("$view\nstate();", edt = true))

            js("$view\naudio.stopPlaying(); 'ok';", edt = true)
            waitFor("stopped", 30_000) { js("$view\nstate();", edt = true).takeIf { it == "stopped" } }
        } finally {
            js("$view\nif (audio != null) audio.stopPlaying(); 'ok';", edt = true)
        }
    }

    /** The "Ren'Py Assets" tool window lists The Question's images, with thumbnails, and its music. */
    @Test
    fun tg_assetsToolWindow() {
        js(
            """
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(new java.lang.Runnable({ run: function () {
                com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py Assets").activate(null);
            } }), com.intellij.openapi.application.ModalityState.nonModal());
            "";
            """.trimIndent(),
        )
        val report = waitFor("assets listed", 60_000) {
            js(
                """
                var f = K("com.github.enerccio.renpy.assets.RenpyAssetsToolWindowFactory").getField("Companion").get(null);
                var images = f.imagesView(project);
                var audio = f.audioView(project);
                if (images == null || audio == null) "";
                else {
                    var im = images.items();
                    var names = [];
                    for (var i = 0; i < im.size(); i++) names.push(String(im.get(i).getName()));
                    var au = audio.items();
                    var sounds = [];
                    for (var i = 0; i < au.size(); i++) sounds.push(String(au.get(i).getPath()) + "=" + au.get(i).getAudioName());
                    "images=" + im.size() + " " + names.join(",") + " | audio=" + sounds.join(",");
                }
                """.trimIndent(),
                // The tool window makes its content when first asked, on the EDT.
                edt = true,
            ).takeIf { it.contains("bg meadow") && it.contains("audio=") }
        }
        println("assets: $report")
        assertTrue(report, report.contains("sylvie green smile") && report.contains("audio=illurock.opus=null"))
        // Thumbnails load in the background: the window shows them once read.
        val picture = projectDir!!.resolve("game/images/bg meadow.jpg")
        assertTrue(Files.isRegularFile(picture))
        val shot = projectDir!!.parent.resolve("assets.png")
        Thread.sleep(2000)
        js(
            """
            var f = K("com.github.enerccio.renpy.assets.RenpyAssetsToolWindowFactory").getField("Companion").get(null);
            var view = f.imagesView(project);
            var img = new java.awt.image.BufferedImage(Math.max(1, view.getWidth()), Math.max(1, view.getHeight()), java.awt.image.BufferedImage.TYPE_INT_ARGB);
            var g = img.createGraphics(); view.paint(g); g.dispose();
            javax.imageio.ImageIO.write(img, "png", new java.io.File("${shot.js()}"));
            "";
            """.trimIndent(),
            edt = true,
        )
        println("assets picture: $shot")
    }

    /**
     * The plugin's setup of a project (excluded folders, the bundled Python, a Run configuration) is
     * made once the project is configured, after PyCharm reloads the project model from `.idea`.
     * Reports what a project has, as `key=value` pairs.
     */
    private fun projectSetup(basePath: String): String = js(
        """
        var ps = com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects();
        var p = null;
        for (var i = 0; i < ps.length; i++) if (String(ps[i].getBasePath()) == "${basePath.js()}") p = ps[i];
        if (p == null || !p.isInitialized()) "";
        else {
            var excluded = [];
            var modules = com.intellij.openapi.module.ModuleManager.getInstance(p).getModules();
            for (var m = 0; m < modules.length; m++) {
                var entries = com.intellij.openapi.roots.ModuleRootManager.getInstance(modules[m]).getContentEntries();
                for (var e = 0; e < entries.length; e++) {
                    var urls = entries[e].getExcludeFolderUrls();
                    for (var u = 0; u < urls.size(); u++) excluded.push(String(urls.get(u)).replace("file://${basePath.js()}/", ""));
                }
            }
            excluded.sort();
            var sdk = com.intellij.openapi.roots.ProjectRootManager.getInstance(p).getProjectSdk();
            var runs = com.intellij.execution.RunManager.getInstance(p).getAllSettings();
            var names = [];
            for (var r = 0; r < runs.size(); r++) names.push(String(runs.get(r).getName()));
            var open = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(p).getOpenFiles();
            var files = [];
            for (var f = 0; f < open.length; f++) files.push(String(open[f].getName()));
            var settings = p.getService(K("com.github.enerccio.renpy.project.RenpyProjectSettings"));
            "excluded=" + excluded.join(",") + ";python=" + (sdk == null ? "none" : String(sdk.getHomePath()).indexOf("${sdkHome.js()}") == 0 ? "bundled" : String(sdk.getHomePath()))
                + ";runs=" + names.join(",") + ";open=" + files.join(",") + ";pending=" + settings.getPendingNewProjectSetup();
        }
        """.trimIndent(),
    )

    /**
     * The screen designer: `screens.rpy` opens with a Design view that shows the screen at the
     * caret as Ren'Py renders it; clicking a widget puts the caret on its line, and an edit that is
     * not saved is drawn.
     */
    @Test
    fun tu_screenDesignerShowsTheScreenAtTheCaret() {
        val screens = projectDir!!.resolve("game/screens.rpy")
        val original = Files.readString(screens)
        val lines = original.lines()
        val header = lines.indexOfFirst { it.startsWith("screen main_menu") }
        val start = lines.indexOfFirst { it.trim().startsWith("textbutton _(\"Start\")") }
        assertTrue(header >= 0 && start >= 0)
        roomForTheEditor()
        val designer = """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${screens.js()}");
            var ed = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(vf);
            var d = ed.getPreviewEditor();
        """.trimIndent()
        try {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${screens.js()}");
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.openFile(vf, true);
                var ed = fem.getSelectedEditor(vf);
                ed.setLayout(com.intellij.openapi.fileEditor.TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
                ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition($header, 0));
                String(ed.getClass().getSimpleName());
                """.trimIndent(),
                edt = true,
            ).let { assertEquals("TextEditorWithPreview", it) }

            val rendered = waitFor("main_menu rendered", 180_000) {
                js(
                    """
                    $designer
                    var r = d.getLastResult();
                    (r != null && String(d.getLastScreen()) == "main_menu") ? String(r.getClass().getSimpleName()) + (r.getBoxes ? "" : ": " + r.getMessage()) : "";
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
            assertEquals("Rendered", rendered)

            // A click on the Start button (drawn by `use navigation`) puts the caret on its line.
            val clicked = js(
                """
                $designer
                var boxes = d.getLastResult().getBoxes();
                var target = null;
                for (var i = 0; i < boxes.size(); i++) if (boxes.get(i).getLine() == ${start + 1} && boxes.get(i).getFile() == "game/screens.rpy") target = boxes.get(i);
                var p = d.pointOf(target);
                var c = d.getCanvasComponent();
                c.dispatchEvent(new java.awt.event.MouseEvent(c, java.awt.event.MouseEvent.MOUSE_CLICKED, java.lang.System.currentTimeMillis(), 0, p.x, p.y, 1, false));
                var info = " | target " + target + " point " + p + " canvas " + c.getSize() + " boxes " + boxes.size() + " same " + (d.getLastResult() === d.getCanvasResult());
                for (var i = 0; i < boxes.size(); i++) if (boxes.get(i).getX() <= target.getX() + target.getWidth() / 2 && boxes.get(i).getX() + boxes.get(i).getWidth() >= target.getX() + target.getWidth() / 2) info += "\n  " + boxes.get(i);
                String(ed.getEditor().getCaretModel().getLogicalPosition().line) + " " + String(d.getScreen()) + " " + d.boxesAtCaret().size() + info;
                """.trimIndent(),
                edt = true,
            )
            assertEquals(clicked, "$start main_menu 1", clicked.substringBefore(" | "))

            // A line added in the editor, not saved, is drawn with its line.
            js(
                """
                $designer
                var doc = ed.getEditor().getDocument();
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, new java.lang.Runnable({ run: function () {
                        doc.insertString(doc.getLineEndOffset($header), "\n    text \"Designer probe\" xalign 0.5 yalign 0.1");
                    } }));
                    ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(${header + 1}, 4));
                } }));
                "ok";
                """.trimIndent(),
            )
            val probe = waitFor("the new line drawn", 60_000) {
                js(
                    """
                    $designer
                    var r = d.getLastResult();
                    var n = 0;
                    if (r != null && r.getBoxes) { var b = r.getBoxes(); for (var i = 0; i < b.size(); i++) if (b.get(i).getLine() == ${header + 2} && b.get(i).getKind() == "Text") n++; }
                    n > 0 ? String(d.boxesAtCaret().size()) : "";
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
            assertEquals("1", probe)
        } finally {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${screens.js()}");
                // The edit was never saved: the file on disk is the original; drop the edit.
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    var doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vf);
                    com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().reloadFromDisk(doc);
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                } }));
                "ok";
                """.trimIndent(),
            )
            assertEquals(original, Files.readString(screens))
        }
    }

    /**
     * The designer's structure: selecting a statement in the tree puts the caret on it, and adding,
     * changing and removing a property edits that line of the script.
     */
    @Test
    fun tub_screenDesignerTreeEditsProperties() {
        val screens = projectDir!!.resolve("game/screens.rpy")
        val original = Files.readString(screens)
        val lines = original.removePrefix("\uFEFF").lines()
        val header = lines.indexOfFirst { it.startsWith("screen main_menu") }
        val start = lines.indexOfFirst { it.trim().startsWith("textbutton _(\"Start\")") }
        val startText = lines[start]
        val designer = """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${screens.js()}");
            var ed = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(vf);
            var d = ed.getPreviewEditor();
            var st = d.getStructure();
            var doc = ed.getEditor().getDocument();
            function lineText(n) { return String(doc.getText(new com.intellij.openapi.util.TextRange(doc.getLineStartOffset(n), doc.getLineEndOffset(n)))); }
            function later(f) { app.invokeAndWait(new java.lang.Runnable({ run: f })); }
        """.trimIndent()
        try {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${screens.js()}");
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.openFile(vf, true);
                var ed = fem.getSelectedEditor(vf);
                ed.setLayout(com.intellij.openapi.fileEditor.TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
                ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition($header, 0));
                "ok";
                """.trimIndent(),
                edt = true,
            )
            waitFor("main_menu's tree", 180_000) {
                // (The tree is read on the EDT: off it, its row count is not kept up to date.)
                js("$designer\n(d.getLastResult() != null && String(d.getLastScreen()) == 'main_menu' && st.getTree().getRowCount() > 5) ? 'ok' : '';", edt = true)
                    .takeIf { it == "ok" }
            }

            // The Start button, inside `use navigation`, selected in the tree: the caret goes to it.
            val selected = js(
                """
                $designer
                var t = st.getTree(); var path = null;
                for (var i = 0; i < t.getRowCount(); i++) if (t.getPathForRow(i).getLastPathComponent().getUserObject().getLine() == ${start + 1}) path = t.getPathForRow(i);
                t.setSelectionPath(path);
                String(ed.getEditor().getCaretModel().getLogicalPosition().line) + " " + st.getSelected().getProperties().size();
                """.trimIndent(),
                edt = true,
            )
            assertEquals("$start 1", selected)

            fun lineNow() = js("$designer\nlineText($start);")
            fun waitProps(what: String, ok: (String) -> Boolean) = waitFor(what, 60_000) {
                js("$designer\nvar s = st.getSelected(); s == null ? '' : String(s.getProperties());").takeIf(ok)
            }

            js("$designer\nlater(function () { st.addProperty('xalign', '0.5'); }); 'ok';")
            assertEquals("$startText xalign 0.5", lineNow())
            waitProps("xalign added") { it.contains("name=xalign, value=0.5") }

            js("$designer\nlater(function () { st.setProperty('xalign', '1.0'); }); 'ok';")
            assertEquals("$startText xalign 1.0", lineNow())
            waitProps("xalign changed") { it.contains("name=xalign, value=1.0") }

            js("$designer\nlater(function () { st.removeProperty('xalign'); }); 'ok';")
            assertEquals(startText, lineNow())
            waitProps("xalign removed") { it.isNotEmpty() && !it.contains("xalign") }
        } finally {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${screens.js()}");
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    var doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vf);
                    com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().reloadFromDisk(doc);
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                } }));
                "ok";
                """.trimIndent(),
            )
            assertEquals(original, Files.readString(screens))
        }
    }

    /**
     * The designer's layout editing: dragging the selected widget writes an offset, dropping a
     * palette widget between two buttons of a vbox puts its statement between theirs, double-click
     * adds after the selected statement, and the corner handle writes a size.
     */
    @Test
    fun tuc_screenDesignerDragDropAndResize() {
        val screens = projectDir!!.resolve("game/screens.rpy")
        val original = Files.readString(screens)
        val designer = """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${screens.js()}");
            var ed = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(vf);
            var d = ed != null ? ed.getPreviewEditor() : null;
            var st = d != null ? d.getStructure() : null;
            var doc = ed != null ? ed.getEditor().getDocument() : null;
            function lineText(n) { return String(doc.getText(new com.intellij.openapi.util.TextRange(doc.getLineStartOffset(n), doc.getLineEndOffset(n)))); }
            function find(start, from) { for (var i = from || 0; i < doc.getLineCount(); i++) if (lineText(i).trim().indexOf(start) == 0) return i; return -1; }
            function caret(n) { ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(n, 0)); }
            function mouse(id, x, y) {
                var c = d.getCanvasComponent();
                var buttons = id == java.awt.event.MouseEvent.MOUSE_RELEASED ? 0 : java.awt.event.InputEvent.BUTTON1_DOWN_MASK;
                c.dispatchEvent(new java.awt.event.MouseEvent(c, id, java.lang.System.currentTimeMillis(), buttons, x, y, 1, false, java.awt.event.MouseEvent.BUTTON1));
            }
            function drag(x, y, dx, dy) {
                mouse(java.awt.event.MouseEvent.MOUSE_PRESSED, x, y);
                mouse(java.awt.event.MouseEvent.MOUSE_DRAGGED, x + dx / 2, y + dy / 2);
                mouse(java.awt.event.MouseEvent.MOUSE_DRAGGED, x + dx, y + dy);
                mouse(java.awt.event.MouseEvent.MOUSE_RELEASED, x + dx, y + dy);
            }
            // Actions run as the IDE runs events: a script's own call on the EDT may not write.
            function act(f) { app.invokeAndWait(new java.lang.Runnable({ run: f })); }
            function selectedAt(start) { var s = st.getSelected(); var b = d.selectedBoxes(); return s != null && b.size() > 0 && lineText(s.getLine() - 1).trim().indexOf(start) == 0; }
        """.trimIndent()
        fun run(code: String, edt: Boolean = true): String = js("$designer\n$code", edt = edt)
        fun selectAndWait(start: String) {
            run("caret(find('$start')); 'ok';")
            waitFor("$start selected", 60_000) { run("selectedAt('$start') ? 'ok' : '';").takeIf { it == "ok" } }
        }
        try {
            run(
                """
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.openFile(com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${screens.js()}"), true);
                ed = fem.getSelectedEditor(vf); doc = ed.getEditor().getDocument();
                ed.setLayout(com.intellij.openapi.fileEditor.TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
                caret(find('screen main_menu'));
                'ok';
                """.trimIndent(),
            )
            waitFor("main_menu rendered", 180_000) {
                run("(d.getLastResult() != null && String(d.getLastScreen()) == 'main_menu' && st.getTree().getRowCount() > 5) ? 'ok' : '';").takeIf { it == "ok" }
            }

            // Drag the title's vbox (it has no position of its own): an offset, on a line of its block.
            val title = run("String(find('text \"[config.name!t]\"'));").toInt()
            run("caret($title - 1); 'ok';")
            waitFor("title vbox selected", 60_000) { run("(st.getSelected() != null && st.getSelected().getLine() == $title && d.selectedBoxes().size() > 0) ? 'ok' : '';").takeIf { it == "ok" } }
            run("act(function () { var p = d.pointOf(d.selectedBoxes().get(0)); drag(p.x, p.y, 40, 20); }); 'ok';", edt = false)
            val offset = run("lineText($title);").trim()
            assertTrue(offset, offset.matches(Regex("xoffset [1-9][0-9]* yoffset [1-9][0-9]*")))
            waitFor("the offset rendered", 60_000) { run("String(st.getSelected())").takeIf { it.contains("name=xoffset") } }

            // Drop a text button between Load and Preferences (navigation's vbox, through `use`).
            run(
                """
                act(function () {
                var bx = d.getLastResult().getBoxes(); var load = find('textbutton _("Load")') + 1; var prefs = find('textbutton _("Preferences")') + 1; var a = null, b = null;
                for (var i = 0; i < bx.size(); i++) { if (bx.get(i).getLine() == load) a = bx.get(i); if (bx.get(i).getLine() == prefs) b = bx.get(i); }
                d.dropWidget("Text button", a.getX() + 5, (a.getY() + a.getHeight() + b.getY()) / 2);
                });
                'ok';
                """.trimIndent(),
                edt = false,
            )
            assertEquals("textbutton \"Button\" action NullAction()", run("lineText(find('textbutton _(\"Preferences\")') - 1).trim();"))
            waitFor("the button in the tree", 60_000) {
                run("var found = false; var r = st.getTree().getRowCount(); for (var i = 0; i < r; i++) if (String(st.getTree().getPathForRow(i).getLastPathComponent().getUserObject().getLabel()) == 'textbutton \"Button\"') found = true; found ? 'ok' : '';")
                    .takeIf { it == "ok" }
            }

            // Double-click adds after the selected statement: a text after the title.
            selectAndWait("text \"[config.name!t]\"")
            run("act(function () { d.addWidget('Text'); }); 'ok';", edt = false)
            assertEquals("text \"Text\"", run("lineText(find('text _(\"Ren\\'Py') - 1).trim();"))

            // The title's corner handle, dragged: its size, in its block.
            waitFor("the text rendered", 60_000) { run("selectedAt('text \"[config.name!t]\"') && d.getLastResult().getBoxes().size() > 0 && find('text \"Text\"') > 0 ? 'ok' : '';").takeIf { it == "ok" } }
            Thread.sleep(1500)
            run(
                """
                act(function () {
                var b = d.selectedBoxes().get(0); var c = d.getCanvasComponent(); var r = d.getLastResult();
                var sc = Math.min((c.getWidth() - 16) / r.getWidth(), (c.getHeight() - 16) / r.getHeight());
                var p = d.pointOf(b);
                drag(Math.round(p.x + b.getWidth() * sc / 2), Math.round(p.y + b.getHeight() * sc / 2), 20, 10);
                });
                'ok';
                """.trimIndent(),
                edt = false,
            )
            val size = run("lineText(find('text \"[config.name!t]\"') + 1);").trim()
            assertTrue(size, size.matches(Regex("xsize [0-9]+ ysize [0-9]+")))
        } finally {
            run(
                """
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${screens.js()}");
                    var fdm = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance();
                    fdm.reloadFromDisk(fdm.getDocument(vf));
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                } }));
                "ok";
                """.trimIndent(),
                edt = false,
            )
            if (Files.readString(screens) != original) Files.writeString(screens, original)
            assertEquals(original, Files.readString(screens))
        }
    }

    /**
     * The designer's device and language: on a phone the caret's touch quick menu is the one drawn
     * (with its lines); on the desktop the status says which device shows it; French changes the
     * main menu's words. The picks are put back.
     */
    @Test
    fun tud_screenDesignerDevicesAndLanguages() {
        val screens = projectDir!!.resolve("game/screens.rpy")
        val lines = Files.readString(screens).removePrefix("\uFEFF").lines()
        val touch = lines.indexOfFirst { it.trim() == "variant \"touch\"" }
        val hbox = (touch until lines.size).first { lines[it].trim() == "hbox:" }
        val designer = """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${screens.js()}");
            var ed = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(vf);
            var d = ed != null ? ed.getPreviewEditor() : null;
            var Device = K("com.github.enerccio.renpy.designer.RenpyScreenPreview${'$'}Device");
            function device(name) { return Device.getMethod("valueOf", java.lang.String).invoke(null, name); }
        """.trimIndent()
        fun run(code: String): String = js("$designer\n$code", edt = true)
        fun waitRendered(what: String, check: String) = waitFor(what, 180_000) {
            run("var r = d.getLastResult(); (r != null && r.getBoxes && String(d.getLastScreen()) == 'quick_menu' && ($check)) ? 'ok' : '';")
                .takeIf { it == "ok" }
        }
        try {
            run(
                """
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.openFile(com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${screens.js()}"), true);
                ed = fem.getSelectedEditor(vf);
                ed.setLayout(com.intellij.openapi.fileEditor.TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
                ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition($hbox, 0));
                ed.getPreviewEditor().pick(device("DESKTOP"), null);
                'ok';
                """.trimIndent(),
            )
            // The desktop draws the other quick menu, and says how to see this one.
            waitRendered("the desktop's quick menu", "String(d.getStatusText()).indexOf('variant \"touch\"') >= 0")
            assertTrue(run("String(d.getStatusText());").contains("Android phone"))
            assertEquals("0", run("String(d.boxesAtCaret().size());"))

            // A phone: the touch one, the caret's hbox among its widgets.
            run("d.pick(device('PHONE'), null); 'ok';")
            waitRendered("the phone's quick menu", "d.boxesAtCaret().size() > 0")
            assertTrue(run("String(d.getStatusText());").contains("small phone touch"))

            // French: the languages are the game's, and the words change.
            run("d.pick(device('DESKTOP'), null); ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(${lines.indexOfFirst { it.startsWith("screen main_menu") }}, 0)); 'ok';")
            waitFor("main menu in English", 180_000) {
                run("var r = d.getLastResult(); (r != null && r.getBoxes && String(d.getLastScreen()) == 'main_menu' && r.getLanguages().contains('french')) ? 'ok' : '';").takeIf { it == "ok" }
            }
            val english = run("var i = d.getLastResult().getImage(); java.util.Arrays.hashCode(i.getRGB(0, 0, i.getWidth(), i.getHeight(), null, 0, i.getWidth())) + '';")
            run("d.pick(device('DESKTOP'), 'french'); 'ok';")
            waitFor("main menu in French", 180_000) {
                run("var i = d.getLastResult().getImage(); var h = java.util.Arrays.hashCode(i.getRGB(0, 0, i.getWidth(), i.getHeight(), null, 0, i.getWidth())) + ''; (h != '$english') ? 'ok' : '';")
                    .takeIf { it == "ok" }
            }
        } finally {
            js(
                """
                $designer
                if (d != null) d.pick(device("DESKTOP"), null);
                com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                "ok";
                """.trimIndent(),
                edt = true,
            )
        }
    }

    /**
     * The scene designer: `script.rpy` opens with a Scene view showing the scene at the caret as
     * Ren'Py draws it; clicking Sylvie puts the caret on the `show` that showed her, dragging her
     * writes her new position into that statement, and Ren'Py draws her there.
     */
    @Test
    fun tue_sceneDesignerShowsTheSceneAtTheCaret() {
        val script = projectDir!!.resolve("game/script.rpy")
        val original = Files.readString(script)
        val show = original.lines().indexOfFirst { it.trim() == "show sylvie green smile" }
        assertTrue(show >= 0)
        roomForTheEditor()
        val designer = """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${script.js()}");
            var ed = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(vf);
            var d = ed.getPreviewEditor();
            function mouse(id, sx, sy) { var p = d.pointOf(sx, sy); var c = d.getCanvasComponent();
              c.dispatchEvent(new java.awt.event.MouseEvent(c, id, java.lang.System.currentTimeMillis(), 0, p.x, p.y, 1, false, java.awt.event.MouseEvent.BUTTON1)); }
            function sylvie() { var r = d.getLastResult(); if (r == null || !r.getSprites) return null;
              var s = r.getSprites(); for (var i = 0; i < s.size(); i++) if (s.get(i).getTag() == "sylvie") return s.get(i); return null; }
        """.trimIndent()
        try {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${script.js()}");
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.closeFile(vf);
                fem.openFile(vf, true);
                var ed = fem.getSelectedEditor(vf);
                ed.setLayout(com.intellij.openapi.fileEditor.TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
                ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition($show, 4));
                String(ed.getPreviewEditor().getName());
                """.trimIndent(),
                edt = true,
            ).let { assertEquals("Scene", it) }

            val shown = waitFor("the scene rendered", 180_000) {
                js(
                    """
                    $designer
                    var r = d.getLastResult(); var s = sylvie();
                    r == null ? "" : !r.getSprites ? "failed: " + r.getMessage() : s == null ? "" :
                        String(s.getName()) + " at " + Math.round(s.getPosX()) + " by line " + d.statementOf(s).getLine();
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
            assertEquals("sylvie green smile at 640 by line ${show + 1}", shown)

            // A click on her (with the caret elsewhere) puts the caret on her statement.
            val clicked = js(
                """
                $designer
                ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(${show + 2}, 0));
                mouse(java.awt.event.MouseEvent.MOUSE_PRESSED, 640, 300);
                mouse(java.awt.event.MouseEvent.MOUSE_RELEASED, 640, 300);
                String(ed.getEditor().getCaretModel().getLogicalPosition().line);
                """.trimIndent(),
                edt = true,
            )
            assertEquals("$show", clicked)

            // Dragged 200 pixels left: the statement gets her position, and Ren'Py draws her there.
            val written = js(
                """
                $designer
                mouse(java.awt.event.MouseEvent.MOUSE_PRESSED, 640, 300);
                mouse(java.awt.event.MouseEvent.MOUSE_DRAGGED, 540, 300);
                mouse(java.awt.event.MouseEvent.MOUSE_RELEASED, 440, 300);
                var doc = ed.getEditor().getDocument();
                String(doc.getText().split("\n").slice($show, ${show + 2}).join("|"));
                """.trimIndent(),
                edt = true,
            )
            // 200 pixels of the screen, give or take the canvas's own (it is drawn scaled).
            val position = Regex("""^    show sylvie green smile:\|        xpos (0\.\d+) ypos 1\.0$""").find(written)
            assertNotNull(written, position)
            val xpos = position!!.groupValues[1].toDouble()
            assertEquals(440.0 / 1280, xpos, 0.004)
            val moved = waitFor("her new place drawn", 60_000) {
                js("$designer\nvar s = sylvie(); s != null && Math.round(s.getPosX()) != 640 ? String(s.getPosX()) : \"\";").takeIf { it.isNotEmpty() }
            }
            assertEquals(xpos * 1280, moved.toDouble(), 1.0)
        } finally {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${script.js()}");
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    var doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vf);
                    com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().reloadFromDisk(doc);
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                } }));
                "ok";
                """.trimIndent(),
            )
            assertEquals(original, Files.readString(script))
        }
    }

    /**
     * The Scene view with a camera and a layered image typed in (not saved), and the handles of
     * the caret's image: its corner zooms it, the one above turns it.
     */
    @Test
    fun tui_sceneDesignerZoomsTurnsAndFollowsTheCamera() {
        val script = projectDir!!.resolve("game/script.rpy")
        val original = Files.readString(script)
        val show = original.lines().indexOfFirst { it.trim() == "show sylvie green smile" }
        assertTrue(show >= 0)
        roomForTheEditor()
        val designer = """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${script.js()}");
            var ed = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(vf);
            var d = ed.getPreviewEditor();
            function mouseAt(id, x, y) { var c = d.getCanvasComponent();
              c.dispatchEvent(new java.awt.event.MouseEvent(c, id, java.lang.System.currentTimeMillis(), 0, Math.round(x), Math.round(y), 1, false, java.awt.event.MouseEvent.BUTTON1)); }
            function sprite(tag) { var r = d.getLastResult(); if (r == null || !r.getSprites) return null;
              var s = r.getSprites(); for (var i = 0; i < s.size(); i++) if (s.get(i).getTag() == tag) return s.get(i); return null; }
        """.trimIndent()
        try {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${script.js()}");
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.closeFile(vf);
                fem.openFile(vf, true);
                var ed = fem.getSelectedEditor(vf);
                ed.setLayout(com.intellij.openapi.fileEditor.TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
                var doc = ed.getEditor().getDocument();
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, new java.lang.Runnable({ run: function () {
                    // At the end: a layered image; before her show: a camera, and the layered image shown.
                    doc.insertString(doc.getTextLength(), "\nlayeredimage ide_li:\n    always:\n        Solid(\"#ff0000\", xysize=(200, 400))\n");
                    doc.insertString(doc.getLineStartOffset($show), "    camera:\n        zoom 1.25\n    show ide_li at left\n");
                } }));
                ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(${show + 3}, 4));
                String(doc.getText().split("\n")[${show + 3}]);
                """.trimIndent(),
                edt = true,
            ).let { assertEquals("    show sylvie green smile", it) }

            // Both drawn through the camera.
            val camera = waitFor("the scene through the camera", 180_000) {
                js(
                    """
                    $designer
                    var r = d.getLastResult(); var s = sprite("sylvie"); var li = sprite("ide_li");
                    r == null ? "" : !r.getSprites ? "failed: " + r.getMessage() : s == null || li == null ? "" :
                        "camera " + s.getMatrix().get(0) + ", layered " + Math.round(li.getWidth()) + "x" + Math.round(li.getHeight());
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
            assertEquals("camera 1.25, layered 250x500", camera)

            // Her corner dragged half as far again from her position point: zoom 1.5.
            val zoomed = js(
                """
                $designer
                var s = sprite("sylvie"); var h = d.handlesOf(s).getFirst();
                var pos = s.getScreenPos(); var p = d.pointOf(pos.getFirst(), pos.getSecond());
                mouseAt(java.awt.event.MouseEvent.MOUSE_PRESSED, h.x, h.y);
                mouseAt(java.awt.event.MouseEvent.MOUSE_DRAGGED, p.x + (h.x - p.x) * 1.2, p.y + (h.y - p.y) * 1.2);
                mouseAt(java.awt.event.MouseEvent.MOUSE_RELEASED, p.x + (h.x - p.x) * 1.5, p.y + (h.y - p.y) * 1.5);
                String(ed.getEditor().getDocument().getText().split("\n").slice(${show + 3}, ${show + 5}).join("|"));
                """.trimIndent(),
                edt = true,
            )
            val zoom = Regex("""^    show sylvie green smile:\|        zoom (\d\.\d+)$""").find(zoomed)
            assertNotNull(zoomed, zoom)
            assertEquals(1.5, zoom!!.groupValues[1].toDouble(), 0.03)
            val drawnZoom = waitFor("her zoom drawn", 60_000) {
                js("$designer\nvar s = sprite(\"sylvie\"); s != null && s.getZoom() != 1.0 ? String(s.getZoom()) : \"\";").takeIf { it.isNotEmpty() }
            }
            assertEquals(zoom.groupValues[1].toDouble(), drawnZoom.toDouble(), 0.001)

            // The handle above her turned a quarter clockwise about her centre: rotate 90.
            val turned = js(
                """
                $designer
                var s = sprite("sylvie"); var h = d.handlesOf(s).getSecond();
                var c = d.pointOf(s.getX() + s.getWidth() / 2, s.getY() + s.getHeight() / 2);
                var vx = h.x - c.x, vy = h.y - c.y;
                mouseAt(java.awt.event.MouseEvent.MOUSE_PRESSED, h.x, h.y);
                mouseAt(java.awt.event.MouseEvent.MOUSE_DRAGGED, c.x - vy * 0.7 + vx * 0.7, c.y + vx * 0.7 + vy * 0.7);
                mouseAt(java.awt.event.MouseEvent.MOUSE_RELEASED, c.x - vy, c.y + vx);
                String(ed.getEditor().getDocument().getText().split("\n").slice(${show + 3}, ${show + 6}).join("|"));
                """.trimIndent(),
                edt = true,
            )
            assertTrue(turned, Regex("""^    show sylvie green smile:\|        rotate (89|90|91)\.0\|        zoom 1\.\d+$""").matches(turned) ||
                Regex("""^    show sylvie green smile:\|        zoom 1\.\d+\|        rotate (89|90|91)\.0$""").matches(turned))
            waitFor("her turn drawn", 60_000) {
                js("$designer\nvar s = sprite(\"sylvie\"); s != null && Math.abs(s.getRotate()) > 80 ? String(s.getRotate()) : \"\";").takeIf { it.isNotEmpty() }
            }
        } finally {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${script.js()}");
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    var doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vf);
                    com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().reloadFromDisk(doc);
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                } }));
                "ok";
                """.trimIndent(),
            )
            assertEquals(original, Files.readString(script))
        }
    }

    /**
     * The ATL preview: a transform typed into `script.rpy` (not saved) plays on a silhouette and
     * on an image picked by name, for as long as it lasts; in a label, the scene at the caret
     * plays, an ATL block on a `show` included; a click on the picture goes to its line.
     */
    @Test
    fun tuf_atlPreviewPlaysTheAnimationAtTheCaret() {
        val script = projectDir!!.resolve("game/script.rpy")
        val original = Files.readString(script)
        val show = original.lines().indexOfFirst { it.trim() == "show sylvie green normal" }
        assertTrue(show >= 0)
        roomForTheEditor()
        val view = """
            var tw = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py ATL");
            var view = tw.getContentManager().getContent(0).getComponent();
            var editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedTextEditor();
            function find(c, type) { if (c instanceof type) return c; if (c.getComponents) { var cs = c.getComponents(); for (var i = 0; i < cs.length; i++) { var r = find(cs[i], type); if (r != null) return r; } } return null; }
            function edit(at, text, caretLine, caretColumn) {
              app.invokeAndWait(new java.lang.Runnable({ run: function () {
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, new java.lang.Runnable({ run: function () { editor.getDocument().insertString(at, text); } }));
                editor.getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(caretLine, caretColumn));
              } }));
            }
        """.trimIndent()
        fun rendered(after: Int): String = waitFor("an animation rendered", 180_000) {
            js(
                """
                $view
                var p = view.getPlan();
                (p != null && view.getRenders() > $after && view.getComplete()) ?
                    String(p.getKind() + " " + view.getFrames().size() + " " + view.getEnds() + " " + view.getError()) : "";
                """.trimIndent(),
            ).takeIf { it.isNotEmpty() }
        }
        fun renders(): Int = js("$view\nString(view.getRenders());").toInt()
        try {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${script.js()}");
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.closeFile(vf);
                fem.openTextEditor(new com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vf, 0), true);
                com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py ATL").show(null);
                "ok";
                """.trimIndent(),
                edt = true,
            )
            var before = renders()
            js(
                """
                $view
                edit(0, "transform ide_hop:\n    xalign 0.1 yalign 1.0\n    easein 0.5 yoffset -150\n    easeout 0.5 yoffset 0\n    linear 1.0 xalign 0.9\n\n", 2, 8);
                "ok";
                """.trimIndent(),
            )
            // Two seconds at 20 frames a second, then still.
            assertEquals("TRANSFORM 41 true null", rendered(before))

            before = renders()
            js("$view\nvar f = find(view, com.intellij.ui.components.JBTextField); f.setText('sylvie green smile'); f.postActionEvent(); 'ok';", edt = true)
            assertEquals("TRANSFORM 41 true null", rendered(before))
            assertEquals("show sylvie green smile at ide_hop", js("$view\nString(view.getPlan().getStatements().get(1).getText());"))
            js("$view\nvar f = find(view, com.intellij.ui.components.JBTextField); f.setText(''); f.postActionEvent(); 'ok';", edt = true)

            // In the label: the scene at the caret, with a block typed on Sylvie's show.
            before = renders()
            val line = show + 6
            js(
                """
                $view
                edit(editor.getDocument().getLineEndOffset($line), ":\n        xalign 0.0\n        linear 1.5 xalign 0.7", ${line + 2}, 8);
                "ok";
                """.trimIndent(),
            )
            assertEquals("SCENE 31 true null", rendered(before))
            val navigated = js(
                """
                $view
                editor.getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(0, 0));
                view.navigate();
                String(editor.getCaretModel().getLogicalPosition().line);
                """.trimIndent(),
                edt = true,
            )
            assertEquals("$line", navigated)
        } finally {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${script.js()}");
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    var doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vf);
                    com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().reloadFromDisk(doc);
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                    com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py ATL").hide(null);
                } }));
                "ok";
                """.trimIndent(),
            )
            assertEquals(original, Files.readString(script))
        }
    }

    /**
     * Stepping through a label in the ATL window: from The Question's first scene to its `with
     * fade`, which plays from black; then the next scene, and its fade from the lecture hall.
     */
    @Test
    fun tug_atlStepsThroughALabelWithTransitions() {
        val script = projectDir!!.resolve("game/script.rpy")
        val lines = Files.readString(script).lines()
        val first = lines.indexOfFirst { it.trim() == "scene bg lecturehall" }
        val uni = lines.indexOfFirst { it.trim() == "scene bg uni" }
        assertTrue(first >= 0 && uni > first)
        roomForTheEditor()
        val view = """
            var tw = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py ATL");
            var view = tw.getContentManager().getContent(0).getComponent();
            var editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedTextEditor();
        """.trimIndent()
        fun renders(): Int = js("$view\nString(view.getRenders());").toInt()
        fun stepped(forward: Boolean): String {
            val before = renders()
            // As a click does: on the EDT, with the write-intent lock.
            js("$view\nvar r = null; app.invokeAndWait(new java.lang.Runnable({ run: function () { r = view.step($forward); } })); String(r);").let { assertEquals("true", it) }
            return waitFor("the step rendered", 180_000) {
                js(
                    """
                    $view
                    var p = view.getPlan();
                    (p != null && view.getRenders() > $before && view.getComplete()) ?
                        String((editor.getCaretModel().getLogicalPosition().line + 1) + " " + p.getTitle() + " " + view.getFrames().size() + " " + view.getError()) : "";
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
        }
        try {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${script.js()}");
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.closeFile(vf);
                var ed = fem.openTextEditor(new com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vf, $first, 4), true);
                com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py ATL").show(null);
                "ok";
                """.trimIndent(),
                edt = true,
            )
            // `fade` is half a second out, half a second in: 21 frames.
            assertEquals("${first + 2} fade at line ${first + 2} 21 null", stepped(true))
            assertEquals("${uni + 1} the scene at line ${uni + 1} 1 null", stepped(true))
            assertEquals("${uni + 2} fade at line ${uni + 2} 21 null", stepped(true))
            // From the lecture hall (the scene when the game last waited), not from black.
            val fade = js(
                """
                $view
                var f = view.getFrames(); var a = f.get(0), b = f.get(f.size() - 1);
                var same = 0; for (var x = 0; x < a.getWidth(); x += 16) for (var y = 0; y < a.getHeight(); y += 16) if (a.getRGB(x, y) == b.getRGB(x, y)) same++;
                String(view.getPlan().getOld() + " " + (a.getRGB(a.getWidth() / 2, a.getHeight() / 2) & 0xffffff) + " " + same);
                """.trimIndent(),
            ).split(" ")
            assertEquals("2", fade[0])
            assertTrue("the first frame is black", fade[1] != "0")
            assertTrue("the first frame is the new scene", fade[2].toInt() < 50)
            assertEquals("${uni + 1} the scene at line ${uni + 1} 1 null", stepped(false))
        } finally {
            js(
                """
                var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${script.js()}");
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                    com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Ren'Py ATL").hide(null);
                } }));
                "ok";
                """.trimIndent(),
            )
        }
    }

    /**
     * The imagemap editor: with an imagemap selected, a drag draws a hotspot (its rectangle in the
     * imagemap's pixels); a selected hotspot dragged moves its rectangle.
     */
    @Test
    fun tuh_screenDesignerDrawsAndMovesHotspots() {
        val map = projectDir!!.resolve("game/ide_map.rpy")
        Files.writeString(
            map,
            """
            screen ide_map():
                imagemap:
                    ground "gui/main_menu.png"
                    hover "gui/game_menu.png"
                    hotspot (100, 100, 200, 100) action NullAction()
            """.trimIndent() + "\n",
        )
        js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${map.js()}"); "ok";""")
        roomForTheEditor()
        val designer = """
            var vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${map.js()}");
            var ed = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedEditor(vf);
            var d = ed != null ? ed.getPreviewEditor() : null;
            var st = d != null ? d.getStructure() : null;
            var doc = ed != null ? ed.getEditor().getDocument() : null;
            function lineText(n) { return String(doc.getText(new com.intellij.openapi.util.TextRange(doc.getLineStartOffset(n), doc.getLineEndOffset(n)))); }
            function caret(n) { ed.getEditor().getCaretModel().moveToLogicalPosition(new com.intellij.openapi.editor.LogicalPosition(n, 4)); }
            function mouse(id, p) {
                var c = d.getCanvasComponent();
                var buttons = id == java.awt.event.MouseEvent.MOUSE_RELEASED ? 0 : java.awt.event.InputEvent.BUTTON1_DOWN_MASK;
                c.dispatchEvent(new java.awt.event.MouseEvent(c, id, java.lang.System.currentTimeMillis(), buttons, p.x, p.y, 1, false, java.awt.event.MouseEvent.BUTTON1));
            }
            function drag(x1, y1, x2, y2) {
                mouse(java.awt.event.MouseEvent.MOUSE_PRESSED, d.pointAt(x1, y1));
                mouse(java.awt.event.MouseEvent.MOUSE_DRAGGED, d.pointAt((x1 + x2) / 2, (y1 + y2) / 2));
                mouse(java.awt.event.MouseEvent.MOUSE_DRAGGED, d.pointAt(x2, y2));
                mouse(java.awt.event.MouseEvent.MOUSE_RELEASED, d.pointAt(x2, y2));
            }
            function act(f) { app.invokeAndWait(new java.lang.Runnable({ run: f })); }
        """.trimIndent()
        fun run(code: String, edt: Boolean = true): String = js("$designer\n$code", edt = edt)
        fun rect(line: String): List<Int> =
            Regex("""hotspot \((-?\d+), (-?\d+), (-?\d+), (-?\d+)\)""").find(line)!!.groupValues.drop(1).map { it.toInt() }
        try {
            run(
                """
                var fem = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
                fem.openFile(vf, true);
                ed = fem.getSelectedEditor(vf); doc = ed.getEditor().getDocument();
                ed.setLayout(com.intellij.openapi.fileEditor.TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
                caret(1);
                'ok';
                """.trimIndent(),
            )
            waitFor("the imagemap selected", 180_000) {
                run("(d.getLastResult() != null && d.getLastResult().getBoxes && st.getSelected() != null && String(st.getSelected().getKind()) == 'imagemap' && d.selectedBoxes().size() > 0) ? 'ok' : '';")
                    .takeIf { it == "ok" }
            }
            run("act(function () { drag(600, 300, 800, 400); }); 'ok';", edt = false)
            val drawn = rect(run("lineText(5);"))
            // From (600, 300) to (800, 400), give or take the canvas's pixels.
            assertTrue(drawn.toString(), drawn.zip(listOf(600, 300, 200, 100)).all { (a, b) -> kotlin.math.abs(a - b) <= 3 })
            assertTrue(run("lineText(5);").trim().endsWith("action NullAction()"))

            // The first hotspot, selected and dragged 50 pixels right: its rectangle moves.
            run("caret(4); 'ok';")
            waitFor("the hotspot selected", 60_000) {
                run("(st.getSelected() != null && String(st.getSelected().getKind()) == 'hotspot' && d.selectedBoxes().size() > 0) ? 'ok' : '';").takeIf { it == "ok" }
            }
            run("act(function () { drag(200, 150, 250, 150); }); 'ok';", edt = false)
            val moved = rect(run("lineText(4);"))
            assertTrue(moved.toString(), kotlin.math.abs(moved[0] - 150) <= 3 && kotlin.math.abs(moved[1] - 100) <= 3 && moved[2] == 200 && moved[3] == 100)
        } finally {
            run(
                """
                app.invokeAndWait(new java.lang.Runnable({ run: function () {
                    var fdm = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance();
                    fdm.reloadFromDisk(fdm.getDocument(vf));
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf);
                } }));
                "ok";
                """.trimIndent(),
                edt = false,
            )
            Files.deleteIfExists(map)
            Files.deleteIfExists(projectDir!!.resolve("game/ide_map.rpyc"))
            js("""com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${projectDir.js()}/game").refresh(false, true); "ok";""")
        }
    }

    /**
     * The SDK's standard library is compiled only; with CPython's sources installed the debugger
     * steps from a game script into `json.dumps` and stops at a breakpoint set in `json/encoder.py`.
     */
    @Test
    fun tv_debuggerStepsIntoTheStandardLibrary() {
        stopDebugSessions()
        val stdlib = "K(\"com.github.enerccio.renpy.debug.RenpyStdlibSources\").getField(\"INSTANCE\").get(null)"
        val dir = Path.of(js("""String($stdlib.getDir().toString());"""))
        System.getProperty("ui.cpythonTgz")?.let { tgz ->
            Files.createDirectories(dir)
            val target = dir.resolve(Path.of(tgz).fileName.toString())
            if (!Files.exists(target)) Files.copy(Path.of(tgz), target)
        }
        val installed = js(
            """
            var sdk = project.getService(K("com.github.enerccio.renpy.project.RenpyProjectSettings")).getSdk();
            var m = $stdlib.install(sdk, null);
            String(m.getPython() + " " + m.getKept() + " " + $stdlib.mirror(sdk.getHome()).toString());
            """.trimIndent(),
        )
        println("stdlib sources: $installed")
        val mirror = Path.of(installed.split(" ", limit = 3)[2])
        val jsonInit = mirror.resolve("lib/python3.12/json/__init__.py")
        val encoder = mirror.resolve("lib/python3.12/json/encoder.py")
        assertTrue(Files.isRegularFile(jsonInit) && Files.isRegularFile(encoder))
        val encoderLines = Files.readAllLines(encoder)
        val encodeDef = encoderLines.indexOfFirst { it.trim() == "def encode(self, o):" }
        val encodeBody = (encodeDef until encoderLines.size).first { encoderLines[it].trim().startsWith("if isinstance(o, str):") }
        val initLines = Files.readAllLines(jsonInit)
        val dumpsDef = initLines.indexOfFirst { it.startsWith("def dumps(") }
        val dumpsEnd = (dumpsDef + 1 until initLines.size).first { initLines[it].startsWith("def ") }

        val game = projectDir!!.resolve("game")
        val source = game.resolve("zz_stdlib.rpy")
        Files.writeString(
            source,
            """
            init python:
                import json

            label zz_stdlib:
                ${'$'} zz_json = json.dumps(41)
                "[zz_json]"
                return
            """.trimIndent() + "\n",
        )
        val where = """
            var s = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession();
            var pos = s == null ? null : s.getCurrentPosition();
            (s != null && s.isSuspended() && pos != null) ? (String(pos.getFile().getPath()) + ":" + (pos.getLine() + 1)) : "";
        """.trimIndent()
        try {
            // The VFS learns of both files first, off the EDT.
            js(
                """
                var lfs = com.intellij.openapi.vfs.LocalFileSystem.getInstance();
                String(lfs.refreshAndFindFileByPath("${source.js()}") != null && lfs.refreshAndFindFileByPath("${encoder.js()}") != null);
                """.trimIndent(),
            ).let { assertEquals("true", it) }
            js(
                """
                var util = com.intellij.xdebugger.XDebuggerUtil.getInstance();
                var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
                var lfs = com.intellij.openapi.vfs.LocalFileSystem.getInstance();
                var script = lfs.findFileByPath("${source.js()}");
                var py = util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyPythonBreakpointType"));
                app.runWriteAction(new java.lang.Runnable({ run: function () {
                    var all = bm.getAllBreakpoints();
                    for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                    bm.addLineBreakpoint(py, script.getUrl(), 4, null);
                } }));
                var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.run.RenpyRunConfigurationType"));
                var rm = com.intellij.execution.RunManager.getInstance(project);
                var settings = rm.createConfiguration("UI test: stdlib", type.getFactory());
                settings.getConfiguration().setCommand(K("com.github.enerccio.renpy.run.RenpyCommand").getField("RUN").get(null));
                settings.getConfiguration().setWarp("game/zz_stdlib.rpy:5");
                rm.addConfiguration(settings);
                // A configuration that fails its check opens its dialog and waits: fail here instead.
                var problem = null; app.runReadAction(new java.lang.Runnable({ run: function () { try { settings.getConfiguration().checkConfiguration(); } catch (e) { if (e.javaException instanceof com.intellij.execution.configurations.RuntimeConfigurationError) problem = String(e.javaException.getMessage()); } } }));
            if (problem != null) throw new Error("The run configuration is not valid: " + problem);
                com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance());
                "ok";
                """.trimIndent(),
                edt = true,
            )
            val first = waitFor("breakpoint on the json.dumps line", 180_000) { js(where).takeIf { it.isNotEmpty() } }
            assertEquals("${source.js()}:5", first)

            // Step Into lands in json.dumps, in the downloaded source. Under warp Ren'Py stops on the
            // line once before it runs it (Step Into from there goes into Ren'Py), so it may take a
            // resume to the line's second stop.
            var at = first
            var inDumps = ""
            for (attempt in 0 until 3) {
                js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().stepInto(); "ok";""", edt = true)
                inDumps = waitFor("step into json.dumps", 60_000) { js(where).takeIf { it.isNotEmpty() && it != at } }
                println("stepped into: $inDumps")
                if (inDumps.startsWith("${jsonInit.js()}:")) break
                js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().resume(); "ok";""", edt = true)
                Thread.sleep(1500)
                at = waitFor("the json.dumps line again", 60_000) { js(where).takeIf { it.isNotEmpty() } }
                assertEquals("${source.js()}:5", at)
            }
            assertTrue(inDumps, inDumps.startsWith("${jsonInit.js()}:"))
            val line = inDumps.substringAfterLast(":").toInt()
            assertTrue(inDumps, line - 1 in dumpsDef until dumpsEnd)

            // A breakpoint set in the source stops the game where the SDK's compiled module runs.
            // (Set only now: Ren'Py encodes JSON itself while it starts.)
            js(
                """
                var util = com.intellij.xdebugger.XDebuggerUtil.getInstance();
                var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
                var enc = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath("${encoder.js()}");
                var plain = util.findBreakpointType(K("com.jetbrains.python.debugger.PyLineBreakpointType"));
                app.runWriteAction(new java.lang.Runnable({ run: function () { bm.addLineBreakpoint(plain, enc.getUrl(), $encodeBody, null); } }));
                "ok";
                """.trimIndent(),
                edt = true,
            )
            Thread.sleep(1000)
            js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().resume(); "ok";""", edt = true)
            val inEncode = waitFor("breakpoint in JSONEncoder.encode", 60_000) { js(where).takeIf { it.isNotEmpty() && it != inDumps } }
            assertEquals("${encoder.js()}:${encodeBody + 1}", inEncode)
            val value = js(
                """
                var p2 = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().getDebugProcess();
                String(p2.evaluate("o", false, false).getValue());
                """.trimIndent(),
            )
            assertEquals("41", value)
        } finally {
            stopDebugSessions()
            Files.deleteIfExists(source)
            Files.deleteIfExists(game.resolve("zz_stdlib.rpyc"))
            js(
                """
                var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
                app.runWriteAction(new java.lang.Runnable({ run: function () {
                    var all = bm.getAllBreakpoints();
                    for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                } }));
                "ok";
                """.trimIndent(),
                edt = true,
            )
        }
    }

    /**
     * A script the game has only compiled: the IDE shows it decompiled, read-only, and the debugger
     * stops at breakpoints set in that copy and steps through it.
     */
    @Test
    fun tw_debuggerStepsThroughADecompiledScript() {
        stopDebugSessions()
        val game = projectDir!!.resolve("game")
        val source = game.resolve("zz_compiled.rpy")
        val compiled = game.resolve("zz_compiled.rpyc")
        Files.writeString(
            source,
            """
            init python:
                def zz_compiled_f():
                    zz_x = 41
                    return zz_x + 1

            label zz_compiled:
                ${'$'} zz_compiled_value = zz_compiled_f()
                "Compiled only: [zz_compiled_value]"
                return
            """.trimIndent() + "\n",
        )
        try {
            // Ren'Py compiles it; then only the .rpyc is left.
            val os = System.getProperty("os.name")
            val platform = when {
                os.startsWith("Windows") -> "py3-windows-x86_64"
                os.startsWith("Mac") -> "py3-mac-universal"
                System.getProperty("os.arch") == "aarch64" -> "py3-linux-aarch64"
                else -> "py3-linux-x86_64"
            }
            val launcher = sdkHome!!.resolve("lib").resolve(platform).resolve(if (os.startsWith("Windows")) "renpy.exe" else "renpy")
            val compile = ProcessBuilder(launcher.toString(), projectDir.toString(), "compile").redirectErrorStream(true).start()
            val compileOutput = compile.inputStream.bufferedReader().readText()
            assertEquals(compileOutput, 0, compile.waitFor())
            assertTrue(compileOutput, Files.isRegularFile(compiled))
            Files.delete(source)
            js("""var g = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${game.js()}"); com.intellij.openapi.vfs.VfsUtil.markDirty(true, false, g); g.refresh(false, true); "ok";""")

            val copy = waitFor("decompiled zz_compiled.rpy", 120_000) {
                js(
                    """
                    var d = project.getService(K("com.github.enerccio.renpy.decompile.RenpyDecompiledScripts"));
                    var f = d.decompiledFor("${game.js()}/zz_compiled.rpy");
                    f == null ? "" : String(f.toString()).replace(/\\/g, "/");
                    """.trimIndent(),
                ).takeIf { it.isNotEmpty() }
            }
            println("decompiled copy: $copy")
            val lines = Files.readAllLines(Path.of(copy))
            assertEquals("label zz_compiled:", lines[5].trim())
            assertEquals("zz_x = 41", lines[2].trim())
            assertFalse(Files.isWritable(Path.of(copy)))

            // A Python breakpoint and a statement breakpoint in the copy; warp to the label.
            js(
                """
                var util = com.intellij.xdebugger.XDebuggerUtil.getInstance();
                var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
                var copy = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("$copy");
                app.runWriteAction(new java.lang.Runnable({ run: function () {
                    var all = bm.getAllBreakpoints();
                    for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                    bm.addLineBreakpoint(util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyPythonBreakpointType")), copy.getUrl(), 6, null);
                    bm.addLineBreakpoint(util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyPythonBreakpointType")), copy.getUrl(), 2, null);
                    bm.addLineBreakpoint(util.findBreakpointType(K("com.github.enerccio.renpy.debug.RenpyStatementBreakpointType")), copy.getUrl(), 7, null);
                } }));
                var type = com.intellij.execution.configurations.ConfigurationTypeUtil.findConfigurationType(K("com.github.enerccio.renpy.run.RenpyRunConfigurationType"));
                var rm = com.intellij.execution.RunManager.getInstance(project);
                var settings = rm.createConfiguration("UI test: decompiled", type.getFactory());
                settings.getConfiguration().setCommand(K("com.github.enerccio.renpy.run.RenpyCommand").getField("RUN").get(null));
                settings.getConfiguration().setWarp("game/zz_compiled.rpy:7");
                rm.addConfiguration(settings);
                // A configuration that fails its check opens its dialog and waits: fail here instead.
                var problem = null; app.runReadAction(new java.lang.Runnable({ run: function () { try { settings.getConfiguration().checkConfiguration(); } catch (e) { if (e.javaException instanceof com.intellij.execution.configurations.RuntimeConfigurationError) problem = String(e.javaException.getMessage()); } } }));
            if (problem != null) throw new Error("The run configuration is not valid: " + problem);
                com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance());
                "ok";
                """.trimIndent(),
                edt = true,
            )
            val where = """
                var s = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession();
                var pos = s == null ? null : s.getCurrentPosition();
                (s != null && s.isSuspended() && pos != null) ? (String(pos.getFile().getPath()) + ":" + (pos.getLine() + 1)) : "";
            """.trimIndent()
            val first = waitFor("Python breakpoint in the decompiled script", 180_000) { js(where).takeIf { it.isNotEmpty() } }
            assertEquals("$copy:7", first)

            // Into the function, defined in the copy. Under warp Ren'Py runs that `$` line twice,
            // so the breakpoint on it can stop again first (as it does with the source).
            var inside = first
            for (i in 0 until 3) {
                if (inside != "$copy:7") break
                js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().resume(); "ok";""", edt = true)
                Thread.sleep(1500)
                inside = waitFor("next stop", 60_000) { js(where).takeIf { it.isNotEmpty() } }
            }
            assertEquals("$copy:3", inside)
            // Stepping over goes to the function's next line, in the copy.
            js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().stepOver(false); "ok";""", edt = true)
            val stepped = waitFor("step over in zz_compiled_f", 60_000) { js(where).takeIf { it.isNotEmpty() && it != inside } }
            assertEquals("$copy:4", stepped)

            js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().resume(); "ok";""", edt = true)
            val second = waitFor("statement breakpoint in the decompiled script", 120_000) {
                js(where).takeIf { it.isNotEmpty() && it != stepped && it != inside && it != first }
            }
            assertEquals("$copy:8", second)
            val value = js(
                """
                var p2 = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().getDebugProcess();
                String(p2.evaluate("zz_compiled_value", false, false).getValue());
                """.trimIndent(),
            )
            assertEquals("42", value)
            js("""com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession().stop(); "ok";""", edt = true)
            waitFor("game process gone", 30_000) { gameProcesses().isEmpty().takeIf { it } }
        } finally {
            stopDebugSessions()
            Files.deleteIfExists(source)
            Files.deleteIfExists(compiled)
            js("""var g = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath("${game.js()}"); com.intellij.openapi.vfs.VfsUtil.markDirty(true, false, g); g.refresh(false, true); "ok";""")
            js(
                """
                var bm = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getBreakpointManager();
                app.runWriteAction(new java.lang.Runnable({ run: function () {
                    var all = bm.getAllBreakpoints();
                    for (var i = 0; i < all.length; i++) if (all[i] instanceof com.intellij.xdebugger.breakpoints.XLineBreakpoint) bm.removeBreakpoint(all[i]);
                } }));
                "ok";
                """.trimIndent(),
                edt = true,
            )
            waitFor("decompiled copy removed", 60_000) {
                js(
                    """
                    var d = project.getService(K("com.github.enerccio.renpy.decompile.RenpyDecompiledScripts"));
                    d.decompiledFor("${game.js()}/zz_compiled.rpy") == null ? "gone" : "";
                    """.trimIndent(),
                ).takeIf { it == "gone" }
            }
        }
    }

    private fun closeProject(basePath: String) {
        js(
            """
            var ps = com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects();
            for (var i = 0; i < ps.length; i++) if (String(ps[i].getBasePath()) == "${basePath.js()}") {
                var p = ps[i];
                app.invokeLater(new java.lang.Runnable({ run: function () {
                    com.intellij.openapi.project.ex.ProjectManagerEx.getInstanceEx().closeAndDispose(p);
                } }), com.intellij.openapi.application.ModalityState.nonModal());
            }
            "";
            """.trimIndent(),
        )
        waitFor("project closed", 60_000) { projectSetup(basePath).takeIf { it.isEmpty() } }
    }

    /** File | New Project | Ren'Py game: the new game ends up with its interpreter, Run configuration and exclusions. */
    @Test
    fun tx_newProjectIsSetUpOnceConfigured() {
        val dir = Files.createTempDirectory("renpy-new").resolve("New Game")
        val base = dir.toString()
        try {
            js(
                """
                var list = com.intellij.openapi.extensions.ExtensionPointName.create("com.intellij.directoryProjectGenerator").getExtensionList();
                var gen = null;
                for (var i = 0; i < list.size(); i++) if (String(list.get(i).getName()) == "Ren'Py game") gen = list.get(i);
                // Another project is open: open the new one in its own window without asking.
                var general = com.intellij.ide.GeneralSettings.getInstance();
                java.lang.System.setProperty("renpy.ui.confirmOpen", String(general.getConfirmOpenNewProject()));
                general.setConfirmOpenNewProject(com.intellij.ide.GeneralSettings.OPEN_PROJECT_NEW_WINDOW);
                app.invokeLater(new java.lang.Runnable({ run: function () {
                    var peer = gen.createPeer();
                    peer.getComponent();
                    // As the New Project dialog's Create button does: inside an action.
                    var section = com.intellij.util.SlowOperations.startSection(com.intellij.util.SlowOperations.ACTION_PERFORM);
                    try {
                        com.intellij.ide.util.projectWizard.AbstractNewProjectStep.doGenerateProject(null, "${base.js()}", gen, peer.getSettings());
                    } finally {
                        section.finish();
                    }
                } }), com.intellij.openapi.application.ModalityState.nonModal());
                "";
                """.trimIndent(),
            )
            val setup = try {
                waitFor("new project set up", 300_000) {
                    // The setup's last step opens script.rpy; it reads the flag first, so wait for the end.
                    projectSetup(base).takeIf { it.contains("pending=false") && it.contains("python=bundled") && it.contains("open=script.rpy") }
                }
            } catch (e: AssertionError) {
                println("new project, not set up: " + projectSetup(base))
                throw e
            }
            println("new project: $setup")
            Thread.sleep(15_000)
            val later = projectSetup(base)
            println("new project, 15 s later: $later")
            assertEquals(setup, later)
            assertTrue(later, later.contains("excluded=game/cache,game/saves,game/tl/None;"))
            assertTrue(later, later.contains("runs=Run game;") && later.contains("open=script.rpy"))
        } finally {
            closeProject(base)
            js(
                """
                var was = java.lang.System.getProperty("renpy.ui.confirmOpen");
                if (was != null) com.intellij.ide.GeneralSettings.getInstance().setConfirmOpenNewProject(java.lang.Integer.parseInt(was));
                "";
                """.trimIndent(),
            )
            dir.parent.toFile().deleteRecursively()
        }
    }

    /** Reopened from the cached project model, the game gets back an exclusion missing from its project files. */
    @Test
    fun ty_reopenedProjectKeepsItsSetup() {
        val base = projectDir!!.toRealPath().toString()
        js(
            """
            var module = com.intellij.openapi.module.ModuleManager.getInstance(project).getModules()[0];
            app.invokeLater(new java.lang.Runnable({ run: function () {
                com.intellij.openapi.roots.ModuleRootModificationUtil.updateModel(module, new com.intellij.util.Consumer({ consume: function (model) {
                    var entries = model.getContentEntries();
                    for (var e = 0; e < entries.length; e++) {
                        var folders = entries[e].getExcludeFolders();
                        for (var f = 0; f < folders.length; f++) if (String(folders[f].getUrl()).endsWith("/game/cache")) entries[e].removeExcludeFolder(folders[f]);
                    }
                } }));
            } }), com.intellij.openapi.application.ModalityState.nonModal());
            "";
            """.trimIndent(),
        )
        waitFor("exclusion removed", 30_000) { projectSetup(base).takeIf { it.isNotEmpty() && !it.contains("game/cache") } }
        closeProject(base)
        val iml = Files.list(projectDir.resolve(".idea")).use { files -> files.filter { it.toString().endsWith(".iml") }.toList() }
        assertTrue("saved without the exclusion: $iml", iml.isNotEmpty() && iml.none { Files.readString(it).contains("game/cache") })

        js(
            """
            app.invokeLater(new java.lang.Runnable({ run: function () {
                com.intellij.ide.impl.ProjectUtil.openOrImport(java.nio.file.Path.of("${base.js()}"), null, true);
            } }), com.intellij.openapi.application.ModalityState.nonModal());
            "";
            """.trimIndent(),
        )
        val setup = waitFor("reopened project set up", 300_000) { projectSetup(base).takeIf { it.contains("game/cache") } }
        println("reopened: $setup")
        Thread.sleep(15_000)
        val later = projectSetup(base)
        println("reopened, 15 s later: $later")
        assertTrue(later, later.contains("excluded=game/cache,game/saves,game/tl/None;"))
    }

    @Test
    fun tz_newProjectWizardMakesAGame() {
        val dir = Files.createTempDirectory("renpy-wizard").resolve("Wizard Game")
        val result = js(
            """
            var holder = [""];
            app.invokeAndWait(new java.lang.Runnable({ run: function () {
                var list = com.intellij.openapi.extensions.ExtensionPointName.create("com.intellij.directoryProjectGenerator").getExtensionList();
                var gen = null;
                for (var i = 0; i < list.size(); i++) if (String(list.get(i).getName()) == "Ren'Py game") gen = list.get(i);
                if (gen == null) { holder[0] = "generator not registered"; return; }
                var peer = gen.createPeer();
                peer.getComponent();
                var settings = peer.getSettings();
                holder[0] = String(settings.getSdk() == null ? "no sdk" : settings.getSdk().getName()) + "|" + String(peer.validate() == null)
                    + "|" + settings.getWidth() + "x" + settings.getHeight();
                holder.push(settings);
            } }), com.intellij.openapi.application.ModalityState.nonModal());
            if (holder.length > 1) {
                var s = holder[1];
                K("com.github.enerccio.renpy.newproject.RenpyProjectGenerator").getField("Companion").get(null)
                    .generate(s.getSdk(), java.nio.file.Path.of("${dir.js()}"), s);
            }
            holder[0];
            """.trimIndent(),
        )
        println("wizard: $result")
        assertTrue(result, result.matches(Regex("Ren'Py [0-9.]+\\|true\\|1920x1080")))
        assertTrue(Files.isRegularFile(dir.resolve("game/script.rpy")))
        dir.parent.toFile().deleteRecursively()
    }

    /** Waits for the current debug session to suspend and returns `file:line` (1-based) of the stop. */
    private fun waitForStop(what: String): String = waitFor(what, 180_000) {
        js(
            """
            var s = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getCurrentSession();
            var pos = s == null ? null : s.getCurrentPosition();
            (s != null && s.isSuspended() && pos != null) ? (pos.getFile().getName() + ":" + (pos.getLine() + 1)) : "";
            """.trimIndent(),
        ).takeIf { it.isNotEmpty() }
    }

    /** Stops every debug session (a failed test can leave one suspended) and waits for the games to end. */
    private fun stopDebugSessions() {
        js(
            """
            var ss = com.intellij.xdebugger.XDebuggerManager.getInstance(project).getDebugSessions();
            for (var i = 0; i < ss.length; i++) ss[i].stop();
            "ok";
            """.trimIndent(),
            edt = true,
        )
        waitFor("debug sessions stopped", 30_000) {
            js("""String(com.intellij.xdebugger.XDebuggerManager.getInstance(project).getDebugSessions().length);""").takeIf { it == "0" }
        }
        waitFor("game process gone", 30_000) { gameProcesses().isEmpty().takeIf { it } }
    }

    /** Presses Stop on everything (destroyProcess, as the Stop button does) and checks the game is gone. */
    /**
     * Hides the tool windows earlier tests left open (run console, assets, outline…), whose sizes
     * the IDE keeps across rounds: with them a designer's preview can shrink to a few pixels.
     */
    private fun roomForTheEditor() {
        js(
            """
            var twm = com.intellij.openapi.wm.ToolWindowManager.getInstance(project);
            var ids = twm.getToolWindowIds();
            for (var i = 0; i < ids.length; i++) { var t = twm.getToolWindow(ids[i]); if (t != null && t.isVisible()) t.hide(null); }
            "ok";
            """.trimIndent(),
            edt = true,
        )
    }

    private fun stopAll() {
        js("""var r = running(); for (var i = 0; i < r.length; i++) r[i].destroyProcess(); "ok";""", edt = true)
        waitFor("game process gone", 20_000) { gameProcesses().isEmpty().takeIf { it } }
        assertEquals("0", js("""String(running().length);"""))
    }
}

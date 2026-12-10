package com.github.enerccio.renpy.run

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Files
import java.nio.file.Path

/**
 * Starts the SDK's platform binary directly, as `renpy.sh` / `renpy.exe` would:
 * `lib/py3-<platform>/renpy <game base> <command> [--warp file:line] [extra args]`.
 */
class RenpyRunState(private val configuration: RenpyRunConfiguration, environment: ExecutionEnvironment) :
    CommandLineState(environment) {

    /** Extra environment for a debug run (see [com.github.enerccio.renpy.debug.RenpyDebugRunner]). */
    var debugEnvironment: Map<String, String> = emptyMap()

    fun buildCommandLine(): GeneralCommandLine {
        val sdk = RenpyProjectSettings.getInstance(configuration.project).sdk
            ?: throw ExecutionException("No Ren'Py SDK is selected for this project")
        val base = configuration.resolveGameBase() ?: throw ExecutionException("No game folder found")
        val cmd = GeneralCommandLine(sdk.launcher.toString())
        if (configuration.command == RenpyCommand.DISTRIBUTE) {
            // A launcher command, run by the SDK's launcher project: launcher distribute <game> [...]
            cmd.withParameters(sdk.home.resolve("launcher").toString(), "distribute", base.toString())
            configuration.packageList.forEach { cmd.addParameters("--package", it) }
            configuration.destination?.let { cmd.addParameters("--destination", it) }
        } else {
            cmd.withParameters(base.toString(), configuration.command.arg)
        }
        cmd
            .withWorkingDirectory(base)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withEnvironment("PYTHONUNBUFFERED", "1")
        configuration.warp?.takeIf { configuration.command == RenpyCommand.RUN }?.let { cmd.addParameters("--warp", it) }
        configuration.extraArgs?.let { cmd.addParameters(ParametersListUtil.parse(it)) }
        for ((key, value) in debugEnvironment) {
            // Ren'Py separates search-path entries with "::"; keep one the user already set.
            val existing = if (key == "RENPY_SEARCHPATH") System.getenv(key)?.takeIf { it.isNotBlank() } else null
            cmd.withEnvironment(key, if (existing != null) "$existing::$value" else value)
        }
        return cmd
    }

    override fun startProcess(): ProcessHandler {
        val base = configuration.resolveGameBase()
        val sdk = RenpyProjectSettings.getInstance(configuration.project).sdk
        addConsoleFilters(RenpyTracebackFilter(configuration.project, base, sdk?.home))

        val started = System.currentTimeMillis()
        val handler = KillableColoredProcessHandler(buildCommandLine())
        // A game paused by a debugger ignores SIGTERM, so Stop always kills hard.
        handler.setShouldKillProcessSoftly(false)
        ProcessTerminatedListener.attach(handler)
        if (base != null) handler.addProcessListener(OpenTracebackOnCrash(configuration, base, started))
        if (base != null && configuration.command == RenpyCommand.DISTRIBUTE) {
            handler.addProcessListener(RenpyDistributeNotifier(configuration, base, started))
        }
        return handler
    }

    /** After a crash, opens the `traceback.txt` / `errors.txt` that Ren'Py wrote during this run. */
    private class OpenTracebackOnCrash(
        private val configuration: RenpyRunConfiguration,
        private val base: Path,
        private val started: Long,
    ) : ProcessAdapter() {
        override fun processTerminated(event: ProcessEvent) {
            val report = listOf("traceback.txt", "errors.txt").map { base.resolve(it) }
                .filter { Files.isRegularFile(it) && Files.getLastModifiedTime(it).toMillis() >= started - 1000 }
                .maxByOrNull { Files.getLastModifiedTime(it).toMillis() } ?: return
            ApplicationManager.getApplication().invokeLater({
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(report) ?: return@invokeLater
                vf.refresh(false, false)
                FileEditorManager.getInstance(configuration.project).openFile(vf, true)
            }, configuration.project.disposed)
        }
    }
}

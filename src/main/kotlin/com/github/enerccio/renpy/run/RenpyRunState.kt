package com.github.enerccio.renpy.run

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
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
        if (base != null) handler.addProcessListener(PrintTracebackOnCrash(handler, base, started))
        if (base != null && configuration.command == RenpyCommand.DISTRIBUTE) {
            handler.addProcessListener(RenpyDistributeNotifier(configuration, base, started))
        }
        return handler
    }

    /**
     * Prints the `traceback.txt` / `errors.txt` Ren'Py writes during this run into the run console,
     * where the file references in it are links: as soon as it appears (the game is still showing
     * its error screen), and again at exit if it changed. The editor is left alone.
     */
    internal class PrintTracebackOnCrash(
        private val handler: ProcessHandler,
        private val base: Path,
        private val started: Long,
    ) : ProcessAdapter() {
        private val printed = mutableMapOf<Path, Long>()
        private var watch: java.util.concurrent.ScheduledFuture<*>? = null

        override fun startNotified(event: ProcessEvent) {
            watch = com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay({ check() }, 1, 1, java.util.concurrent.TimeUnit.SECONDS)
        }

        override fun processTerminated(event: ProcessEvent) {
            watch?.cancel(false)
            check()
        }

        @Synchronized
        private fun check() {
            for (name in listOf("traceback.txt", "errors.txt")) {
                val file = base.resolve(name)
                val modified = try {
                    if (!Files.isRegularFile(file)) continue
                    Files.getLastModifiedTime(file).toMillis()
                } catch (_: java.io.IOException) {
                    continue
                }
                if (modified < started - 1000 || printed[file] == modified) continue
                // Ren'Py may still be writing it; a file that is still growing is read next time.
                val text = try {
                    Files.readString(file)
                } catch (_: java.io.IOException) {
                    continue
                }
                if (text.isBlank()) continue
                printed[file] = modified
                handler.notifyTextAvailable("\n=== $name ===\n" + text.trimEnd() + "\n\n", ProcessOutputTypes.STDERR)
            }
        }
    }
}

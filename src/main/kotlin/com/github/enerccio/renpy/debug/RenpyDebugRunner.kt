package com.github.enerccio.renpy.debug

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.run.RenpyCommand
import com.github.enerccio.renpy.run.RenpyRunConfiguration
import com.github.enerccio.renpy.run.RenpyRunState
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.jetbrains.python.PythonHelper
import com.jetbrains.python.debugger.PyDebugProcess
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Debug for a Ren'Py "Run" configuration. The game starts exactly as for Run, with two extra
 * environment variables: `RENPY_SEARCHPATH` adds the IDE's hook folder to the game's script search
 * path, and `RENPY_IDE_DEBUG` tells the hook where the IDE listens and which folders to put on
 * `sys.path`. The hook connects pydevd to a [PyDebugProcess] listening on a free local port,
 * which is how PyCharm debugs any Python program.
 */
class RenpyDebugRunner : GenericProgramRunner<RunnerSettings>() {
    override fun getRunnerId(): String = "RenpyDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is RenpyRunConfiguration && profile.command == RenpyCommand.RUN

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        val runState = state as RenpyRunState
        val configuration = environment.runProfile as RenpyRunConfiguration
        val base = configuration.resolveGameBase() ?: throw ExecutionException("No game folder found")
        val sdkHome = RenpyProjectSettings.getInstance(environment.project).sdk?.home
        FileDocumentManager.getInstance().saveAllDocuments()
        try {
            RenpyDebugFiles.ensure()
        } catch (e: IOException) {
            throw ExecutionException("Could not write the debugger's files: ${e.message}", e)
        }

        val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        runState.debugEnvironment = mapOf(
            "RENPY_SEARCHPATH" to RenpyDebugFiles.hookDir.toString(),
            "RENPY_IDE_DEBUG" to config(server.localPort),
        )
        val result = try {
            runState.execute(environment.executor, this)
        } catch (e: ExecutionException) {
            server.close()
            throw e
        } ?: run { server.close(); return null }

        // The session builder's result carries the descriptor; XDebugSession.getRunContentDescriptor
        // is not allowed with the split debugger.
        return XDebuggerManager.getInstance(environment.project).newSessionBuilder(object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess =
                PyDebugProcess(session, server, result.executionConsole, result.processHandler, false).apply {
                    positionConverter = RenpyPositionConverter(base, sdkHome)
                }
        }).environment(environment).startSession().runContentDescriptor
    }

    private fun config(port: Int): String {
        val paths = listOf(
            RenpyDebugFiles.helpersDir.toString(),
            PythonHelper.DEBUGGER.pythonPathEntry,
            RenpyDebugFiles.stdlibDir.toString(),
        )
        return """{"host": "127.0.0.1", "port": $port, "suspend": false, "paths": [${paths.joinToString(", ") { json(it) }}]}"""
    }

    private fun json(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

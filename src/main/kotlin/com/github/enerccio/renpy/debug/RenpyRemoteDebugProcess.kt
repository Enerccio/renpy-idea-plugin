package com.github.enerccio.renpy.debug

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.xdebugger.XDebugSession
import com.jetbrains.python.debugger.PyRemoteDebugProcess
import java.net.ServerSocket

/** PyCharm's debug server, telling the user how to start a Ren'Py game so that it connects. */
class RenpyRemoteDebugProcess(
    session: XDebugSession,
    server: ServerSocket,
    console: ExecutionConsole,
    handler: ProcessHandler,
    private val environment: Map<String, String>,
    private val launcherStarted: Boolean,
) : PyRemoteDebugProcess(session, server, console, handler, "") {

    override fun printConsoleInfo() {
        val port = environment["RENPY_IDE_DEBUG"]?.let { Regex("\"port\": (\\d+)").find(it)?.groupValues?.get(1) }
        printToConsole("Waiting for Ren'Py games on port $port.\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        if (launcherStarted) {
            printToConsole("Games started from the Ren'Py launcher this session opened connect here.\n\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        }
        printToConsole("To debug a game started some other way, start it with this environment:\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        for ((key, value) in environment) {
            printToConsole("  $key=${shellQuote(value)}\n", ConsoleViewContentType.NORMAL_OUTPUT)
        }
        printToConsole("\n", ConsoleViewContentType.NORMAL_OUTPUT)
    }

    /**
     * The game was not started by the IDE, so Stop cannot kill it: resume it before disconnecting,
     * or a game paused at a breakpoint stays frozen (it then cannot even answer its quit dialog).
     */
    override fun stop() {
        val context = session?.suspendContext
        if (context != null && isConnected) {
            try {
                resume(context)
            } catch (e: Exception) {
                // Disconnecting below still lets pydevd release the game's threads.
            }
        }
        super.stop()
    }

    private fun shellQuote(s: String): String = if (s.all { it.isLetterOrDigit() || it in "/._-:" }) s else "'" + s.replace("'", "'\\''") + "'"
}

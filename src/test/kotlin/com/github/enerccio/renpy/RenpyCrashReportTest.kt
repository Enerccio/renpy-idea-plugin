package com.github.enerccio.renpy

import com.github.enerccio.renpy.run.RenpyRunState
import com.intellij.execution.process.NopProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.attribute.FileTime

/** A crash report Ren'Py writes during a run goes to the run console, once per version of the file. */
class RenpyCrashReportTest : TestCase() {
    fun testReportIsPrintedWhileRunningAndOnlyAgainIfChanged() {
        val base = Files.createTempDirectory("renpy-crash")
        try {
            // A report from an earlier run is not shown.
            val old = base.resolve("errors.txt")
            Files.writeString(old, "old errors")
            Files.setLastModifiedTime(old, FileTime.fromMillis(System.currentTimeMillis() - 60_000))

            val handler = NopProcessHandler()
            val err = StringBuilder()
            handler.addProcessListener(object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    if (outputType == ProcessOutputTypes.STDERR) synchronized(err) { err.append(event.text) }
                }
            })
            handler.addProcessListener(RenpyRunState.PrintTracebackOnCrash(handler, base, System.currentTimeMillis()))
            handler.startNotify()

            Files.writeString(base.resolve("traceback.txt"), "I'm sorry, but an uncaught exception occurred.\n  File \"game/script.rpy\", line 3, in script\n")
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && !synchronized(err) { err.contains("game/script.rpy") }) Thread.sleep(100)
            assertTrue(err.toString(), err.contains("=== traceback.txt ===") && err.contains("File \"game/script.rpy\", line 3"))

            handler.destroyProcess()
            handler.waitFor(5_000)
            assertEquals(err.toString(), 1, Regex("=== traceback.txt ===").findAll(err).count())
            assertFalse(err.toString(), err.contains("old errors"))
        } finally {
            base.toFile().deleteRecursively()
        }
    }
}

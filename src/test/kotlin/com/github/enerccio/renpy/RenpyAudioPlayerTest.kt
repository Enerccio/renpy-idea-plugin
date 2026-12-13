package com.github.enerccio.renpy

import com.github.enerccio.renpy.assets.RenpyAudioPlayer
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * The assets view's player against a real Ren'Py SDK (silent: the build sets SDL's dummy audio
 * driver). Skipped unless RENPY_SDK_HOME points at one.
 */
class RenpyAudioPlayerTest : BasePlatformTestCase() {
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
            RenpyAudioPlayer.getInstance(project).dispose()
            sdk?.let {
                RenpyPythonSdkBridge.remove(it)
                RenpySdkRegistry.getInstance().remove(it.name)
            }
            RenpyProjectSettings.getInstance(project).sdkName = null
        } finally {
            super.tearDown()
        }
    }

    private fun <T> blocking(block: suspend () -> T): T {
        val future = ApplicationManager.getApplication().executeOnPooledThread<T> { runBlocking { block() } }
        return PlatformTestUtil.waitForFuture(future, 2 * 60 * 1000)
    }

    fun testPlaysPausesSeeksAndStops() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        val player = RenpyAudioPlayer.getInstance(project)
        val opus = sdk.home.resolve("the_question/game/illurock.opus")
        assertFalse(blocking { player.state() }.playing)

        val started = blocking { player.play(opus) }
        assertNull(started.error, started.error)
        assertEquals(opus.toAbsolutePath().toString(), started.file)
        Thread.sleep(1000)
        val playing = blocking { player.state() }
        assertTrue(playing.toString(), playing.position > 0.3 && playing.duration in 27.0..29.0)

        // Paused, it stays where it was.
        val paused = blocking { player.pause() }
        assertTrue(paused.paused)
        Thread.sleep(500)
        assertEquals(paused.position, blocking { player.state() }.position, 0.01)
        assertFalse(blocking { player.resume() }.paused)

        assertTrue(blocking { player.seek(20.0) }.position >= 20.0)

        // Another format, then stop.
        val ogg = sdk.home.resolve("tutorial/game/tower_clock.ogg")
        assertEquals(ogg.toAbsolutePath().toString(), blocking { player.play(ogg) }.file)
        assertFalse(blocking { player.stop() }.playing)

        // A file that is not there: an error, and the player still works.
        val missing = blocking { player.play(sdk.home.resolve("no-such-sound.ogg")) }
        assertTrue(missing.toString(), missing.error?.contains("No such file") == true)
        assertEquals(opus.toAbsolutePath().toString(), blocking { player.play(opus) }.file)
    }

    fun testATrackThatEndsStopsPlaying() {
        val sdk = sdk ?: return
        RenpyProjectSettings.getInstance(project).sdkName = sdk.name
        val player = RenpyAudioPlayer.getInstance(project)
        val opus = sdk.home.resolve("the_question/game/illurock.opus")
        blocking { player.play(opus) }
        Thread.sleep(800)
        val duration = blocking { player.state() }.duration
        blocking { player.seek(duration - 0.5) }
        val deadline = System.currentTimeMillis() + 10_000
        while (blocking { player.state() }.playing && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertFalse(blocking { player.state() }.playing)
    }
}

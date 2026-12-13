package com.github.enerccio.renpy.assets

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Plays the game's music and sounds for the assets view, with Ren'Py's own audio code: a small
 * Ren'Py game of the plugin's (`renpy/audio/player`, run with the command `ide_audio_player`)
 * that plays any file the game could, shows no window and loads nothing of the user's game. One
 * process per project, started on first use, stopped when idle and with the project.
 */
@Service(Service.Level.PROJECT)
class RenpyAudioPlayer(private val project: Project, private val scope: CoroutineScope) : Disposable {

    /** What plays: [file] (null when nothing does), where in it and how long it is, in seconds. */
    data class State(val file: String?, val position: Double, val duration: Double, val paused: Boolean, val error: String? = null) {
        val playing: Boolean get() = file != null
    }

    private class Player(val process: Process, val socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))

        fun ask(request: JsonObject): JsonObject {
            writer.write(Gson().toJson(request))
            writer.newLine()
            writer.flush()
            val line = reader.readLine() ?: throw IOException("The audio player ended" + if (process.isAlive) "" else " (exit ${process.exitValue()})")
            return JsonParser.parseString(line).asJsonObject
        }

        fun stop() {
            try {
                writer.write("{\"op\": \"quit\"}\n")
                writer.flush()
            } catch (_: IOException) {
            }
            runCatching { socket.close() }
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    private val mutex = Mutex()
    @Volatile private var player: Player? = null
    @Volatile private var lastUse = 0L
    @Volatile private var last = State(null, 0.0, 0.0, false)
    @Volatile private var idleWatch = false

    /** The last state the player reported (without asking it). */
    val lastState: State get() = last

    /** Plays [file] from its start, instead of what played. */
    suspend fun play(file: Path): State = ask(JsonObject().apply {
        addProperty("op", "play")
        addProperty("file", file.toAbsolutePath().toString())
    })

    suspend fun stop(): State = if (player == null) State(null, 0.0, 0.0, false).also { last = it } else ask(op("stop"))
    suspend fun pause(): State = ask(op("pause"))
    suspend fun resume(): State = ask(op("resume"))
    suspend fun seek(seconds: Double): State = ask(op("seek").apply { addProperty("pos", seconds) })

    /** What plays now (asks the player; nothing plays if it is not running). */
    suspend fun state(): State = if (player == null) State(null, 0.0, 0.0, false) else ask(op("state"))

    private fun op(name: String) = JsonObject().apply { addProperty("op", name) }

    private suspend fun ask(request: JsonObject): State = withContext(Dispatchers.IO) {
        mutex.withLock {
            lastUse = System.currentTimeMillis()
            val state = try {
                val p = player?.takeIf { it.process.isAlive } ?: start().also { player = it; watchIdle() }
                try {
                    parse(p.ask(request))
                } catch (e: IOException) {
                    p.stop()
                    player = null
                    throw e
                }
            } catch (e: IOException) {
                State(null, 0.0, 0.0, false, e.message ?: e.toString())
            }
            last = state
            state
        }
    }

    private fun parse(o: JsonObject): State {
        o.get("error")?.takeUnless { it.isJsonNull }?.let { return last.copy(error = it.asString) }
        return State(
            file = o.get("file")?.takeUnless { it.isJsonNull }?.asString,
            position = o.get("pos")?.asDouble ?: 0.0,
            duration = o.get("duration")?.asDouble ?: 0.0,
            paused = o.get("paused")?.asBoolean ?: false,
        )
    }

    private fun start(): Player {
        val sdk = RenpyProjectSettings.getInstance(project).sdk ?: throw IOException("No Ren'Py SDK is set for this project.")
        if (!sdk.isValid) throw IOException("The Ren'Py SDK at ${sdk.homePath} is not usable.")
        val base = ensureGame()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val output = base.resolve("output.txt")
        val cmd = GeneralCommandLine(sdk.launcher.toString(), base.toString(), "ide_audio_player", "--savedir", base.resolve("saves").toString())
            .withWorkingDirectory(base)
            .withEnvironment("RENPY_IDE_AUDIO_PORT", server.localPort.toString())
            .withEnvironment("RENPY_LOG_BASE", base.resolve("log").toString())
            // No window, no focus: it never starts the display, and these keep SDL from showing one.
            .withEnvironment("SDL_MAC_BACKGROUND_APP", "1")
            .apply { if (SystemInfo.isLinux) withEnvironment("SDL_VIDEODRIVER", "offscreen") }
        val process = cmd.toProcessBuilder().redirectErrorStream(true).redirectOutput(output.toFile()).start()
        val socket = try {
            server.use { s ->
                s.soTimeout = 500
                val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
                var accepted: Socket? = null
                while (accepted == null) {
                    try {
                        accepted = s.accept()
                    } catch (_: SocketTimeoutException) {
                        if (!process.isAlive) throw IOException(startFailure(base, output))
                        if (System.currentTimeMillis() > deadline) throw IOException("Ren'Py did not start the audio player in ${START_TIMEOUT_MS / 1000} s.")
                    }
                }
                accepted
            }
        } catch (e: IOException) {
            if (process.isAlive) process.destroyForcibly()
            throw e
        }
        socket.soTimeout = REQUEST_TIMEOUT_MS
        val p = Player(process, socket)
        val ready = p.reader.readLine() ?: throw IOException(startFailure(base, output))
        LOG.info("Audio player: $ready")
        return p
    }

    private fun startFailure(base: Path, output: Path): String {
        for (name in listOf("errors.txt", "traceback.txt")) {
            val f = base.resolve("log").resolve(name)
            if (Files.isRegularFile(f)) {
                val text = Files.readString(f).trim()
                if (text.isNotEmpty()) return "Ren'Py could not start the audio player:\n" + text.lines().take(30).joinToString("\n")
            }
        }
        val text = runCatching { Files.readString(output) }.getOrDefault("").trim()
        return "Ren'Py could not start the audio player." + if (text.isEmpty()) "" else "\n" + text.lines().takeLast(20).joinToString("\n")
    }

    /** Stops the process when nothing played and nothing was asked for a while. */
    private fun watchIdle() {
        if (idleWatch) return
        idleWatch = true
        scope.launch {
            try {
                while (player != null) {
                    delay(30_000)
                    if (System.currentTimeMillis() - lastUse > IDLE_MS && !state().playing) {
                        mutex.withLock {
                            player?.stop()
                            player = null
                        }
                    }
                }
            } finally {
                idleWatch = false
            }
        }
    }

    override fun dispose() {
        player?.stop()
        player = null
    }

    companion object {
        private val LOG = logger<RenpyAudioPlayer>()
        private const val START_TIMEOUT_MS = 60_000
        private const val REQUEST_TIMEOUT_MS = 30_000
        private const val IDLE_MS = 10 * 60 * 1000L
        private const val SCRIPT = "ide_audio_player.rpy"

        fun getInstance(project: Project): RenpyAudioPlayer = project.service()

        /** The player's game, in the IDE's system directory (Ren'Py writes its cache and logs there). */
        fun ensureGame(): Path {
            val base = Path.of(PathManager.getSystemPath(), "renpy-support", "audio", "player")
            val bytes = RenpyAudioPlayer::class.java.getResourceAsStream("/renpy/audio/player/game/$SCRIPT")?.use { it.readBytes() }
                ?: throw IOException("missing resource $SCRIPT")
            val game = base.resolve("game")
            val target = game.resolve(SCRIPT)
            if (!(Files.exists(target) && Files.readAllBytes(target).contentEquals(bytes))) {
                Files.createDirectories(game)
                Files.write(target, bytes)
                Files.deleteIfExists(game.resolve(SCRIPT + "c"))
            }
            Files.createDirectories(base.resolve("saves"))
            Files.createDirectories(base.resolve("log"))
            return base
        }
    }
}

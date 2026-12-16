package com.github.enerccio.renpy.designer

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
import com.intellij.openapi.util.io.FileUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Renders the game's screens with the project SDK, for the screen designer.
 *
 * Each game folder gets one Ren'Py process, started on first use with the command
 * `ide_screen_preview` that `zz_ide_screen_preview.rpy` (on the game's search path, from the IDE's
 * system folder) adds. It loads the game as Ren'Py does, with no window in front, and answers on a
 * loopback socket. Saves, persistent data and logs go to the IDE's system folder, not the game's.
 * After the game's files change on disk the process is started again on the next request; unsaved
 * edits of one file are sent with the request instead. It stops after [IDLE_MS] without requests.
 */
@Service(Service.Level.PROJECT)
class RenpyScreenPreview(private val project: Project, private val scope: CoroutineScope) : Disposable {

    /** A screen as the game defines it. [file] is relative to the game's base folder (`game/screens.rpy`). */
    data class ScreenInfo(val name: String, val variant: String?, val file: String, val line: Int, val parameters: List<Pair<String, Boolean>>)

    /** A widget's area in the screen's virtual pixels, and the script line that made it. */
    data class Box(val file: String, val line: Int, val kind: String, val x: Double, val y: Double, val width: Double, val height: Double)

    /**
     * The device a preview is for: Ren'Py's variants for it (`RENPY_VARIANT`, as the launcher's
     * emulator sets them); none for the computer the IDE runs on (`large pc`).
     */
    enum class Device(val label: String, val variant: String?) {
        DESKTOP("Desktop", null),
        PHONE("Android phone", "small phone touch android mobile"),
        TABLET("Android tablet", "medium tablet touch android mobile"),
        TV("Television", "small tv android mobile"),
        IPHONE("iPhone", "small phone touch ios mobile"),
        IPAD("iPad", "medium tablet touch ios mobile");

        override fun toString() = label
    }

    /** A property of a statement: its name, its value's source text, and the line that value is on. */
    data class Property(val name: String, val value: String, val line: Int)

    /**
     * A statement of the screen: [kind] is the statement (`textbutton`, `vbox`, `if`, `use`, …),
     * [label] how it reads; the statements of a `use`d screen are inside its `use`.
     */
    data class Node(val kind: String, val label: String, val file: String?, val line: Int?, val properties: List<Property>, val children: List<Node>) {
        /** Whether properties can be added to it (a displayable or the screen; not if, for, use). */
        val takesProperties: Boolean get() = kind !in setOf("if", "elif", "else", "for", "use", "default", "transclude")

        fun walk(): Sequence<Node> = sequenceOf(this) + children.asSequence().flatMap { it.walk() }
    }

    sealed interface Result
    data class Rendered(
        val image: BufferedImage, val width: Int, val height: Int, val boxes: List<Box>, val samples: String, val millis: Long,
        val tree: Node? = null,
        /** The variants the screen was rendered for (`small phone touch …`, `large pc`), the game's languages. */
        val variants: List<String> = emptyList(),
        val languages: List<String> = emptyList(),
    ) : Result
    data class Failed(val message: String, val file: String?, val line: Int?) : Result

    /**
     * An image of the scene: [statement] is the index of the statement that last showed it; [x],
     * [y], [width], [height] the box it is drawn in on the screen. [posX], [posY] is its position
     * point in its layer's pixels, and [matrix] (a, b, c, d, e, f) maps those to the screen's
     * (x' = a x + b y + e, y' = c x + d y + f): a camera moves, zooms or turns a layer.
     * [zoom] and [rotate] are what its statement's ATL block gives it (1 and 0 without one).
     */
    data class Sprite(
        val statement: Int, val layer: String, val tag: String, val name: String,
        val x: Double, val y: Double, val width: Double, val height: Double, val posX: Double, val posY: Double,
        val matrix: List<Double> = listOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0), val zoom: Double = 1.0, val rotate: Double = 0.0,
    ) {
        /** A point of the layer on the screen. */
        fun toScreen(lx: Double, ly: Double): Pair<Double, Double> =
            (matrix[0] * lx + matrix[1] * ly + matrix[4]) to (matrix[2] * lx + matrix[3] * ly + matrix[5])

        /** A move on the screen as a move in the layer. */
        fun toLayerDelta(dx: Double, dy: Double): Pair<Double, Double> {
            val det = matrix[0] * matrix[3] - matrix[1] * matrix[2]
            if (Math.abs(det) < 1e-9) return dx to dy
            return ((matrix[3] * dx - matrix[1] * dy) / det) to ((-matrix[2] * dx + matrix[0] * dy) / det)
        }

        /** Where the position point is on the screen. */
        val screenPos: Pair<Double, Double> get() = toScreen(posX, posY)
    }

    data class SceneRendered(val image: BufferedImage, val width: Int, val height: Int, val sprites: List<Sprite>, val millis: Long) : Result

    /**
     * Frames of an animation, [fps] a second from where the request started; [done]: nothing
     * moves after the last one (at [end] seconds).
     */
    data class AtlFrames(val frames: List<BufferedImage>, val done: Boolean, val end: Double?, val millis: Long) : Result

    /** A statement for [scene]: [file] relative to the game's base, [line] 1-based, [text] dedented. */
    data class SceneStatement(val file: String, val line: Int, val text: String)

    private inner class Server(val base: Path, val device: Device, val process: Process, val socket: Socket) {
        var variants: List<String> = emptyList()
        var languages: List<String> = emptyList()
        var used = System.currentTimeMillis()
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
        val generation = generations[key(base)]?.get() ?: 0L

        fun ask(request: JsonObject): JsonObject {
            writer.write(Gson().toJson(request))
            writer.newLine()
            writer.flush()
            val line = reader.readLine() ?: throw IOException("The preview process ended" + exitInfo())
            return JsonParser.parseString(line).asJsonObject
        }

        fun exitInfo(): String = if (process.isAlive) "" else " (exit ${process.exitValue()})"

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

    private val servers = ConcurrentHashMap<String, Server>()
    private val generations = ConcurrentHashMap<String, AtomicLong>()
    private val mutex = Mutex()
    @Volatile private var lastUse = 0L

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val idleWatch = java.util.concurrent.atomic.AtomicBoolean()

    /** [listener] runs after the game's files changed (to render again), until [parent] is disposed. */
    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        com.intellij.openapi.util.Disposer.register(parent) { listeners -= listener }
    }

    /** Called when the game's scripts or images change on disk: its process starts again on the next request. */
    fun invalidate(base: Path) {
        generations.computeIfAbsent(key(base)) { AtomicLong() }.incrementAndGet()
        listeners.forEach { it() }
    }

    private val designed = ConcurrentHashMap<String, Int>()

    /** A designer shows [path] until [parent] is disposed: its text goes with every render. */
    fun designing(path: String, parent: Disposable) {
        val p = FileUtil.toSystemIndependentName(path)
        designed.merge(p, 1, Int::plus)
        com.intellij.openapi.util.Disposer.register(parent) { designed.computeIfPresent(p) { _, n -> (n - 1).takeIf { it > 0 } } }
    }

    /**
     * [invalidate] for the game a changed file belongs to, if one has a preview process. A file a
     * designer shows only renders again: its text, screens and styles go with each render anyway.
     */
    fun fileChanged(path: String) {
        val p = FileUtil.toSystemIndependentName(path)
        if (designed.containsKey(p)) {
            listeners.forEach { it() }
            return
        }
        for (k in servers.keys.map { it.substringBefore(DEVICE_SEPARATOR) }.toSet()) {
            if (p.startsWith("$k/")) invalidate(Path.of(k))
        }
    }

    /** The screens the game defines (with the SL2 language). */
    suspend fun screens(base: Path, device: Device = Device.DESKTOP): List<ScreenInfo> = call(base, device) { server ->
        val answer = server.ask(JsonObject().apply { addProperty("op", "screens") })
        answer.get("error")?.let { throw IOException(it.asString) }
        answer.getAsJsonArray("screens").map { e ->
            val o = e.asJsonObject
            ScreenInfo(
                name = o.get("name").asString,
                variant = o.get("variant")?.takeUnless { it.isJsonNull }?.asString,
                file = o.get("file").asString,
                line = o.get("line").asInt,
                parameters = o.getAsJsonArray("parameters").map { p -> p.asJsonArray[0].asString to p.asJsonArray[1].asBoolean },
            )
        }
    }

    /**
     * Renders [screen] with [args] (Python keyword arguments, `who="Eileen"`) for [device] in
     * [language] (null: the game's own). With [text], the screens of [file] (relative to [base])
     * are first defined again from it.
     */
    suspend fun render(
        base: Path, screen: String, args: String, file: String?, text: String?,
        device: Device = Device.DESKTOP, language: String? = null,
    ): Result = try {
        call(base, device) { server ->
            val out = dir.resolve("images").resolve(id(base) + "-" + device.name.lowercase() + ".rgba")
            Files.createDirectories(out.parent)
            val started = System.nanoTime()
            val answer = server.ask(JsonObject().apply {
                addProperty("op", "render")
                addProperty("screen", screen)
                addProperty("args", args)
                addProperty("out", out.toString())
                addProperty("language", language.orEmpty())
                if (file != null && text != null) {
                    addProperty("file", file)
                    addProperty("text", text)
                }
            })
            answer.get("error")?.takeUnless { it.isJsonNull }?.let {
                return@call Failed(it.asString, answer.get("file")?.takeUnless { f -> f.isJsonNull }?.asString,
                    answer.get("line")?.takeUnless { l -> l.isJsonNull }?.asInt)
            }
            val pixels = answer.getAsJsonArray("pixels")
            val masks = answer.getAsJsonArray("masks").map { it.asLong }
            val image = decode(Files.readAllBytes(out), pixels[0].asInt, pixels[1].asInt, answer.get("pitch").asInt, masks)
            val boxes = answer.getAsJsonArray("boxes").map { e ->
                val b = e.asJsonArray
                Box(b[0].asString, b[1].asInt, b[2].asString, b[3].asDouble, b[4].asDouble, b[5].asDouble, b[6].asDouble)
            }
            val tree = answer.get("tree")?.takeUnless { it.isJsonNull }?.asJsonObject?.let { node(it) }
            Rendered(image, answer.get("width").asInt, answer.get("height").asInt, boxes, answer.get("samples")?.asString.orEmpty(),
                (System.nanoTime() - started) / 1_000_000, tree, server.variants, server.languages)
        }
    } catch (e: IOException) {
        Failed(e.message ?: e.toString(), null, null)
    }

    /**
     * Renders the scene [statements] (`scene`, `show`, `hide`, `camera`) set up, run in order in a
     * new context, after the `image`/`layeredimage`/`transform` statements of [definitions].
     */
    suspend fun scene(
        base: Path, statements: List<SceneStatement>, device: Device = Device.DESKTOP, language: String? = null,
        definitions: List<SceneStatement> = emptyList(),
    ): Result = try {
        call(base, device) { server ->
            val out = dir.resolve("images").resolve(id(base) + "-scene-" + device.name.lowercase() + ".rgba")
            Files.createDirectories(out.parent)
            val started = System.nanoTime()
            val answer = server.ask(JsonObject().apply {
                addProperty("op", "scene")
                addProperty("out", out.toString())
                addProperty("language", language.orEmpty())
                fun list(items: List<SceneStatement>) = com.google.gson.JsonArray().apply {
                    items.forEach { st ->
                        add(JsonObject().apply { addProperty("file", st.file); addProperty("line", st.line); addProperty("text", st.text) })
                    }
                }
                add("definitions", list(definitions))
                add("statements", list(statements))
            })
            answer.get("error")?.takeUnless { it.isJsonNull }?.let {
                return@call Failed(it.asString, answer.get("file")?.takeUnless { f -> f.isJsonNull }?.asString,
                    answer.get("line")?.takeUnless { l -> l.isJsonNull }?.asInt)
            }
            val pixels = answer.getAsJsonArray("pixels")
            val masks = answer.getAsJsonArray("masks").map { it.asLong }
            val image = decode(Files.readAllBytes(out), pixels[0].asInt, pixels[1].asInt, answer.get("pitch").asInt, masks)
            val sprites = answer.getAsJsonArray("sprites").map { e ->
                val o = e.asJsonObject
                Sprite(o.get("statement").asInt, o.get("layer").asString, o.get("tag").asString, o.get("name").asString,
                    o.get("x").asDouble, o.get("y").asDouble, o.get("w").asDouble, o.get("h").asDouble, o.get("posx").asDouble, o.get("posy").asDouble,
                    o.getAsJsonArray("matrix").map { it.asDouble }, o.get("zoom").asDouble, o.get("rotate").asDouble)
            }
            SceneRendered(image, answer.get("width").asInt, answer.get("height").asInt, sprites, (System.nanoTime() - started) / 1_000_000)
        }
    } catch (e: IOException) {
        Failed(e.message ?: e.toString(), null, null)
    }

    /**
     * [count] frames of the scene [statements] set up, from [start] seconds, [fps] a second, [width]
     * pixels wide, after the `transform`/`image` statements of [definitions] run (the images
     * `ide_atl_sample` and `ide_atl_background` exist for them). The same [key] as the last call,
     * starting where it ended, goes on with the same animation.
     */
    suspend fun atl(
        base: Path, key: String, definitions: List<SceneStatement>, statements: List<SceneStatement>,
        start: Double, count: Int, fps: Int, width: Int, device: Device = Device.DESKTOP,
        transition: String? = null, old: Int = 0,
    ): Result = try {
        call(base, device) { server ->
            val out = dir.resolve("images").resolve(id(base) + "-atl-" + device.name.lowercase() + ".rgba")
            Files.createDirectories(out.parent)
            val started = System.nanoTime()
            fun list(items: List<SceneStatement>) = com.google.gson.JsonArray().apply {
                items.forEach { st -> add(JsonObject().apply { addProperty("file", st.file); addProperty("line", st.line); addProperty("text", st.text) }) }
            }
            val answer = server.ask(JsonObject().apply {
                addProperty("op", "atl")
                addProperty("key", key)
                add("definitions", list(definitions))
                add("statements", list(statements))
                addProperty("start", start)
                addProperty("count", count)
                addProperty("fps", fps)
                addProperty("width", width)
                addProperty("out", out.toString())
                if (transition != null) {
                    addProperty("transition", transition)
                    addProperty("old", old)
                }
            })
            answer.get("error")?.takeUnless { it.isJsonNull }?.let {
                return@call Failed(it.asString, answer.get("file")?.takeUnless { f -> f.isJsonNull }?.asString,
                    answer.get("line")?.takeUnless { l -> l.isJsonNull }?.asInt)
            }
            val n = answer.get("frames").asInt
            val w = answer.get("width").asInt
            val h = answer.get("height").asInt
            val pitch = answer.get("pitch").asInt
            val masks = answer.getAsJsonArray("masks").map { it.asLong }
            val bytes = Files.readAllBytes(out)
            val size = answer.get("size").asInt
            val frames = (0 until n).map { i -> decode(bytes.copyOfRange(i * size, (i + 1) * size), w, h, pitch, masks) }
            AtlFrames(frames, answer.get("done").asBoolean, answer.get("end")?.takeUnless { it.isJsonNull }?.asDouble,
                (System.nanoTime() - started) / 1_000_000)
        }
    } catch (e: IOException) {
        Failed(e.message ?: e.toString(), null, null)
    }

    private fun node(o: JsonObject): Node = Node(
        kind = o.get("kind").asString,
        label = o.get("label").asString,
        file = o.get("file")?.takeUnless { it.isJsonNull }?.asString,
        line = o.get("line")?.takeUnless { it.isJsonNull }?.asInt,
        properties = o.getAsJsonArray("props").map { p ->
            val a = p.asJsonArray
            Property(a[0].asString, a[1].asString, a[2].takeUnless { it.isJsonNull }?.asInt ?: 0)
        },
        children = o.getAsJsonArray("children").map { node(it.asJsonObject) },
    )

    private val propertyNames = ConcurrentHashMap<String, List<String>>()

    /** The properties a screen statement accepts (`textbutton` → action, xalign, …), as Ren'Py's parser lists them. */
    suspend fun properties(base: Path, statement: String, device: Device = Device.DESKTOP): List<String> {
        propertyNames[statement]?.let { return it }
        val names = try {
            call(base, device) { server ->
                val answer = server.ask(JsonObject().apply { addProperty("op", "properties"); addProperty("statement", statement) })
                answer.getAsJsonArray("properties")?.map { it.asString }.orEmpty()
            }
        } catch (e: IOException) {
            return emptyList()
        }
        if (names.isNotEmpty()) propertyNames[statement] = names
        return names
    }

    private suspend fun <T> call(base: Path, device: Device = Device.DESKTOP, block: (Server) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            lastUse = System.currentTimeMillis()
            val k = key(base) + DEVICE_SEPARATOR + device.name
            var server = servers[k]
            val current = generations[key(base)]?.get() ?: 0L
            if (server != null && (!server.process.isAlive || server.generation != current)) {
                server.stop()
                servers.remove(k)
                server = null
            }
            if (server == null) {
                // Each is a whole game in memory: the one used longest ago goes.
                while (servers.size >= MAX_PROCESSES) {
                    val oldest = servers.entries.minByOrNull { it.value.used } ?: break
                    oldest.value.stop()
                    servers.remove(oldest.key)
                }
                server = start(base, device)
                servers[k] = server
                scheduleIdleStop()
            }
            server.used = System.currentTimeMillis()
            try {
                block(server)
            } catch (e: IOException) {
                server.stop()
                servers.remove(k)
                throw e
            } finally {
                lastUse = System.currentTimeMillis()
            }
        }
    }

    /** False once SDL's offscreen driver failed to start a preview (no EGL): a window is used then. */
    @Volatile private var offscreen = com.intellij.openapi.util.SystemInfo.isLinux

    /**
     * Starts the preview process. On Linux it renders with SDL's offscreen driver: no window shows
     * (macOS has SDL_MAC_BACKGROUND_APP for that) and no display is needed. Where that cannot start,
     * it starts again with a window, and keeps to that.
     */
    private fun start(base: Path, device: Device): Server {
        if (offscreen) {
            try {
                return start(base, device, true)
            } catch (e: IOException) {
                LOG.warn("The screen preview could not start without a window; it uses one from now on: ${e.message}")
                offscreen = false
            }
        }
        return start(base, device, false)
    }

    private fun start(base: Path, device: Device, offscreen: Boolean): Server {
        val sdk = RenpyProjectSettings.getInstance(project).sdk ?: throw IOException("No Ren'Py SDK is set for this project.")
        if (!sdk.isValid) throw IOException("The Ren'Py SDK at ${sdk.homePath} is not usable.")
        val hook = ensureHook()
        val work = dir.resolve("games").resolve(id(base) + if (device == Device.DESKTOP) "" else "-" + device.name.lowercase())
        Files.createDirectories(work.resolve("saves"))
        Files.createDirectories(work.resolve("log"))
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        server.soTimeout = START_TIMEOUT_MS
        val output = work.resolve("output.txt")
        val cmd = GeneralCommandLine(sdk.launcher.toString(), base.toString(), "ide_screen_preview", "--savedir", work.resolve("saves").toString())
            .withWorkingDirectory(base)
            .withEnvironment("RENPY_SEARCHPATH", hook.toString())
            .withEnvironment("RENPY_IDE_PREVIEW_PORT", server.localPort.toString())
            .withEnvironment("RENPY_LOG_BASE", work.resolve("log").toString())
            .withEnvironment("SDL_MAC_BACKGROUND_APP", "1")
            .withEnvironment("SDL_AUDIODRIVER", "dummy")
            .withEnvironment("PYTHONUNBUFFERED", "1")
            .apply { if (device.variant != null) withEnvironment("RENPY_VARIANT", device.variant) }
            .apply { if (offscreen) withEnvironment("SDL_VIDEODRIVER", "offscreen") }
        val process = cmd.toProcessBuilder()
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start()
        val socket = try {
            server.use { s ->
                // Wait for the game to connect, or to fail loading.
                val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
                s.soTimeout = 500
                var accepted: Socket? = null
                while (accepted == null) {
                    try {
                        accepted = s.accept()
                    } catch (_: SocketTimeoutException) {
                        if (!process.isAlive) throw IOException(startFailure(work, output))
                        if (System.currentTimeMillis() > deadline) {
                            process.destroyForcibly()
                            throw IOException("Ren'Py did not start the preview in ${START_TIMEOUT_MS / 1000} s.")
                        }
                    }
                }
                accepted
            }
        } catch (e: IOException) {
            if (process.isAlive) process.destroyForcibly()
            throw e
        }
        socket.soTimeout = REQUEST_TIMEOUT_MS
        val s = Server(base, device, process, socket)
        val ready = s.reader.readLine() ?: throw IOException(startFailure(work, output))
        LOG.info("Screen preview for $base (${device.label}): $ready")
        runCatching {
            val o = JsonParser.parseString(ready).asJsonObject
            s.variants = o.getAsJsonArray("variants")?.map { it.asString }.orEmpty()
            s.languages = o.getAsJsonArray("languages")?.map { it.asString }.orEmpty()
        }
        return s
    }

    /** What Ren'Py said when it could not load the game: the end of `traceback.txt` / `errors.txt`, or its output. */
    private fun startFailure(work: Path, output: Path): String {
        for (name in listOf("errors.txt", "traceback.txt")) {
            val f = work.resolve("log").resolve(name)
            if (Files.isRegularFile(f)) {
                val text = Files.readString(f).trim()
                if (text.isNotEmpty()) return "Ren'Py could not load the game:\n" + text.lines().take(40).joinToString("\n")
            }
        }
        val text = runCatching { Files.readString(output) }.getOrDefault("").trim()
        return "Ren'Py could not start the preview." + if (text.isEmpty()) "" else "\n" + text.lines().takeLast(30).joinToString("\n")
    }

    private fun scheduleIdleStop() {
        if (!idleWatch.compareAndSet(false, true)) return
        scope.launch {
            try {
                watchIdle()
            } finally {
                idleWatch.set(false)
            }
        }
    }

    private suspend fun watchIdle() {
        run {
            while (servers.isNotEmpty()) {
                delay(60_000)
                if (System.currentTimeMillis() - lastUse > IDLE_MS && mutex.tryLock()) {
                    try {
                        servers.values.forEach { it.stop() }
                        servers.clear()
                    } finally {
                        mutex.unlock()
                    }
                }
            }
        }
    }

    /** Stops every preview process (tests, project close). */
    fun stopAll() {
        servers.values.forEach { it.stop() }
        servers.clear()
    }

    override fun dispose() = stopAll()

    companion object {
        private val LOG = logger<RenpyScreenPreview>()
        private const val START_TIMEOUT_MS = 120_000
        private const val REQUEST_TIMEOUT_MS = 60_000
        private const val IDLE_MS = 10 * 60 * 1000L
        private const val HOOK = "zz_ide_screen_preview.rpy"

        fun getInstance(project: Project): RenpyScreenPreview = project.service()

        val dir: Path get() = Path.of(PathManager.getSystemPath(), "renpy-support", "designer")

        private const val DEVICE_SEPARATOR = "|"
        private const val MAX_PROCESSES = 2

        private fun key(base: Path): String = FileUtil.toSystemIndependentName(base.normalize().toString())

        private fun id(base: Path): String {
            val name = base.fileName?.toString()?.replace(Regex("[^A-Za-z0-9._-]"), "_") ?: "game"
            return name + "-" + Integer.toHexString(key(base).hashCode())
        }

        /** Writes the hook from the plugin's resources; drops a compiled copy of an older one. */
        @Throws(IOException::class)
        fun ensureHook(): Path {
            val bytes = RenpyScreenPreview::class.java.getResourceAsStream("/renpy/designer/hook/$HOOK")?.use { it.readBytes() }
                ?: throw IOException("missing resource $HOOK")
            val hook = dir.resolve("hook")
            val target = hook.resolve(HOOK)
            if (!(Files.exists(target) && Files.readAllBytes(target).contentEquals(bytes))) {
                Files.createDirectories(hook)
                Files.write(target, bytes)
                Files.deleteIfExists(hook.resolve(HOOK + "c"))
            }
            return hook
        }

        /**
         * The surface's pixels: rows of [pitch] bytes, each pixel a little-endian 32-bit integer whose
         * channels [masks] (r, g, b, a) give.
         */
        fun decode(bytes: ByteArray, width: Int, height: Int, pitch: Int, masks: List<Long>): BufferedImage {
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val shifts = masks.map { m -> if (m == 0L) -1 else java.lang.Long.numberOfTrailingZeros(m) }
            val row = IntArray(width)
            for (y in 0 until height) {
                val start = y * pitch
                for (x in 0 until width) {
                    val p = buffer.getInt(start + x * 4).toLong() and 0xFFFFFFFFL
                    fun channel(i: Int): Int = if (shifts[i] < 0) 255 else ((p and masks[i]) ushr shifts[i]).toInt() and 0xFF
                    row[x] = (channel(3) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
                }
                image.setRGB(0, y, width, 1, row, 0, width)
            }
            return image
        }
    }
}

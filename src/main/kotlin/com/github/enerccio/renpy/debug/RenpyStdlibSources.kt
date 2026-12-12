package com.github.enerccio.renpy.debug

import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.settings.RenpySdkActions
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.io.HttpRequests
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Sources of the standard library a Ren'Py SDK's Python runs, so the debugger can step into it.
 *
 * The SDK ships `lib/python3.X/` compiled only. CPython's source release of the same version has
 * the sources; `renpy_stdlib_sources.py`, run with the SDK's Python, keeps from it each module whose
 * compiled code and line numbers are the SDK's (modules Ren'Py changed are left out). They go to
 * `<system>/renpy-support/stdlib-sources/<sdk>/lib/python3.X/`, the SDK's own layout, which is
 * what [RenpyPositionConverter] maps the game's `lib/python3.X/…` frames to.
 *
 * The tarball is downloaded only after the user agrees ([offer]); it is kept for other SDKs with
 * the same Python.
 */
object RenpyStdlibSources {
    private val LOG = logger<RenpyStdlibSources>()
    private const val DECLINED = "renpy.stdlibSources.declined"
    private const val TIMEOUT_MS = 5 * 60 * 1000

    val dir: Path get() = Path.of(PathManager.getSystemPath(), "renpy-support", "stdlib-sources")

    private val versions = ConcurrentHashMap<String, String>()
    private val offered = ConcurrentHashMap.newKeySet<String>()

    /** The folder mirroring the SDK's home that holds its sources (`lib/python3.X/…`), whether or not it is filled yet. */
    fun mirror(sdkHome: Path): Path {
        val name = sdkHome.fileName?.toString()?.replace(Regex("[^A-Za-z0-9._-]"), "_") ?: "sdk"
        val id = Integer.toHexString(FileUtil.toSystemIndependentName(sdkHome.normalize().toString()).hashCode())
        return dir.resolve("$name-$id")
    }

    /** The mirror of [sdkHome] once its sources are there, else null. */
    fun ready(sdkHome: Path): Path? = mirror(sdkHome).takeIf { Files.isRegularFile(manifestPath(it)) }

    /** Whether [file] is one of these sources. */
    fun isSource(file: VirtualFile): Boolean {
        val root = FileUtil.toSystemIndependentName(dir.toString()) + "/"
        return file.isInLocalFileSystem && FileUtil.startsWith(file.path, root, com.intellij.openapi.util.SystemInfo.isFileSystemCaseSensitive)
    }

    /** "CPython 3.12.8" for a file in a mirror, from its manifest. */
    fun describe(file: VirtualFile): String? {
        var dir: VirtualFile? = file.parent
        while (dir != null) {
            dir.findChild("manifest.json")?.let { m ->
                val python = readManifest(Path.of(m.path))?.python ?: return null
                return "CPython $python"
            }
            dir = dir.parent
        }
        return null
    }

    /** The version of the SDK's Python, e.g. `3.12.8` (asks the interpreter; not on the EDT). */
    fun pythonVersion(sdk: RenpySdk): String? {
        versions[sdk.homePath]?.let { return it }
        val cmd = GeneralCommandLine(sdk.python.toString(), "-I", "-B", "-c", "import sys; print('%d.%d.%d' % sys.version_info[:3])")
            .withCharset(StandardCharsets.UTF_8)
        val out = try {
            CapturingProcessHandler(cmd).runProcess(30_000)
        } catch (e: Exception) {
            LOG.info("Could not ask ${sdk.python} its version: $e")
            return null
        }
        val version = out.stdout.trim().takeIf { out.exitCode == 0 && Regex("""\d+\.\d+\.\d+""").matches(it) } ?: return null
        versions[sdk.homePath] = version
        return version
    }

    /**
     * When a debug session starts and the SDK's standard library sources are missing, asks once per
     * Python version (and IDE session) whether to download them. Call off the EDT.
     */
    fun offer(project: Project, sdk: RenpySdk) {
        if (!sdk.isValid || ready(sdk.home) != null) return
        val version = pythonVersion(sdk) ?: return
        val props = PropertiesComponent.getInstance()
        if (props.getList(DECLINED)?.contains(version) == true || !offered.add(version)) return
        NotificationGroupManager.getInstance().getNotificationGroup(RenpySdkActions.NOTIFICATION_GROUP)
            .createNotification(
                "Step into the Python standard library?",
                "The SDK's Python $version has its standard library compiled only. Download CPython $version's " +
                    "sources from python.org (about 27 MB) so the debugger can show and step through them?",
                NotificationType.INFORMATION,
            )
            .addAction(NotificationAction.createSimpleExpiring("Download") { download(project, sdk) })
            .addAction(NotificationAction.createSimpleExpiring("Don't ask again") {
                props.setList(DECLINED, (props.getList(DECLINED).orEmpty() + version).distinct())
            })
            .notify(project)
    }

    /** Downloads and verifies the sources in the background; says how it went in a notification. */
    fun download(project: Project?, sdk: RenpySdk) {
        object : Task.Backgroundable(project, "Downloading Python standard library sources", true) {
            var result: Manifest? = null
            override fun run(indicator: ProgressIndicator) {
                result = install(sdk, indicator)
            }

            override fun onSuccess() {
                val m = result ?: return
                val left = if (m.different.isNullOrEmpty()) "" else
                    " Left out, as Ren'Py changed them: ${m.different.joinToString(", ")}."
                notify(project, "CPython ${m.python} sources ready", "${m.kept} standard library modules can be stepped into.$left", NotificationType.INFORMATION)
            }

            override fun onThrowable(error: Throwable) {
                LOG.info(error)
                notify(project, "Python standard library sources were not installed", error.message ?: error.toString(), NotificationType.ERROR)
            }
        }.queue()
    }

    /** Fetches the tarball if needed and fills the SDK's mirror. Blocking. */
    @Throws(IOException::class)
    fun install(sdk: RenpySdk, indicator: ProgressIndicator?): Manifest {
        val version = pythonVersion(sdk) ?: throw IOException("Could not run ${sdk.python}")
        val lib = Files.list(sdk.home.resolve("lib")).use { s ->
            s.filter { Files.isDirectory(it) && it.fileName.toString().startsWith("python3") }.findFirst().orElse(null)
        } ?: throw IOException("No lib/python3.* in ${sdk.home}")
        val tarball = dir.resolve("Python-$version.tgz")
        if (!Files.isRegularFile(tarball)) {
            Files.createDirectories(dir)
            val part = dir.resolve("Python-$version.tgz.part")
            indicator?.text = "Downloading CPython $version sources"
            HttpRequests.request("https://www.python.org/ftp/python/$version/Python-$version.tgz")
                .saveToFile(part.toFile(), indicator)
            Files.move(part, tarball, StandardCopyOption.REPLACE_EXISTING)
        }
        indicator?.text = "Checking the sources against the SDK's compiled modules"
        return extract(sdk.python, tarball, lib, mirror(sdk.home).resolve("lib").resolve(lib.fileName.toString()))
            ?.also { versions[sdk.homePath] = version }
            ?: throw IOException("Could not check the sources; see idea.log")
    }

    /** Runs the extractor: [tarball]'s modules that match [lib]'s `.pyc` files go to [out]. */
    fun extract(python: Path, tarball: Path, lib: Path, out: Path): Manifest? {
        Files.createDirectories(out.parent)
        val cmd = GeneralCommandLine(python.toString(), "-I", "-B", ensureScript().toString(), "extract", tarball.toString(), lib.toString(), out.toString())
            .withCharset(StandardCharsets.UTF_8)
        val output = CapturingProcessHandler(cmd).runProcess(TIMEOUT_MS)
        if (output.exitCode != 0 || output.isTimeout) {
            LOG.warn("Extracting $tarball failed (exit ${output.exitCode}): ${output.stderr.takeLast(2000)}")
            return null
        }
        // The mirror's root keeps a copy, so a file can tell which Python it is from.
        val manifest = out.resolve("manifest.json")
        Files.copy(manifest, manifestPath(out.parent.parent), StandardCopyOption.REPLACE_EXISTING)
        LocalFileSystem.getInstance().refreshNioFiles(listOf(out.parent.parent))
        return readManifest(manifest)
    }

    private fun manifestPath(mirror: Path): Path = mirror.resolve("manifest.json")

    private fun readManifest(path: Path): Manifest? = try {
        Gson().fromJson(Files.readString(path), Manifest::class.java)
    } catch (e: IOException) {
        null
    } catch (e: JsonSyntaxException) {
        null
    }

    @Throws(IOException::class)
    private fun ensureScript(): Path {
        val bytes = RenpyStdlibSources::class.java.getResourceAsStream("/renpy/stdlib/renpy_stdlib_sources.py")
            ?.use { it.readBytes() } ?: throw IOException("missing resource renpy_stdlib_sources.py")
        val target = dir.resolve("renpy_stdlib_sources.py")
        if (!(Files.exists(target) && Files.readAllBytes(target).contentEquals(bytes))) {
            Files.createDirectories(target.parent)
            Files.write(target, bytes)
        }
        return target
    }

    private fun notify(project: Project?, title: String, text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(RenpySdkActions.NOTIFICATION_GROUP)
            .createNotification(title, text, type).notify(project)
    }

    /** What the extractor reports. */
    class Manifest(val python: String?, val kept: Int, val different: List<String>?, val missing: Int)

    /** Starts [offer] on a pooled thread. */
    fun offerLater(project: Project, sdk: RenpySdk?) {
        if (sdk == null) return
        ApplicationManager.getApplication().executeOnPooledThread { offer(project, sdk) }
    }
}

package com.github.enerccio.renpy.sdk

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.io.Decompressor
import com.intellij.util.io.HttpRequests
import com.intellij.util.system.CpuArch
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** The release index at renpy.org/dl/: a plain directory listing with one folder per version. */
object RenpyReleases {
    const val BASE_URL = "https://www.renpy.org/dl/"

    private val VERSION_DIR = Regex("""href="(\d+(?:\.\d+){1,3})/"""")

    /** Versions from the index HTML, newest first. Non-version folders are skipped. */
    fun parseIndex(html: String): List<RenpyVersion> =
        VERSION_DIR.findAll(html).map { RenpyVersion(it.groupValues[1]) }.distinct().sortedDescending().toList()

    fun fetchVersions(indicator: ProgressIndicator?): List<RenpyVersion> =
        parseIndex(HttpRequests.request(BASE_URL).readString(indicator))

    /** The SDK archive for this host. The `.zip` holds all desktop platforms; ARM Linux has its own build. */
    fun archiveName(version: RenpyVersion): String =
        if (SystemInfo.isLinux && CpuArch.isArm64()) "renpy-$version-sdkarm.tar.bz2" else "renpy-$version-sdk.zip"

    /**
     * Finds [fileName]'s SHA-256 in a `checksums.txt`. The file is PGP-signed text with `# md5`,
     * `# sha1` and `# sha256` sections of `<hash> <filename>` lines.
     */
    fun parseSha256(checksums: String, fileName: String): String? {
        var inSha256 = false
        for (raw in checksums.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#")) {
                inSha256 = line.removePrefix("#").trim().equals("sha256", ignoreCase = true)
                continue
            }
            if (line.startsWith("-----")) inSha256 = false
            if (!inSha256 || line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2 && parts[1].trim() == fileName && parts[0].length == 64) return parts[0].lowercase()
        }
        return null
    }

    /**
     * Downloads, verifies and extracts an SDK into [installRoot]. Returns the SDK home
     * (`<installRoot>/renpy-<version>-sdk`). Nothing is left behind on failure.
     */
    fun install(version: RenpyVersion, installRoot: Path, indicator: ProgressIndicator): Path {
        val archive = archiveName(version)
        val dirUrl = "$BASE_URL$version/"

        indicator.isIndeterminate = true
        indicator.text = "Fetching checksums for Ren'Py $version"
        val expected = parseSha256(HttpRequests.request(dirUrl + "checksums.txt").readString(indicator), archive)
            ?: throw IOException("No SHA-256 for $archive in $dirUrl" + "checksums.txt")

        Files.createDirectories(installRoot)
        val tmp = Files.createTempFile(installRoot, ".download-", "-$archive")
        val staging = installRoot.resolve(".staging-$version")
        try {
            indicator.isIndeterminate = false
            indicator.text = "Downloading $archive"
            HttpRequests.request(dirUrl + archive).saveToFile(tmp.toFile(), indicator)

            indicator.isIndeterminate = true
            indicator.text = "Verifying $archive"
            val actual = sha256(tmp)
            if (!actual.equals(expected, ignoreCase = true)) {
                throw IOException("Checksum mismatch for $archive: expected $expected, got $actual")
            }

            indicator.text = "Extracting $archive"
            deleteRecursively(staging)
            val decompressor = if (archive.endsWith(".zip")) Decompressor.Zip(tmp).withZipExtensions() else Decompressor.Tar(tmp)
            decompressor.extract(staging)
            indicator.checkCanceled()

            // The archive holds one top-level folder, renpy-<version>-sdk.
            val top = staging.listDirectoryEntries().singleOrNull { it.isDirectory() } ?: staging
            val home = installRoot.resolve(if (top == staging) "renpy-$version-sdk" else top.name)
            if (Files.exists(home)) throw IOException("$home already exists")
            Files.move(top, home, StandardCopyOption.ATOMIC_MOVE)
            makeExecutable(home)
            if (!RenpySdkLayout.isSdkHome(home)) throw IOException("Extracted archive is not a Ren'Py SDK: $home")
            return home
        } finally {
            Files.deleteIfExists(tmp)
            deleteRecursively(staging)
        }
    }

    /** Zip extraction may drop the executable bits that the launcher binaries need. */
    private fun makeExecutable(home: Path) {
        if (SystemInfo.isWindows) return
        home.resolve("renpy.sh").toFile().setExecutable(true, false)
        val lib = home.resolve("lib")
        if (!lib.isDirectory()) return
        for (dir in lib.listDirectoryEntries("py3-*")) {
            for (f in dir.listDirectoryEntries()) if (Files.isRegularFile(f)) f.toFile().setExecutable(true, false)
        }
        val app = home.resolve("renpy.app/Contents/MacOS")
        if (app.isDirectory()) app.listDirectoryEntries().forEach { it.toFile().setExecutable(true, false) }
    }

    fun sha256(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun deleteRecursively(path: Path) {
        if (Files.exists(path)) path.toFile().deleteRecursively()
    }
}

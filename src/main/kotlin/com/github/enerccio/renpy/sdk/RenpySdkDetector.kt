package com.github.enerccio.renpy.sdk

import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** Finds SDKs already on disk in the usual places. */
object RenpySdkDetector {
    fun candidateRoots(): List<Path> {
        val home = Path.of(System.getProperty("user.home"))
        val roots = mutableListOf(
            RenpySdkRegistry.getInstance().installRoot,
            home, home.resolve("Downloads"), home.resolve("Desktop"), home.resolve("Applications"),
            home.resolve("Documents"), home.resolve("opt"),
        )
        when {
            SystemInfo.isMac -> roots.add(Path.of("/Applications"))
            SystemInfo.isWindows -> listOfNotNull(System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"), "C:\\")
                .forEach { roots.add(Path.of(it)) }
            else -> roots.addAll(listOf(Path.of("/opt"), Path.of("/usr/local")))
        }
        return roots.distinct()
    }

    /** SDK homes found one level below the candidate roots, e.g. `~/Downloads/renpy-8.6.2-sdk`. */
    fun detect(): List<Path> = candidateRoots().filter { it.isDirectory() }.flatMap { root ->
        runCatching {
            root.listDirectoryEntries().filter { it.name.lowercase().startsWith("renpy") && it.isDirectory() }
        }.getOrDefault(emptyList())
    }.filter { RenpySdkLayout.isSdkHome(it) && Files.isReadable(it) }.distinct()
}

package com.github.enerccio.renpy.run

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.execution.filters.ConsoleFilterProvider
import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Path

/**
 * Links Ren'Py file references in console output to the editor:
 * tracebacks (`File "game/script.rpy", line 12`) and lint/compile messages (`game/script.rpy:12`).
 * `game/…` paths resolve against the game base, `renpy/…` against the SDK.
 */
class RenpyTracebackFilter(
    private val project: Project,
    private val gameBase: Path?,
    private val sdkHome: Path?,
) : Filter {
    override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
        val lineStart = entireLength - line.length
        val items = mutableListOf<Filter.ResultItem>()
        for (regex in PATTERNS) {
            for (m in regex.findAll(line)) {
                val path = m.groups[1] ?: continue
                val lineNo = m.groupValues[2].toIntOrNull() ?: continue
                val file = resolve(path.value) ?: continue
                val vf = LocalFileSystem.getInstance().findFileByNioFile(file) ?: continue
                items += Filter.ResultItem(
                    lineStart + path.range.first,
                    lineStart + m.range.last + 1,
                    OpenFileHyperlinkInfo(project, vf, (lineNo - 1).coerceAtLeast(0)),
                )
            }
            if (items.isNotEmpty()) break
        }
        return if (items.isEmpty()) null else Filter.Result(items)
    }

    fun resolve(path: String): Path? {
        val p = runCatching { Path.of(path) }.getOrNull() ?: return null
        return when {
            p.isAbsolute -> p
            path.startsWith("renpy/") || path.startsWith("launcher/") -> sdkHome?.resolve(p)
            else -> gameBase?.resolve(p)
        }
    }

    companion object {
        val PATTERNS = listOf(
            Regex("""File "([^"]+\.(?:rpym?|py))", line (\d+)"""),
            Regex("""((?:[A-Za-z]:)?[^\s:"']*\.rpym?):(\d+)"""),
        )
    }
}

/** Adds [RenpyTracebackFilter] to every console in a Ren'Py project (tests, terminals, other run types). */
class RenpyConsoleFilterProvider : ConsoleFilterProvider {
    override fun getDefaultFilters(project: Project): Array<Filter> {
        val base = RenpyProjectUtil.gameBase(project)?.toNioPath() ?: return Filter.EMPTY_ARRAY
        val sdk = RenpyProjectSettings.getInstance(project).sdk?.home
        return arrayOf(RenpyTracebackFilter(project, base, sdk))
    }
}

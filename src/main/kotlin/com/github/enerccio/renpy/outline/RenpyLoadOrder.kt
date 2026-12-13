package com.github.enerccio.renpy.outline

import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPsiUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil

/**
 * A script as Ren'Py loads it: [path] is relative to `game/` (or `renpy/common/`) without `.rpy`
 * (or `_ren.py`), as Ren'Py sorts it; [name] is the file's own path, to show.
 */
data class RenpyScript(val path: String, val file: PsiFile, val common: Boolean, val name: String = "$path.rpy") {
    /** A `_ren.py` file: Python, with its Ren'Py statements in `"""renpy` blocks. */
    val renPy: Boolean get() = name.endsWith("_ren.py")
}

/** Code that runs while the game starts: a `python early` block, or an init statement with its priority. */
data class RenpyInitEntry(
    val priority: Int,
    val early: Boolean,
    val script: RenpyScript,
    /** Where the statement starts in its file. */
    val offset: Int,
    val line: Int,
    val text: String,
)

data class RenpyLabelEntry(val name: String, val script: RenpyScript, val element: PsiElement, val line: Int)

/**
 * Ren'Py's load order, as `renpy/script.py` has it. Scripts load Ren'Py's own (`renpy/common`)
 * first, then the game's, sorted by `game_key`; init code is then stably sorted by priority, so
 * within one priority it runs in script order, then in the order it is written. `python early`
 * runs before all of it, as each script loads.
 */
object RenpyLoadOrder {
    /** `game_key` of `renpy/script.py`, for a game script's [path] (relative to `game/`, no extension). */
    fun gameKey(path: String, hasLibs: Boolean = false, hasMods: Boolean = false): Triple<Int, String, String> {
        val parts = path.split("/")
        var priority = 1
        var sortKey = path
        if (hasLibs && path.startsWith("libs/")) {
            priority = 0
            if (parts.size > 2) sortKey = parts.drop(2).joinToString("/")
        }
        if (hasMods && path.startsWith("mods/")) {
            priority = 2
            sortKey = if (parts.size > 2) parts.drop(2).joinToString("/") else parts[1]
        }
        priority *= 2
        if (sortKey >= "A") priority += 1
        return Triple(priority, sortKey, path)
    }

    private val KEY_ORDER = compareBy<Triple<Int, String, String>>({ it.first }, { it.second }, { it.third })

    /** The scripts in load order: Ren'Py's own (if [common]) then the game's. */
    fun scripts(project: Project, common: Boolean): List<RenpyScript> {
        val psi = PsiManager.getInstance(project)
        val rv = ArrayList<RenpyScript>()
        if (common) {
            val sdk = RenpyProjectSettings.getInstance(project).sdk
            val dir = sdk?.let { LocalFileSystem.getInstance().findFileByNioFile(it.home.resolve("renpy/common")) }
            if (dir != null) {
                scriptFiles(dir).sortedBy { it.first }
                    .forEach { (path, vf) -> psi.findFile(vf)?.let { rv += RenpyScript(path, it, true, VfsUtilCore.getRelativePath(vf, dir) ?: vf.name) } }
            }
        }
        val game = RenpyProjectUtil.gameBase(project)?.findChild("game") ?: return rv
        val hasLibs = game.findFileByRelativePath("libs/libs.txt") != null
        val hasMods = game.findFileByRelativePath("mods/mods.txt") != null
        scriptFiles(game)
            .sortedWith(compareBy(KEY_ORDER) { gameKey(it.first, hasLibs, hasMods) })
            .forEach { (path, vf) -> psi.findFile(vf)?.let { rv += RenpyScript(path, it, false, VfsUtilCore.getRelativePath(vf, game) ?: vf.name) } }
        return rv
    }

    /** `.rpy` and `_ren.py` files under [dir], by their path without the extension (translations in `tl/` included). */
    private fun scriptFiles(dir: VirtualFile): List<Pair<String, VirtualFile>> {
        val rv = ArrayList<Pair<String, VirtualFile>>()
        VfsUtilCore.iterateChildrenRecursively(dir, { f ->
            if (!f.isDirectory || f == dir) return@iterateChildrenRecursively true
            val rel = VfsUtilCore.getRelativePath(f, dir) ?: return@iterateChildrenRecursively false
            rel != "cache" && rel != "saves"
        }) { f ->
            if (!f.isDirectory && f.fileType == RenpyFileType && f.extension == "rpy") {
                VfsUtilCore.getRelativePath(f, dir)?.let { rv += it.removeSuffix(".rpy") to f }
            } else if (!f.isDirectory && f.name.endsWith("_ren.py")) {
                VfsUtilCore.getRelativePath(f, dir)?.let { rv += it.removeSuffix("_ren.py") to f }
            }
            true
        }
        return rv
    }

    /** The init code of [scripts] in the order it runs: `python early` first, then by priority. */
    fun initOrder(scripts: List<RenpyScript>): List<RenpyInitEntry> {
        val all = scripts.flatMap { initEntries(it) }
        return all.filter { it.early } + all.filter { !it.early }.sortedBy { it.priority } // stable, as Python's sort
    }

    private val EARLY = Regex("""^python\s+early\b""")
    private val OFFSET = Regex("""^init\s+offset\s*=\s*(-?\d+)""")
    private val INIT = Regex("""^init(?:\s+(-?\d+))?(?![\w.])(?!\s+label\b)""") // `init label` is a label
    private val WITH_PRIORITY = Regex("""^(?:define|default|transform)(?:\s+(-?\d+))?\s""")
    private val IMAGE = Regex("""^image\s""")
    private val SCREEN = Regex("""^screen\s""")
    private val AT_OFFSET = Regex("""^(?:style|layeredimage)\s|^translate\s+\S+\s+strings\b""")

    /** The top-level statements of one script that run while the game starts, with their priorities. */
    fun initEntries(script: RenpyScript): List<RenpyInitEntry> {
        val rv = ArrayList<RenpyInitEntry>()
        val text = script.file.text
        var offset = 0 // `init offset = N`, for the rest of the file
        for ((start, first) in statements(script)) {
            fun entry(priority: Int, early: Boolean = false) {
                rv += RenpyInitEntry(priority, early, script, start, StringUtil.offsetToLineNumber(text, start) + 1, first)
            }
            OFFSET.find(first)?.let {
                offset = it.groupValues[1].toInt()
                continue
            }
            when {
                EARLY.containsMatchIn(first) -> entry(0, early = true)
                INIT.containsMatchIn(first) -> entry(number(INIT.find(first)!!) + offset)
                WITH_PRIORITY.containsMatchIn(first) -> entry(number(WITH_PRIORITY.find(first)!!) + offset)
                IMAGE.containsMatchIn(first) -> entry(500 + offset)
                SCREEN.containsMatchIn(first) -> entry(-500 + offset) // `screen 2 name`: a language version, not a priority
                AT_OFFSET.containsMatchIn(first) -> entry(offset)
            }
        }
        return rv
    }

    /** The top-level statements of [script], each by where it starts and its first line. */
    private fun statements(script: RenpyScript): List<Pair<Int, String>> {
        if (!script.renPy) {
            return script.file.children
                .filter { !(it is PsiWhiteSpace || it is PsiComment || it is PsiErrorElement || it.textLength == 0) }
                .map { it.textRange.startOffset to it.text.lineSequence().first().trim() }
        }
        // A `_ren.py` file: the unindented lines of its `"""renpy` blocks (the Python after a block is
        // the body of the block's last statement), as `renpy/lexer.py` reads it.
        val rv = ArrayList<Pair<Int, String>>()
        var inBlock = false
        var at = 0
        for (line in script.file.text.split('\n')) {
            when {
                !inBlock && line.startsWith("\"\"\"renpy") -> inBlock = true
                inBlock && line.trim() == "\"\"\"" -> inBlock = false
                inBlock && line.isNotBlank() && !line[0].isWhitespace() && !line.startsWith("#") -> rv += at to line.trim()
            }
            at += line.length + 1
        }
        return rv
    }

    private fun number(m: MatchResult): Int = m.groupValues[1].takeIf { it.isNotEmpty() }?.toInt() ?: 0

    /** The labels of [scripts], each script's in the order they are written (`call ... from` labels left out). */
    fun labels(scripts: List<RenpyScript>): List<RenpyLabelEntry> = scripts.filter { !it.renPy }.flatMap { script ->
        val text = script.file.text
        PsiTreeUtil.findChildrenOfType(script.file, RenpyDeclaration::class.java)
            .filter { it.kind == RenpyDeclKind.LABEL && it.parent?.node?.elementType != RenpyElementTypes.CALL }
            .mapNotNull { decl ->
                val name = decl.name ?: return@mapNotNull null
                RenpyLabelEntry(RenpyPsiUtil.fullLabelName(decl, name), script, decl, StringUtil.offsetToLineNumber(text, decl.textRange.startOffset) + 1)
            }
    }
}

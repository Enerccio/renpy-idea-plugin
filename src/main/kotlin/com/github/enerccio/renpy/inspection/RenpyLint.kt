package com.github.enerccio.renpy.inspection

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.util.PathUtil
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiFile
import com.intellij.util.Alarm
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** One thing Ren'Py reported about a line: a lint message, or a parse error (`error`). */
data class RenpyLintProblem(val line: Int, val message: String, val error: Boolean)

/**
 * Runs the SDK's `lint` on the game after its scripts are saved (and when the project opens) and
 * keeps what it reported, by file, for [RenpyLintAnnotator]. One run at a time; saves during a run
 * start one more after it.
 *
 * Lint loads the game as running it does, so it writes the `.rpyc` files; `errors.txt`,
 * `traceback.txt` and `log.txt` it leaves in the game's folder are removed unless they were there.
 */
@Service(Service.Level.PROJECT)
class RenpyLintService(private val project: Project) : Disposable {
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val running = AtomicBoolean(false)
    @Volatile private var again = false
    @Volatile private var startedAt = 0L
    private val problems = ConcurrentHashMap<String, List<RenpyLintProblem>>()

    /** Asks for a run soon; runs requested close together are one. */
    fun request() {
        if (project.isDisposed) return
        alarm.cancelAllRequests()
        alarm.addRequest({ runNow() }, DELAY_MS)
    }

    /** What the last run reported for [file], unless the file changed since that run began. */
    fun problems(file: VirtualFile): List<RenpyLintProblem> {
        if (file.timeStamp > startedAt) return emptyList()
        return problems[file.path].orEmpty()
    }

    /** Runs lint now on this thread (tests; the alarm otherwise). Returns false if it could not run. */
    fun runNow(): Boolean {
        if (!running.compareAndSet(false, true)) {
            again = true
            return false
        }
        try {
            val settings = RenpyProjectSettings.getInstance(project)
            val sdk = settings.sdk
            val base = com.intellij.openapi.application.ReadAction.compute<VirtualFile?, Throwable> { RenpyProjectUtil.gameBase(project) }
            if (!settings.lintAfterSave || sdk == null || base == null) {
                if (problems.isNotEmpty()) { problems.clear(); restartHighlighting() }
                return false
            }
            startedAt = System.currentTimeMillis()
            val dir = base.toNioPath()
            val leftovers = listOf("errors.txt", "traceback.txt", "log.txt").map { dir.resolve(it) }.filterNot { Files.exists(it) }
            val cmd = GeneralCommandLine(sdk.launcher.toString(), base.path, "lint")
                .withWorkingDirectory(dir)
                .withEnvironment("PYTHONUNBUFFERED", "1")
            val output = try {
                CapturingProcessHandler(cmd).runProcess(TIMEOUT_MS)
            } finally {
                leftovers.forEach { runCatching { Files.deleteIfExists(it) } }
            }
            if (output.isTimeout) {
                LOG.warn("Ren'Py lint timed out")
                return false
            }
            val found = parse(output.stdout + "\n" + output.stderr, base)
            problems.clear()
            problems.putAll(found)
            restartHighlighting()
            return true
        } catch (e: Exception) {
            LOG.warn("Ren'Py lint could not run", e)
            return false
        } finally {
            running.set(false)
            if (again) {
                again = false
                request()
            }
        }
    }

    private fun restartHighlighting() {
        ApplicationManager.getApplication().invokeLater({ DaemonCodeAnalyzer.getInstance(project).restart() }, project.disposed)
    }

    override fun dispose() {}

    companion object {
        private val LOG = logger<RenpyLintService>()
        private const val DELAY_MS = 1500
        private const val TIMEOUT_MS = 180_000

        /** `game/script.rpy:12 message`, as lint's `report()` prints. */
        private val REPORT = Regex("""^(\S[^\n]*?\.(?:rpy|rpym|py)):(\d+) (.+)$""")

        /** `File "game/script.rpy", line 3: message`, as a parse error is printed. */
        private val PARSE_ERROR = Regex("""^File "([^"]+)", line (\d+): (.+)$""")

        /** A section of the report after the messages ("Unreachable Statements:", "Statistics:"). */
        private val SECTION = Regex("""^[A-Z][^:]*:\s*$""")

        @JvmStatic
        fun getInstance(project: Project): RenpyLintService = project.service()

        /** Lint's messages by file path. Text tags and missing labels are left to the plugin's own checks. */
        fun parse(output: String, base: VirtualFile): Map<String, List<RenpyLintProblem>> {
            val found = LinkedHashMap<String, MutableList<RenpyLintProblem>>()
            fun add(path: String, line: Int, message: String, error: Boolean) {
                val file = (if (Path.of(path).isAbsolute) LocalFileSystem.getInstance().findFileByPath(path) else base.findFileByRelativePath(path)) ?: return
                found.getOrPut(file.path) { mutableListOf() } += RenpyLintProblem(line, message, error)
            }
            for (raw in output.lineSequence()) {
                val line = raw.trimEnd().removePrefix("﻿")
                PARSE_ERROR.find(line)?.let { add(it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3], error = true) }
                if (SECTION.matches(line)) break
                val m = REPORT.find(line) ?: continue
                val message = m.groupValues[3]
                if (OWN_CHECKS.any { message.contains(it, ignoreCase = true) }) continue
                add(m.groupValues[1], m.groupValues[2].toInt(), message, error = false)
            }
            return found
        }

        /** Lint messages the plugin's own inspections already show, as they are typed. */
        private val OWN_CHECKS = listOf("text tag", "nonexistent label")
    }
}

/** Starts a lint run when a script of a game is saved, changed on disk, added, removed or moved. */
class RenpyLintFileListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (project.isDisposed) return
        val relevant = events.any { event ->
            if (event is VFilePropertyChangeEvent && !event.isRename) return@any false
            val path = event.path
            if (!isScript(path) && !(event is VFilePropertyChangeEvent && isScript(event.oldPath))) return@any false
            val dir = LocalFileSystem.getInstance().findFileByPath(PathUtil.getParentPath(path)) ?: return@any false
            RenpyProjectUtil.gameBaseFor(dir) != null
        }
        if (relevant) RenpyLintService.getInstance(project).request()
    }

    private fun isScript(path: String) = path.endsWith(".rpy") || path.endsWith(".rpym") || path.endsWith("_ren.py")
}

/** Shows in the editor what Ren'Py's lint last reported for the file. */
class RenpyLintAnnotator : ExternalAnnotator<RenpyLintAnnotator.Info, List<RenpyLintProblem>>() {
    class Info(val project: Project, val file: VirtualFile)

    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Info? = collectInformation(file)

    override fun collectInformation(file: PsiFile): Info? {
        val vf = file.virtualFile ?: return null
        // Lint read the saved file: with unsaved changes its line numbers may be off.
        if (FileDocumentManager.getInstance().isFileModified(vf)) return null
        return Info(file.project, vf)
    }

    companion object {
        /**
         * Whether the plugin's undefined-reference inspection already reports what [message] says
         * about a name on the line at [range] (`'eileen happy' is not an image.`, `Could not
         * evaluate 'fade2'…`): the same problem would show twice.
         */
        fun shownByPlugin(file: PsiFile, range: TextRange, message: String): Boolean {
            val key = com.intellij.codeInsight.daemon.HighlightDisplayKey.find(RenpyUndefinedReferenceInspection.SHORT_NAME) ?: return false
            val profile = com.intellij.profile.codeInspection.InspectionProjectProfileManager.getInstance(file.project).currentProfile
            if (!profile.isToolEnabled(key, file)) return false
            val refs = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(file, com.github.enerccio.renpy.psi.RenpyReferenceElement::class.java)
                .filter { range.intersects(it.textRange) }
            return refs.any { ref ->
                message.contains("'${ref.refName}'") && RenpyUndefinedReferenceInspection.problem(ref) != null
            }
        }
    }

    override fun doAnnotate(info: Info): List<RenpyLintProblem> = RenpyLintService.getInstance(info.project).problems(info.file)

    override fun apply(file: PsiFile, problems: List<RenpyLintProblem>, holder: AnnotationHolder) {
        val document = file.viewProvider.document ?: return
        for (p in problems) {
            val index = p.line - 1
            if (index < 0 || index >= document.lineCount) continue
            val start = document.getLineStartOffset(index)
            val end = document.getLineEndOffset(index)
            if (shownByPlugin(file, TextRange(start, end), p.message)) continue
            val text = document.charsSequence.subSequence(start, end)
            val indent = text.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: 0
            if (start + indent >= end) continue
            holder.newAnnotation(if (p.error) HighlightSeverity.ERROR else HighlightSeverity.WARNING, "Ren'Py lint: ${p.message}")
                .range(TextRange(start + indent, end))
                .create()
        }
    }
}

package com.github.enerccio.renpy.designer

import com.github.enerccio.renpy.decompile.RenpyDecompiledScripts
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.math.abs

/**
 * The "Scene" side of a script: the scene at the caret as the project's Ren'Py shows it there,
 * from the `scene`, `show` and `hide` statements that lead to it (see [RenpyScenePlan]). Clicking
 * an image puts the caret on the statement that showed it; dragging it writes its new position
 * (`xpos`/`ypos` in the statement's ATL block). Edits show without saving.
 */
class RenpySceneDesigner(
    private val project: Project,
    private val file: VirtualFile,
    private val textEditor: TextEditor,
    private val base: Path,
) : UserDataHolderBase(), FileEditor {

    /** The file's name as Ren'Py knows it, relative to the base folder: `game/script.rpy`. */
    private val relative: String = base.relativize(Path.of(file.path)).toString().replace('\\', '/')

    private val preview = RenpyScreenPreview.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val canvas = Canvas()
    private val status = JBLabel().apply {
        border = JBUI.Borders.empty(2, 6)
        foreground = UIUtil.getContextHelpForeground()
    }
    private val panel = JPanel(BorderLayout())

    /** The statements the scene shown was made of, and the last result (for tests). */
    @Volatile var plan: List<RenpyScenePlan.Statement> = emptyList()
        private set
    @Volatile var lastResult: RenpyScreenPreview.Result? = null
        private set
    private var renderedPlan: List<Pair<Int, String>>? = null

    init {
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
        toolbar.add(JButton("Refresh", AllIcons.Actions.Refresh).apply {
            toolTipText = "Render the scene again"
            addActionListener { renderedPlan = null; request() }
        })
        toolbar.add(status)
        panel.add(toolbar, BorderLayout.NORTH)
        panel.add(canvas, BorderLayout.CENTER)

        textEditor.editor.caretModel.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) = request()
        }, this)
        textEditor.editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = request()
        }, this)
        panel.addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && panel.isShowing) request()
        }
        preview.addListener(this) { renderedPlan = null; request() }
        preview.designing(file.path, this)

        @OptIn(FlowPreview::class)
        scope.launch {
            requests.debounce(250).collectLatest { render() }
        }
    }

    /** Renders again (soon), if the scene at the caret changed. */
    fun request() {
        requests.tryEmit(Unit)
    }

    /** The scene's statements at the caret, from the committed PSI. */
    private fun planAtCaret(): List<RenpyScenePlan.Statement> {
        val document = textEditor.editor.document
        val documents = PsiDocumentManager.getInstance(project)
        documents.commitDocument(document)
        val psi = documents.getPsiFile(document) ?: return emptyList()
        return ReadAction.compute<List<RenpyScenePlan.Statement>, RuntimeException> {
            RenpyScenePlan.statementsAt(psi, textEditor.editor.caretModel.offset)
        }
    }

    private suspend fun render() {
        val statements = withContext(Dispatchers.EDT) {
            if (!panel.isShowing) return@withContext null
            planAtCaret()
        } ?: return
        val key = statements.map { it.line to it.text }
        if (key == renderedPlan) return
        if (statements.isEmpty()) {
            withContext(Dispatchers.EDT) {
                plan = statements
                renderedPlan = key
                lastResult = null
                canvas.result = null
                status.text = "No scene here: no scene or show statement leads to this line."
                canvas.repaint()
            }
            return
        }
        withContext(Dispatchers.EDT) { status.text = "Rendering the scene…" }
        val result = preview.scene(base, statements.map { RenpyScreenPreview.SceneStatement(relative, it.line, it.text) })
        withContext(Dispatchers.EDT) {
            plan = statements
            renderedPlan = key
            show(result)
        }
    }

    private fun show(result: RenpyScreenPreview.Result) {
        lastResult = result
        when (result) {
            is RenpyScreenPreview.SceneRendered -> {
                canvas.result = result
                status.foreground = UIUtil.getContextHelpForeground()
                val first = plan.first()
                status.text = "${result.sprites.size} image" + (if (result.sprites.size == 1) "" else "s") +
                    ", from line ${first.line} (${plan.size} statement" + (if (plan.size == 1) "" else "s") + "), " +
                    "rendered by Ren'Py in ${result.millis} ms. Click an image for its statement, drag it to move it."
            }
            is RenpyScreenPreview.Failed -> {
                status.foreground = JBColor.RED
                status.text = result.message + (result.line?.let { " (line $it)" } ?: "")
            }
            else -> {}
        }
        canvas.repaint()
    }

    /** The statement that showed [sprite] in the scene shown. */
    fun statementOf(sprite: RenpyScreenPreview.Sprite): RenpyScenePlan.Statement? = plan.getOrNull(sprite.statement)

    /** Puts the caret on [line] (1-based) of this file. */
    fun navigate(line: Int) {
        val editor = textEditor.editor
        val l = (line - 1).coerceIn(0, editor.document.lineCount - 1)
        val text = editor.document.charsSequence.subSequence(editor.document.getLineStartOffset(l), editor.document.getLineEndOffset(l))
        editor.caretModel.moveToLogicalPosition(LogicalPosition(l, text.indexOfFirst { it != ' ' && it != '\t' }.coerceAtLeast(0)))
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    }

    /** The image drawn topmost at a point of the screen (virtual pixels). */
    fun spriteAt(x: Double, y: Double): RenpyScreenPreview.Sprite? =
        (canvas.result?.sprites ?: emptyList()).lastOrNull { x >= it.x && y >= it.y && x < it.x + it.width && y < it.y + it.height }

    /** The canvas, and the point of it where a point of the screen (virtual pixels) is drawn. */
    val canvasComponent: JComponent get() = canvas

    fun pointOf(x: Double, y: Double): java.awt.Point? {
        val (scale, ox, oy) = canvas.placement() ?: return null
        return java.awt.Point(Math.round(ox + x * scale).toInt(), Math.round(oy + y * scale).toInt())
    }

    /**
     * Moves [sprite] by [dx], [dy] (screen pixels): its statement gets the new position, as a
     * fraction of the screen, in its ATL block. One undo step.
     */
    fun move(sprite: RenpyScreenPreview.Sprite, dx: Double, dy: Double): Boolean {
        val result = canvas.result ?: return false
        val statement = statementOf(sprite) ?: return false
        val element = statement.element
        if (!element.isValid) return false
        val document = textEditor.editor.document
        val start = element.textRange.startOffset
        val original = element.text.trimEnd()
        val lineStart = document.getLineStartOffset(document.getLineNumber(start))
        val indent = document.charsSequence.subSequence(lineStart, start).toString()
        if (indent.isNotBlank()) return false
        val xpos = RenpyScenePlan.fraction(sprite.posX + dx, result.width)
        val ypos = RenpyScenePlan.fraction(sprite.posY + dy, result.height)
        val replacement = RenpyScenePlan.withPosition(original, indent, xpos, ypos)
        WriteCommandAction.runWriteCommandAction(project, "Move ${sprite.tag}", null, {
            document.replaceString(start, start + original.length, replacement)
        })
        return true
    }

    private inner class Canvas : JComponent() {
        var result: RenpyScreenPreview.SceneRendered? = null
        private var hover: RenpyScreenPreview.Sprite? = null
        private var drag: RenpyScreenPreview.Sprite? = null
        private var click: RenpyScreenPreview.Sprite? = null
        private var dragStart: java.awt.Point? = null
        private var dragAt: java.awt.Point? = null

        init {
            val mouse = object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val s = at(e)
                    if (s != hover) {
                        hover = s
                        toolTipText = s?.let { sp ->
                            "${sp.name}: ${statementOf(sp)?.let { "line ${it.line}, " }.orEmpty()}click to go there" +
                                (if (statementOf(sp)?.kind == "scene") "" else ", drag to move it")
                        }
                        cursor = if (s != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                        repaint()
                    }
                }

                override fun mouseExited(e: MouseEvent) {
                    hover = null
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    // The background (what `scene` showed) is clicked, not moved.
                    drag = at(e)?.takeIf { s -> statementOf(s)?.kind != "scene" }
                    click = at(e)
                    dragStart = e.point
                    dragAt = e.point
                }

                override fun mouseDragged(e: MouseEvent) {
                    if (drag == null) return
                    dragAt = e.point
                    repaint()
                }

                override fun mouseReleased(e: MouseEvent) {
                    val start = dragStart ?: return
                    val sprite = drag
                    val clicked = click
                    drag = null
                    click = null
                    val (scale, _, _) = placement() ?: return
                    val moved = abs(e.x - start.x) + abs(e.y - start.y) > 3
                    if (moved && sprite != null) {
                        move(sprite, (e.x - start.x) / scale, (e.y - start.y) / scale)
                    } else if (!moved && clicked != null) {
                        statementOf(clicked)?.let { navigate(it.line) }
                    }
                    repaint()
                }
            }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
        }

        private fun at(e: MouseEvent): RenpyScreenPreview.Sprite? {
            val (scale, ox, oy) = placement() ?: return null
            return spriteAt((e.x - ox) / scale, (e.y - oy) / scale)
        }

        /** Scale (component pixels a screen pixel) and offset of the scene in the component. */
        fun placement(): Triple<Double, Double, Double>? {
            val r = result ?: return null
            val scale = minOf(width.toDouble() / r.width, height.toDouble() / r.height)
            return Triple(scale, (width - r.width * scale) / 2, (height - r.height * scale) / 2)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.color = JBColor.PanelBackground
            g2.fillRect(0, 0, width, height)
            val r = result ?: return
            val (scale, ox, oy) = placement() ?: return
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g2.drawImage(r.image, ox.toInt(), oy.toInt(), (r.width * scale).toInt(), (r.height * scale).toInt(), null)
            fun rect(s: RenpyScreenPreview.Sprite, dx: Double = 0.0, dy: Double = 0.0) = java.awt.geom.Rectangle2D.Double(
                ox + s.x * scale + dx, oy + s.y * scale + dy, s.width * scale, s.height * scale,
            )
            val caretLine = textEditor.editor.caretModel.logicalPosition.line + 1
            for (s in r.sprites) {
                val own = statementOf(s)?.line == caretLine
                if (s == hover || own) {
                    g2.color = if (own) SELECTED else HOVER
                    g2.stroke = BasicStroke(if (own) 2f else 1f)
                    g2.draw(rect(s))
                }
            }
            val d = drag
            val start = dragStart
            val now = dragAt
            if (d != null && start != null && now != null && (now.x != start.x || now.y != start.y)) {
                // The image (as drawn in the scene) where it would go.
                val k = r.image.width.toDouble() / r.width
                val x0 = (d.x * k).toInt().coerceIn(0, r.image.width - 1)
                val y0 = (d.y * k).toInt().coerceIn(0, r.image.height - 1)
                val w = (d.width * k).toInt().coerceAtMost(r.image.width - x0)
                val h = (d.height * k).toInt().coerceAtMost(r.image.height - y0)
                if (w > 0 && h > 0) {
                    val target = rect(d, (now.x - start.x).toDouble(), (now.y - start.y).toDouble())
                    val old = g2.composite
                    g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.7f)
                    g2.drawImage(r.image.getSubimage(x0, y0, w, h), target.x.toInt(), target.y.toInt(), target.width.toInt(), target.height.toInt(), null)
                    g2.composite = old
                    g2.color = SELECTED
                    g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 4f), 0f)
                    g2.draw(target)
                }
            }
        }
    }

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = canvas
    override fun getName(): String = "Scene"
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getFile(): VirtualFile = file

    override fun dispose() {
        scope.cancel()
    }

    companion object {
        private val HOVER = JBColor(Color(0x3574F0), Color(0x548AF7))
        private val SELECTED = JBColor(Color(0xE5A000), Color(0xF2C55C))

        /** A `scene` or `show` statement at the start of a line. */
        private val SCENE = Regex("""(?m)^[ \t]+(scene|show)[ \t]+(?!screen\b)\w""")

        fun showsScenes(text: CharSequence): Boolean = SCENE.containsMatchIn(text)
    }
}

/**
 * A game script with `scene` or `show` statements (and no screens, which have the screen designer)
 * opens in a text editor with a "Scene" view beside it (the editor alone at first).
 */
class RenpySceneDesignerProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean {
        if (file.fileType != RenpyFileType || !file.isInLocalFileSystem || file.extension != "rpy") return false
        if (RenpyDecompiledScripts.getInstance(project).isDecompiled(file)) return false
        if (RenpyProjectUtil.gameBaseFor(file) == null) return false
        val text = FileDocumentManager.getInstance().getCachedDocument(file)?.charsSequence ?: try {
            VfsUtilCore.loadText(file)
        } catch (_: IOException) {
            return false
        }
        return RenpySceneDesigner.showsScenes(text) && !RenpyScreenDesigner.definesScreens(text)
    }

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        val text = TextEditorProvider.getInstance().createEditor(project, file) as TextEditor
        val base = RenpyProjectUtil.gameBaseFor(file)!!.let { Path.of(it.path) }
        return TextEditorWithPreview(text, RenpySceneDesigner(project, file, text, base), "Ren'Py Scene", TextEditorWithPreview.Layout.SHOW_EDITOR)
    }

    override fun getEditorTypeId(): String = "renpy-scene-designer"
    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

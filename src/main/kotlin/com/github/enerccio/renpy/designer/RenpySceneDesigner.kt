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
 * from the `scene`, `show`, `hide` and `camera` statements that lead to it (see
 * [RenpyScenePlan]), after the file's `image`, `layeredimage` and `transform` statements.
 * Clicking an image puts the caret on the statement that showed it; dragging it writes its new
 * position (`xpos`/`ypos` in the statement's ATL block). The image of the caret's statement has
 * handles: its corner zooms it (`zoom`), the one above it turns it (`rotate`). Edits show
 * without saving.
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
    private var definitions: List<Pair<Int, String>> = emptyList()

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

    /** The scene's statements at the caret, and the file's definitions, from the committed PSI. */
    private fun planAtCaret(): Pair<List<RenpyScenePlan.Statement>, List<Pair<Int, String>>> {
        val document = textEditor.editor.document
        val documents = PsiDocumentManager.getInstance(project)
        documents.commitDocument(document)
        val psi = documents.getPsiFile(document) ?: return emptyList<RenpyScenePlan.Statement>() to emptyList()
        return ReadAction.compute<Pair<List<RenpyScenePlan.Statement>, List<Pair<Int, String>>>, RuntimeException> {
            RenpyScenePlan.statementsAt(psi, textEditor.editor.caretModel.offset) to RenpyScenePlan.definitions(psi)
        }
    }

    private suspend fun render() {
        val (statements, defs) = withContext(Dispatchers.EDT) {
            if (!panel.isShowing) return@withContext null
            planAtCaret()
        } ?: return
        val key = statements.map { it.line to it.text } + listOf(-1 to "") + defs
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
        val result = preview.scene(base, statements.map { RenpyScreenPreview.SceneStatement(relative, it.line, it.text) },
            definitions = defs.map { (line, text) -> RenpyScreenPreview.SceneStatement(relative, line, text) })
        withContext(Dispatchers.EDT) {
            plan = statements
            definitions = defs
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
                val cameras = plan.filter { it.kind == "camera" }.map { it.line }
                status.text = "${result.sprites.size} image" + (if (result.sprites.size == 1) "" else "s") +
                    ", from line ${first.line} (${plan.size} statement" + (if (plan.size == 1) "" else "s") + ")" +
                    (if (cameras.isEmpty()) "" else ", camera from line " + cameras.joinToString(", ")) +
                    ", rendered by Ren'Py in ${result.millis} ms. Click an image for its statement, drag it to move it; " +
                    "the caret's image zooms by its corner and turns by the handle above it."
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
        // A camera moves, zooms or turns the layer: the move is the layer's.
        val (lx, ly) = sprite.toLayerDelta(dx, dy)
        val xpos = RenpyScenePlan.fraction(sprite.posX + lx, result.width)
        val ypos = RenpyScenePlan.fraction(sprite.posY + ly, result.height)
        return rewrite(sprite, "Move ${sprite.tag}") { text, indent -> RenpyScenePlan.withPosition(text, indent, xpos, ypos) }
    }

    /** Zooms [sprite] by [factor] (its statement's block gets `zoom`, times what it had). One undo step. */
    fun zoom(sprite: RenpyScreenPreview.Sprite, factor: Double): Boolean {
        if (factor <= 0.0 || factor.isNaN()) return false
        val zoom = (sprite.zoom * factor).coerceIn(0.01, 100.0)
        return rewrite(sprite, "Zoom ${sprite.tag}") { text, indent -> RenpyScenePlan.withZoom(text, indent, zoom) }
    }

    /** Turns [sprite] [degrees] more, clockwise (its statement's block gets `rotate`). One undo step. */
    fun rotate(sprite: RenpyScreenPreview.Sprite, degrees: Double): Boolean {
        var angle = (sprite.rotate + degrees) % 360.0
        if (angle > 180.0) angle -= 360.0
        if (angle <= -180.0) angle += 360.0
        return rewrite(sprite, "Rotate ${sprite.tag}") { text, indent -> RenpyScenePlan.withRotate(text, indent, angle) }
    }

    private fun rewrite(sprite: RenpyScreenPreview.Sprite, name: String, edit: (String, String) -> String): Boolean {
        val statement = statementOf(sprite) ?: return false
        if (statement.kind == "scene") return false
        val element = statement.element
        if (!element.isValid) return false
        val document = textEditor.editor.document
        val start = element.textRange.startOffset
        val original = element.text.trimEnd()
        val lineStart = document.getLineStartOffset(document.getLineNumber(start))
        val indent = document.charsSequence.subSequence(lineStart, start).toString()
        if (indent.isNotBlank()) return false
        val replacement = edit(original, indent)
        WriteCommandAction.runWriteCommandAction(project, name, null, {
            document.replaceString(start, start + original.length, replacement)
        })
        return true
    }

    /** The image of the caret's statement: the one with handles (not what `scene` showed). */
    fun selectedSprite(): RenpyScreenPreview.Sprite? {
        val caretLine = textEditor.editor.caretModel.logicalPosition.line + 1
        return canvas.result?.sprites?.lastOrNull { s -> statementOf(s)?.let { it.line == caretLine && it.kind != "scene" } == true }
    }

    /**
     * Where [sprite]'s handles are, in the canvas: zoom (its bottom-right corner) and rotate
     * (above it), kept inside the scene drawn when the box goes past its edge.
     */
    fun handlesOf(sprite: RenpyScreenPreview.Sprite): Pair<java.awt.Point, java.awt.Point>? {
        val result = canvas.result ?: return null
        val zoom = pointOf(sprite.x + sprite.width, sprite.y + sprite.height) ?: return null
        val top = pointOf(sprite.x + sprite.width / 2, sprite.y) ?: return null
        val topLeft = pointOf(0.0, 0.0) ?: return null
        val bottomRight = pointOf(result.width.toDouble(), result.height.toDouble()) ?: return null
        val inset = JBUI.scale(HANDLE)
        fun inside(x: Int, y: Int) = java.awt.Point(
            x.coerceIn(topLeft.x + inset, maxOf(topLeft.x + inset, bottomRight.x - inset)),
            y.coerceIn(topLeft.y + inset, maxOf(topLeft.y + inset, bottomRight.y - inset)),
        )
        return inside(zoom.x, zoom.y) to inside(top.x, top.y - JBUI.scale(ROTATE_STALK))
    }

    private inner class Canvas : JComponent() {
        var result: RenpyScreenPreview.SceneRendered? = null
        private var hover: RenpyScreenPreview.Sprite? = null
        private var drag: RenpyScreenPreview.Sprite? = null
        private var click: RenpyScreenPreview.Sprite? = null
        private var dragStart: java.awt.Point? = null
        private var dragAt: java.awt.Point? = null
        private var handle: Handle? = null

        init {
            val mouse = object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    handleAt(e.point)?.let { (h, _) ->
                        toolTipText = if (h == Handle.ZOOM) "Drag to zoom (zoom)" else "Drag to turn (rotate)"
                        cursor = Cursor.getPredefinedCursor(if (h == Handle.ZOOM) Cursor.SE_RESIZE_CURSOR else Cursor.MOVE_CURSOR)
                        return
                    }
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
                    val grabbed = handleAt(e.point)
                    handle = grabbed?.first
                    if (grabbed != null) {
                        drag = grabbed.second
                        click = null
                        dragStart = e.point
                        dragAt = e.point
                        return
                    }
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
                    val grabbed = handle
                    drag = null
                    click = null
                    handle = null
                    val (scale, _, _) = placement() ?: return
                    val moved = abs(e.x - start.x) + abs(e.y - start.y) > 3
                    if (moved && sprite != null && grabbed == Handle.ZOOM) {
                        zoomFactor(sprite, start, e.point)?.let { zoom(sprite, it) }
                    } else if (moved && sprite != null && grabbed == Handle.ROTATE) {
                        rotate(sprite, turn(sprite, start, e.point))
                    } else if (moved && sprite != null) {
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

        /** The handle of the selected image at [p], if any. */
        private fun handleAt(p: java.awt.Point): Pair<Handle, RenpyScreenPreview.Sprite>? {
            val s = selectedSprite() ?: return null
            val (zoomAt, rotateAt) = handlesOf(s) ?: return null
            val near = JBUI.scale(HANDLE) + 2
            return when {
                abs(p.x - zoomAt.x) <= near && abs(p.y - zoomAt.y) <= near -> Handle.ZOOM to s
                abs(p.x - rotateAt.x) <= near && abs(p.y - rotateAt.y) <= near -> Handle.ROTATE to s
                else -> null
            }
        }

        /** The zoom a drag of the corner from [from] to [to] makes: about the image's position point. */
        fun zoomFactor(s: RenpyScreenPreview.Sprite, from: java.awt.Point, to: java.awt.Point): Double? {
            val (px, py) = s.screenPos
            val pivot = pointOf(px, py) ?: return null
            val d0 = Math.hypot((from.x - pivot.x).toDouble(), (from.y - pivot.y).toDouble())
            val d1 = Math.hypot((to.x - pivot.x).toDouble(), (to.y - pivot.y).toDouble())
            if (d0 < 4.0) return null
            return d1 / d0
        }

        /** The turn (degrees, clockwise) a drag of the handle from [from] to [to] makes: about the image's centre. */
        fun turn(s: RenpyScreenPreview.Sprite, from: java.awt.Point, to: java.awt.Point): Double {
            val c = pointOf(s.x + s.width / 2, s.y + s.height / 2) ?: return 0.0
            val a0 = Math.atan2((from.y - c.y).toDouble(), (from.x - c.x).toDouble())
            val a1 = Math.atan2((to.y - c.y).toDouble(), (to.x - c.x).toDouble())
            return Math.round(Math.toDegrees(a1 - a0)).toDouble()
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
                    val target = rect(d)
                    val saved = g2.transform
                    when (handle) {
                        Handle.ZOOM -> zoomFactor(d, start, now)?.let { f ->
                            val (px, py) = d.screenPos
                            val p = pointOf(px, py)
                            if (p != null) {
                                g2.translate(p.x.toDouble(), p.y.toDouble())
                                g2.scale(f, f)
                                g2.translate(-p.x.toDouble(), -p.y.toDouble())
                            }
                        }
                        Handle.ROTATE -> g2.rotate(Math.toRadians(turn(d, start, now)), target.centerX, target.centerY)
                        null -> g2.translate((now.x - start.x).toDouble(), (now.y - start.y).toDouble())
                    }
                    val old = g2.composite
                    g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.7f)
                    g2.drawImage(r.image.getSubimage(x0, y0, w, h), target.x.toInt(), target.y.toInt(), target.width.toInt(), target.height.toInt(), null)
                    g2.composite = old
                    g2.color = SELECTED
                    g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 4f), 0f)
                    g2.draw(target)
                    g2.transform = saved
                }
            }
            val selected = selectedSprite()
            if (selected != null && (drag == null || handle == null)) {
                val (zoomAt, rotateAt) = handlesOf(selected) ?: return
                val size = JBUI.scale(HANDLE)
                g2.stroke = BasicStroke(1f)
                g2.color = SELECTED
                val top = pointOf(selected.x + selected.width / 2, selected.y)
                if (top != null) g2.drawLine(top.x, top.y, rotateAt.x, rotateAt.y)
                g2.fillRect(zoomAt.x - size / 2, zoomAt.y - size / 2, size, size)
                g2.fillOval(rotateAt.x - size / 2, rotateAt.y - size / 2, size, size)
                g2.color = JBColor.PanelBackground
                g2.drawRect(zoomAt.x - size / 2, zoomAt.y - size / 2, size, size)
                g2.drawOval(rotateAt.x - size / 2, rotateAt.y - size / 2, size, size)
            }
        }
    }

    enum class Handle { ZOOM, ROTATE }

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
        private const val HANDLE = 8
        private const val ROTATE_STALK = 24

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

package com.github.enerccio.renpy.designer

import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.Timer

class RenpyAtlToolWindowFactory : ToolWindowFactory, DumbAware {
    override suspend fun isApplicableAsync(project: Project): Boolean = RenpyProjectUtil.detectGameBases(project).isNotEmpty()

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val view = RenpyAtlView(project, toolWindow)
        val content = ContentFactory.getInstance().createContent(view, "", false)
        content.setDisposer(view)
        toolWindow.contentManager.addContent(content)
    }

    companion object {
        const val ID = "Ren'Py ATL"
    }
}

/**
 * Plays the animation at the caret of the Ren'Py script being edited (see [RenpyAtlPlan]): a
 * `transform` on an image, an `image` with an ATL block, or the scene at a line of a label, as the
 * project's Ren'Py draws it, frame by frame. Frames come a second at a time and play as they come;
 * a timeline scrubs through them. Edits show without saving.
 */
class RenpyAtlView(private val project: Project, private val toolWindow: ToolWindow) : SimpleToolWindowPanel(true, true), Disposable {
    private val preview = RenpyScreenPreview.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var renderJob: Job? = null

    /** The plan shown, its frames so far, whether all came, and the frame shown (for tests too). */
    @Volatile var plan: RenpyAtlPlan.Plan? = null
        private set
    val frames: MutableList<BufferedImage> = java.util.Collections.synchronizedList(ArrayList())
    @Volatile var complete = false
        private set
    /** Nothing moves after the last frame (else: the animation goes on past [MAX_SECONDS]). */
    @Volatile var ends = false
        private set
    @Volatile var error: String? = null
        private set
    var index = 0
        private set
    private var planFile: com.intellij.openapi.vfs.VirtualFile? = null
    private var generation = 0
    /** Render again even if the plan is the same (Refresh, another image, the game changed). */
    @Volatile private var forced = false

    /** How many renders started (for tests: one more means the plan shown is a new render). */
    val renders: Int get() = generation

    private val canvas = Canvas()
    private val title = JBLabel().apply { border = JBUI.Borders.empty(0, 6) }
    private val time = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val slider = JSlider(0, 0, 0)
    private val play = JButton(AllIcons.Actions.Pause)
    private val loop = JBCheckBox("Loop", PropertiesComponent.getInstance().getBoolean(LOOP_KEY, true))
    private val sample = JBTextField(PropertiesComponent.getInstance(project).getValue(SAMPLE_KEY, ""), 14).apply {
        emptyText.text = "silhouette"
        toolTipText = "The image a transform is shown on, as in `show` (empty: Ren'Py's silhouette)"
    }
    private var playing = true
    private var pausedAtEnd = 0
    private var sliderUpdating = false
    private val timer = Timer(1000 / FPS) { tick() }

    init {
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
        play.toolTipText = "Play / pause"
        play.addActionListener { playing = !playing; updateControls() }
        val restart = JButton(AllIcons.Actions.Restart).apply {
            toolTipText = "From the start"
            addActionListener { show(0); playing = true; updateControls() }
        }
        val refresh = JButton(AllIcons.Actions.Refresh).apply {
            toolTipText = "Render again"
            addActionListener { forced = true; request() }
        }
        val back = JButton(AllIcons.Actions.Back).apply {
            toolTipText = "The label's previous scene, show, hide or with statement"
            addActionListener { step(false) }
        }
        val forward = JButton(AllIcons.Actions.Forward).apply {
            toolTipText = "The label's next scene, show, hide or with statement (its transition plays)"
            addActionListener { step(true) }
        }
        loop.addActionListener { PropertiesComponent.getInstance().setValue(LOOP_KEY, loop.isSelected, true) }
        sample.addActionListener {
            PropertiesComponent.getInstance(project).setValue(SAMPLE_KEY, sample.text.trim(), "")
            forced = true
            request()
        }
        bar.add(play)
        bar.add(restart)
        bar.add(refresh)
        bar.add(back)
        bar.add(forward)
        bar.add(loop)
        bar.add(JBLabel("Image:").apply { border = JBUI.Borders.emptyLeft(8) })
        bar.add(sample)
        bar.add(title)
        val bottom = JPanel(BorderLayout())
        bottom.add(slider, BorderLayout.CENTER)
        bottom.add(time.apply { border = JBUI.Borders.empty(0, 6) }, BorderLayout.EAST)
        slider.addChangeListener {
            if (!sliderUpdating) {
                playing = false
                show(slider.value)
                updateControls()
            }
        }
        val body = JPanel(BorderLayout())
        body.add(canvas, BorderLayout.CENTER)
        body.add(bottom, BorderLayout.SOUTH)
        setToolbar(bar)
        setContent(body)

        val multicaster = EditorFactory.getInstance().eventMulticaster
        multicaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) {
                if (event.editor.project == project) request()
            }
        }, this)
        multicaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (file.fileType == RenpyFileType) request()
            }
        }, this)
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) = request()
        })
        project.messageBus.connect(this).subscribe(com.intellij.openapi.wm.ex.ToolWindowManagerListener.TOPIC,
            object : com.intellij.openapi.wm.ex.ToolWindowManagerListener {
                override fun stateChanged(toolWindowManager: ToolWindowManager) {
                    if (toolWindow.isVisible) request()
                }
            })
        preview.addListener(this) { forced = true; request() }

        @OptIn(FlowPreview::class)
        scope.launch {
            requests.debounce(400).collectLatest { replan() }
        }
        timer.start()
        updateControls()
        request()
    }

    /** Looks at the caret again (soon); renders when what it animates changed. */
    fun request() {
        requests.tryEmit(Unit)
    }

    private fun currentEditor(): Editor? = FileEditorManager.getInstance(project).selectedTextEditor

    private suspend fun replan() {
        data class Found(val plan: RenpyAtlPlan.Plan?, val base: Path?, val file: com.intellij.openapi.vfs.VirtualFile?)
        val found = withContext(Dispatchers.EDT) {
            if (!toolWindow.isVisible) return@withContext null
            val editor = currentEditor() ?: return@withContext Found(null, null, null)
            val vf = FileDocumentManager.getInstance().getFile(editor.document)
            if (vf == null || vf.fileType != RenpyFileType) return@withContext Found(null, null, null)
            val baseDir = RenpyProjectUtil.gameBaseFor(vf) ?: return@withContext Found(null, null, null)
            val documents = PsiDocumentManager.getInstance(project)
            documents.commitDocument(editor.document)
            val psi = documents.getPsiFile(editor.document) ?: return@withContext Found(null, null, null)
            val base = Path.of(baseDir.path)
            val relative = base.relativize(Path.of(vf.path)).toString().replace('\\', '/')
            val offset = editor.caretModel.offset
            val p = ReadAction.compute<RenpyAtlPlan.Plan?, RuntimeException> {
                RenpyAtlPlan.at(psi, offset, relative, sample.text.trim())
            }
            Found(p, base, vf)
        } ?: return
        val p = found.plan
        if (p == null) {
            withContext(Dispatchers.EDT) {
                // Keep what was shown while the caret is somewhere without an animation.
                if (plan == null) {
                    title.text = "Put the caret in a transform, an image with an ATL block, or a label."
                    canvas.repaint()
                }
            }
            return
        }
        if (!forced && p.key == plan?.key) return
        withContext(Dispatchers.EDT) {
            forced = false
            start(p, found.base!!, found.file!!)
        }
    }

    private fun start(p: RenpyAtlPlan.Plan, base: Path, file: com.intellij.openapi.vfs.VirtualFile) {
        renderJob?.cancel()
        val gen = ++generation
        plan = p
        planFile = file
        frames.clear()
        complete = false
        ends = false
        error = null
        index = 0
        pausedAtEnd = 0
        playing = true
        title.foreground = UIUtil.getLabelForeground()
        title.text = "Rendering ${p.title}…"
        updateControls()
        val key = "$gen:" + p.key.hashCode()
        fun steps(list: List<RenpyAtlPlan.Step>) = list.map { RenpyScreenPreview.SceneStatement(it.file, it.line, it.text) }
        renderJob = scope.launch {
            var startAt = 0.0
            val started = System.currentTimeMillis()
            while (true) {
                val result = preview.atl(base, key, steps(p.definitions), steps(p.statements), startAt, FPS, FPS, WIDTH,
                    transition = p.transition, old = p.old)
                if (gen != generation) return@launch
                when (result) {
                    is RenpyScreenPreview.AtlFrames -> {
                        frames.addAll(result.frames)
                        startAt += result.frames.size.toDouble() / FPS
                        val finished = result.done || frames.size >= MAX_SECONDS * FPS
                        withContext(Dispatchers.EDT) {
                            if (gen != generation) return@withContext
                            if (finished) {
                                complete = true
                                ends = result.done
                                val seconds = "%.2f".format(java.util.Locale.ROOT, (frames.size - 1).toDouble() / FPS)
                                title.text = p.title + ": " + (if (result.done) "$seconds s, then still" else "goes on past $MAX_SECONDS s (shown: the first $MAX_SECONDS)") +
                                    ", rendered by Ren'Py in ${System.currentTimeMillis() - started} ms. Click the picture for its line."
                            } else {
                                title.text = "Rendering ${p.title}… ${"%.1f".format(java.util.Locale.ROOT, startAt)} s"
                            }
                            updateControls()
                        }
                        if (finished) return@launch
                    }
                    is RenpyScreenPreview.Failed -> {
                        withContext(Dispatchers.EDT) {
                            if (gen != generation) return@withContext
                            error = result.message
                            complete = true
                            title.foreground = JBColor.RED
                            title.text = result.message + (result.line?.let { " (line $it)" } ?: "")
                            updateControls()
                        }
                        return@launch
                    }
                    else -> return@launch
                }
            }
        }
    }

    /** The next frame, when playing; at the end it starts again after a moment (with Loop). */
    private fun tick() {
        if (!playing || frames.isEmpty() || !toolWindow.isVisible) return
        if (index < frames.size - 1) {
            show(index + 1)
        } else if (complete && loop.isSelected) {
            if (++pausedAtEnd >= FPS) {
                pausedAtEnd = 0
                show(0)
            }
        } else if (complete) {
            playing = false
            updateControls()
        }
    }

    private fun show(i: Int) {
        index = i.coerceIn(0, (frames.size - 1).coerceAtLeast(0))
        updateControls()
        canvas.repaint()
    }

    private fun updateControls() {
        play.icon = if (playing) AllIcons.Actions.Pause else AllIcons.Actions.Execute
        sliderUpdating = true
        slider.maximum = (frames.size - 1).coerceAtLeast(0)
        slider.value = index
        sliderUpdating = false
        time.text = "%.2f s".format(java.util.Locale.ROOT, index.toDouble() / FPS) +
            (if (complete) " / %.2f s".format(java.util.Locale.ROOT, (frames.size - 1).coerceAtLeast(0).toDouble() / FPS) else "")
        canvas.repaint()
    }

    /**
     * Steps through the label at the caret: puts the caret on its next (or previous) `scene`,
     * `show`, `hide` or `with` statement, which then plays. False when there is none.
     */
    fun step(forward: Boolean): Boolean {
        val editor = currentEditor() ?: return false
        val documents = PsiDocumentManager.getInstance(project)
        documents.commitDocument(editor.document)
        val psi = documents.getPsiFile(editor.document) ?: return false
        val document = editor.document
        val caretLine = editor.caretModel.logicalPosition.line
        val target = ReadAction.compute<Int?, RuntimeException> {
            val leaf = psi.findElementAt(editor.caretModel.offset.coerceIn(0, (document.textLength - 1).coerceAtLeast(0)))
            val label = generateSequence(com.intellij.psi.util.PsiTreeUtil.getParentOfType(leaf, com.github.enerccio.renpy.psi.RenpyDeclaration::class.java)) {
                com.intellij.psi.util.PsiTreeUtil.getParentOfType(it, com.github.enerccio.renpy.psi.RenpyDeclaration::class.java)
            }.firstOrNull { it.kind == com.github.enerccio.renpy.psi.RenpyDeclKind.LABEL } ?: psi
            val lines = com.intellij.psi.util.PsiTreeUtil.collectElements(label) { it.node?.elementType in STEPS }
                .filter { !SCREEN.containsMatchIn(it.text) }
                .map { document.getLineNumber(it.textRange.startOffset) }
                .distinct().sorted()
            if (forward) lines.firstOrNull { it > caretLine } else lines.lastOrNull { it < caretLine }
        } ?: return false
        val text = document.charsSequence.subSequence(document.getLineStartOffset(target), document.getLineEndOffset(target))
        editor.caretModel.moveToLogicalPosition(LogicalPosition(target, text.indexOfFirst { it != ' ' && it != '\t' }.coerceAtLeast(0)))
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        request()
        return true
    }

    /** Puts the caret on the line the animation comes from. */
    fun navigate() {
        val p = plan ?: return
        val vf = planFile ?: return
        val editor = FileEditorManager.getInstance(project).openTextEditor(com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vf), true) ?: return
        val l = (p.line - 1).coerceIn(0, editor.document.lineCount - 1)
        val text = editor.document.charsSequence.subSequence(editor.document.getLineStartOffset(l), editor.document.getLineEndOffset(l))
        editor.caretModel.moveToLogicalPosition(LogicalPosition(l, text.indexOfFirst { it != ' ' && it != '\t' }.coerceAtLeast(0)))
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    }

    private inner class Canvas : JComponent() {
        init {
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = navigate()
            })
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.color = JBColor.PanelBackground
            g2.fillRect(0, 0, width, height)
            val image = synchronized(frames) { frames.getOrNull(index) } ?: return
            val scale = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
            val w = (image.width * scale).toInt()
            val h = (image.height * scale).toInt()
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g2.drawImage(image, (width - w) / 2, (height - h) / 2, w, h, null)
        }
    }

    override fun dispose() {
        timer.stop()
        renderJob?.cancel()
        scope.cancel()
        frames.clear()
    }

    companion object {
        const val FPS = 20
        const val MAX_SECONDS = 8
        /** Frames are this wide (pixels): enough for a tool window, light to keep. */
        const val WIDTH = 480
        private val STEPS = setOf(
            com.github.enerccio.renpy.psi.RenpyElementTypes.SCENE, com.github.enerccio.renpy.psi.RenpyElementTypes.SHOW,
            com.github.enerccio.renpy.psi.RenpyElementTypes.HIDE, com.github.enerccio.renpy.psi.RenpyElementTypes.WITH,
        )
        private val SCREEN = Regex("""^(show|hide)\s+screen\b""")
        private const val LOOP_KEY = "renpy.atl.loop"
        private const val SAMPLE_KEY = "renpy.atl.sample"
    }
}

package com.github.enerccio.renpy.designer

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import kotlin.math.abs
import kotlin.math.roundToInt
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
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
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent as SwingDocumentEvent
import javax.swing.event.DocumentListener as SwingDocumentListener

/**
 * The "Design" side of a script that defines screens: the screen at the caret as the project's
 * Ren'Py renders it. Clicking a widget puts the caret on the line that made it; the widgets of the
 * caret's line are highlighted. Edits show without saving (the file's screens are defined again
 * from the editor's text).
 */
class RenpyScreenDesigner(
    private val project: Project,
    private val file: VirtualFile,
    private val textEditor: TextEditor,
    private val base: Path,
) : UserDataHolderBase(), FileEditor {

    /** The file's name as Ren'Py knows it, relative to the base folder: `game/screens.rpy`. */
    private val relative: String = base.relativize(Path.of(file.path)).toString().replace('\\', '/')

    private val preview = RenpyScreenPreview.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val screensModel = DefaultComboBoxModel<String>()
    private val screenCombo = ComboBox(screensModel)
    private val argsField = JBTextField(10)
    private val deviceCombo = ComboBox(RenpyScreenPreview.Device.entries.toTypedArray()).apply {
        selectedItem = RenpyScreenSamples.device(project)
        toolTipText = "The device to render for: Ren'Py's screen variants and the game's variant-dependent settings"
    }
    private val languagesModel = DefaultComboBoxModel<String>(arrayOf(DEFAULT_LANGUAGE))
    private val languageCombo = ComboBox(languagesModel).apply { toolTipText = "The language to render in (the game's translations)" }

    /** Picks the device and the language (null: the game's own), as the toolbar does (for UI tests). */
    fun pick(device: RenpyScreenPreview.Device, language: String?) {
        deviceCombo.selectedItem = device
        if (language != null && (0 until languagesModel.size).none { languagesModel.getElementAt(it) == language }) languagesModel.addElement(language)
        languageCombo.selectedItem = language ?: DEFAULT_LANGUAGE
    }

    /** The status line's text. */
    val statusText: String get() = status.text

    /** The device and language shown (null: the game's own language). */
    val device: RenpyScreenPreview.Device get() = deviceCombo.selectedItem as RenpyScreenPreview.Device
    val language: String? get() = (languageCombo.selectedItem as String?)?.takeIf { it != DEFAULT_LANGUAGE }
    private val canvas = Canvas()
    private val status = JBLabel()
    private val palette = RenpyScreenPalette.component { addWidget(it) }
    val structure = RenpyScreenStructure(
        project, base,
        onSelect = { node -> if (node.file != null && node.line != null) navigate(node.file, node.line) },
        propertiesOf = { statement, then ->
            scope.launch {
                val names = preview.properties(base, statement, device)
                withContext(Dispatchers.EDT) { then(names) }
            }
        },
        report = { message -> showStatus(message, null) },
    )
    private var statusLine: Int? = null
    private var statusFile: String? = null
    private var updating = false

    @Volatile var lastResult: RenpyScreenPreview.Result? = null
        private set

    /** The screen [lastResult] is of (the picker may already show the next one). */
    @Volatile var lastScreen: String? = null
        private set

    /** The screen shown: the one at the caret, or the one picked. */
    val screen: String? get() = screenCombo.selectedItem as String?

    private val panel = JPanel(BorderLayout()).apply {
        // Row one: the screen, Refresh, device and language (wrapping when narrow); row two: the
        // arguments, the whole width.
        val bar = JPanel(com.intellij.ui.components.panels.VerticalLayout(JBUI.scale(2)))
        bar.border = JBUI.Borders.empty(2, 6)
        bar.add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(JPanel(com.intellij.util.ui.WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
                add(JBLabel("Screen:"))
                add(screenCombo)
                add(JButton(AllIcons.Actions.Refresh).apply {
                    toolTipText = "Load the game again and render (after changes to other files, defines or images)"
                    addActionListener {
                        preview.invalidate(base)
                        request()
                    }
                })
                // A label wraps with its picker.
                fun labeled(label: String, c: JComponent) = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                    add(JBLabel(label))
                    add(c)
                }
                add(labeled("Device:", deviceCombo))
                add(labeled("Language:", languageCombo))
            }, BorderLayout.CENTER)
        })
        bar.add(JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(JBLabel("Arguments:"), BorderLayout.WEST)
            add(argsField, BorderLayout.CENTER)
        })
        add(bar, BorderLayout.NORTH)
        add(JBSplitter(true, 0.62f).apply {
            firstComponent = JPanel(BorderLayout()).apply {
                add(com.intellij.ui.ScrollPaneFactory.createScrollPane(palette, com.intellij.ui.SideBorder.RIGHT), BorderLayout.WEST)
                add(canvas, BorderLayout.CENTER)
            }
            secondComponent = structure.component
        }, BorderLayout.CENTER)
        status.border = JBUI.Borders.empty(2, 6)
        status.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val line = statusLine ?: return
                navigate(statusFile ?: relative, line)
            }
        })
        add(status, BorderLayout.SOUTH)
        // The editor beside it keeps its room: the toolbar wraps, the preview scales.
        minimumSize = java.awt.Dimension(JBUI.scale(160), JBUI.scale(120))
    }

    init {
        argsField.emptyText.text = "Sample values"
        refreshScreens()
        selectScreenAtCaret()
        screenCombo.addActionListener {
            if (updating) return@addActionListener
            screen?.let { setArgs(RenpyScreenSamples.get(project, it)) }
            request()
        }
        RenpyScreenSamples.language(project)?.let { saved ->
            languagesModel.addElement(saved)
            languageCombo.selectedItem = saved
        }
        deviceCombo.addActionListener {
            RenpyScreenSamples.setDevice(project, device)
            request()
        }
        languageCombo.addActionListener {
            if (updating) return@addActionListener
            RenpyScreenSamples.setLanguage(project, language)
            request()
        }
        argsField.document.addDocumentListener(object : SwingDocumentListener {
            override fun insertUpdate(e: SwingDocumentEvent) = argsChanged()
            override fun removeUpdate(e: SwingDocumentEvent) = argsChanged()
            override fun changedUpdate(e: SwingDocumentEvent) = argsChanged()
        })
        textEditor.editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                refreshScreens()
                request()
            }
        }, this)
        textEditor.editor.caretModel.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) {
                // A line the shown screen draws (also through `use`) keeps it; another screen's switches.
                if (boxesAtCaret().isEmpty() && selectScreenAtCaret()) {
                    request()
                } else {
                    structure.select(relative, caretLine())
                    canvas.repaint()
                }
            }
        }, this)
        panel.addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && panel.isShowing) request()
        }
        preview.addListener(this) { request() }
        preview.designing(file.path, this)

        @OptIn(FlowPreview::class)
        scope.launch {
            requests.debounce(250).collectLatest { render() }
        }
    }

    /** Renders again (soon). */
    fun request() {
        requests.tryEmit(Unit)
    }

    private fun argsChanged() {
        if (updating) return
        screen?.let { RenpyScreenSamples.set(project, it, argsField.text) }
        request()
    }

    private fun setArgs(text: String) {
        updating = true
        try {
            argsField.text = text
        } finally {
            updating = false
        }
    }

    private suspend fun render() {
        var device = RenpyScreenPreview.Device.DESKTOP
        var language: String? = null
        val (name, args, text) = withContext(Dispatchers.EDT) {
            if (!panel.isShowing) return@withContext Triple(null, "", "")
            device = this@RenpyScreenDesigner.device
            language = this@RenpyScreenDesigner.language
            Triple(screen, argsField.text, textEditor.editor.document.text)
        }
        if (name == null) {
            withContext(Dispatchers.EDT) { if (panel.isShowing) showStatus("This file defines no screen.", null) }
            return
        }
        withContext(Dispatchers.EDT) { status.text = "Rendering $name…"; status.foreground = UIUtil.getContextHelpForeground() }
        val result = preview.render(base, name, args, relative, text, device, language)
        withContext(Dispatchers.EDT) { show(result, name) }
    }

    private fun show(result: RenpyScreenPreview.Result, screen: String) {
        lastResult = result
        lastScreen = screen
        when (result) {
            is RenpyScreenPreview.Rendered -> {
                canvas.result = result
                structure.show(result.tree)
                structure.select(relative, caretLine())
                argsField.emptyText.text = result.samples.ifEmpty { "None needed" }.let { "Sample values: $it" }
                status.foreground = UIUtil.getContextHelpForeground()
                showLanguages(result.languages)
                status.text = "${result.width}×${result.height}" +
                    (if (result.variants.isEmpty()) "" else ", variants ${result.variants.joinToString(" ")}") +
                    ", rendered by Ren'Py in ${result.millis} ms"
                statusLine = null
                variantNote(result.variants)?.let { status.text = it }
            }
            is RenpyScreenPreview.Failed -> showStatus(result.message, result.line, result.file)
            is RenpyScreenPreview.SceneRendered, is RenpyScreenPreview.AtlFrames -> {}
        }
        canvas.repaint()
    }

    /** The language picker's choices: the game's own and its translations, the picked one kept. */
    private fun showLanguages(languages: List<String>) {
        val wanted = listOf(DEFAULT_LANGUAGE) + languages
        val current = (0 until languagesModel.size).map { languagesModel.getElementAt(it) }
        if (current == wanted || languages.isEmpty() && current.size <= 2) return
        updating = true
        try {
            val selected = languageCombo.selectedItem
            languagesModel.removeAllElements()
            wanted.forEach { languagesModel.addElement(it) }
            languageCombo.selectedItem = selected?.takeIf { it in wanted } ?: DEFAULT_LANGUAGE
        } finally {
            updating = false
        }
    }

    /**
     * When the caret's screen is a definition for a variant the device does not have
     * (`variant "touch"` on the desktop), which one is shown instead; null otherwise.
     */
    fun variantNote(variants: List<String>): String? {
        val wanted = variantAtCaret() ?: return null
        if (wanted in variants) return null
        val devices = RenpyScreenPreview.Device.entries.filter { d -> d.variant?.split(' ')?.contains(wanted) == true }
        return "This definition is for variant \"$wanted\": the one shown is for ${variants.joinToString(" ").ifEmpty { "this device" }}." +
            if (devices.isEmpty()) "" else " Pick ${devices.joinToString(" or ") { it.label }} to see it."
    }

    /** The `variant` of the screen definition the caret is in, if it has one. */
    private fun variantAtCaret(): String? {
        val doc = textEditor.editor.document
        val caretLine = textEditor.editor.caretModel.logicalPosition.line
        val header = definedScreens().lastOrNull { it.second - 1 <= caretLine } ?: return null
        val headerLine = header.second - 1
        val headerIndent = indentOf(doc.charsSequence.subSequence(doc.getLineStartOffset(headerLine), doc.getLineEndOffset(headerLine)))
        var l = headerLine + 1
        while (l < doc.lineCount) {
            val text = doc.charsSequence.subSequence(doc.getLineStartOffset(l), doc.getLineEndOffset(l))
            if (text.isNotBlank() && !text.trimStart().startsWith("#")) {
                if (indentOf(text) <= headerIndent) break
                VARIANT.find(text)?.let { return it.groupValues[1] }
            }
            l++
        }
        return null
    }

    private fun showStatus(message: String, line: Int?, inFile: String? = null) {
        statusLine = line
        statusFile = inFile
        val where = if (line != null) " <a href=''>(${inFile ?: relative}:$line)</a>" else ""
        status.foreground = if (line != null || message.contains("rror")) JBColor.RED else UIUtil.getContextHelpForeground()
        status.text = "<html>" + com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(message.lines().take(6).joinToString(" ")) + where + "</html>"
        status.cursor = if (line != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
    }

    /** The screens this file defines, from its text: name to the line (1-based) of `screen`. */
    private fun definedScreens(): List<Pair<String, Int>> =
        SCREEN.findAll(textEditor.editor.document.charsSequence).map { m ->
            m.groupValues[2] to textEditor.editor.document.getLineNumber(m.range.first) + 1
        }.toList()

    private fun refreshScreens() {
        val names = definedScreens().map { it.first }.distinct()
        val current = (0 until screensModel.size).map { screensModel.getElementAt(it) }
        if (names == current) return
        updating = true
        try {
            val selected = screen
            screensModel.removeAllElements()
            names.forEach { screensModel.addElement(it) }
            screensModel.selectedItem = selected?.takeIf { it in names } ?: names.firstOrNull()
        } finally {
            updating = false
        }
    }

    /** Shows the screen whose block the caret is in; true if that changed the screen. */
    private fun selectScreenAtCaret(): Boolean {
        val doc = textEditor.editor.document
        val caretLine = textEditor.editor.caretModel.logicalPosition.line
        val headers = definedScreens()
        val header = headers.lastOrNull { it.second - 1 <= caretLine } ?: return false
        val headerLine = header.second - 1
        val indent = indentOf(doc.charsSequence.subSequence(doc.getLineStartOffset(headerLine), doc.getLineEndOffset(headerLine)))
        for (l in headerLine + 1..caretLine) {
            val text = doc.charsSequence.subSequence(doc.getLineStartOffset(l), doc.getLineEndOffset(l))
            if (text.isBlank() || text.trimStart().startsWith("#")) continue
            if (indentOf(text) <= indent) return false
        }
        if (header.first == screen) return false
        updating = true
        try {
            screensModel.selectedItem = header.first
        } finally {
            updating = false
        }
        setArgs(RenpyScreenSamples.get(project, header.first))
        return true
    }

    private fun indentOf(text: CharSequence): Int = text.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) text.length else it }

    /** The line (1-based) the caret is on. */
    private fun caretLine(): Int = textEditor.editor.caretModel.logicalPosition.line + 1

    /** Puts the caret on [line] of [target] (this file, or opens another of the game's files). */
    fun navigate(target: String, line: Int) {
        if (target == relative) {
            val editor = textEditor.editor
            val l = (line - 1).coerceIn(0, editor.document.lineCount - 1)
            val text = editor.document.charsSequence.subSequence(editor.document.getLineStartOffset(l), editor.document.getLineEndOffset(l))
            editor.caretModel.moveToLogicalPosition(LogicalPosition(l, indentOf(text)))
            editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        } else {
            val vf = LocalFileSystem.getInstance().findFileByNioFile(base.resolve(target)) ?: return
            OpenFileDescriptor(project, vf, line - 1, 0).navigate(true)
        }
    }

    /** The widget drawn topmost at a point of the screen (virtual pixels), the screen itself last. */
    fun boxAt(x: Double, y: Double): RenpyScreenPreview.Box? {
        val boxes = (lastResult as? RenpyScreenPreview.Rendered)?.boxes ?: return null
        val inside = boxes.filter { x >= it.x && y >= it.y && x < it.x + it.width && y < it.y + it.height }
        return inside.lastOrNull { it.kind != "ScreenDisplayable" } ?: inside.lastOrNull()
    }

    /** The widgets the caret's line made. */
    fun boxesAtCaret(): List<RenpyScreenPreview.Box> {
        val boxes = (lastResult as? RenpyScreenPreview.Rendered)?.boxes ?: return emptyList()
        val line = caretLine()
        // On a property's line, the widgets of the statement it belongs to.
        val owner = structure.nodeAt(relative, line)
        val lines = setOfNotNull(line, owner?.takeIf { it.file == relative }?.line)
        return boxes.filter { it.file == relative && it.line in lines && it.kind != "ScreenDisplayable" }
    }

    /** The widgets the selected statement made (what dragging moves). */
    fun selectedBoxes(): List<RenpyScreenPreview.Box> {
        val node = structure.selected ?: return emptyList()
        val boxes = (lastResult as? RenpyScreenPreview.Rendered)?.boxes ?: return emptyList()
        return boxes.filter { it.file == node.file && it.line == node.line && it.kind != "ScreenDisplayable" }
    }

    /** Adds [widget] where it was dropped: [x], [y] in the screen's virtual pixels. */
    fun dropWidget(widget: RenpyScreenPalette.Widget, x: Double, y: Double): Boolean {
        val r = lastResult as? RenpyScreenPreview.Rendered ?: return false
        val screen = structure.screen ?: return false
        val drop = RenpyScreenLayout.drop(screen, r.boxes, x, y, r.width, r.height)
        val snippet = drop.pos?.let { RenpyScreenLayout.placed(widget.snippet, it) } ?: widget.snippet
        return structure.insert(drop.container, drop.before, snippet, "add ${widget.name.lowercase()}")
    }

    /** [dropWidget] and [addWidget] by the palette's name for the widget (for UI tests). */
    fun dropWidget(name: String, x: Double, y: Double): Boolean = RenpyScreenPalette.named(name)?.let { dropWidget(it, x, y) } ?: false
    fun addWidget(name: String): Boolean = RenpyScreenPalette.named(name)?.let { addWidget(it) } ?: false

    /** Adds [widget] to the selected statement if it holds others, else after it. */
    fun addWidget(widget: RenpyScreenPalette.Widget): Boolean {
        val what = "add ${widget.name.lowercase()}"
        val node = structure.selected ?: structure.screen ?: return false
        if (node.kind in RenpyScreenLayout.CONTAINERS || node.kind in BLOCKS) return structure.insert(node, null, widget.snippet, what)
        val parent = structure.parentOf(node)
        if (parent == null || parent.kind == "use" || parent.file != node.file) {
            showStatus("Select the statement to add ${widget.name.lowercase()} to.", null)
            return false
        }
        val next = parent.children.getOrNull(parent.children.indexOf(node) + 1)?.takeIf { it.kind != "elif" && it.kind != "else" }
        return structure.insert(parent, next, widget.snippet, what)
    }

    /** The statement that lays [node] out: its parent, past if, for and use. */
    private fun layoutParent(node: RenpyScreenPreview.Node): RenpyScreenPreview.Node? {
        var p = structure.parentOf(node)
        while (p != null && p.kind in BLOCKS + setOf("use", "transclude")) p = structure.parentOf(p)
        return p
    }

    /** The area of [node]'s layout parent around [box]: the parent's box, or the screen. */
    private fun parentArea(node: RenpyScreenPreview.Node, box: RenpyScreenPreview.Box, r: RenpyScreenPreview.Rendered): RenpyScreenLayout.Area {
        val parent = layoutParent(node)
        val around = parent?.let { p ->
            r.boxes.filter { it.file == p.file && it.line == p.line && it.kind != "ScreenDisplayable" }
                .firstOrNull { it.x <= box.x + 0.5 && it.y <= box.y + 0.5 && it.x + it.width >= box.x + box.width - 0.5 && it.y + it.height >= box.y + box.height - 0.5 }
        }
        return if (around != null) RenpyScreenLayout.Area(around.width, around.height) else RenpyScreenLayout.Area(r.width.toDouble(), r.height.toDouble())
    }

    /** Moves the selected statement's widget [box] by [dx], [dy] (virtual pixels), in its script. */
    fun moveSelected(dx: Double, dy: Double, box: RenpyScreenPreview.Box? = selectedBoxes().firstOrNull()) {
        val node = structure.selected ?: return
        if (node.kind in HOTSPOTS) {
            structure.reshapeHotspot(node, dx.roundToInt(), dy.roundToInt(), 0, 0, "move ${node.kind}")
            return
        }
        val r = lastResult as? RenpyScreenPreview.Rendered ?: return
        val b = box ?: return
        val changes = RenpyScreenLayout.move(node.properties, dx, dy, RenpyScreenLayout.Area(b.width, b.height), parentArea(node, b, r),
            RenpyScreenLayout.stackedBy(layoutParent(node)?.kind))
        structure.applyLayout(node, "move ${node.kind}", changes)
    }

    /** Resizes the selected statement's widget [box] by [dw], [dh] (virtual pixels), in its script. */
    fun resizeSelected(dw: Double, dh: Double, box: RenpyScreenPreview.Box? = selectedBoxes().firstOrNull()) {
        val node = structure.selected ?: return
        if (node.kind in HOTSPOTS) {
            structure.reshapeHotspot(node, 0, 0, dw.roundToInt(), dh.roundToInt(), "resize ${node.kind}")
            return
        }
        val r = lastResult as? RenpyScreenPreview.Rendered ?: return
        val b = box ?: return
        val changes = RenpyScreenLayout.resize(node.properties, dw, dh, RenpyScreenLayout.Area(b.width, b.height), parentArea(node, b, r))
        structure.applyLayout(node, "resize ${node.kind}", changes)
    }

    /**
     * Adds a hotspot to the selected `imagemap` ([box] the imagemap's widget): the rectangle from
     * ([x1], [y1]) to ([x2], [y2]) in the screen's virtual pixels, any two corners.
     */
    fun drawHotspot(x1: Double, y1: Double, x2: Double, y2: Double, box: RenpyScreenPreview.Box? = selectedBoxes().firstOrNull()): Boolean {
        val node = structure.selected?.takeIf { it.kind == "imagemap" } ?: return false
        val b = box ?: return false
        val left = (minOf(x1, x2) - b.x).roundToInt().coerceAtLeast(0)
        val top = (minOf(y1, y2) - b.y).roundToInt().coerceAtLeast(0)
        val width = abs(x2 - x1).roundToInt().coerceAtLeast(1)
        val height = abs(y2 - y1).roundToInt().coerceAtLeast(1)
        return structure.insert(node, null, listOf("hotspot ($left, $top, $width, $height) action NullAction()"), "add hotspot")
    }

    /** Where [box]'s centre is drawn in the canvas (UI tests click there). */
    fun pointOf(box: RenpyScreenPreview.Box): java.awt.Point? = canvas.pointOf(box)

    /** Where the point [x], [y] of the screen (virtual pixels) is drawn in the canvas. */
    fun pointAt(x: Double, y: Double): java.awt.Point? = canvas.pointAt(x, y)

    /** The canvas the screen is drawn in. */
    val canvasComponent: JComponent get() = canvas

    /** What the canvas draws (for tests). */
    val canvasResult: RenpyScreenPreview.Rendered? get() = canvas.result

    /** The statement keyword of a widget's line (`textbutton`), for tooltips. */
    private fun statementOf(box: RenpyScreenPreview.Box): String {
        if (box.file != relative) return box.kind
        val doc = textEditor.editor.document
        val l = box.line - 1
        if (l !in 0 until doc.lineCount) return box.kind
        return doc.charsSequence.subSequence(doc.getLineStartOffset(l), doc.getLineEndOffset(l)).trim()
            .split(Regex("[\\s:(]"), limit = 2).first().ifEmpty { box.kind }
    }

    private inner class Canvas : JComponent() {
        var result: RenpyScreenPreview.Rendered? = null
        private var hover: RenpyScreenPreview.Box? = null

        /** A drag of a selected widget: moving it, or its bottom right corner. */
        private inner class Drag(val box: RenpyScreenPreview.Box, val resize: Boolean, val startX: Int, val startY: Int, val draw: Boolean = false) {
            var dx = 0
            var dy = 0
            var moved = false
        }

        private var drag: Drag? = null
        private var dragged = false

        init {
            background = JBColor(Color(0x3c3f41), Color(0x2b2b2b))
            isOpaque = true
            val mouse = object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val box = toScreen(e.x, e.y)?.let { (x, y) -> boxAt(x, y) }
                    if (box != hover) {
                        hover = box
                        toolTipText = box?.let { "${statementOf(it)} — ${it.file}:${it.line}" }
                        repaint()
                    }
                }

                override fun mouseExited(e: MouseEvent) {
                    hover = null
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    drag = null
                    val r = result ?: return
                    if (!javax.swing.SwingUtilities.isLeftMouseButton(e)) return
                    val (ox, oy, scale) = placement(r)
                    val handle = JBUI.scale(5)
                    for (b in selectedBoxes()) {
                        val right = ox + (b.x + b.width) * scale
                        val bottom = oy + (b.y + b.height) * scale
                        if (abs(e.x - right) <= handle && abs(e.y - bottom) <= handle) {
                            drag = Drag(b, resize = true, e.x, e.y)
                            return
                        }
                    }
                    val (x, y) = toScreen(e.x, e.y) ?: return
                    // In a selected imagemap, a drag draws a new hotspot (an imagemap is rarely moved).
                    val draws = structure.selected?.kind == "imagemap"
                    selectedBoxes().lastOrNull { x >= it.x && y >= it.y && x < it.x + it.width && y < it.y + it.height }
                        ?.let { drag = Drag(it, resize = false, e.x, e.y, draw = draws) }
                }

                override fun mouseDragged(e: MouseEvent) {
                    val d = drag ?: return
                    d.dx = e.x - d.startX
                    d.dy = e.y - d.startY
                    if (abs(d.dx) > 3 || abs(d.dy) > 3) d.moved = true
                    repaint()
                }

                override fun mouseReleased(e: MouseEvent) {
                    val d = drag ?: return
                    drag = null
                    repaint()
                    if (!d.moved) return
                    dragged = true
                    val r = result ?: return
                    val scale = placement(r).third
                    if (d.draw) {
                        val (x1, y1) = toScreen(d.startX, d.startY) ?: return
                        val (x2, y2) = toScreen(d.startX + d.dx, d.startY + d.dy) ?: (x1 + d.dx / scale to y1 + d.dy / scale)
                        drawHotspot(x1, y1, x2, y2, d.box)
                    } else if (d.resize) resizeSelected(d.dx / scale, d.dy / scale, d.box) else moveSelected(d.dx / scale, d.dy / scale, d.box)
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (dragged) {
                        dragged = false
                        return
                    }
                    val box = toScreen(e.x, e.y)?.let { (x, y) -> boxAt(x, y) } ?: return
                    navigate(box.file, box.line)
                    repaint()
                }
            }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
            transferHandler = object : javax.swing.TransferHandler() {
                override fun canImport(support: TransferSupport): Boolean =
                    support.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.stringFlavor) && result != null

                override fun importData(support: TransferSupport): Boolean {
                    if (!support.isDrop) return false
                    val widget = RenpyScreenPalette.widgetOf(support.transferable) ?: return false
                    val at = support.dropLocation.dropPoint
                    val (x, y) = toScreen(at.x, at.y) ?: return false
                    return dropWidget(widget, x, y)
                }
            }
        }

        /** Where the screen is drawn: x, y, and the scale of its virtual pixels. */
        private fun placement(r: RenpyScreenPreview.Rendered): Triple<Double, Double, Double> {
            val margin = JBUI.scale(8).toDouble()
            val scale = minOf((width - 2 * margin) / r.width, (height - 2 * margin) / r.height).coerceAtLeast(0.05)
            return Triple((width - r.width * scale) / 2, (height - r.height * scale) / 2, scale)
        }

        fun pointOf(b: RenpyScreenPreview.Box): java.awt.Point? {
            val r = result ?: return null
            val (ox, oy, scale) = placement(r)
            return java.awt.Point((ox + (b.x + b.width / 2) * scale).toInt(), (oy + (b.y + b.height / 2) * scale).toInt())
        }

        fun pointAt(x: Double, y: Double): java.awt.Point? {
            val r = result ?: return null
            val (ox, oy, scale) = placement(r)
            return java.awt.Point((ox + x * scale).roundToInt(), (oy + y * scale).roundToInt())
        }

        fun toScreen(px: Int, py: Int): Pair<Double, Double>? {
            val r = result ?: return null
            val (ox, oy, scale) = placement(r)
            val x = (px - ox) / scale
            val y = (py - oy) / scale
            return if (x < 0 || y < 0 || x > r.width || y > r.height) null else x to y
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2 = g.create() as Graphics2D
            try {
                g2.color = background
                g2.fillRect(0, 0, width, height)
                val r = result ?: return
                val (ox, oy, scale) = placement(r)
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.drawImage(r.image, ox.toInt(), oy.toInt(), (r.width * scale).toInt(), (r.height * scale).toInt(), null)
                fun rect(b: RenpyScreenPreview.Box) = java.awt.geom.Rectangle2D.Double(ox + b.x * scale, oy + b.y * scale, b.width * scale, b.height * scale)
                for (b in boxesAtCaret()) {
                    g2.color = Color(255, 160, 0, 60)
                    g2.fill(rect(b))
                    g2.color = Color(255, 160, 0)
                    g2.stroke = BasicStroke(2f)
                    g2.draw(rect(b))
                }
                val handle = JBUI.scale(4).toDouble()
                for (b in selectedBoxes()) {
                    val r2 = rect(b)
                    g2.color = Color(255, 160, 0)
                    g2.fill(java.awt.geom.Rectangle2D.Double(r2.maxX - handle, r2.maxY - handle, 2 * handle, 2 * handle))
                }
                drag?.takeIf { it.moved }?.let { d ->
                    val r2 = rect(d.box)
                    val ghost = if (d.draw) java.awt.geom.Rectangle2D.Double(
                        minOf(d.startX, d.startX + d.dx).toDouble(), minOf(d.startY, d.startY + d.dy).toDouble(), abs(d.dx).toDouble(), abs(d.dy).toDouble(),
                    )
                    else if (d.resize) java.awt.geom.Rectangle2D.Double(r2.x, r2.y, maxOf(1.0, r2.width + d.dx), maxOf(1.0, r2.height + d.dy))
                    else java.awt.geom.Rectangle2D.Double(r2.x + d.dx, r2.y + d.dy, r2.width, r2.height)
                    g2.color = Color(255, 160, 0)
                    g2.stroke = BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(5f, 4f), 0f)
                    g2.draw(ghost)
                }
                hover?.let {
                    g2.color = Color(80, 160, 255)
                    g2.stroke = BasicStroke(1.5f)
                    g2.draw(rect(it))
                }
            } finally {
                g2.dispose()
            }
        }
    }

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = canvas
    override fun getName(): String = "Design"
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
        /** Statements whose block holds widgets but that draw nothing themselves. */
        private val BLOCKS = setOf("if", "elif", "else", "for")
        /** Statements whose rectangle is their argument: `hotspot (x, y, w, h)`. */
        private val HOTSPOTS = setOf("hotspot", "hotbar")
        private const val DEFAULT_LANGUAGE = "Game's own"
        private val VARIANT = Regex("^[ \\t]+variant[ \\t]+[\"']([A-Za-z0-9_]+)[\"']")

        /** `screen name` at the start of a line (any indentation: also inside `init` blocks). */
        private val SCREEN = Regex("""(?m)^([ \t]*)screen[ \t]+([A-Za-z_][A-Za-z0-9_]*)""")

        fun definesScreens(text: CharSequence): Boolean = SCREEN.containsMatchIn(text)
    }
}

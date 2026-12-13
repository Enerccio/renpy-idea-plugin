package com.github.enerccio.renpy.assets

import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Image
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.DefaultListCellRenderer
import javax.swing.ImageIcon
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/** The "Ren'Py Assets" tool window: the game's images and sounds. */
class RenpyAssetsToolWindowFactory : ToolWindowFactory {
    override suspend fun isApplicableAsync(project: Project): Boolean = RenpyProjectUtil.detectGameBases(project).isNotEmpty()

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val images = RenpyImagesView(project)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(images, "Images", false).also { it.setDisposer(images) })
        val audio = RenpyAudioView(project)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(audio, "Audio", false).also { it.setDisposer(audio) })
    }

    companion object {
        const val ID = "Ren'Py Assets"

        fun imagesView(project: Project): RenpyImagesView? =
            ToolWindowManager.getInstance(project).getToolWindow(ID)?.contentManager?.contents?.firstNotNullOfOrNull { it.component as? RenpyImagesView }

        fun audioView(project: Project): RenpyAudioView? =
            ToolWindowManager.getInstance(project).getToolWindow(ID)?.contentManager?.contents?.firstNotNullOfOrNull { it.component as? RenpyAudioView }
    }
}

/** A filtered list of assets, refreshed when files are added, removed or renamed. */
abstract class RenpyAssetListView<T : Any>(protected val project: Project, private val copyText: String) :
    SimpleToolWindowPanel(true, true), Disposable {
    val model = CollectionListModel<T>()
    val list = JBList(model)
    private val filter = SearchTextField(false)
    private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private var all: List<T> = emptyList()

    protected abstract fun load(): List<T>
    protected abstract fun matches(item: T, text: String): Boolean
    protected abstract fun open(item: T)
    protected abstract fun reference(item: T): String
    protected abstract fun summary(shown: Int, total: Int): String

    /** Actions a kind of asset adds to the toolbar, after Refresh and Copy. */
    protected open fun extraActions(): List<com.intellij.openapi.actionSystem.AnAction> = emptyList()

    /** Above the count at the bottom: a view's own controls. */
    protected val footer = JPanel(BorderLayout())

    init {
        val top = JPanel(BorderLayout())
        top.add(filter, BorderLayout.CENTER)
        val center = JPanel(BorderLayout())
        center.add(top, BorderLayout.NORTH)
        center.add(JBScrollPane(list), BorderLayout.CENTER)
        footer.add(status, BorderLayout.SOUTH)
        center.add(footer, BorderLayout.SOUTH)
        setContent(center)

        val group = DefaultActionGroup()
        group.add(object : DumbAwareAction("Refresh", null, AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        })
        group.add(object : DumbAwareAction(copyText, null, AllIcons.Actions.Copy) {
            override fun actionPerformed(e: AnActionEvent) {
                list.selectedValue?.let { CopyPasteManager.getInstance().setContents(StringSelection(reference(it))) }
            }
        })
        extraActions().forEach { group.add(it) }
        val toolbar = ActionManager.getInstance().createActionToolbar("RenpyAssets", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)

        filter.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                list.selectedValue?.let { open(it) } ?: return false
                return true
            }
        }.installOn(list)
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) list.selectedValue?.let { open(it) }
            }
        })
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                alarm.cancelAllRequests()
                alarm.addRequest({ refresh() }, 1000)
            }
        })
        refresh()
    }

    fun refresh() {
        ReadAction.nonBlocking<List<T>> { load() }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { items ->
                all = items
                applyFilter()
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun applyFilter() {
        val text = filter.text.trim()
        val shown = if (text.isEmpty()) all else all.filter { matches(it, text) }
        model.replaceAll(shown)
        status.text = summary(shown.size, all.size)
    }

    /** Every item shown, for tests. */
    fun items(): List<T> = model.items

    override fun dispose() {}
}

class RenpyImagesView(project: Project) : RenpyAssetListView<RenpyImageAsset>(project, "Copy show Statement") {
    private val thumbnails = ConcurrentHashMap<String, ImageIcon>()
    private val loading = ConcurrentHashMap.newKeySet<String>()

    init {
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                super.getListCellRendererComponent(list, "", index, selected, focus)
                val asset = value as RenpyImageAsset
                val gray = if (selected) "" else " color='#${ColorHex.of(UIUtil.getContextHelpForeground())}'"
                text = "<html><b>${esc(asset.name)}</b><br><span$gray>${esc(asset.where)}${if (asset.isDeclared) "" else " (automatic)"}</span></html>"
                icon = asset.file?.let { thumbnail(it) } ?: AllIcons.FileTypes.Image
                iconTextGap = JBUI.scale(8)
                border = JBUI.Borders.empty(3, 6)
                return this
            }
        }
    }

    override fun load(): List<RenpyImageAsset> = RenpyAssets.images(project)
    override fun matches(item: RenpyImageAsset, text: String) = item.name.contains(text, ignoreCase = true) || item.where.contains(text, ignoreCase = true)
    override fun reference(item: RenpyImageAsset) = "show ${item.name}"
    override fun summary(shown: Int, total: Int) = if (shown == total) "$total images" else "$shown of $total images"

    override fun open(item: RenpyImageAsset) {
        val target = item.declarationFile?.let { OpenFileDescriptor(project, it, item.declarationOffset) }
            ?: item.file?.let { OpenFileDescriptor(project, it) } ?: return
        target.navigate(true)
    }

    /** A thumbnail of [file] 48 pixels high, loaded off the EDT; null until it is ready. */
    private fun thumbnail(file: VirtualFile): ImageIcon? {
        val key = "${file.url}@${file.modificationStamp}"
        thumbnails[key]?.let { return it }
        if (loading.add(key)) {
            ApplicationManager.getApplication().executeOnPooledThread {
                val image = try {
                    file.inputStream.use { ImageIO.read(it) }
                } catch (_: Exception) {
                    null
                }
                if (image != null) {
                    // Fitted into a fixed 96×48 box, centred, so the names line up.
                    val boxW = JBUI.scale(96)
                    val boxH = JBUI.scale(48)
                    val scale = minOf(boxW.toDouble() / image.width.coerceAtLeast(1), boxH.toDouble() / image.height.coerceAtLeast(1))
                    val w = (image.width * scale).toInt().coerceAtLeast(1)
                    val h = (image.height * scale).toInt().coerceAtLeast(1)
                    val box = java.awt.image.BufferedImage(boxW, boxH, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                    val g = box.createGraphics()
                    g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g.drawImage(image.getScaledInstance(w, h, Image.SCALE_SMOOTH), (boxW - w) / 2, (boxH - h) / 2, null)
                    g.dispose()
                    thumbnails[key] = ImageIcon(box)
                    ApplicationManager.getApplication().invokeLater({ list.repaint() }, ModalityState.any())
                }
            }
        }
        return null
    }
}

class RenpyAudioView(project: Project) : RenpyAssetListView<RenpyAudioAsset>(project, "Copy play Statement") {
    private val player get() = RenpyAudioPlayer.getInstance(project)

    /** The track playing (or paused), its place and length: under the list. */
    private val nowPlaying = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
    private val slider = javax.swing.JSlider(0, 1000, 0).apply { isEnabled = false }
    private var updatingSlider = false
    private val ticker = javax.swing.Timer(250) { poll() }
    private var polling = false
    private var lastMode: Triple<String?, Boolean, Boolean>? = null

    /** What the player said last (null before anything played). */
    @Volatile var playerState: RenpyAudioPlayer.State? = null
        private set

    init {
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                super.getListCellRendererComponent(list, "", index, selected, focus)
                val asset = value as RenpyAudioAsset
                val gray = if (selected) "" else " color='#${ColorHex.of(UIUtil.getContextHelpForeground())}'"
                val name = asset.audioName?.let { "audio.${esc(it)}" } ?: esc(asset.path)
                val size = "%.1f KB".format(asset.file.length / 1024.0)
                text = "<html><b>$name</b><br><span$gray>${esc(asset.path)} · $size</span></html>"
                val state = playerState
                icon = when {
                    state?.file != asset.file.path -> AllIcons.FileTypes.Any_type
                    state.paused -> AllIcons.Actions.Pause
                    else -> AllIcons.Actions.Execute
                }
                border = JBUI.Borders.empty(3, 6)
                return this
            }
        }
        footer.add(JPanel(BorderLayout()).apply {
            add(nowPlaying, BorderLayout.NORTH)
            add(slider, BorderLayout.CENTER)
            border = JBUI.Borders.emptyTop(2)
        }, BorderLayout.CENTER)
        slider.addChangeListener {
            if (updatingSlider || slider.valueIsAdjusting) return@addChangeListener
            val state = playerState ?: return@addChangeListener
            if (state.playing && state.duration > 0) run { player.seek(slider.value / 1000.0 * state.duration) }
        }
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_SPACE) {
                    togglePlay()
                    e.consume()
                }
            }
        })
        show(null)
    }

    override fun load(): List<RenpyAudioAsset> = RenpyAssets.audio(project)
    override fun matches(item: RenpyAudioAsset, text: String) = item.path.contains(text, ignoreCase = true)
    override fun reference(item: RenpyAudioAsset) = "play music ${RenpyAssets.audioReference(item)}"
    override fun summary(shown: Int, total: Int) = if (shown == total) "$total sounds" else "$shown of $total sounds"

    override fun extraActions(): List<com.intellij.openapi.actionSystem.AnAction> = listOf(
        object : DumbAwareAction("Play / Pause", "Play the selected sound (Space), or pause what plays", AllIcons.Actions.Execute) {
            override fun actionPerformed(e: AnActionEvent) = togglePlay()
            override fun update(e: AnActionEvent) {
                val state = playerState
                val playingSelected = state != null && state.playing && !state.paused && (list.selectedValue == null || list.selectedValue.file.path == state.file)
                e.presentation.icon = if (playingSelected) AllIcons.Actions.Pause else AllIcons.Actions.Execute
                e.presentation.text = if (playingSelected) "Pause" else "Play"
                e.presentation.isEnabled = list.selectedValue != null || state?.playing == true
            }
            override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
        },
        object : DumbAwareAction("Stop", "Stop playing", AllIcons.Actions.Suspend) {
            override fun actionPerformed(e: AnActionEvent) = stopPlaying()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = playerState?.playing == true
            }
            override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
        },
    )

    /** Double-click and Enter play the sound. */
    override fun open(item: RenpyAudioAsset) = play(item)

    /** Plays [item] from its start. */
    fun play(item: RenpyAudioAsset) {
        val path = java.nio.file.Path.of(item.file.path)
        run { player.play(path) }
    }

    /** Space and the Play button: the selected sound plays, or what plays pauses and resumes. */
    fun togglePlay() {
        val state = playerState
        val selected = list.selectedValue
        when {
            selected != null && (state == null || state.file != selected.file.path) -> play(selected)
            state?.playing == true && state.paused -> run { player.resume() }
            state?.playing == true -> run { player.pause() }
            selected != null -> play(selected)
        }
    }

    fun stopPlaying() = run { player.stop() }

    /** Asks the player off the EDT, then shows what it says. */
    private fun run(request: suspend () -> RenpyAudioPlayer.State) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val state = kotlinx.coroutines.runBlocking { request() }
            ApplicationManager.getApplication().invokeLater({ show(state) }, ModalityState.any())
        }
    }

    private fun poll() {
        if (polling) return
        polling = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val state = try {
                kotlinx.coroutines.runBlocking { player.state() }
            } finally {
                polling = false
            }
            ApplicationManager.getApplication().invokeLater({ show(state) }, ModalityState.any())
        }
    }

    private fun show(state: RenpyAudioPlayer.State?) {
        playerState = state
        if (state?.error != null) {
            nowPlaying.foreground = com.intellij.ui.JBColor.RED
            nowPlaying.text = state.error.lines().first()
            nowPlaying.toolTipText = state.error
        } else {
            nowPlaying.foreground = UIUtil.getContextHelpForeground()
            nowPlaying.toolTipText = null
            nowPlaying.text = if (state == null || !state.playing) "Double-click or press Space to play a sound"
            else "${if (state.paused) "Paused" else "Playing"}: ${state.file!!.substringAfterLast('/').substringAfterLast('\\')}  " +
                "${time(state.position)} / ${time(state.duration)}"
        }
        updatingSlider = true
        try {
            slider.isEnabled = state?.playing == true && state.duration > 0
            slider.value = if (state != null && state.duration > 0) (state.position / state.duration * 1000).toInt().coerceIn(0, 1000) else 0
        } finally {
            updatingSlider = false
        }
        // Polls while something plays; stops when it ended.
        if (state?.playing == true && !state.paused) ticker.start() else ticker.stop()
        list.repaint()
        // The toolbar's Play/Pause follows the state (when it changes), not only the user's activity.
        val mode = Triple(state?.file, state?.playing == true, state?.paused == true)
        if (mode != lastMode) {
            lastMode = mode
            com.intellij.ide.ActivityTracker.getInstance().inc()
        }
    }

    private fun time(seconds: Double): String {
        val s = seconds.toInt().coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    override fun dispose() {
        ticker.stop()
        super.dispose()
    }
}

private object ColorHex {
    fun of(c: java.awt.Color) = "%02x%02x%02x".format(c.red, c.green, c.blue)
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

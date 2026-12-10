package com.github.enerccio.renpy.flow

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyPsiUtil
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JPanel

/** The "Ren'Py Story" tool window: the game's labels and how the story moves between them. */
class RenpyFlowToolWindowFactory : ToolWindowFactory {
    override suspend fun isApplicableAsync(project: Project): Boolean = RenpyProjectUtil.detectGameBases(project).isNotEmpty()

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val view = RenpyFlowView(project)
        val content = ContentFactory.getInstance().createContent(view, "Graph", false)
        content.setDisposer(view)
        toolWindow.contentManager.addContent(content)
        val stats = com.github.enerccio.renpy.stats.RenpyStatsView(project)
        val statsContent = ContentFactory.getInstance().createContent(stats, "Statistics", false)
        statsContent.setDisposer(stats)
        toolWindow.contentManager.addContent(statsContent)
    }

    companion object {
        const val ID = "Ren'Py Story"

        fun view(project: Project): RenpyFlowView? =
            ToolWindowManager.getInstance(project).getToolWindow(ID)?.contentManager?.contents
                ?.firstNotNullOfOrNull { it.component as? RenpyFlowView }

        fun statsView(project: Project): com.github.enerccio.renpy.stats.RenpyStatsView? =
            ToolWindowManager.getInstance(project).getToolWindow(ID)?.contentManager?.contents
                ?.firstNotNullOfOrNull { it.component as? com.github.enerccio.renpy.stats.RenpyStatsView }
    }
}

class RenpyFlowView(private val project: Project) : SimpleToolWindowPanel(true, true), Disposable {
    val panel = RenpyFlowPanel(project)
    private val scroll = JBScrollPane(panel)
    private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private var firstLayout = true
    var graph: RenpyFlowGraph? = null
        private set

    init {
        scroll.verticalScrollBar.unitIncrement = 16
        scroll.horizontalScrollBar.unitIncrement = 16
        val center = JPanel(BorderLayout())
        center.add(scroll, BorderLayout.CENTER)
        center.add(status, BorderLayout.SOUTH)
        setContent(center)

        val group = DefaultActionGroup()
        group.add(object : DumbAwareAction("Refresh", "Rebuild the story graph", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        })
        group.add(object : DumbAwareAction("Zoom In", null, AllIcons.General.ZoomIn) {
            override fun actionPerformed(e: AnActionEvent) = panel.setZoom(panel.zoom * 1.25)
        })
        group.add(object : DumbAwareAction("Zoom Out", null, AllIcons.General.ZoomOut) {
            override fun actionPerformed(e: AnActionEvent) = panel.setZoom(panel.zoom / 1.25)
        })
        group.add(object : DumbAwareAction("Fit", "Zoom to show the whole story", AllIcons.General.FitContent) {
            override fun actionPerformed(e: AnActionEvent) = panel.fit(scroll.viewport.extentSize)
        })
        group.add(object : ToggleAction("Show Calls", "Show call edges", AllIcons.Actions.StepOut) {
            override fun isSelected(e: AnActionEvent) = panel.showCalls
            override fun setSelected(e: AnActionEvent, state: Boolean) { panel.showCalls = state }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        group.add(object : DumbAwareAction("Copy as Graphviz DOT", "Copy the story graph in Graphviz's DOT language", AllIcons.Actions.Copy) {
            override fun actionPerformed(e: AnActionEvent) {
                graph?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.toDot())) }
            }
        })
        val toolbar = ActionManager.getInstance().createActionToolbar("RenpyStory", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)

        // Rebuild a moment after the scripts change.
        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childrenChanged(event: PsiTreeChangeEvent) {
                if (event.file?.fileType != RenpyFileType) return
                alarm.cancelAllRequests()
                alarm.addRequest({ refresh() }, 1500)
            }
        }, this)
        refresh()
    }

    /** Builds the graph in the background, in smart mode, then shows it. */
    fun refresh() {
        status.text = "Reading the story..."
        ReadAction.nonBlocking<RenpyFlowGraph> { RenpyFlowGraph.of(project) }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(com.intellij.openapi.application.ModalityState.any()) { show(it) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun show(g: RenpyFlowGraph) {
        graph = g
        panel.setGraph(g)
        if (firstLayout && g.nodes.isNotEmpty()) {
            firstLayout = false
            ApplicationManager.getApplication().invokeLater { panel.fit(scroll.viewport.extentSize) }
        }
        val labels = g.nodes.count { it.kind == RenpyFlowNodeKind.LABEL }
        val lines = g.nodes.sumOf { it.dialogueLines }
        val unreached = g.unreached().size
        status.text = "<html>$labels labels, $lines lines of dialogue" +
            (if (unreached > 0) ", <b>$unreached not reached</b>" else "") +
            " &nbsp; <font color='#${hex(RenpyFlowPanel.JUMP)}'>— jump</font> &nbsp;<font color='#${hex(RenpyFlowPanel.CHOICE)}'>— choice</font>" +
            " &nbsp;<font color='#${hex(RenpyFlowPanel.CALL)}'>- - call</font> &nbsp;<font color='#${hex(RenpyFlowPanel.FALL)}'>··· falls through</font>" +
            " &nbsp;<font color='#${hex(RenpyFlowPanel.ACTION)}'>— screen action</font></html>"
    }

    private fun hex(c: java.awt.Color) = "%02x%02x%02x".format(c.red, c.green, c.blue)

    /** Selects the label called [name] and scrolls to it. */
    fun select(name: String): Boolean {
        val node = graph?.label(name) ?: return false
        panel.select(node)
        return true
    }

    override fun dispose() {}

    init {
        Disposer.register(project, this)
    }
}

/** Editor action: show the label at the caret in the story graph. */
class RenpyShowInStoryAction : DumbAwareAction("Show in Story Graph", "Select this label in the Ren'Py Story tool window", RenpyIcons.RENPY) {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = labelAtCaret(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val name = labelAtCaret(e) ?: return
        val window = ToolWindowManager.getInstance(project).getToolWindow(RenpyFlowToolWindowFactory.ID) ?: return
        window.show {
            window.contentManager.findContent("Graph")?.let { window.contentManager.setSelectedContent(it) }
            val view = RenpyFlowToolWindowFactory.view(project) ?: return@show
            if (!view.select(name)) {
                view.refresh()
                ApplicationManager.getApplication().invokeLater { view.select(name) }
            }
        }
    }

    private fun labelAtCaret(e: AnActionEvent): String? {
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        if (file.fileType != RenpyFileType) return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        var element = file.findElementAt(editor.caretModel.offset)
        while (element != null) {
            val decl = PsiTreeUtil.getParentOfType(element, RenpyDeclaration::class.java, false) ?: return null
            if (decl.kind == RenpyDeclKind.LABEL && decl.parent?.node?.elementType.let {
                    it != com.github.enerccio.renpy.psi.RenpyElementTypes.CALL && it != com.github.enerccio.renpy.psi.RenpyElementTypes.MENU
                }) {
                return decl.name?.let { RenpyPsiUtil.fullLabelName(decl, it) }
            }
            element = decl.parent
        }
        return null
    }
}

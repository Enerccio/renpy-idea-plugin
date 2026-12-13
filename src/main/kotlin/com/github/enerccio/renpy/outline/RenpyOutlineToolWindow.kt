package com.github.enerccio.renpy.outline

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/** The "Ren'Py Outline" tool window: the game's init code in the order it runs, and its labels. */
class RenpyOutlineToolWindowFactory : ToolWindowFactory {
    override suspend fun isApplicableAsync(project: Project): Boolean = RenpyProjectUtil.detectGameBases(project).isNotEmpty()

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        for (mode in RenpyOutlineView.Mode.entries) {
            val view = RenpyOutlineView(project, mode)
            val content = ContentFactory.getInstance().createContent(view, mode.title, false)
            content.setDisposer(view)
            toolWindow.contentManager.addContent(content)
        }
    }

    companion object {
        const val ID = "Ren'Py Outline"

        fun view(project: Project, mode: RenpyOutlineView.Mode): RenpyOutlineView? =
            ToolWindowManager.getInstance(project).getToolWindow(ID)?.contentManager?.contents
                ?.firstNotNullOfOrNull { (it.component as? RenpyOutlineView)?.takeIf { v -> v.mode == mode } }
    }
}

class RenpyOutlineView(private val project: Project, val mode: Mode) : SimpleToolWindowPanel(true, true), Disposable {
    enum class Mode(val title: String) { INIT("Init Order"), LABELS("Labels") }

    /** A row: a group (a priority, a script) or a place in a script. */
    class Row(val primary: String, val secondary: String, val icon: Icon?, val file: VirtualFile? = null, val offset: Int = 0) {
        override fun toString() = "$primary $secondary".trim()
    }

    val tree = Tree(DefaultTreeModel(DefaultMutableTreeNode()))
    private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    /** Ren'Py's own init code (`renpy/common`) too, which runs before and between the game's. */
    var includeCommon: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean(COMMON_KEY, false)
        set(value) = PropertiesComponent.getInstance(project).setValue(COMMON_KEY, value, false)

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(t: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                val r = (value as? DefaultMutableTreeNode)?.userObject as? Row ?: return
                icon = r.icon
                append(r.primary, if (r.file == null) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                if (r.secondary.isNotEmpty()) append("  " + r.secondary, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        TreeSpeedSearch.installOn(tree, true) { path -> ((path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? Row)?.toString() ?: "" }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) navigate()
            }
        })
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) navigate()
            }
        })
        val center = JPanel(BorderLayout())
        center.add(JBScrollPane(tree), BorderLayout.CENTER)
        center.add(status, BorderLayout.SOUTH)
        setContent(center)

        val group = DefaultActionGroup()
        group.add(object : DumbAwareAction("Refresh", "Read the scripts again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        })
        group.add(object : DumbAwareAction("Expand All", null, AllIcons.Actions.Expandall) {
            override fun actionPerformed(e: AnActionEvent) = TreeUtil.expandAll(tree)
        })
        group.add(object : DumbAwareAction("Collapse All", null, AllIcons.Actions.Collapseall) {
            override fun actionPerformed(e: AnActionEvent) = TreeUtil.collapseAll(tree, 0)
        })
        if (mode == Mode.INIT) {
            group.add(object : ToggleAction("Include Ren'Py's Own", "Show the init code of Ren'Py's own scripts (renpy/common) too", RenpyIcons.RENPY) {
                override fun isSelected(e: AnActionEvent) = includeCommon
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    includeCommon = state
                    refresh()
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("RenpyOutline", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)

        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childrenChanged(event: PsiTreeChangeEvent) {
                if (event.file?.fileType != RenpyFileType) return
                alarm.cancelAllRequests()
                alarm.addRequest({ refresh() }, 1500)
            }
        }, this)
        refresh()
    }

    fun refresh() {
        status.text = "Reading the scripts..."
        val common = mode == Mode.INIT && includeCommon
        ReadAction.nonBlocking<Pair<DefaultMutableTreeNode, String>> { build(RenpyLoadOrder.scripts(project, common)) }
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { (root, text) -> show(root, text) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun build(scripts: List<RenpyScript>): Pair<DefaultMutableTreeNode, String> {
        val root = DefaultMutableTreeNode()
        fun place(script: RenpyScript, line: Int) = script.name + ":" + line
        when (mode) {
            Mode.INIT -> {
                val entries = RenpyLoadOrder.initOrder(scripts)
                val groups = LinkedHashMap<String, MutableList<RenpyInitEntry>>()
                for (e in entries) groups.getOrPut(if (e.early) "python early" else "init " + e.priority) { ArrayList() } += e
                for ((title, members) in groups) {
                    val group = DefaultMutableTreeNode(Row(title, count(members.size, "statement"), AllIcons.Nodes.Folder))
                    for (e in members) {
                        group.add(DefaultMutableTreeNode(Row(e.text, place(e.script, e.line), iconOf(e.script), e.script.file.virtualFile, e.offset)))
                    }
                    root.add(group)
                }
                return root to "${entries.size} init statements in ${scripts.size} scripts, in the order Ren'Py runs them"
            }
            Mode.LABELS -> {
                val labels = RenpyLoadOrder.labels(scripts)
                val byScript = labels.groupBy { it.script }
                for (script in scripts) {
                    val own = byScript[script] ?: continue
                    val file = DefaultMutableTreeNode(Row(script.name, count(own.size, "label"), RenpyIcons.RENPY))
                    var global: DefaultMutableTreeNode? = null
                    for (l in own) {
                        val node = DefaultMutableTreeNode(Row(l.name, "line " + l.line, AllIcons.Nodes.Tag, script.file.virtualFile, l.element.textRange.startOffset))
                        val local = '.' in l.name
                        val parent = global
                        if (local && parent != null && l.name.startsWith((parent.userObject as Row).primary + ".")) {
                            parent.add(node)
                        } else {
                            file.add(node)
                            if (!local) global = node
                        }
                    }
                    root.add(file)
                }
                return root to "${labels.size} labels in ${byScript.size} scripts, in load order"
            }
        }
    }

    private fun count(n: Int, what: String) = "$n $what" + (if (n == 1) "" else "s")

    private fun iconOf(script: RenpyScript): Icon = if (script.common) AllIcons.Nodes.PpLib else RenpyIcons.RENPY

    private fun show(root: DefaultMutableTreeNode, text: String) {
        val old = tree.model.root as DefaultMutableTreeNode
        val first = old.childCount == 0
        // The groups (priorities, scripts) that were open stay open.
        val open = (0 until old.childCount).map { old.getChildAt(it) as DefaultMutableTreeNode }
            .filter { tree.isExpanded(javax.swing.tree.TreePath(arrayOf<Any>(old, it))) }
            .mapTo(HashSet()) { (it.userObject as Row).primary }
        tree.model = DefaultTreeModel(root)
        if (first) {
            TreeUtil.expandAll(tree)
        } else {
            for (i in 0 until root.childCount) {
                val node = root.getChildAt(i) as DefaultMutableTreeNode
                if ((node.userObject as Row).primary in open) tree.expandPath(javax.swing.tree.TreePath(arrayOf<Any>(root, node)))
            }
        }
        status.text = text
    }

    private fun navigate() {
        val row = (tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? Row ?: return
        val file = row.file ?: return
        OpenFileDescriptor(project, file, row.offset).navigate(true)
    }

    /** The rows' text, one per line, indented by depth: for tests. */
    fun rowsText(): String {
        val sb = StringBuilder()
        fun walk(node: DefaultMutableTreeNode, depth: Int) {
            for (i in 0 until node.childCount) {
                val child = node.getChildAt(i) as DefaultMutableTreeNode
                sb.append("  ".repeat(depth)).append(child.userObject.toString()).append('\n')
                walk(child, depth + 1)
            }
        }
        walk(tree.model.root as DefaultMutableTreeNode, 0)
        return sb.toString()
    }

    override fun dispose() {}

    companion object {
        private const val COMMON_KEY = "renpy.outline.includeCommon"
    }
}

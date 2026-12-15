package com.github.enerccio.renpy.designer

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JTree
import javax.swing.table.AbstractTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/**
 * The designer's structure: the screen's statements as a tree (with `use`d screens inside their
 * `use`) and the selected statement's properties, whose values can be changed, added and removed.
 * Every change is an edit of the script's text (one undo step); the screen then renders again.
 */
class RenpyScreenStructure(
    private val project: Project,
    private val base: Path,
    /** Called when the user selects a statement: the designer puts the caret on it. */
    private val onSelect: (RenpyScreenPreview.Node) -> Unit,
    /** The properties a statement accepts, for adding one. */
    private val propertiesOf: (String, (List<String>) -> Unit) -> Unit,
    /** Shows a message under the preview. */
    private val report: (String) -> Unit,
) {
    private val root = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(root)
    val tree = Tree(treeModel)
    private val tableModel = PropertiesModel()
    val table = JBTable(tableModel)
    private var updating = false
    private var nodes: List<RenpyScreenPreview.Node> = emptyList()
    private var parents: Map<RenpyScreenPreview.Node, RenpyScreenPreview.Node> = emptyMap()

    /** The screen's statement (the tree's top). */
    var screen: RenpyScreenPreview.Node? = null
        private set

    /** The statement whose properties are shown. */
    var selected: RenpyScreenPreview.Node? = null
        private set

    val component: JComponent

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(t: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                val node = (value as? DefaultMutableTreeNode)?.userObject as? RenpyScreenPreview.Node ?: return
                append(node.label.take(80), SimpleTextAttributes.REGULAR_ATTRIBUTES)
                val where = if (node.file != null && node.line != null) "  ${node.file.substringAfterLast('/')}:${node.line}" else ""
                append(where, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        tree.addTreeSelectionListener {
            val node = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? RenpyScreenPreview.Node
            showProperties(node)
            if (!updating && node != null) onSelect(node)
        }
        table.setShowGrid(false)
        table.emptyText.text = "Select a statement"
        val properties = ToolbarDecorator.createDecorator(table)
            .setAddAction { addProperty() }
            .setAddActionName("Add Property")
            .setAddActionUpdater { selected?.takesProperties == true }
            .setRemoveAction { removeProperty() }
            .setRemoveActionName("Remove Property")
            .disableUpDownActions()
            .createPanel()
        component = JBSplitter(false, 0.5f).apply {
            firstComponent = ScrollPaneFactory.createScrollPane(tree)
            secondComponent = properties
        }
    }

    /** Shows [screen]'s statements (all expanded), keeping the selected statement if it is still there. */
    fun show(screen: RenpyScreenPreview.Node?) {
        val keep = selected?.let { it.file to it.line }
        updating = true
        try {
            root.removeAllChildren()
            nodes = screen?.walk()?.toList().orEmpty()
            this.screen = screen
            parents = buildMap { nodes.forEach { n -> n.children.forEach { put(it, n) } } }
            if (screen != null) root.add(treeNode(screen))
            treeModel.reload()
            expandAll()
            // The old statement's lines may be stale: nothing is selected unless it is found again.
            showProperties(null)
            val file = keep?.first
            if (file != null) select(file, keep.second)
        } finally {
            updating = false
        }
    }

    /** Expands every row now (TreeUtil.expandAll may do it later). */
    private fun expandAll() {
        tree.expandPath(TreePath(root))
        var row = 0
        while (row < tree.rowCount) {
            tree.expandRow(row)
            row++
        }
    }

    private fun treeNode(node: RenpyScreenPreview.Node): DefaultMutableTreeNode =
        DefaultMutableTreeNode(node).apply { node.children.forEach { add(treeNode(it)) } }

    /**
     * The statement on [line] of [file]: the one that starts there, or the one with a property
     * there; null if neither.
     */
    fun nodeAt(file: String, line: Int): RenpyScreenPreview.Node? =
        nodes.lastOrNull { it.file == file && it.line == line }
            ?: nodes.lastOrNull { n -> n.file == file && n.properties.any { it.line == line } }

    /** The statement that starts on [line] of [file] (not one with a property there). */
    fun statementAt(file: String, line: Int): RenpyScreenPreview.Node? = nodes.lastOrNull { it.file == file && it.line == line }

    /** The statement [node] is in. */
    fun parentOf(node: RenpyScreenPreview.Node): RenpyScreenPreview.Node? = parents[node]

    /** Selects the statement on that line (see [nodeAt]); keeps the selection if there is none. */
    fun select(file: String, line: Int?) {
        val node = line?.let { nodeAt(file, it) } ?: return
        val path = findPath(node) ?: return
        if (tree.selectionPath == path) {
            showProperties(node)
            return
        }
        val was = updating
        updating = true
        try {
            tree.selectionPath = path
            tree.scrollPathToVisible(path)
        } finally {
            updating = was
        }
    }

    private fun findPath(node: RenpyScreenPreview.Node): TreePath? {
        var found: TreePath? = null
        TreeUtil.traverse(root) { n ->
            if ((n as DefaultMutableTreeNode).userObject === node) {
                found = TreePath(n.path)
                false
            } else true
        }
        return found
    }

    private fun showProperties(node: RenpyScreenPreview.Node?) {
        selected = node
        tableModel.fireTableDataChanged()
        table.emptyText.text = when {
            node == null -> "Select a statement"
            !node.takesProperties -> "No properties"
            else -> "No properties: add one with +"
        }
    }

    private fun documentOf(node: RenpyScreenPreview.Node): Document? {
        val file = node.file ?: return null
        val vf = LocalFileSystem.getInstance().findFileByNioFile(base.resolve(file)) ?: return null
        return FileDocumentManager.getInstance().getDocument(vf)
    }

    private fun apply(node: RenpyScreenPreview.Node, what: String, edit: (CharSequence) -> RenpyScreenEdits.Edit?) =
        applyAll(node, what) { text -> edit(text)?.let { listOf(it) } }

    /**
     * Makes the edits [edits] gives for the text of [node]'s file (all against that text, not
     * overlapping) as one command; reports it when there are none. True if made.
     */
    private fun applyAll(node: RenpyScreenPreview.Node, what: String, edits: (CharSequence) -> List<RenpyScreenEdits.Edit>?): Boolean {
        val document = documentOf(node) ?: return false.also { report("Cannot open ${node.file}.") }
        val changes = edits(document.charsSequence)
            ?: return false.also { report("Could not $what here: change it in the editor.") }
        if (!document.isWritable) return false.also { report("${node.file} is read-only.") }
        WriteCommandAction.runWriteCommandAction(project, "Screen Designer: ${what.replaceFirstChar { it.uppercase() }}", null, {
            for (c in changes.sortedByDescending { it.start }) document.replaceString(c.start, c.end, c.text)
        })
        return true
    }

    /**
     * Moves the `hotspot` or `hotbar` [node] by [dx], [dy] and resizes it by [dw], [dh] (whole
     * pixels): its rectangle is rewritten. False when it is not written as four numbers.
     */
    fun reshapeHotspot(node: RenpyScreenPreview.Node, dx: Int, dy: Int, dw: Int, dh: Int, what: String): Boolean {
        val line = node.line ?: return false
        return apply(node, what) { text ->
            RenpyScreenEdits.hotspot(text, line)?.let { r ->
                RenpyScreenEdits.setHotspot(text, line, listOf(r[0] + dx, r[1] + dy, maxOf(1, r[2] + dw), maxOf(1, r[3] + dh)))
            }
        }
    }

    /** Makes the changes a drag in the preview asks for (see [RenpyScreenLayout]) to [node]. */
    fun applyLayout(node: RenpyScreenPreview.Node, what: String, changes: List<RenpyScreenLayout.Change>) {
        if (changes.isEmpty()) return
        val line = node.line ?: return
        applyAll(node, what) { text ->
            changes.map { c ->
                when (c) {
                    is RenpyScreenLayout.Set -> RenpyScreenEdits.setProperty(text, c.line, c.name, c.old, c.value)
                    is RenpyScreenLayout.Add -> RenpyScreenEdits.addProperties(text, line, c.properties)
                } ?: return@applyAll null
            }
        }
    }

    /**
     * Puts [snippet] into [container]: before its child [before] (a statement it holds, in its file)
     * or at its end. True if it did.
     */
    fun insert(container: RenpyScreenPreview.Node, before: RenpyScreenPreview.Node?, snippet: List<String>, what: String): Boolean {
        val line = container.line ?: return false
        val beforeLine = before?.takeIf { it.file == container.file }?.line
        return applyAll(container, what) { text -> RenpyScreenEdits.insertChild(text, line, beforeLine, snippet) }
    }

    /** Sets property [name] of the selected statement to [value] (its source text). */
    fun setProperty(name: String, value: String) {
        val node = selected ?: return
        val property = node.properties.firstOrNull { it.name == name } ?: return
        if (value.trim() == property.value) return
        apply(node, "change $name") { RenpyScreenEdits.setProperty(it, property.line, name, property.value, value) }
    }

    /** Adds `name value` to the selected statement. */
    fun addProperty(name: String, value: String) {
        val node = selected ?: return
        val line = node.line ?: return
        apply(node, "add $name") { RenpyScreenEdits.addProperty(it, line, name, value) }
    }

    /** Removes property [name] of the selected statement. */
    fun removeProperty(name: String) {
        val node = selected ?: return
        val property = node.properties.firstOrNull { it.name == name } ?: return
        apply(node, "remove $name") { RenpyScreenEdits.removeProperty(it, property.line, name, property.value) }
    }

    private fun addProperty() {
        val node = selected ?: return
        if (!node.takesProperties) return
        propertiesOf(node.kind) { names ->
            val have = node.properties.map { it.name }.toSet()
            val choices = names.filterNot { it in have }
            if (choices.isEmpty()) {
                askValue(node, Messages.showInputDialog(project, "Property name:", "Add Property", null) ?: return@propertiesOf)
                return@propertiesOf
            }
            JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
                .setTitle("Add Property to ${node.kind}")
                .setNamerForFiltering { it }
                .setItemChosenCallback { askValue(node, it) }
                .createPopup()
                .showInCenterOf(table)
        }
    }

    private fun askValue(node: RenpyScreenPreview.Node, name: String) {
        val value = Messages.showInputDialog(project, "Value of $name (a Python expression):", "Add Property", null) ?: return
        if (selected === node) addProperty(name.trim(), value)
    }

    private fun removeProperty() {
        val node = selected ?: return
        val row = table.selectedRow.takeIf { it >= 0 } ?: return
        removeProperty(node.properties[row].name)
    }

    private inner class PropertiesModel : AbstractTableModel() {
        override fun getRowCount(): Int = selected?.properties?.size ?: 0
        override fun getColumnCount(): Int = 2
        override fun getColumnName(column: Int): String = if (column == 0) "Property" else "Value"
        override fun getValueAt(row: Int, column: Int): Any {
            val p = selected!!.properties[row]
            return if (column == 0) p.name else p.value
        }

        override fun isCellEditable(row: Int, column: Int): Boolean = column == 1
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val p = selected?.properties?.getOrNull(row) ?: return
            setProperty(p.name, value?.toString().orEmpty())
        }
    }
}

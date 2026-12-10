package com.github.enerccio.renpy.stats

import com.github.enerccio.renpy.lang.RenpyFileType
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.pom.Navigatable
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.table.JBTable
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.text.NumberFormat
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter

/** One table of the statistics: its columns, rows, and where a row leads. */
class RenpyStatsTable(
    val title: String,
    private val columns: List<String>,
    /** Columns holding numbers: right-aligned, sorted as numbers. */
    private val numeric: Set<Int>,
) : AbstractTableModel() {
    var rows: List<List<Any>> = emptyList()
        private set
    var targets: List<(() -> Navigatable?)?> = emptyList()
        private set

    fun set(rows: List<List<Any>>, targets: List<(() -> Navigatable?)?>) {
        this.rows = rows
        this.targets = targets
        fireTableDataChanged()
    }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column]
    override fun getValueAt(row: Int, column: Int): Any = rows[row][column]
    override fun getColumnClass(column: Int): Class<*> = if (column in numeric) Number::class.java else String::class.java

    /** The table as CSV, as shown (header first). */
    fun toCsv(order: List<Int> = rows.indices.toList()): String = buildString {
        append(columns.joinToString(",") { csv(it) }).append('\n')
        for (i in order) append(rows[i].joinToString(",") { csv(it.toString()) }).append('\n')
    }

    private fun csv(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
}

/** The "Statistics" tab of the Ren'Py Story tool window. */
class RenpyStatsView(private val project: Project) : SimpleToolWindowPanel(true, true), Disposable {
    private val summary = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }
    val speakers = RenpyStatsTable("Speakers", listOf("Speaker", "Name", "Blocks", "Words", "Characters", "Share of words"), setOf(2, 3, 4, 5))
    val labels = RenpyStatsTable("Labels", listOf("Label", "File", "Blocks", "Words", "Characters"), setOf(2, 3, 4))
    val files = RenpyStatsTable("Files", listOf("File", "Blocks", "Words", "Characters"), setOf(1, 2, 3))
    val languages = RenpyStatsTable("Translations", listOf("Language", "Blocks", "Words", "Characters", "Lines translated", "Unused blocks"), setOf(1, 2, 3, 5))
    private val tables = listOf(speakers, labels, files, languages).map { model -> model to table(model) }
    private val tabs = JBTabbedPane()
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    var stats: RenpyDialogueStats? = null
        private set

    init {
        for ((model, table) in tables) tabs.addTab(model.title, JBScrollPane(table))
        val center = JPanel(BorderLayout())
        center.add(summary, BorderLayout.NORTH)
        center.add(tabs, BorderLayout.CENTER)
        setContent(center)

        val group = DefaultActionGroup()
        group.add(object : DumbAwareAction("Refresh", "Count the dialogue again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        })
        group.add(object : DumbAwareAction("Copy as CSV", "Copy the table shown as CSV", AllIcons.Actions.Copy) {
            override fun actionPerformed(e: AnActionEvent) {
                val (model, table) = tables[tabs.selectedIndex]
                val order = (0 until table.rowCount).map { table.convertRowIndexToModel(it) }
                CopyPasteManager.getInstance().setContents(StringSelection(model.toCsv(order)))
            }
        })
        val toolbar = ActionManager.getInstance().createActionToolbar("RenpyStatistics", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)

        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childrenChanged(event: PsiTreeChangeEvent) {
                if (event.file?.fileType != RenpyFileType) return
                alarm.cancelAllRequests()
                alarm.addRequest({ refresh() }, 2000)
            }
        }, this)
        refresh()
    }

    private fun table(model: RenpyStatsTable): JBTable {
        val table = JBTable(model)
        table.rowSorter = TableRowSorter(model)
        table.setShowGrid(false)
        val numbers = object : DefaultTableCellRenderer() {
            init { horizontalAlignment = RIGHT }
            override fun setValue(value: Any?) {
                text = when (value) {
                    // A share, in percent.
                    is Double -> "%.1f%%".format(value)
                    is Number -> NumberFormat.getIntegerInstance().format(value)
                    else -> value?.toString().orEmpty()
                }
            }
        }
        table.setDefaultRenderer(Number::class.java, numbers)
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val row = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                model.targets.getOrNull(table.convertRowIndexToModel(row))?.invoke()?.navigate(true)
            }
        })
        return table
    }

    fun refresh() {
        summary.text = "Counting dialogue..."
        ReadAction.nonBlocking<RenpyDialogueStats> { RenpyDialogueStats.of(project) }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { show(it) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun open(file: VirtualFile, offset: Int): () -> Navigatable? = { OpenFileDescriptor(project, file, offset) }

    private fun show(s: RenpyDialogueStats) {
        stats = s
        val n = NumberFormat.getIntegerInstance()
        val t = s.total
        val minutes = t.words / RenpyDialogueStats.WORDS_PER_MINUTE
        summary.text = if (t.blocks == 0) "No dialogue yet." else
            "<html><b>${n.format(t.blocks)}</b> dialogue blocks, <b>${n.format(t.words)}</b> words, ${n.format(t.characters)} characters" +
                " &nbsp;·&nbsp; %.1f words a block".format(t.words.toDouble() / t.blocks) +
                " &nbsp;·&nbsp; ${s.menus} menus &nbsp;·&nbsp; about ${if (minutes < 1) "a minute" else "$minutes minutes"} of reading" +
                " (${RenpyDialogueStats.WORDS_PER_MINUTE} words a minute)</html>"
        val totalWords = t.words.coerceAtLeast(1)
        speakers.set(
            s.speakers.map { listOf(it.who, it.displayName.orEmpty(), it.count.blocks, it.count.words, it.count.characters, 100.0 * it.count.words / totalWords) },
            s.speakers.map { sp -> sp.declaration?.let { d -> { d as? Navigatable } } },
        )
        labels.set(
            s.labels.map { listOf(it.name, it.file.name, it.count.blocks, it.count.words, it.count.characters) },
            s.labels.map { open(it.file, it.offset) },
        )
        files.set(
            s.files.map { listOf(it.path, it.count.blocks, it.count.words, it.count.characters) },
            s.files.map { open(it.file, 0) },
        )
        val lines = t.blocks.coerceAtLeast(1)
        languages.set(
            s.languages.map {
                listOf(it.language, it.count.blocks, it.count.words, it.count.characters, "${it.translatedLines} (%.0f%%)".format(100.0 * it.translatedLines / lines), it.unusedBlocks)
            },
            s.languages.map { null },
        )
    }

    override fun dispose() {}
}

/** Tools | Ren'Py Dialogue Statistics: opens the Statistics tab of the Ren'Py Story tool window. */
class RenpyShowStatisticsAction : DumbAwareAction("Ren'Py Dialogue Statistics", "Words and lines of dialogue by speaker, label, file and translation", com.github.enerccio.renpy.RenpyIcons.RENPY) {
    override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let {
            com.intellij.openapi.wm.ToolWindowManager.getInstance(it).getToolWindow(com.github.enerccio.renpy.flow.RenpyFlowToolWindowFactory.ID)
        } != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val window = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow(com.github.enerccio.renpy.flow.RenpyFlowToolWindowFactory.ID) ?: return
        window.show {
            window.contentManager.findContent("Statistics")?.let { window.contentManager.setSelectedContent(it) }
        }
    }
}

package com.github.enerccio.renpy.settings

import com.github.enerccio.renpy.inspection.RenpyLintService

import com.github.enerccio.renpy.index.RenpySdkCommon

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.Messages
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.CollectionListModel
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.toNullableProperty
import java.nio.file.Path

/**
 * Settings → Languages & Frameworks → Ren'Py. The SDK list is IDE-wide and changes take effect
 * immediately; the project part (SDK choice, game folder, interpreter) is applied with OK/Apply.
 */
class RenpyConfigurable(private val project: Project) : BoundConfigurable("Ren'Py") {
    private val settings = RenpyProjectSettings.getInstance(project)
    private val listModel = CollectionListModel<RenpySdk>()
    private val comboModel = CollectionComboBoxModel<String>()

    private var sdkName: String? = settings.sdkName
    private var gameBase: String = settings.gameBase ?: ""
    private var useSdkPython: Boolean = settings.useSdkPython
    private var lintAfterSave: Boolean = settings.lintAfterSave

    private fun reloadSdks(select: RenpySdk? = null) {
        val sdks = RenpySdkRegistry.getInstance().sdks()
        listModel.replaceAll(sdks)
        val current = comboModel.selected
        comboModel.replaceAll(sdks.map { it.name })
        comboModel.selectedItem = select?.name ?: current?.takeIf { c -> sdks.any { it.name == c } }
    }

    override fun createPanel(): DialogPanel {
        val list = JBList(listModel).apply {
            cellRenderer = SimpleListCellRenderer.create { label: JBLabel, sdk: RenpySdk?, _: Int ->
                if (sdk == null) return@create
                label.text = sdk.name + "  —  " + sdk.homePath + if (sdk.managed) "  (downloaded)" else ""
                label.icon = if (sdk.isValid) com.github.enerccio.renpy.RenpyIcons.RENPY else AllIcons.General.Error
            }
            emptyText.text = "No Ren'Py SDKs. Download one or add an existing folder."
        }
        val decorated = ToolbarDecorator.createDecorator(list)
            .setAddAction { RenpySdkActions.addLocal(project) { reloadSdks(it) } }
            .setAddActionName("Add Existing SDK…")
            .setRemoveAction { list.selectedValue?.let { if (RenpySdkActions.remove(project, it)) reloadSdks() } }
            .disableUpDownActions()
            .addExtraAction(object : DumbAwareAction("Download SDK…", "Download a Ren'Py SDK from renpy.org", AllIcons.Actions.Download) {
                override fun actionPerformed(e: AnActionEvent) {
                    RenpySdkActions.download(project) { reloadSdks(it) }
                }
            })
            .addExtraAction(object : DumbAwareAction(
                "Download Python Standard Library Sources",
                "Download the CPython sources of the selected SDK's Python from python.org, so the debugger can step into the standard library",
                AllIcons.Actions.Download,
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    list.selectedValue?.let { com.github.enerccio.renpy.debug.RenpyStdlibSources.download(project, it) }
                }

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = list.selectedValue?.isValid == true
                }

                override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
            })
            .addExtraAction(object : DumbAwareAction("Detect SDKs", "Look for SDKs in the usual folders", AllIcons.Actions.Find) {
                override fun actionPerformed(e: AnActionEvent) {
                    RenpySdkActions.detect(project) { added -> reloadSdks(added.firstOrNull()) }
                }
            })
            .createPanel()

        reloadSdks()
        comboModel.selectedItem = sdkName

        return panel {
            group("This Project") {
                row("Ren'Py SDK:") {
                    comboBox(comboModel, SimpleListCellRenderer.create("<none>") { it })
                        .bindItem(::sdkName.toNullableProperty())
                        .align(AlignX.FILL)
                }
                row("Game folder:") {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Game Folder"),
                        project,
                    ) { vf -> relativize(vf.toNioPath()) }
                        .bindText(::gameBase)
                        .align(AlignX.FILL)
                        .comment("The folder that contains <code>game/</code>, relative to the project. Empty: detect automatically" +
                            (RenpyProjectUtil.detectGameBases(project).firstOrNull()?.let { " (now: ${relativize(it.toNioPath()).ifEmpty { "project folder" }})" } ?: "") + ".")
                }
                row {
                    checkBox("Use the SDK's bundled Python as the project interpreter")
                        .bindSelected(::useSdkPython)
                        .comment("Makes <code>renpy.*</code> and the SDK's Python version resolve in code insight.")
                }
                row {
                    checkBox("Check scripts with Ren'Py's lint after saving")
                        .bindSelected(::lintAfterSave)
                        .comment("Runs the SDK's <code>lint</code> in the background and shows what it reports in the editor.")
                }
            }
            group("Installed SDKs (shared by all projects)") {
                row { cell(decorated).align(Align.FILL) }.resizableRow()
            }
        }
    }

    private fun relativize(path: Path): String {
        val root = project.guessProjectDir()?.toNioPath() ?: return path.toString()
        return if (path.startsWith(root)) root.relativize(path).toString().replace('\\', '/') else path.toString()
    }

    override fun apply() {
        super.apply()
        val oldCommon = RenpySdkCommon.dir(project)
        settings.sdkName = sdkName
        settings.gameBase = gameBase
        settings.useSdkPython = useSdkPython
        settings.lintAfterSave = lintAfterSave
        RenpyLintService.getInstance(project).request()
        RenpySdkCommon.fireChanged(project, oldCommon)
        com.github.enerccio.renpy.decompile.RenpyDecompiledScripts.getInstance(project).refresh()
        val sdk = settings.sdk
        if (sdk != null && useSdkPython) {
            try {
                RenpyPythonSdkBridge.applyToProject(project, sdk)
            } catch (e: Exception) {
                Messages.showErrorDialog(project, e.message ?: e.toString(), "Could Not Set Up the Bundled Python")
            }
        }
    }
}

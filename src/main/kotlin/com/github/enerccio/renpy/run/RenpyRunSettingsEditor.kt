package com.github.enerccio.renpy.run

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.RawCommandLineEditor
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent

class RenpyRunSettingsEditor(project: Project) : SettingsEditor<RenpyRunConfiguration>() {
    private val command = ComboBox(RenpyCommand.entries.toTypedArray())
    private val gameBase = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Game Folder"))
    }
    private val warp = JBTextField().apply { emptyText.text = "game/script.rpy:42" }
    private val extraArgs = RawCommandLineEditor()
    private val packages = JBTextField().apply { emptyText.text = "pc, mac, linux (empty: Ren'Py's defaults)" }
    private val destination = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Output Folder"))
    }

    override fun resetEditorFrom(s: RenpyRunConfiguration) {
        command.selectedItem = s.command
        gameBase.text = s.gameBase ?: ""
        warp.text = s.warp ?: ""
        extraArgs.text = s.extraArgs ?: ""
        packages.text = s.packages ?: ""
        destination.text = s.destination ?: ""
    }

    override fun applyEditorTo(s: RenpyRunConfiguration) {
        s.command = command.selectedItem as? RenpyCommand ?: RenpyCommand.RUN
        s.gameBase = gameBase.text
        s.warp = warp.text
        s.extraArgs = extraArgs.text
        s.packages = packages.text
        s.destination = destination.text
    }

    override fun createEditor(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Command:", command)
        .addLabeledComponent("Game folder:", gameBase)
        .addTooltip("The folder that contains game/. Empty: the project's game folder.")
        .addLabeledComponent("Warp to:", warp)
        .addTooltip("Run only: start the game at this statement, e.g. game/script.rpy:42.")
        .addLabeledComponent("Packages:", packages)
        .addTooltip("Distribute only: the packages to build, as named in the game's build settings.")
        .addLabeledComponent("Output folder:", destination)
        .addTooltip("Distribute only. Empty: Ren'Py's default, <name>-<version>-dists next to the game folder.")
        .addLabeledComponent("Extra arguments:", extraArgs)
        .addComponentFillVertically(javax.swing.JPanel(), 0)
        .panel
}

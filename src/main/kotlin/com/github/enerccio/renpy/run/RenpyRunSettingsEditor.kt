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

    override fun resetEditorFrom(s: RenpyRunConfiguration) {
        command.selectedItem = s.command
        gameBase.text = s.gameBase ?: ""
        warp.text = s.warp ?: ""
        extraArgs.text = s.extraArgs ?: ""
    }

    override fun applyEditorTo(s: RenpyRunConfiguration) {
        s.command = command.selectedItem as? RenpyCommand ?: RenpyCommand.RUN
        s.gameBase = gameBase.text
        s.warp = warp.text
        s.extraArgs = extraArgs.text
    }

    override fun createEditor(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Command:", command)
        .addLabeledComponent("Game folder:", gameBase)
        .addTooltip("The folder that contains game/. Empty: the project's game folder.")
        .addLabeledComponent("Warp to:", warp)
        .addTooltip("Run only: start the game at this statement, e.g. game/script.rpy:42.")
        .addLabeledComponent("Extra arguments:", extraArgs)
        .addComponentFillVertically(javax.swing.JPanel(), 0)
        .panel
}

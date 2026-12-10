package com.github.enerccio.renpy.translation

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent

/** What to pass to Ren'Py's `translate` command. */
data class RenpyTranslateOptions(
    val language: String,
    /** `--empty`: new translations are empty rather than a copy of the original. */
    val empty: Boolean = false,
    /** `--strings-only`: only `translate <language> strings:` blocks. */
    val stringsOnly: Boolean = false,
)

/**
 * Generates or updates `game/tl/<language>/` with the SDK's own `translate` command, as the
 * launcher's "Generate Translations" does: `<sdk renpy> <game base> translate <language>`. Ren'Py
 * adds blocks for new dialogue and strings and keeps the translations already there.
 */
object RenpyTranslationGenerator {
    fun commandLine(project: Project, base: VirtualFile, options: RenpyTranslateOptions): GeneralCommandLine? {
        val sdk = RenpyProjectSettings.getInstance(project).sdk ?: return null
        val cmd = GeneralCommandLine(sdk.launcher.toString(), base.path, "translate", options.language)
            .withWorkingDirectory(base.toNioPath())
            .withEnvironment("PYTHONUNBUFFERED", "1")
        if (options.empty) cmd.addParameter("--empty")
        if (options.stringsOnly) cmd.addParameter("--strings-only")
        return cmd
    }

    @JvmOverloads
    fun generate(project: Project, base: VirtualFile, options: RenpyTranslateOptions, onDone: (Boolean) -> Unit = {}) {
        val notifications = NotificationGroupManager.getInstance().getNotificationGroup("Ren'Py")
        val cmd = commandLine(project, base, options)
        if (cmd == null) {
            notifications.createNotification("No Ren'Py SDK is selected for this project", NotificationType.ERROR).notify(project)
            return
        }
        object : Task.Backgroundable(project, "Generating ${options.language} translations", true) {
            var ok = false
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val output = CapturingProcessHandler(cmd).runProcessWithProgressIndicator(indicator, 10 * 60 * 1000)
                ok = output.exitCode == 0 && !output.isTimeout && !output.isCancelled
                // Ren'Py writes the files itself: make the IDE see them.
                base.findChild("game")?.let { VfsUtil.markDirtyAndRefresh(false, true, true, it) }
                val tl = "game/tl/${options.language}"
                if (ok) {
                    notifications.createNotification("Translations for ${options.language} are up to date in $tl", NotificationType.INFORMATION).notify(project)
                } else {
                    val text = (output.stderr.ifBlank { output.stdout }).lines().takeLast(15).joinToString("\n")
                    notifications.createNotification("Generating ${options.language} translations failed", text, NotificationType.ERROR).notify(project)
                }
            }

            override fun onFinished() = onDone(ok)
        }.queue()
    }
}

/** Tools | Ren'Py: Generate Translations... */
class RenpyGenerateTranslationsAction :
    DumbAwareAction("Generate Ren'Py Translations...", "Create or update game/tl/<language> with the SDK's translate command", RenpyIcons.RENPY) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && gameBase(project, e.getData(CommonDataKeys.VIRTUAL_FILE)) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val base = gameBase(project, e.getData(CommonDataKeys.VIRTUAL_FILE)) ?: return
        val dialog = Dialog(project)
        if (!dialog.showAndGet()) return
        RenpyTranslationGenerator.generate(project, base, dialog.options())
    }

    private fun gameBase(project: Project, file: VirtualFile?): VirtualFile? =
        file?.takeIf { it.fileType == RenpyFileType }?.let { RenpyProjectUtil.gameBaseFor(it) } ?: RenpyProjectUtil.gameBase(project)

    private class Dialog(project: Project) : DialogWrapper(project) {
        private val language = ComboBox(RenpyTranslations.languages(project).toTypedArray()).apply { isEditable = true }
        private val empty = JBCheckBox("Leave new translations empty")
        private val stringsOnly = JBCheckBox("Only strings (menus, interface)")

        init {
            title = "Generate Ren'Py Translations"
            init()
        }

        override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
            .addLabeledComponent("Language:", language)
            .addComponent(empty)
            .addComponent(stringsOnly)
            .panel

        override fun getPreferredFocusedComponent(): JComponent = language

        override fun doValidate() =
            if (Regex("^[A-Za-z_][A-Za-z_0-9]*$").matches(languageText())) null
            else com.intellij.openapi.ui.ValidationInfo("A language is a name such as french or schinese", language)

        private fun languageText() = (language.editor.item?.toString() ?: language.selectedItem?.toString()).orEmpty().trim()

        fun options() = RenpyTranslateOptions(languageText(), empty.isSelected, stringsOnly.isSelected)
    }
}

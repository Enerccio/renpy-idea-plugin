package com.github.enerccio.renpy.run

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement

/** "Run 'game'" from the context menu of any file or folder inside a Ren'Py game. */
class RenpyRunConfigurationProducer : LazyRunConfigurationProducer<RenpyRunConfiguration>() {
    override fun getConfigurationFactory(): ConfigurationFactory = RenpyRunConfigurationType.getInstance().factory

    override fun setupConfigurationFromContext(
        configuration: RenpyRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val base = baseFor(context) ?: return false
        configuration.command = RenpyCommand.RUN
        configuration.gameBase = relativeToProject(context, base)
        configuration.warp = null
        configuration.name = configuration.suggestedName() ?: base.name
        return true
    }

    override fun isConfigurationFromContext(configuration: RenpyRunConfiguration, context: ConfigurationContext): Boolean {
        val base = baseFor(context) ?: return false
        return configuration.command == RenpyCommand.RUN && configuration.warp == null &&
            configuration.resolveGameBase()?.normalize() == base.toNioPath().normalize()
    }

    private fun baseFor(context: ConfigurationContext): VirtualFile? {
        val file = context.location?.virtualFile ?: return null
        return RenpyProjectUtil.gameBaseFor(file)
    }

    private fun relativeToProject(context: ConfigurationContext, base: VirtualFile): String {
        val root = context.project.guessProjectDir() ?: return base.path
        return VfsUtilCore.getRelativePath(base, root, '/') ?: base.path
    }
}

/** Editor action: run the game and warp to the statement at the caret (`--warp game/x.rpy:N`). */
class RenpyWarpHereAction : DumbAwareAction("Warp Here", "Run the game and start it at this statement", RenpyIcons.RENPY) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && e.getData(CommonDataKeys.EDITOR) != null &&
            file != null && file.fileType == RenpyFileType && RenpyProjectUtil.gameBaseFor(file) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val base = RenpyProjectUtil.gameBaseFor(file) ?: return
        val spec = (VfsUtilCore.getRelativePath(file, base, '/') ?: return) + ":" + (editor.caretModel.logicalPosition.line + 1)

        val runManager = RunManager.getInstance(project)
        val settings = runManager.createConfiguration("Warp to $spec", RenpyRunConfigurationType.getInstance().factory)
        val configuration = settings.configuration as RenpyRunConfiguration
        configuration.command = RenpyCommand.RUN
        configuration.gameBase = project.guessProjectDir()?.let { VfsUtilCore.getRelativePath(base, it, '/') } ?: base.path
        configuration.warp = spec
        runManager.setTemporaryConfiguration(settings)
        runManager.selectedConfiguration = settings
        ProgramRunnerUtil.executeConfiguration(settings, DefaultRunExecutor.getRunExecutorInstance())
    }
}

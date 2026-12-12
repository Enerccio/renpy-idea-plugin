package com.github.enerccio.renpy.newproject

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.github.enerccio.renpy.run.RenpyCommand
import com.github.enerccio.renpy.run.RenpyRunConfiguration
import com.github.enerccio.renpy.run.RenpyRunConfigurationType
import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.intellij.execution.RunManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.github.enerccio.renpy.project.RenpyProjectConfigured
import com.intellij.openapi.application.EDT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The part of creating a game that needs the opened project: the bundled Python as interpreter,
 * a Run configuration, and `script.rpy` in the editor. It waits for the project files to load
 * (earlier model changes are overwritten by that), and runs once: whoever comes first, the
 * generator or the startup activity, finds [RenpyProjectSettings.pendingNewProjectSetup] set.
 */
object RenpyNewProjectSetup {
    fun scheduleWhenLoaded(project: Project) {
        RenpyProjectConfigured.getInstance(project).whenConfigured("finish the new Ren'Py game") {
            withContext(Dispatchers.EDT) { finish(project) }
        }
    }

    /** On the EDT. */
    fun finish(project: Project) {
        val settings = RenpyProjectSettings.getInstance(project)
        if (!settings.pendingNewProjectSetup) return
        settings.pendingNewProjectSetup = false
        val sdk = settings.sdk ?: return
        if (settings.useSdkPython) {
            try {
                RenpyPythonSdkBridge.applyToProject(project, sdk)
            } catch (e: Exception) {
                logger<RenpyNewProjectSetup>().warn("Could not set up the bundled Python", e)
            }
        }
        val runManager = RunManager.getInstance(project)
        if (runManager.getConfigurationSettingsList(RenpyRunConfigurationType.getInstance()).isEmpty()) {
            val run = runManager.createConfiguration("Run game", RenpyRunConfigurationType.getInstance().factory)
            (run.configuration as RenpyRunConfiguration).command = RenpyCommand.RUN
            runManager.addConfiguration(run)
            runManager.selectedConfiguration = run
        }
        RenpyProjectUtil.gameBase(project)?.findFileByRelativePath("game/script.rpy")?.let {
            FileEditorManager.getInstance(project).openFile(it, true)
        }
    }
}

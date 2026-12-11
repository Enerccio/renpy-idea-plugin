package com.github.enerccio.renpy.project

import com.github.enerccio.renpy.newproject.RenpyNewProjectSetup
import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.github.enerccio.renpy.settings.RenpyConfigurable
import com.github.enerccio.renpy.settings.RenpySdkActions
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.workspaceModel.ide.JpsProjectLoadingManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext

/** On open: exclude Ren'Py's generated folders and offer to bind the project to an SDK. */
class RenpyStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        // Changes to the project model made before the project files are loaded (the model can
        // start from a cache) are replaced when they load, so wait for that first.
        suspendCancellableCoroutine { cont ->
            JpsProjectLoadingManager.getInstance(project).jpsProjectLoaded { cont.resume(Unit) }
        }
        val base = readAction { RenpyProjectUtil.gameBase(project) } ?: return
        withContext(Dispatchers.EDT) { excludeGeneratedFolders(project, base) }
        com.github.enerccio.renpy.inspection.RenpyLintService.getInstance(project).request()

        val settings = RenpyProjectSettings.getInstance(project)
        if (settings.pendingNewProjectSetup) withContext(Dispatchers.EDT) { RenpyNewProjectSetup.finish(project) }
        if (settings.sdk != null) return
        withContext(Dispatchers.EDT) { offerSdk(project) }
    }

    private fun excludeGeneratedFolders(project: Project, base: VirtualFile) {
        val module = ModuleUtilCore.findModuleForFile(base, project) ?: return
        ModuleRootModificationUtil.updateModel(module) { model ->
            for (entry in model.contentEntries) {
                val root = entry.file ?: continue
                if (!VfsUtilCore.isAncestor(root, base, false)) continue
                val existing = entry.excludeFolderUrls.toSet()
                for (rel in RenpyProjectUtil.EXCLUDED_DIRS) {
                    val url = base.url + "/" + rel
                    if (url !in existing) entry.addExcludeFolder(url)
                }
            }
        }
    }

    private fun offerSdk(project: Project) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(RenpySdkActions.NOTIFICATION_GROUP)
        val newest = RenpySdkRegistry.getInstance().newest()
        val notification = group.createNotification(
            "Ren'Py project",
            if (newest != null) "No Ren'Py SDK is selected for this project." else "No Ren'Py SDK is installed yet.",
            NotificationType.INFORMATION,
        )
        if (newest != null) {
            notification.addAction(NotificationAction.createSimpleExpiring("Use ${newest.name}") {
                val settings = RenpyProjectSettings.getInstance(project)
                settings.sdkName = newest.name
                if (settings.useSdkPython) runCatching { RenpyPythonSdkBridge.applyToProject(project, newest) }
            })
        } else {
            notification.addAction(NotificationAction.createSimpleExpiring("Download Ren'Py…") {
                RenpySdkActions.download(project) { sdk ->
                    val settings = RenpyProjectSettings.getInstance(project)
                    settings.sdkName = sdk.name
                    if (settings.useSdkPython) runCatching { RenpyPythonSdkBridge.applyToProject(project, sdk) }
                }
            })
        }
        notification.addAction(NotificationAction.createSimpleExpiring("Settings…") {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, RenpyConfigurable::class.java)
        })
        notification.notify(project)
    }
}

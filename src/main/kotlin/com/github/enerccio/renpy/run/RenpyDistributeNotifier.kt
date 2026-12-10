package com.github.enerccio.renpy.run

import com.github.enerccio.renpy.settings.RenpySdkActions
import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** After a Distribute run, says where the packages went, with a link to the folder. */
class RenpyDistributeNotifier(
    private val configuration: RenpyRunConfiguration,
    private val base: Path,
    private val started: Long,
) : ProcessAdapter() {
    override fun processTerminated(event: ProcessEvent) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(RenpySdkActions.NOTIFICATION_GROUP)
        if (event.exitCode != 0) {
            group.createNotification("Ren'Py Distribute failed", "Exit code ${event.exitCode}; see the run console.", NotificationType.ERROR)
                .notify(configuration.project)
            return
        }
        val output = outputFolder()
        val notification = group.createNotification(
            "Ren'Py Distribute finished",
            output?.let { "Packages are in $it" } ?: "The packages were built.",
            NotificationType.INFORMATION,
        )
        if (output != null) {
            notification.addAction(NotificationAction.createSimpleExpiring(RevealFileAction.getActionName()) {
                RevealFileAction.openDirectory(output)
            })
        }
        notification.notify(configuration.project)
    }

    /** The configured folder, else the `*-dists` folder next to the game that this run wrote to. */
    fun outputFolder(): Path? {
        configuration.destination?.let { d ->
            val p = Path.of(d)
            return if (p.isAbsolute) p else base.resolve(p)
        }
        val parent = base.parent ?: return null
        return Files.list(parent).use { s ->
            s.filter { it.isDirectory() && it.name.endsWith("-dists") && Files.getLastModifiedTime(it).toMillis() >= started - 1000 }
                .toList().maxByOrNull { Files.getLastModifiedTime(it).toMillis() }
        }
    }
}

package com.github.enerccio.renpy.settings

import com.github.enerccio.renpy.sdk.RenpyPythonSdkBridge
import com.github.enerccio.renpy.sdk.RenpyReleases
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkDetector
import com.github.enerccio.renpy.sdk.RenpySdkLayout
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.github.enerccio.renpy.sdk.RenpyVersion
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.toNullableProperty
import java.nio.file.Path
import javax.swing.JComponent

/** UI flows for adding, downloading and removing SDKs. Callbacks run on the EDT. */
object RenpySdkActions {
    const val NOTIFICATION_GROUP = "Ren'Py"

    fun addLocal(project: Project?, onAdded: (RenpySdk) -> Unit) {
        val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
            .withTitle("Select Ren'Py SDK Folder")
            .withDescription("The folder that contains renpy.py, renpy.sh and lib/")
        val dir = FileChooser.chooseFile(descriptor, project, null) ?: return
        val home = dir.toNioPath()
        if (!RenpySdkLayout.isSdkHome(home)) {
            Messages.showErrorDialog(project, "$home does not contain renpy.py and renpy/.", "Not a Ren'Py SDK")
            return
        }
        onAdded(RenpySdkRegistry.getInstance().add(home, managed = false))
    }

    fun detect(project: Project?, onAdded: (List<RenpySdk>) -> Unit) {
        object : Task.Modal(project, "Looking for Ren'Py SDKs", true) {
            var found: List<Path> = emptyList()
            override fun run(indicator: ProgressIndicator) {
                found = RenpySdkDetector.detect()
            }

            override fun onSuccess() {
                val registry = RenpySdkRegistry.getInstance()
                val added = found.filter { registry.findByHome(it) == null }.map { registry.add(it, managed = false) }
                if (added.isEmpty()) {
                    Messages.showInfoMessage(project, "No new Ren'Py SDKs found.", "Detect SDKs")
                }
                onAdded(added)
            }
        }.queue()
    }

    fun download(project: Project?, onInstalled: (RenpySdk) -> Unit) {
        object : Task.Modal(project, "Fetching Ren'Py versions", true) {
            var versions: List<RenpyVersion> = emptyList()
            override fun run(indicator: ProgressIndicator) {
                versions = RenpyReleases.fetchVersions(indicator)
            }

            override fun onSuccess() {
                if (versions.isEmpty()) {
                    Messages.showErrorDialog(project, "No versions found at ${RenpyReleases.BASE_URL}.", "Download Ren'Py SDK")
                    return
                }
                val dialog = DownloadDialog(project, versions)
                if (dialog.showAndGet()) startInstall(project, dialog.version, Path.of(dialog.target), onInstalled)
            }

            override fun onThrowable(error: Throwable) {
                Messages.showErrorDialog(project, "Could not read ${RenpyReleases.BASE_URL}: ${error.message}", "Download Ren'Py SDK")
            }
        }.queue()
    }

    private fun startInstall(project: Project?, version: RenpyVersion, root: Path, onInstalled: (RenpySdk) -> Unit) {
        RenpySdkRegistry.getInstance().installRoot = root
        object : Task.Backgroundable(project, "Installing Ren'Py $version", true) {
            var home: Path? = null
            override fun run(indicator: ProgressIndicator) {
                home = RenpyReleases.install(version, root, indicator)
            }

            override fun onSuccess() {
                val sdk = RenpySdkRegistry.getInstance().add(home!!, managed = true)
                NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
                    .createNotification("${sdk.name} installed", sdk.homePath, NotificationType.INFORMATION)
                    .notify(project)
                onInstalled(sdk)
            }

            override fun onThrowable(error: Throwable) {
                NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
                    .createNotification("Ren'Py $version was not installed", error.message ?: error.toString(), NotificationType.ERROR)
                    .notify(project)
            }
        }.queue()
    }

    /** Unregisters [sdk]; for downloaded SDKs, offers to delete the files too. */
    fun remove(project: Project?, sdk: RenpySdk): Boolean {
        val deleteFiles = if (sdk.managed) {
            when (Messages.showYesNoCancelDialog(
                project,
                "Also delete the SDK files in ${sdk.homePath}?",
                "Remove ${sdk.name}",
                "Remove and Delete Files", "Remove from List Only", "Cancel", Messages.getQuestionIcon(),
            )) {
                Messages.YES -> true
                Messages.NO -> false
                else -> return false
            }
        } else false
        RenpyPythonSdkBridge.remove(sdk)
        RenpySdkRegistry.getInstance().remove(sdk.name)
        if (deleteFiles) {
            object : Task.Backgroundable(project, "Deleting ${sdk.name}", false) {
                override fun run(indicator: ProgressIndicator) {
                    sdk.home.toFile().deleteRecursively()
                }
            }.queue()
        }
        return true
    }

    private class DownloadDialog(project: Project?, private val versions: List<RenpyVersion>) : DialogWrapper(project) {
        var version: RenpyVersion = versions.first()
        var target: String = RenpySdkRegistry.getInstance().installRoot.toString()
        private lateinit var dialogPanel: DialogPanel

        init {
            title = "Download Ren'Py SDK"
            init()
        }

        override fun createCenterPanel(): JComponent {
            dialogPanel = panel {
                row("Version:") {
                    comboBox(versions).bindItem(::version.toNullableProperty())
                        .comment("Newest first. Downloads ${RenpyReleases.archiveName(versions.first()).replace(versions.first().text, "<version>")} from renpy.org and checks its SHA-256.")
                }
                row("Install into:") {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Install Folder"),
                    ).bindText(::target).align(AlignX.FILL)
                }
            }
            return dialogPanel
        }

        override fun doOKAction() {
            dialogPanel.apply()
            super.doOKAction()
        }
    }
}

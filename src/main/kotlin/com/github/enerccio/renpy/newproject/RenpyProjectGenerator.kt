package com.github.enerccio.renpy.newproject

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.sdk.RenpySdk
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.facet.ui.ValidationResult
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.DirectoryProjectGeneratorBase
import com.intellij.platform.ProjectGeneratorPeer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Icon

/** What the New Project page collects. */
data class RenpyNewProjectSettings(
    val sdk: RenpySdk?,
    val width: Int = 1920,
    val height: Int = 1080,
    val accent: String = "#0099cc",
    val light: Boolean = false,
)

/**
 * "Ren'Py game" in File | New Project. The game is made by the SDK's own launcher command
 * `generate_gui <dir> --start`, the code behind the launcher's "Create New Project", so it matches
 * that SDK version exactly. The game is named after the project folder, as in the launcher.
 */
class RenpyProjectGenerator : DirectoryProjectGeneratorBase<RenpyNewProjectSettings>() {
    override fun getName(): String = "Ren'Py game"
    override fun getDescription(): String = "A new Ren'Py visual novel, made from the selected SDK's template."
    override fun getLogo(): Icon = RenpyIcons.RENPY
    override fun createPeer(): ProjectGeneratorPeer<RenpyNewProjectSettings> = RenpyProjectGeneratorPeer()

    override fun validate(baseDirPath: String): ValidationResult {
        val dir = Path.of(baseDirPath)
        if (Files.isDirectory(dir.resolve("game"))) return ValidationResult("This folder already holds a Ren'Py game.")
        return ValidationResult.OK
    }

    override fun generateProject(project: Project, baseDir: VirtualFile, settings: RenpyNewProjectSettings, module: Module) {
        val sdk = settings.sdk ?: return
        val target = Path.of(baseDir.path)
        val work = {
            ProgressManager.getInstance().progressIndicator?.text = "Creating the game with ${sdk.name}…"
            generate(sdk, target, settings)
        }
        try {
            if (ApplicationManager.getApplication().isDispatchThread) {
                ProgressManager.getInstance().runProcessWithProgressSynchronously<Unit, IOException>(work, "Creating Ren'Py Game", false, project)
            } else {
                work()
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: IOException) {
            ApplicationManager.getApplication().invokeLater {
                Messages.showErrorDialog(project, e.message ?: e.toString(), "Could Not Create the Ren'Py Game")
            }
            return
        }
        baseDir.refresh(false, true)
        val projectSettings = RenpyProjectSettings.getInstance(project)
        projectSettings.sdkName = sdk.name
        // Finished by the startup activity once the project files have loaded.
        projectSettings.pendingNewProjectSetup = true
        RenpyNewProjectSetup.scheduleWhenLoaded(project)
    }

    companion object {
        /** Runs `<launcher> <sdk>/launcher generate_gui <target> --start …`. Not on the EDT. */
        @Throws(IOException::class)
        fun generate(sdk: RenpySdk, target: Path, settings: RenpyNewProjectSettings) {
            // generate_gui refuses an existing folder without game/; the IDE has made the folder already.
            Files.createDirectories(target.resolve("game"))
            val cmd = GeneralCommandLine(sdk.launcher.toString())
                .withParameters(
                    sdk.home.resolve("launcher").toString(), "generate_gui", target.toString(), "--start",
                    "--width", settings.width.toString(), "--height", settings.height.toString(),
                    "--accent", settings.accent, "--boring", if (settings.light) "#ffffff" else "#000000",
                    "--template", sdk.home.resolve("gui").toString(),
                )
                .withWorkingDirectory(target)
            if (settings.light) cmd.addParameter("--light")
            val output = CapturingProcessHandler(cmd).runProcess(120_000)
            if (output.isTimeout) throw IOException("The Ren'Py launcher did not finish creating the game in time.")
            if (output.exitCode != 0 || !Files.isRegularFile(target.resolve("game/script.rpy"))) {
                val log = (output.stderr + output.stdout).trim().lines().takeLast(15).joinToString("\n")
                throw IOException("The Ren'Py launcher could not create the game (exit code ${output.exitCode}).\n$log")
            }
        }
    }
}

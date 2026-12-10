package com.github.enerccio.renpy.debug

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.NopProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.DefaultExecutionResult
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent

class RenpyDebugServerConfigurationType : ConfigurationTypeBase(
    ID, "Ren'Py Debug Server",
    "Debug Ren'Py games started outside the IDE: from the Ren'Py launcher, a terminal or a build", RenpyIcons.RENPY,
) {
    init {
        addFactory(object : ConfigurationFactory(this) {
            override fun getId(): String = ID
            override fun createTemplateConfiguration(project: Project): RunConfiguration =
                RenpyDebugServerConfiguration(project, this, "Ren'Py Debug Server")
            override fun getOptionsClass(): Class<out BaseState> = RenpyDebugServerOptions::class.java
        })
    }

    val factory: ConfigurationFactory get() = configurationFactories.single()

    companion object {
        const val ID = "RenpyDebugServer"
        const val DEFAULT_PORT = 5677
        fun getInstance(): RenpyDebugServerConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(RenpyDebugServerConfigurationType::class.java)
    }
}

class RenpyDebugServerOptions : LocatableRunConfigurationOptions() {
    var port by property(RenpyDebugServerConfigurationType.DEFAULT_PORT)
    var startLauncher by property(true)
}

/**
 * Listens for games that load the IDE's debug hook. Debug only. With [startLauncher], it also
 * starts the SDK's Ren'Py launcher with the hook's environment, so every game started from the
 * launcher connects; otherwise its console shows the environment to start a game with.
 */
class RenpyDebugServerConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<RenpyDebugServerOptions>(project, factory, name) {

    public override fun getOptions(): RenpyDebugServerOptions = super.getOptions() as RenpyDebugServerOptions

    var port: Int
        get() = options.port
        set(value) {
            options.port = value
        }

    var startLauncher: Boolean
        get() = options.startLauncher
        set(value) {
            options.startLauncher = value
        }

    override fun checkConfiguration() {
        if (port !in 1..65535) throw RuntimeConfigurationError("The port must be between 1 and 65535")
        if (startLauncher && RenpyProjectSettings.getInstance(project).sdk == null) {
            throw RuntimeConfigurationError("No Ren'Py SDK is selected for this project")
        }
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = Editor()

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState? =
        if (executor.id == DefaultDebugExecutor.EXECUTOR_ID) State(environment) else null

    /** The console, and the launcher process or a stand-in that ends when the session stops. */
    inner class State(private val environment: ExecutionEnvironment) : RunProfileState {
        /** Set by the runner before [execute]. */
        var debugEnvironment: Map<String, String> = emptyMap()

        override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
            val handler = if (startLauncher) startLauncherProcess() else NopProcessHandler()
            val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
            console.attachToProcess(handler)
            return DefaultExecutionResult(console, handler)
        }

        private fun startLauncherProcess(): ProcessHandler {
            val sdk = RenpyProjectSettings.getInstance(project).sdk
                ?: throw ExecutionException("No Ren'Py SDK is selected for this project")
            val cmd = GeneralCommandLine(sdk.launcher.toString(), sdk.home.resolve("launcher").toString())
                .withWorkingDirectory(sdk.home)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
                .withEnvironment(debugEnvironment)
            return KillableColoredProcessHandler(cmd).apply { setShouldKillProcessSoftly(true) }
        }
    }

    private class Editor : SettingsEditor<RenpyDebugServerConfiguration>() {
        private val port = JBTextField()
        private val launcher = JBCheckBox("Start the Ren'Py launcher; games started from it connect")

        override fun resetEditorFrom(s: RenpyDebugServerConfiguration) {
            port.text = s.port.toString()
            launcher.isSelected = s.startLauncher
        }

        override fun applyEditorTo(s: RenpyDebugServerConfiguration) {
            s.port = port.text.trim().toIntOrNull() ?: RenpyDebugServerConfigurationType.DEFAULT_PORT
            s.startLauncher = launcher.isSelected
        }

        override fun createEditor(): JComponent = FormBuilder.createFormBuilder()
            .addLabeledComponent("Port:", port)
            .addComponent(launcher)
            .addTooltip("Otherwise start the game yourself with the environment the debug console shows.")
            .addComponentFillVertically(javax.swing.JPanel(), 0)
            .panel
    }
}

package com.github.enerccio.renpy.run

import com.github.enerccio.renpy.RenpyIcons
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.project.RenpyProjectUtil
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import java.nio.file.Files
import java.nio.file.Path

class RenpyRunConfigurationType : ConfigurationTypeBase(
    ID, "Ren'Py", "Run, lint or compile a Ren'Py game with the project's Ren'Py SDK", RenpyIcons.RENPY,
) {
    init {
        addFactory(RenpyConfigurationFactory(this))
    }

    val factory: ConfigurationFactory get() = configurationFactories.single()

    companion object {
        const val ID = "RenpyRunConfiguration"
        fun getInstance(): RenpyRunConfigurationType = ConfigurationTypeUtil.findConfigurationType(RenpyRunConfigurationType::class.java)
    }
}

class RenpyConfigurationFactory(type: RenpyRunConfigurationType) : ConfigurationFactory(type) {
    override fun getId(): String = RenpyRunConfigurationType.ID
    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        RenpyRunConfiguration(project, this, "Ren'Py")
    override fun getOptionsClass(): Class<out BaseState> = RenpyRunConfigurationOptions::class.java
}

/** The Ren'Py command-line commands the run configuration offers. */
enum class RenpyCommand(val arg: String, val title: String) {
    RUN("run", "Run"),
    LINT("lint", "Lint"),
    COMPILE("compile", "Compile"),

    /** The launcher's `distribute`: builds the game's packages (zip, dmg, ...). */
    DISTRIBUTE("distribute", "Distribute"),
    ;

    override fun toString(): String = title

    companion object {
        fun of(arg: String?): RenpyCommand = entries.firstOrNull { it.arg == arg } ?: RUN
    }
}

class RenpyRunConfigurationOptions : LocatableRunConfigurationOptions() {
    var command by string(RenpyCommand.RUN.arg)

    /** The game base (folder containing `game/`); empty = the project's game folder. */
    var gameBase by string()

    /** `game/script.rpy:42`; only used with the run command. */
    var warp by string()
    var extraArgs by string()

    /** Distribute only: comma-separated package names (pc, mac, linux, market, ...); empty = Ren'Py's defaults. */
    var packages by string()

    /** Distribute only: output folder; empty = Ren'Py's default (`<name>-dists` next to the game). */
    var destination by string()
}

class RenpyRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<RenpyRunConfigurationOptions>(project, factory, name) {

    public override fun getOptions(): RenpyRunConfigurationOptions = super.getOptions() as RenpyRunConfigurationOptions

    var command: RenpyCommand
        get() = RenpyCommand.of(options.command)
        set(value) {
            options.command = value.arg
        }

    var gameBase: String?
        get() = options.gameBase
        set(value) {
            options.gameBase = value?.takeIf { it.isNotBlank() }
        }

    var warp: String?
        get() = options.warp
        set(value) {
            options.warp = value?.takeIf { it.isNotBlank() }
        }

    var extraArgs: String?
        get() = options.extraArgs
        set(value) {
            options.extraArgs = value?.takeIf { it.isNotBlank() }
        }

    var packages: String?
        get() = options.packages
        set(value) {
            options.packages = value?.takeIf { it.isNotBlank() }
        }

    var destination: String?
        get() = options.destination
        set(value) {
            options.destination = value?.takeIf { it.isNotBlank() }
        }

    /** [packages] as a list. */
    val packageList: List<String> get() = packages.orEmpty().split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }

    /** The game base this configuration runs: its own setting, else the project's. */
    fun resolveGameBase(): Path? {
        gameBase?.let { configured ->
            val p = Path.of(configured)
            return if (p.isAbsolute) p else project.guessProjectDir()?.toNioPath()?.resolve(p)
        }
        return RenpyProjectUtil.gameBase(project)?.toNioPath()
    }

    override fun checkConfiguration() {
        val sdk = RenpyProjectSettings.getInstance(project).sdk
            ?: throw RuntimeConfigurationError("No Ren'Py SDK is selected for this project (Settings | Languages & Frameworks | Ren'Py)")
        if (!sdk.isValid) throw RuntimeConfigurationError("${sdk.name} is missing or broken: ${sdk.launcher} not found")
        val base = resolveGameBase() ?: throw RuntimeConfigurationError("No game folder: set one, or open a project that contains game/")
        if (!Files.isDirectory(base.resolve("game"))) throw RuntimeConfigurationError("$base has no game/ folder")
        val w = warp
        if (w != null) {
            if (command != RenpyCommand.RUN) throw RuntimeConfigurationError("Warp only works with the Run command")
            if (!Regex(""".+:\d+""").matches(w)) throw RuntimeConfigurationError("Warp must look like game/script.rpy:42")
        }
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = RenpyRunSettingsEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        RenpyRunState(this, environment)

    override fun suggestedName(): String? {
        val base = resolveGameBase()?.fileName?.toString() ?: return null
        return when {
            warp != null -> "Warp to $warp"
            command == RenpyCommand.RUN -> base
            else -> "${command.title} $base"
        }
    }
}

package com.github.enerccio.renpy.project

import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/** Per-project choice of SDK (by name, so the project stays portable) and game base directory. */
@Service(Service.Level.PROJECT)
@State(name = "RenpyProject", storages = [Storage("renpy.xml")])
class RenpyProjectSettings : PersistentStateComponent<RenpyProjectSettings.SettingsState> {

    class SettingsState {
        var sdkName: String? = null

        /** Game base (the folder that contains `game/`), relative to the project dir; null = auto-detect. */
        var gameBase: String? = null
        var useSdkPython: Boolean = true

        /** Run Ren'Py's lint after scripts are saved and show what it reports in the editor. */
        var lintAfterSave: Boolean = true

        /** Set by the New Project wizard; the startup activity finishes the setup and clears it. */
        var pendingNewProjectSetup: Boolean = false
    }

    private var state = SettingsState()

    override fun getState(): SettingsState = state
    override fun loadState(state: SettingsState) {
        this.state = state
    }

    var sdkName: String?
        get() = state.sdkName
        set(value) {
            state.sdkName = value
        }

    var gameBase: String?
        get() = state.gameBase
        set(value) {
            state.gameBase = value?.takeIf { it.isNotBlank() }
        }

    var useSdkPython: Boolean
        get() = state.useSdkPython
        set(value) {
            state.useSdkPython = value
        }

    var lintAfterSave: Boolean
        get() = state.lintAfterSave
        set(value) {
            state.lintAfterSave = value
        }

    var pendingNewProjectSetup: Boolean
        get() = state.pendingNewProjectSetup
        set(value) {
            state.pendingNewProjectSetup = value
        }

    val sdk: RenpySdk? get() = RenpySdkRegistry.getInstance().find(sdkName)

    companion object {
        fun getInstance(project: Project): RenpyProjectSettings = project.service()
    }
}

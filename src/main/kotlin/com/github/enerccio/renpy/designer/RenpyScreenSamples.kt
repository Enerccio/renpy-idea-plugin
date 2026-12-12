package com.github.enerccio.renpy.designer

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project

/**
 * The arguments the user gave a screen in the designer (Python keyword arguments, as `show screen`
 * takes), kept per project and screen. Parameters left out get samples from the preview process.
 */
object RenpyScreenSamples {
    private fun key(screen: String) = "renpy.designer.args.$screen"

    fun get(project: Project, screen: String): String = PropertiesComponent.getInstance(project).getValue(key(screen), "")

    fun set(project: Project, screen: String, args: String) {
        val props = PropertiesComponent.getInstance(project)
        if (args.isBlank()) props.unsetValue(key(screen)) else props.setValue(key(screen), args.trim())
    }

    /** The device the designer previews for, per project. */
    fun device(project: Project): RenpyScreenPreview.Device =
        PropertiesComponent.getInstance(project).getValue("renpy.designer.device")
            ?.let { name -> RenpyScreenPreview.Device.entries.firstOrNull { it.name == name } } ?: RenpyScreenPreview.Device.DESKTOP

    fun setDevice(project: Project, device: RenpyScreenPreview.Device) =
        PropertiesComponent.getInstance(project).setValue("renpy.designer.device", device.name, RenpyScreenPreview.Device.DESKTOP.name)

    /** The language the designer previews in (null: the game's own), per project. */
    fun language(project: Project): String? = PropertiesComponent.getInstance(project).getValue("renpy.designer.language")

    fun setLanguage(project: Project, language: String?) =
        PropertiesComponent.getInstance(project).setValue("renpy.designer.language", language)
}

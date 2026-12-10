package com.github.enerccio.renpy.newproject

import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.github.enerccio.renpy.settings.RenpySdkActions
import com.intellij.ide.util.projectWizard.SettingsStep
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.platform.ProjectGeneratorPeer
import com.intellij.ui.ColorUtil
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.ColorIcon
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

/** Settings for a new game: the SDK, the resolution and the GUI colours, as the launcher offers them. */
class RenpyProjectGeneratorPeer : ProjectGeneratorPeer<RenpyNewProjectSettings> {
    private class Theme(val accent: String, val light: Boolean)

    private val sdkModel = DefaultComboBoxModel<RenpySdk>()
    private val sdkCombo = ComboBox(sdkModel).apply {
        renderer = SimpleListCellRenderer.create("No Ren'Py SDK installed") { "${it.name}  (${it.homePath})" }
    }
    private val sizeCombo = ComboBox(SIZES.toTypedArray()).apply {
        selectedItem = SIZES[1]
        renderer = SimpleListCellRenderer.create("") { "${it.first} × ${it.second}" }
    }
    private val themeCombo = ComboBox(THEMES.toTypedArray()).apply {
        renderer = SimpleListCellRenderer.create { label, value, _ ->
            label.text = (if (value.light) "Light, " else "Dark, ") + value.accent
            label.icon = ColorIcon(12, ColorUtil.fromHex(value.accent))
        }
    }
    private val listeners = mutableListOf<ProjectGeneratorPeer.SettingsListener>()

    private val panel: JComponent by lazy {
        reloadSdks()
        panel {
            row("Ren'Py SDK:") {
                cell(sdkCombo)
                button("Download…") {
                    RenpySdkActions.download(null) { sdk -> reloadSdks(sdk) }
                }
            }
            row("Resolution:") { cell(sizeCombo).comment("The size the game's assets are drawn for; 1920 × 1080 is the launcher's default.") }
            row("GUI colours:") { cell(themeCombo) }
        }.also {
            sdkCombo.addActionListener { listeners.forEach { l -> l.stateChanged(validate() == null) } }
        }
    }

    private fun reloadSdks(select: RenpySdk? = null) {
        val sdks = RenpySdkRegistry.getInstance().sdks().filter { it.isValid }
        sdkModel.removeAllElements()
        sdks.forEach { sdkModel.addElement(it) }
        sdkModel.selectedItem = select?.let { s -> sdks.firstOrNull { it.name == s.name } } ?: RenpySdkRegistry.getInstance().newest()
        listeners.forEach { it.stateChanged(validate() == null) }
    }

    override fun getComponent(): JComponent = panel

    override fun buildUI(settingsStep: SettingsStep) {
        settingsStep.addSettingsComponent(panel)
    }

    override fun getSettings(): RenpyNewProjectSettings {
        @Suppress("UNCHECKED_CAST")
        val size = sizeCombo.selectedItem as Pair<Int, Int>
        val theme = themeCombo.selectedItem as Theme
        return RenpyNewProjectSettings(sdkCombo.selectedItem as RenpySdk?, size.first, size.second, theme.accent, theme.light)
    }

    override fun validate(): ValidationInfo? =
        if (sdkCombo.selectedItem == null) ValidationInfo("Choose a Ren'Py SDK, or download one.", sdkCombo) else null

    override fun isBackgroundJobRunning(): Boolean = false

    override fun addSettingsListener(listener: ProjectGeneratorPeer.SettingsListener) {
        listeners += listener
    }

    private companion object {
        val SIZES = listOf(1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160)

        // The launcher's own colour choices (launcher/game/gui7.rpy): accents on black, then on white.
        val THEMES = listOf("#0099cc", "#99ccff", "#66cc00", "#cccc00", "#cc6600").map { Theme(it, false) } +
            listOf("#003366", "#0099ff", "#336600", "#000000", "#cc6600").map { Theme(it, true) }
    }
}

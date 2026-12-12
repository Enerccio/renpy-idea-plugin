package com.github.enerccio.renpy.designer

import com.intellij.ui.components.JBList
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DropMode
import javax.swing.JComponent
import javax.swing.ListSelectionModel
import javax.swing.TransferHandler

/** The widgets the designer can add: what each is called and the statement it writes. */
object RenpyScreenPalette {
    data class Widget(val name: String, val snippet: List<String>) {
        override fun toString() = name
    }

    /** What a drag from the palette carries: this prefix and the widget's name. */
    const val PREFIX = "renpy-screen-widget:"

    val WIDGETS = listOf(
        Widget("Text", listOf("text \"Text\"")),
        Widget("Text button", listOf("textbutton \"Button\" action NullAction()")),
        Widget("Image", listOf("add Solid(\"#808080\") xysize (100, 100)")),
        Widget("Input", listOf("input default \"Name\" length 20")),
        Widget("Bar", listOf("bar value StaticValue(0.5, 1.0) xsize 300")),
        Widget("Space", listOf("null width 50 height 50")),
        Widget("Frame", listOf("frame:", "    text \"Frame\"")),
        Widget("Vertical box", listOf("vbox:", "    spacing 10", "    text \"Item 1\"", "    text \"Item 2\"")),
        Widget("Horizontal box", listOf("hbox:", "    spacing 10", "    text \"Item 1\"", "    text \"Item 2\"")),
        Widget("Fixed", listOf("fixed:", "    xysize (200, 200)")),
        Widget("Viewport", listOf("viewport:", "    xysize (300, 200)", "    draggable True", "    mousewheel True", "    text \"Content\"")),
    )

    fun named(name: String): Widget? = WIDGETS.firstOrNull { it.name == name }

    /** The palette: drag a widget into the preview, or double-click it to add it to the selected statement. */
    fun component(onActivate: (Widget) -> Unit): JBList<Widget> = JBList(WIDGETS).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        dragEnabled = true
        dropMode = DropMode.ON
        toolTipText = "Drag into the preview, or double-click to add to the selected statement"
        transferHandler = object : TransferHandler() {
            override fun getSourceActions(c: JComponent) = COPY
            override fun createTransferable(c: JComponent): Transferable? = selectedValue?.let { StringSelection(PREFIX + it.name) }
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) selectedValue?.let(onActivate)
            }
        })
    }

    /** The widget a drop carries, if it came from the palette. */
    fun widgetOf(t: Transferable): Widget? {
        if (!t.isDataFlavorSupported(DataFlavor.stringFlavor)) return null
        val text = t.getTransferData(DataFlavor.stringFlavor) as? String ?: return null
        return text.takeIf { it.startsWith(PREFIX) }?.let { named(it.removePrefix(PREFIX)) }
    }
}

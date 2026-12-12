package com.github.enerccio.renpy.designer

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What dragging a widget in the designer changes in its statement: the position or size
 * properties it already has, when their values are plain numbers, else an offset or a size added.
 * Lengths are in the screen's virtual pixels; a float (`0.5`) is a fraction of the parent, as in
 * Ren'Py.
 */
object RenpyScreenLayout {
    sealed interface Change
    /** Property [name] (value [old], on [line]) becomes [value]. */
    data class Set(val name: String, val old: String, val value: String, val line: Int) : Change
    /** Properties to add to the statement. */
    data class Add(val properties: List<Pair<String, String>>) : Change

    /** A box: where the widget is and how big, or its parent's area. */
    data class Area(val width: Double, val height: Double)

    /**
     * Moving the widget by [dx], [dy]. [stacked] names the axes its container lays out by itself
     * (`y` in a vbox, `x` in an hbox, `xy` in a grid): along those only an offset moves it.
     */
    fun move(
        properties: List<RenpyScreenPreview.Property>, dx: Double, dy: Double,
        widget: Area, parent: Area, stacked: String = "",
    ): List<Change> {
        val work = Work(properties)
        for (axis in listOf(Axis.X, Axis.Y)) {
            val d = if (axis == Axis.X) dx else dy
            if (abs(d) < 0.5) continue
            val parentSize = axis.of(parent)
            val free = parentSize - axis.of(widget)
            val placed = axis.letter in stacked
            val done = !placed && (
                work.shift(axis.p("pos"), "pos", axis) { number -> number.plus(d, parentSize) } ||
                    work.shift(axis.p("align"), "align", axis) { number ->
                        if (free < 1) null else Number.ofFloat((number.value + d / free).coerceIn(0.0, 1.0))
                    } ||
                    work.shift(axis.p("center"), null, axis) { number -> number.plus(d, parentSize) }
                ) ||
                work.shift(axis.p("offset"), "offset", axis) { number -> if (number.float) null else number.plus(d, parentSize) }
            if (!done) work.add(axis.p("offset"), d.roundToInt().toString())
        }
        return work.changes()
    }

    /** Resizing the widget by [dw], [dh] (its bottom right corner dragged). */
    fun resize(properties: List<RenpyScreenPreview.Property>, dw: Double, dh: Double, widget: Area, parent: Area): List<Change> {
        val work = Work(properties)
        for (axis in listOf(Axis.X, Axis.Y)) {
            val d = if (axis == Axis.X) dw else dh
            if (abs(d) < 0.5) continue
            val target = (axis.of(widget) + d).coerceAtLeast(1.0)
            val parentSize = axis.of(parent)
            fun sized(number: Number): Number? =
                if (number.float) (if (parentSize < 1) null else Number.ofFloat(target / parentSize)) else Number.ofInt(target)
            val done = work.shift(axis.p("size"), "xysize", axis, ::sized) ||
                work.shift(if (axis == Axis.X) "width" else "height", null, axis, ::sized) ||
                work.shift(axis.p("maximum"), "maximum", axis, ::sized)
            if (!done) work.add(axis.p("size"), target.roundToInt().toString())
        }
        return work.changes()
    }

    /** Statements that hold others where a new one can go. */
    val CONTAINERS = setOf("screen", "vbox", "hbox", "fixed", "frame", "window", "viewport")

    /** The axes a container lays out by itself. */
    fun stackedBy(kind: String?): String = when (kind) {
        "vbox" -> "y"
        "hbox" -> "x"
        "grid", "vpgrid", "side" -> "xy"
        else -> ""
    }

    /** Where a widget dropped at [x], [y] goes: into [container], before [before], at [pos] in it (a free container). */
    data class Drop(val container: RenpyScreenPreview.Node, val before: RenpyScreenPreview.Node?, val pos: Pair<Int, Int>?)

    /**
     * Where a widget dropped at [x], [y] (virtual pixels) of a [width] by [height] rendering of
     * [screen] goes: into the innermost container drawn there, and in a vbox or hbox before the first
     * child drawn after the point; in another container at the point.
     */
    fun drop(screen: RenpyScreenPreview.Node, boxes: List<RenpyScreenPreview.Box>, x: Double, y: Double, width: Int, height: Int): Drop {
        val nodes = screen.walk().toList()
        fun RenpyScreenPreview.Box.has(px: Double, py: Double) = px >= this.x && py >= this.y && px < this.x + this.width && py < this.y + this.height
        var container = screen
        var area = RenpyScreenPreview.Box(screen.file ?: "", screen.line ?: 0, "screen", 0.0, 0.0, width.toDouble(), height.toDouble())
        for (box in boxes.filter { it.has(x, y) }.sortedBy { it.width * it.height }) {
            val node = nodes.lastOrNull { it.file == box.file && it.line == box.line } ?: continue
            if (node.kind in CONTAINERS) {
                container = node
                area = box
                break
            }
        }
        val axis = stackedBy(container.kind)
        if (axis.isEmpty()) return Drop(container, null, (x - area.x).roundToInt() to (y - area.y).roundToInt())
        fun RenpyScreenPreview.Box.inside() = this.x >= area.x - 0.5 && this.y >= area.y - 0.5 &&
            this.x + this.width <= area.x + area.width + 0.5 && this.y + this.height <= area.y + area.height + 0.5
        for (child in container.children) {
            if (child.file != container.file || child.kind == "elif" || child.kind == "else") continue
            val box = child.walk().firstNotNullOfOrNull { n -> boxes.firstOrNull { it.file == n.file && it.line == n.line && it.inside() } } ?: continue
            val after = if (axis == "y") box.y + box.height / 2 > y else box.x + box.width / 2 > x
            if (after) return Drop(container, child, null)
        }
        return Drop(container, null, null)
    }

    /** [snippet] with `pos (x, y)` on its first line (before its `:`). */
    fun placed(snippet: List<String>, pos: Pair<Int, Int>): List<String> {
        val first = snippet.first()
        val at = " pos (${pos.first}, ${pos.second})"
        val line = if (first.endsWith(":")) first.dropLast(1) + at + ":" else first + at
        return listOf(line) + snippet.drop(1)
    }

    private enum class Axis(val letter: String) {
        X("x"), Y("y");

        fun p(suffix: String) = letter + suffix
        fun of(a: Area) = if (this == X) a.width else a.height
        val index get() = ordinal
    }

    /** A number as written: an int is pixels, a float a fraction. */
    private class Number(val value: Double, val float: Boolean) {
        fun plus(d: Double, parentSize: Double): Number? =
            if (!float) ofInt(value + d) else if (parentSize < 1) null else ofFloat(value + d / parentSize)

        override fun toString(): String =
            if (!float) value.roundToInt().toString()
            else "%.3f".format(java.util.Locale.ROOT, value).trimEnd('0').let { if (it.endsWith(".")) it + "0" else it }

        companion object {
            fun ofInt(v: Double) = Number(v.roundToInt().toDouble(), false)
            fun ofFloat(v: Double) = Number(v, true)
            fun parse(text: String): Number? {
                val t = text.trim()
                return when {
                    t.matches(Regex("-?\\d+")) -> Number(t.toDouble(), false)
                    t.matches(Regex("-?(\\d+\\.\\d*|\\.\\d+)")) -> Number(t.toDouble(), true)
                    else -> null
                }
            }
        }
    }

    private val TUPLE = Regex("^\\(\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*\\)$")

    private class Work(properties: List<RenpyScreenPreview.Property>) {
        private val byName = properties.associateBy { it.name }
        private val sets = LinkedHashMap<String, Set>()
        private val tuples = HashMap<String, Array<String>>()
        private val adds = mutableListOf<Pair<String, String>>()

        /**
         * Changes [single] (`xpos`), or [tuple]'s component for [axis] (`pos`), with [change] when its
         * value is a plain number; false if there is none or it is not one.
         */
        fun shift(single: String, tuple: String?, axis: Axis, change: (Number) -> Number?): Boolean {
            byName[single]?.let { p ->
                val n = Number.parse(p.value) ?: return false
                val v = change(n) ?: return false
                sets[single] = Set(single, p.value, v.toString(), p.line)
                return true
            }
            val t = tuple?.let { byName[it] } ?: return false
            val parts = tuples[tuple] ?: TUPLE.matchEntire(t.value.trim())?.let { arrayOf(it.groupValues[1], it.groupValues[2]) } ?: return false
            val n = Number.parse(parts[axis.index]) ?: return false
            val v = change(n) ?: return false
            parts[axis.index] = v.toString()
            tuples[tuple] = parts
            sets[tuple] = Set(tuple, t.value, "(${parts[0]}, ${parts[1]})", t.line)
            return true
        }

        fun add(name: String, value: String) {
            adds += name to value
        }

        fun changes(): List<Change> = sets.values.toList() + (if (adds.isEmpty()) emptyList() else listOf(Add(adds.toList())))
    }
}

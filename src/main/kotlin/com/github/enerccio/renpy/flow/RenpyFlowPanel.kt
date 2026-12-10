package com.github.enerccio.renpy.flow

import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.StartupUiUtil
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.AffineTransform
import java.awt.geom.CubicCurve2D
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JViewport
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.atan2

/** Draws a [RenpyFlowLayout]; click selects, double-click opens the label, Ctrl+wheel zooms. */
class RenpyFlowPanel(private val project: Project) : JComponent() {
    var layout: RenpyFlowLayout? = null
        private set
    var zoom = 1.0
        private set
    var selected: RenpyFlowNode? = null
        private set
    /** Whether call edges are drawn. */
    var showCalls = true
        set(value) { field = value; repaint() }

    private val titleFont: Font get() = StartupUiUtil.labelFont.deriveFont(Font.BOLD)
    private val smallFont: Font get() = StartupUiUtil.labelFont.deriveFont(StartupUiUtil.labelFont.size2D - 2f)

    init {
        isOpaque = true
        ToolTipManager.sharedInstance().registerComponent(this)
        val mouse = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val node = nodeAt(e.point)
                select(node, scroll = false)
                if (node != null && e.clickCount == 2) open(node)
            }

            override fun mouseWheelMoved(e: MouseWheelEvent) {
                if (e.isControlDown || e.isMetaDown) {
                    setZoom(zoom * if (e.wheelRotation < 0) 1.15 else 1 / 1.15, e.point)
                } else {
                    parent?.dispatchEvent(SwingUtilities.convertMouseEvent(this@RenpyFlowPanel, e, parent))
                }
            }
        }
        addMouseListener(mouse)
        addMouseWheelListener(mouse)
    }

    fun setGraph(graph: RenpyFlowGraph) {
        val metrics = getFontMetrics(titleFont)
        val small = getFontMetrics(smallFont)
        val unreached = graph.unreached().toSet()
        layout = RenpyFlowLayout(graph, { n ->
            (maxOf(metrics.stringWidth(n.name), small.stringWidth(subtitle(graph, n, n in unreached))) + JBUI.scale(28)).toDouble().coerceAtLeast(90.0)
        })
        selected = selected?.let { old -> graph.nodes.firstOrNull { it.name == old.name && it.kind == old.kind } }
        revalidate()
        repaint()
    }

    fun setZoom(value: Double, anchor: Point? = null) {
        val old = zoom
        zoom = value.coerceIn(0.1, 3.0)
        revalidate()
        val viewport = parent as? JViewport
        if (viewport != null && anchor != null) {
            val view = viewport.viewPosition
            val dx = anchor.x - view.x
            val dy = anchor.y - view.y
            val nx = (anchor.x * zoom / old - dx).toInt().coerceAtLeast(0)
            val ny = (anchor.y * zoom / old - dy).toInt().coerceAtLeast(0)
            SwingUtilities.invokeLater { viewport.viewPosition = Point(nx, ny) }
        }
        repaint()
    }

    /** Zoom so the whole graph fits [size]. */
    fun fit(size: Dimension) {
        val l = layout ?: return
        if (l.width <= 0 || l.height <= 0) return
        setZoom(minOf(size.width / l.width, size.height / l.height, 1.0))
    }

    fun select(node: RenpyFlowNode?, scroll: Boolean = true) {
        selected = node
        if (node != null && scroll) {
            layout?.bounds?.get(node)?.let { r ->
                val view = Rectangle((r.x * zoom).toInt() - 80, (r.y * zoom).toInt() - 80, (r.width * zoom).toInt() + 160, (r.height * zoom).toInt() + 160)
                scrollRectToVisible(view)
            }
        }
        repaint()
    }

    fun open(node: RenpyFlowNode) {
        OpenFileDescriptor(project, node.file, node.offset).navigate(true)
    }

    private fun nodeAt(p: Point): RenpyFlowNode? = layout?.nodeAt(p.x / zoom, p.y / zoom)

    override fun getPreferredSize(): Dimension {
        val l = layout ?: return Dimension(200, 200)
        return Dimension((l.width * zoom).toInt(), (l.height * zoom).toInt())
    }

    override fun getToolTipText(e: MouseEvent): String? {
        val node = nodeAt(e.point) ?: return null
        val g = layout?.graph ?: return null
        val into = g.incoming(node).size
        val from = g.outgoing(node).size
        val what = if (node.kind == RenpyFlowNodeKind.SCREEN) "screen" else "label"
        return "<html><b>$what ${node.name}</b><br>${node.file.name}<br>" +
            (if (node.kind == RenpyFlowNodeKind.LABEL) "${node.dialogueLines} lines of dialogue, ${node.words} words<br>" else "") +
            "$into in, $from out<br><i>Double-click to open</i></html>"
    }

    override fun paintComponent(g0: Graphics) {
        val g = g0.create() as Graphics2D
        try {
            g.color = UIUtil.getPanelBackground()
            g.fillRect(0, 0, width, height)
            val l = layout ?: return
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.transform(AffineTransform.getScaleInstance(zoom, zoom))
            val unreached = l.graph.unreached().toSet()
            for (e in l.graph.edges) if (showCalls || e.kind != RenpyFlowEdgeKind.CALL) paintEdge(g, l, e)
            for ((node, r) in l.bounds) paintNode(g, node, r, node in unreached)
        } finally {
            g.dispose()
        }
    }

    private fun edgeColor(e: RenpyFlowEdge): Color = when (e.kind) {
        RenpyFlowEdgeKind.JUMP -> JUMP
        RenpyFlowEdgeKind.CHOICE -> CHOICE
        RenpyFlowEdgeKind.CALL -> CALL
        RenpyFlowEdgeKind.FALLTHROUGH -> FALL
        RenpyFlowEdgeKind.ACTION -> ACTION
    }

    private fun paintEdge(g: Graphics2D, l: RenpyFlowLayout, e: RenpyFlowEdge) {
        val a = l.bounds[e.from] ?: return
        val b = l.bounds[e.to] ?: return
        val highlighted = selected != null && (e.from === selected || e.to === selected)
        val base = edgeColor(e)
        g.color = if (selected == null || highlighted) base else ColorUtilAlpha.withAlpha(base, 60)
        val width = if (highlighted) 2.2f else 1.3f
        g.stroke = when (e.kind) {
            RenpyFlowEdgeKind.CALL -> BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(6f, 4f), 0f)
            RenpyFlowEdgeKind.FALLTHROUGH -> BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(2f, 4f), 0f)
            else -> if (e.conditional) BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(9f, 3f), 0f) else BasicStroke(width)
        }
        val curve: CubicCurve2D.Double
        val end: Point2D.Double
        if (e.from === e.to) {
            // A loop on the node's right side.
            val x = a.maxX
            val y = a.centerY
            curve = CubicCurve2D.Double(x, y - 8, x + 40, y - 30, x + 40, y + 30, x, y + 8)
            end = Point2D.Double(x, y + 8)
        } else if (e in l.backEdges || b.y <= a.y) {
            // Back up the graph: out of the right side, around, into the right side.
            val x1 = a.maxX
            val y1 = a.centerY
            val x2 = b.maxX
            val y2 = b.centerY
            val bulge = 50 + (a.y - b.y).coerceAtLeast(0.0) * 0.15
            curve = CubicCurve2D.Double(x1, y1, maxOf(x1, x2) + bulge, y1, maxOf(x1, x2) + bulge, y2, x2, y2)
            end = Point2D.Double(x2, y2)
        } else {
            val x1 = a.centerX
            val y1 = a.maxY
            val x2 = b.centerX
            val y2 = b.y
            val dy = (y2 - y1) / 2
            curve = CubicCurve2D.Double(x1, y1, x1, y1 + dy, x2, y2 - dy, x2, y2)
            end = Point2D.Double(x2, y2)
        }
        g.draw(curve)
        // Arrowhead along the curve's last tangent.
        val angle = atan2(end.y - curve.ctrly2, end.x - curve.ctrlx2)
        val head = Path2D.Double().apply {
            moveTo(end.x, end.y)
            lineTo(end.x - 9 * kotlin.math.cos(angle - 0.4), end.y - 9 * kotlin.math.sin(angle - 0.4))
            lineTo(end.x - 9 * kotlin.math.cos(angle + 0.4), end.y - 9 * kotlin.math.sin(angle + 0.4))
            closePath()
        }
        g.stroke = BasicStroke(1f)
        g.fill(head)
        e.caption?.takeIf { zoom > 0.45 }?.let { caption ->
            g.font = smallFont
            val fm = g.fontMetrics
            val backwards = e.from === e.to || e in l.backEdges || b.y <= a.y
            val x: Double
            val y: Double
            val room: Double
            if (backwards) {
                // Beside the loop, at its middle.
                x = curve.ctrlx1
                y = (curve.y1 + curve.y2) / 2
                room = 160.0
            } else {
                // Just above the target, in its own column, stacked when several choices lead there.
                val into = l.graph.edges.filter { it.to === e.to && it.caption != null && it !in l.backEdges && it.from !== it.to && l.bounds[it.from]?.let { f -> f.y < b.y } == true }
                val index = into.indexOf(e).coerceAtLeast(0)
                x = b.centerX
                y = b.y - 5 - index * fm.height
                room = b.width + l.nodeGap - 6
            }
            var text = caption
            if (fm.stringWidth(text) > room) {
                while (text.length > 1 && fm.stringWidth("$text…") > room) text = text.dropLast(1)
                text = text.trimEnd() + "…"
            }
            val w = fm.stringWidth(text)
            val box = Rectangle2D.Double(x - w / 2.0 - 3, y - fm.ascent + 1.0, w + 6.0, fm.height.toDouble())
            g.color = ColorUtilAlpha.withAlpha(UIUtil.getPanelBackground(), 225)
            g.fill(box)
            g.color = if (selected == null || highlighted) CHOICE_TEXT else ColorUtilAlpha.withAlpha(CHOICE_TEXT, 90)
            g.drawString(text, (x - w / 2).toFloat(), y.toFloat())
        }
    }

    private fun paintNode(g: Graphics2D, node: RenpyFlowNode, r: Rectangle2D.Double, unreached: Boolean) {
        val shape = RoundRectangle2D.Double(r.x, r.y, r.width, r.height, 14.0, 14.0)
        g.color = when {
            node.kind == RenpyFlowNodeKind.SCREEN -> SCREEN_FILL
            node.isEntry -> ENTRY_FILL
            unreached -> UNREACHED_FILL
            else -> LABEL_FILL
        }
        g.fill(shape)
        g.color = if (node === selected) SELECTED else BORDER
        g.stroke = BasicStroke(if (node === selected || node.isEntry) 2.4f else 1.2f)
        g.draw(shape)
        g.color = UIUtil.getLabelForeground()
        g.font = titleFont
        val fm = g.fontMetrics
        val title = node.name
        g.drawString(title, (r.centerX - fm.stringWidth(title) / 2.0).toFloat(), (r.y + 18).toFloat())
        g.font = smallFont
        val sub = layout?.graph?.let { subtitle(it, node, unreached) }.orEmpty()
        val sfm = g.fontMetrics
        g.color = UIUtil.getContextHelpForeground()
        g.drawString(sub, (r.centerX - sfm.stringWidth(sub) / 2.0).toFloat(), (r.y + 34).toFloat())
    }

    private fun subtitle(graph: RenpyFlowGraph, node: RenpyFlowNode, unreached: Boolean): String = when {
        node.kind == RenpyFlowNodeKind.SCREEN -> "screen"
        unreached -> "not reached"
        graph.fromPython(node) -> "${node.dialogueLines} lines · from Python"
        else -> "${node.dialogueLines} lines"
    }

    companion object {
        val JUMP = JBColor(Color(0x3574F0), Color(0x548AF7))
        val CHOICE = JBColor(Color(0xC77C02), Color(0xE0A84A))
        val CHOICE_TEXT = JBColor(Color(0x8A5600), Color(0xE8C27A))
        val CALL = JBColor(Color(0x208A3C), Color(0x57965C))
        val FALL = JBColor(Color(0x8C8C8C), Color(0x7A7E85))
        val ACTION = JBColor(Color(0x9C3FBF), Color(0xB57FCC))
        val LABEL_FILL = JBColor(Color(0xF2F5FA), Color(0x2B2D30))
        val ENTRY_FILL = JBColor(Color(0xE3F0E6), Color(0x253627))
        val SCREEN_FILL = JBColor(Color(0xF3EAF7), Color(0x33283A))
        val UNREACHED_FILL = JBColor(Color(0xFBE9E9), Color(0x402929))
        val BORDER = JBColor(Color(0xA8ADBD), Color(0x5A5D63))
        val SELECTED = JBColor(Color(0x3574F0), Color(0x548AF7))
    }
}

private object ColorUtilAlpha {
    fun withAlpha(c: Color, alpha: Int) = Color(c.red, c.green, c.blue, alpha)
}

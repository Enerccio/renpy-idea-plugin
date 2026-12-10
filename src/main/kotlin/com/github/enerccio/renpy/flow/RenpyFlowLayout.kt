package com.github.enerccio.renpy.flow

import java.awt.geom.Rectangle2D

/**
 * A layered, top-down layout of a [RenpyFlowGraph]: cycles are broken where a depth-first
 * search from the entry labels meets a node on its own path (those edges are drawn as loops
 * back up), layers are longest paths, and the order within a layer is improved by a few
 * barycenter sweeps.
 */
class RenpyFlowLayout(
    val graph: RenpyFlowGraph,
    /** Width of a node's box for its text. */
    nodeWidth: (RenpyFlowNode) -> Double,
    val nodeHeight: Double = 44.0,
    /** Room between layers, for edges and the menu choice captions above each node. */
    val layerGap: Double = 86.0,
    val nodeGap: Double = 28.0,
) {
    val bounds: Map<RenpyFlowNode, Rectangle2D.Double>
    val backEdges: Set<RenpyFlowEdge>
    val layers: List<List<RenpyFlowNode>>

    init {
        val nodes = graph.nodes
        val out = nodes.associateWith { n -> graph.edges.filter { it.from === n } }

        // 1. Back edges, by depth-first search from entries, then from whatever is left.
        val back = HashSet<RenpyFlowEdge>()
        val state = HashMap<RenpyFlowNode, Int>() // 1 = on the path, 2 = done
        fun dfs(start: RenpyFlowNode) {
            // Iterative, so a long story cannot overflow the stack.
            val stack = ArrayDeque<Pair<RenpyFlowNode, Iterator<RenpyFlowEdge>>>()
            state[start] = 1
            stack.addLast(start to out.getValue(start).iterator())
            while (stack.isNotEmpty()) {
                val (node, edges) = stack.last()
                if (edges.hasNext()) {
                    val e = edges.next()
                    when (state[e.to]) {
                        1 -> back += e
                        2 -> {}
                        else -> {
                            state[e.to] = 1
                            stack.addLast(e.to to out.getValue(e.to).iterator())
                        }
                    }
                } else {
                    state[node] = 2
                    stack.removeLast()
                }
            }
        }
        val roots = nodes.filter { it.isEntry } + nodes.filter { n -> graph.edges.none { it.to === n } } + nodes
        for (r in roots) if (r !in state) dfs(r)
        backEdges = back

        // 2. Layers: the longest path from a source, over forward edges.
        val forward = graph.edges.filter { it !in back && it.from !== it.to }
        val incoming = nodes.associateWith { n -> forward.filter { it.to === n } }
        val layer = HashMap<RenpyFlowNode, Int>()
        val pending = nodes.associateWithTo(HashMap()) { n -> incoming.getValue(n).map { it.from }.distinct().size }
        val ready = ArrayDeque(nodes.filter { pending[it] == 0 })
        ready.forEach { layer[it] = 0 }
        while (ready.isNotEmpty()) {
            val n = ready.removeFirst()
            for (e in forward.filter { it.from === n }.distinctBy { it.to }) {
                layer[e.to] = maxOf(layer[e.to] ?: 0, layer.getValue(n) + 1)
                pending[e.to] = pending.getValue(e.to) - 1
                if (pending[e.to] == 0) ready.addLast(e.to)
            }
        }
        nodes.forEach { layer.putIfAbsent(it, 0) }
        // A source other than an entry (a screen, a label reached from Python) sits one layer
        // above the first node it leads to, not in the top row.
        for (n in nodes.filter { !it.isEntry && incoming.getValue(it).isEmpty() }) {
            val targets = forward.filter { it.from === n }.map { layer.getValue(it.to) }
            if (targets.isNotEmpty()) layer[n] = (targets.min() - 1).coerceAtLeast(0)
        }
        // Nodes with no edges at all are laid out in rows under the story.
        val isolated = nodes.filter { n -> graph.edges.none { it.from === n || it.to === n } }.toSet()
        val count = (nodes.filter { it !in isolated }.maxOfOrNull { layer.getValue(it) } ?: -1) + 1
        val byLayer = MutableList(count) { ArrayList<RenpyFlowNode>() }
        nodes.filter { it !in isolated }.forEach { byLayer[layer.getValue(it)] += it }

        // 3. Order: barycenters of neighbours in the layer above, then below, a few times.
        val position = HashMap<RenpyFlowNode, Double>()
        fun renumber(list: List<RenpyFlowNode>) = list.forEachIndexed { i, n -> position[n] = i.toDouble() }
        byLayer.forEach { renumber(it) }
        val neighbours = nodes.associateWith { n ->
            forward.filter { it.from === n }.map { it.to } + forward.filter { it.to === n }.map { it.from }
        }
        repeat(6) { sweep ->
            val order = if (sweep % 2 == 0) byLayer.indices else byLayer.indices.reversed()
            for (i in order) {
                val adjacent = if (sweep % 2 == 0) i - 1 else i + 1
                val list = byLayer[i]
                val keys = list.associateWith { n ->
                    val near = neighbours.getValue(n).filter { layer[it] == adjacent }
                    if (near.isEmpty()) position.getValue(n) else near.map { position.getValue(it) }.average()
                }
                list.sortWith(compareBy<RenpyFlowNode> { keys.getValue(it) }.thenBy { position.getValue(it) })
                renumber(list)
            }
        }
        layers = byLayer

        // 4. Coordinates: each layer centred on the widest.
        val widths = nodes.associateWith { nodeWidth(it) }
        val layerWidths = byLayer.map { l -> l.sumOf { widths.getValue(it) } + nodeGap * (l.size - 1).coerceAtLeast(0) }
        val widest = layerWidths.maxOrNull() ?: 0.0
        val result = HashMap<RenpyFlowNode, Rectangle2D.Double>()
        byLayer.forEachIndexed { i, l ->
            var x = (widest - layerWidths[i]) / 2 + MARGIN
            val y = MARGIN + i * (nodeHeight + layerGap)
            for (n in l) {
                val w = widths.getValue(n)
                result[n] = Rectangle2D.Double(x, y, w, nodeHeight)
                x += w + nodeGap
            }
        }
        // The isolated nodes, wrapped at the story's width.
        if (isolated.isNotEmpty()) {
            val rowWidth = maxOf(widest, 900.0)
            var x = MARGIN
            var y = MARGIN + byLayer.size * (nodeHeight + layerGap)
            val rows = ArrayList<ArrayList<RenpyFlowNode>>().apply { add(ArrayList()) }
            for (n in nodes.filter { it in isolated }) {
                val w = widths.getValue(n)
                if (x > MARGIN && x + w > MARGIN + rowWidth) {
                    x = MARGIN
                    y += nodeHeight + nodeGap
                    rows += ArrayList<RenpyFlowNode>()
                }
                result[n] = Rectangle2D.Double(x, y, w, nodeHeight)
                rows.last() += n
                x += w + nodeGap
            }
            byLayer.addAll(rows)
        }
        bounds = result
    }

    val width: Double get() = (bounds.values.maxOfOrNull { it.maxX } ?: 0.0) + MARGIN
    val height: Double get() = (bounds.values.maxOfOrNull { it.maxY } ?: 0.0) + MARGIN

    fun nodeAt(x: Double, y: Double): RenpyFlowNode? = bounds.entries.firstOrNull { it.value.contains(x, y) }?.key

    companion object {
        const val MARGIN = 30.0
    }
}

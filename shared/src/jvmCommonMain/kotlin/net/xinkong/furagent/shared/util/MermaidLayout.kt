package net.xinkong.furagent.shared.util

/**
 * Diagram DSL 的轻量解析 + 自动布局。
 *
 * 纯数据层，不含 Compose 依赖：AI 只写节点与连接，这里负责
 * ①识别形状/标签/链式/回边；②最长路径分层；③层内重心排序减少交叉；
 * ④把过宽的一层折成多行。双端共用同一份布局结果。
 *
 * 富结构模式：出现 @group 控制行时走 [placeRich]，产出带容器、配色、副标题
 * 和底部说明的布局；旧语法完全不受影响，仍走 [place]。
 */
object MermaidLayout {

    data class Edge(
        val from: String,
        val label: String,
        val to: String,
        val dashed: Boolean = false,
        val arrow: Boolean = true
    )

    /** 富结构分组容器。 */
    data class Group(
        val id: String,
        val title: String,
        val subtitle: String = "",
        val color: String = "blue"
    )

    /** 节点附加样式；空串表示沿用默认。 */
    data class NodeMeta(
        val subtitle: String = "",
        val color: String = "",
        val groupId: String = ""
    )

    data class Diagram(
        val kind: String,
        val title: String,
        val nodes: List<String>,
        val edges: List<Edge>,
        val raw: String,
        val labels: Map<String, String> = emptyMap(),
        val shapes: Map<String, String> = emptyMap(),
        val groups: List<Group> = emptyList(),
        val meta: Map<String, NodeMeta> = emptyMap(),
        val note: String = "",
        val badges: List<String> = emptyList()
    ) {
        /** 是否使用富结构渲染。 */
        val rich: Boolean get() = groups.isNotEmpty()
    }

    /** 颜色名 → ARGB；渲染层据此取色，布局层不依赖 Compose。 */
    val PALETTE: Map<String, Long> = linkedMapOf(
        "blue" to 0xFF3B82F6L,
        "green" to 0xFF10B981L,
        "purple" to 0xFF8B5CF6L,
        "amber" to 0xFFF59E0BL,
        "rose" to 0xFFF43F5EL,
        "cyan" to 0xFF06B6D4L,
        "indigo" to 0xFF6366F1L,
        "teal" to 0xFF14B8A6L,
        "orange" to 0xFFF97316L,
        "slate" to 0xFF64748BL
    )

    fun colorOf(name: String): Long = PALETTE[name.trim().lowercase()] ?: PALETTE.getValue("blue")

    /** 运算符按长度降序，保证 -->|x| 先于 --> 匹配。 */
    private val EDGE_OP = Regex("""-->\|[^|]*\||-\.->\|[^|]*\||-\.->|==>|<--|---|-->""")

    private val ID_RE = Regex("""^([A-Za-z0-9_]+)\s*(.*)$""")

    private val RE_COLOR = Regex("""\s+#([A-Za-z]+)\s*$""")
    private val RE_OWNER = Regex("""\s+@([A-Za-z0-9_]+)\s*$""")
    private val RE_GROUP = Regex("""^@group\s+([A-Za-z0-9_]+)\s*(.*)$""")
    private val RE_NOTE = Regex("""^@note\s+(.*)$""")
    private val RE_BADGES = Regex("""^@badges\s+(.*)$""")

    /**
     * 解析一个端点 token：ID[文字] / ID(文字) / ID{文字} / ID((文字)) /
     * ID{{文字}} / ID([文字]) / ID[(文字)]；裸 ID 时显示名就是 ID。
     */
    private fun nodeToken(token: String): Triple<String, String, String>? {
        val t = token.trim()
        val m = ID_RE.find(t) ?: return null
        val id = m.groupValues[1]
        val rest = m.groupValues[2].trim()
        if (rest.isEmpty()) return Triple(id, id, "box")

        fun unwrap(open: String, close: String, shape: String): Triple<String, String, String>? =
            if (rest.startsWith(open) && rest.endsWith(close) && rest.length >= open.length + close.length)
                Triple(id, rest.drop(open.length).dropLast(close.length).trim(), shape)
            else null

        return unwrap("((", "))", "circle")
            ?: unwrap("{{", "}}", "hexagon")
            ?: unwrap("([", "])", "stadium")
            ?: unwrap("[(", ")]", "cylinder")
            ?: unwrap("{", "}", "diamond")
            ?: unwrap("(", ")", "round")
            ?: unwrap("[", "]", "box")
            ?: Triple(id, id, "box")
    }

    fun parse(code: String): Diagram {
        val lines = code.lines().map { it.trim() }.filter { it.isNotBlank() }
        var kind = "flowchart"
        var title = ""
        var start = 0

        lines.firstOrNull()?.let { first ->
            if (Regex("""^(flowchart|graph|mindmap)\b.*$""", RegexOption.IGNORE_CASE).matches(first)) {
                kind = first.substringBefore(' ').lowercase()
                start = 1
            } else if (first.startsWith("@")) {
                // 首行就是控制行（如 @group），没有图标题
            } else if (EDGE_OP.find(first) == null && !first.any { it in "[({" } &&
                first.any { it.code > 127 }) {
                // 纯文字行含中文且不含形状/运算符 → 图标题
                title = first
                start = 1
            }
        }

        val labels = LinkedHashMap<String, String>()
        val shapes = LinkedHashMap<String, String>()
        val meta = LinkedHashMap<String, NodeMeta>()
        val groups = ArrayList<Group>()
        val order = LinkedHashSet<String>()
        val edges = ArrayList<Edge>()
        val badges = ArrayList<String>()
        var note = ""
        var currentGroup = ""

        fun remember(token: String): String {
            val t = token.trim()
            val (id, label, shape) = nodeToken(t) ?: return t
            labels.putIfAbsent(id, label)
            shapes.putIfAbsent(id, shape)
            order.add(id)
            return id
        }

        /** 从行尾反复剥掉 #color / @owner token，返回「正文 / 颜色 / 归属组」。 */
        fun stripTail(src: String): Triple<String, String, String> {
            var s = src.trim()
            var color = ""
            var owner = ""
            while (true) {
                val cm = RE_COLOR.find(s)
                if (cm != null) {
                    color = cm.groupValues[1].lowercase()
                    s = s.removeRange(cm.range).trim()
                    continue
                }
                val om = RE_OWNER.find(s)
                if (om != null) {
                    owner = om.groupValues[1]
                    s = s.removeRange(om.range).trim()
                    continue
                }
                break
            }
            return Triple(s, color, owner)
        }

        /** 记录节点副标题/颜色/归属。labels 仍保留含 | 的原文，旧渲染不受影响。 */
        fun record(id: String, tailColor: String, tailOwner: String) {
            if (id.isBlank()) return
            val full = labels[id] ?: id
            val sub = if ('|' in full) full.substringAfter('|').trim() else ""
            val old = meta[id]
            meta[id] = NodeMeta(
                subtitle = old?.subtitle?.ifBlank { sub } ?: sub,
                color = tailColor.ifBlank { old?.color.orEmpty() },
                groupId = tailOwner.ifBlank { old?.groupId?.ifBlank { currentGroup } ?: currentGroup }
            )
        }

        for (rawLine in lines.drop(start)) {
            val line = rawLine.replace(Regex("""%%.*$"""), "").trim()
            if (line.isEmpty()) continue

            val gm = RE_GROUP.find(line)
            if (gm != null) {
                val gid = gm.groupValues[1]
                val (body, color, _) = stripTail(gm.groupValues[2])
                val inner = body.trim().removePrefix("[").removeSuffix("]").trim()
                val parts = inner.split('|', limit = 2)
                val g = Group(
                    id = gid,
                    title = parts[0].trim().ifBlank { gid },
                    subtitle = parts.getOrElse(1) { "" }.trim(),
                    color = color.ifBlank { "blue" }
                )
                groups.add(g)
                currentGroup = gid
                remember(gid)
                meta[gid] = NodeMeta(color = g.color)
                continue
            }
            val nm = RE_NOTE.find(line)
            if (nm != null) {
                note = nm.groupValues[1].trim()
                continue
            }
            val bm = RE_BADGES.find(line)
            if (bm != null) {
                bm.groupValues[1].split('|').map { it.trim() }.filter { it.isNotBlank() }
                    .forEach { badges.add(it) }
                continue
            }

            val (body, tailColor, tailOwner) = stripTail(line)
            // A -- 说明 --> B 统一成 A -->|说明| B
            val normalized = body.replace(Regex("""--\s+([^>\-]+?)\s+-->"""), "-->|$1|")
            val ops = EDGE_OP.findAll(normalized).toList()
            if (ops.isEmpty()) {
                val id = remember(normalized)
                record(id, tailColor, tailOwner)
                continue
            }

            val segments = ArrayList<String>()
            var cursor = 0
            ops.forEach { m ->
                segments.add(normalized.substring(cursor, m.range.first).trim())
                cursor = m.range.last + 1
            }
            segments.add(normalized.substring(cursor).trim())
            segments.forEach { seg ->
                val id = remember(seg)
                record(id, tailColor, tailOwner)
            }

            ops.forEachIndexed { i, m ->
                var from = segments.getOrNull(i).orEmpty()
                var to = segments.getOrNull(i + 1).orEmpty()
                val op = m.value
                val label = if ('|' in op) op.substringAfter('|').substringBefore('|').trim() else ""
                val dashed = op.startsWith("-.")
                val arrow = op != "---"
                if (op == "<--") {
                    val tmp = from; from = to; to = tmp
                }
                val fid = remember(from)
                val tid = remember(to)
                // 自环无意义且渲染器无法可靠绘制，忽略但保留节点
                if (fid.isNotBlank() && tid.isNotBlank() && fid != tid) {
                    edges.add(Edge(fid, label, tid, dashed, arrow))
                }
            }
        }
        return Diagram(kind, title, order.toList(), edges, code, labels, shapes, groups, meta, note, badges)
    }

    /** 一次分析同时给出分层结果与回边下标，避免 place/layers 各算一遍。 */
    private fun analyze(d: Diagram): Pair<List<List<String>>, Set<Int>> {
        val all = LinkedHashSet<String>()
        d.nodes.forEach { all.add(it) }
        d.edges.forEach { all.add(it.from); all.add(it.to) }

        val adj = LinkedHashMap<String, MutableList<Pair<Int, String>>>()
        all.forEach { adj[it] = mutableListOf() }
        d.edges.forEachIndexed { i, e -> adj.getOrPut(e.from) { mutableListOf() }.add(i to e.to) }

        // DFS 找回边：指向仍在递归栈中的节点。回边不参与分层，交给渲染器绕行画。
        val color = HashMap<String, Int>()
        val back = HashSet<Int>()
        fun dfs(v: String) {
            color[v] = 1
            adj[v]?.forEach { (i, to) ->
                when (color[to] ?: 0) {
                    0 -> dfs(to)
                    1 -> back.add(i)
                }
            }
            color[v] = 2
        }
        all.forEach { if ((color[it] ?: 0) == 0) dfs(it) }

        // 最长路径分层：节点排在所有父节点之下，避免「多入度 + 长跨度」错位。
        val rank = HashMap<String, Int>()
        all.forEach { rank[it] = 0 }
        repeat(all.size.coerceAtLeast(1)) {
            var changed = false
            d.edges.forEachIndexed { i, e ->
                if (i !in back && e.from != e.to) {
                    val next = (rank[e.from] ?: 0) + 1
                    if ((rank[e.to] ?: 0) < next) {
                        rank[e.to] = next
                        changed = true
                    }
                }
            }
            if (!changed) return@repeat
        }
        val buckets = LinkedHashMap<Int, MutableList<String>>()
        all.forEach { buckets.getOrPut(rank[it] ?: 0) { mutableListOf() }.add(it) }
        return buckets.keys.sorted().map { buckets[it]!! } to back
    }

    /** 分层结果（每层是节点 ID 列表）。 */
    fun layers(d: Diagram): List<List<String>> = analyze(d).first

    // ===== 带坐标的布局 =====

    /** 富结构容器在渲染层的投影。 */
    data class PlacedGroup(
        val id: String,
        val title: String,
        val subtitle: String,
        val color: Long
    )

    data class PlacedNode(
        val id: String,
        val label: String,
        val col: Int,
        val row: Int,
        val shape: String,
        val subtitle: String = "",
        val color: Long = 0L,
        val groupId: String = ""
    )

    data class PlacedEdge(
        val from: PlacedNode,
        val to: PlacedNode,
        val label: String,
        val isBack: Boolean = false,
        val dashed: Boolean = false,
        val arrow: Boolean = true,
        val lane: Int = 0
    )

    data class Placement(
        val nodes: List<PlacedNode>,
        val edges: List<PlacedEdge>,
        val cols: Int,
        val rows: Int,
        val title: String = "",
        val groups: List<PlacedGroup> = emptyList(),
        val note: String = "",
        val badges: List<String> = emptyList()
    )

    /** 一层最多并排几个节点；超出的折到下一行并居中，避免六节点挤成一排。 */
    private const val MAX_PER_ROW = 4

    fun place(d: Diagram): Placement {
        val (levels, back) = analyze(d)
        if (levels.isEmpty()) return Placement(emptyList(), emptyList(), 0, 0)

        // 层内重心排序：上/下交替扫描，让子节点靠近父节点，显著减少斜线交叉。
        var order = levels.map { it.toMutableList() }
        val dagEdges = d.edges.mapIndexedNotNull { i, e -> if (i in back || e.from == e.to) null else e }
        repeat(6) { pass ->
            val sweep = if (pass % 2 == 0) order.indices.toList() else order.indices.reversed().toList()
            sweep.forEach { li ->
                if (order[li].size <= 1) return@forEach
                val pos = HashMap<String, Int>()
                order.forEachIndexed { l, list -> list.forEachIndexed { c, id -> pos[id] = c } }
                val bary = HashMap<String, Float>()
                order[li].forEach { id ->
                    val ns = ArrayList<Int>()
                    dagEdges.forEach { e ->
                        if (e.to == id && li > 0) pos[e.from]?.let { ns.add(it) }
                        else if (e.from == id && li < order.size - 1) pos[e.to]?.let { ns.add(it) }
                    }
                    bary[id] = if (ns.isEmpty()) (pos[id] ?: 0).toFloat() else ns.average().toFloat()
                }
                val sorted = order[li].sortedWith { a, b ->
                    val ba = bary[a] ?: 0f
                    val bb = bary[b] ?: 0f
                    when {
                        ba < bb - 0.001f -> -1
                        ba > bb + 0.001f -> 1
                        else -> (pos[a] ?: 0).compareTo(pos[b] ?: 0)
                    }
                }
                order[li].clear()
                order[li].addAll(sorted)
            }
        }

        val nodes = ArrayList<PlacedNode>()
        val byId = LinkedHashMap<String, PlacedNode>()
        var row = 0
        order.forEach { level ->
            val width = level.size.coerceAtMost(MAX_PER_ROW)
            level.chunked(MAX_PER_ROW).forEach { chunk ->
                val offset = (width - chunk.size) / 2
                chunk.forEachIndexed { i, id ->
                    val node = PlacedNode(id, d.labels[id] ?: id, offset + i, row, d.shapes[id] ?: "box")
                    nodes.add(node)
                    byId[id] = node
                }
                row++
            }
        }

        var laneSeq = 0
        val edges = ArrayList<PlacedEdge>()
        d.edges.forEachIndexed { i, e ->
            val from = byId[e.from]
            val to = byId[e.to]
            if (from != null && to != null) {
                val isBack = i in back
                val lane = if (isBack) (laneSeq++ % 3) else 0
                edges.add(PlacedEdge(from, to, e.label, isBack, e.dashed, e.arrow, lane))
            }
        }
        val cols = order.maxOfOrNull { it.size.coerceAtMost(MAX_PER_ROW) } ?: 0
        return Placement(nodes, edges, cols, row)
    }

    /** 统一入口：有 @group 走富结构布局，否则保持原分层布局。 */
    fun layout(d: Diagram): Placement = if (d.groups.isEmpty()) place(d) else placeRich(d)

    /**
     * 富结构布局：每个分组一列，组内节点纵向堆叠。
     * 连线只连接真实卡片；分组 ID 之间/指向分组的边在容器布局里没有稳定锚点，
     * 由 @note 承担说明职责，这里跳过绘制（纯文本仍保留）。
     */
    fun placeRich(d: Diagram): Placement {
        val groups = d.groups
        if (groups.isEmpty()) return place(d)

        val groupIds = groups.map { it.id }.toSet()
        val nodes = ArrayList<PlacedNode>()
        val byId = LinkedHashMap<String, PlacedNode>()
        var maxRows = 0

        groups.forEachIndexed { gi, g ->
            val owned = d.nodes.filter { it !in groupIds && d.meta[it]?.groupId == g.id }
            owned.forEachIndexed { ri, id ->
                val m = d.meta[id]
                val full = d.labels[id] ?: id
                val node = PlacedNode(
                    id = id,
                    label = full.substringBefore('|').trim(),
                    col = gi,
                    row = ri,
                    shape = d.shapes[id] ?: "box",
                    subtitle = m?.subtitle.orEmpty(),
                    color = if (m?.color?.isNotBlank() == true) colorOf(m.color) else colorOf(g.color),
                    groupId = g.id
                )
                nodes.add(node)
                byId[id] = node
            }
            maxRows = maxOf(maxRows, owned.size)
        }

        // 没有归属的节点排在所有分组下方，避免丢失内容。
        val loose = d.nodes.filter { it !in byId && it !in groupIds }
        loose.forEachIndexed { i, id ->
            val m = d.meta[id]
            val full = d.labels[id] ?: id
            val node = PlacedNode(
                id = id,
                label = full.substringBefore('|').trim(),
                col = i % groups.size,
                row = maxRows + i / groups.size,
                shape = d.shapes[id] ?: "box",
                subtitle = m?.subtitle.orEmpty(),
                color = if (m?.color?.isNotBlank() == true) colorOf(m.color) else colorOf("slate")
            )
            nodes.add(node)
            byId[id] = node
        }
        val rows = if (loose.isEmpty()) maxRows
                   else maxRows + (loose.size + groups.size - 1) / groups.size

        val edges = ArrayList<PlacedEdge>()
        d.edges.forEach { e ->
            val from = byId[e.from]
            val to = byId[e.to]
            if (from != null && to != null) {
                edges.add(PlacedEdge(from, to, e.label, false, e.dashed, e.arrow))
            }
        }

        return Placement(
            nodes = nodes,
            edges = edges,
            cols = groups.size,
            rows = rows,
            title = d.title,
            groups = groups.map { PlacedGroup(it.id, it.title, it.subtitle, colorOf(it.color)) },
            note = d.note,
            badges = d.badges
        )
    }

    /** 面向复制/朗读的纯文本：一行一条边。 */
    fun toPlainText(d: Diagram): String = buildString {
        appendLine(if (d.title.isBlank()) "${d.kind}:" else "${d.title}:")
        if (d.edges.isEmpty()) {
            d.nodes.filterNot { it in d.groups.map { g -> g.id } }
                .forEach { id -> appendLine("• ${d.labels[id] ?: id}") }
        } else {
            d.edges.forEach { e ->
                append("• ${d.labels[e.from] ?: e.from} ")
                if (e.label.isNotBlank()) append("-- ${e.label} --> ")
                else if (!e.arrow) append("--- ")
                else if (e.dashed) append("-.-> ")
                else append("--> ")
                appendLine(d.labels[e.to] ?: e.to)
            }
        }
        if (d.note.isNotBlank()) appendLine(d.note)
        if (d.badges.isNotEmpty()) appendLine(d.badges.joinToString(" · "))
    }.trim()
}

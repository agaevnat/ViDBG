package org.vidbg.canvas

import com.intellij.icons.AllIcons
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueKind
import org.vidbg.graph.CanvasModel
import org.vidbg.graph.RootKey
import org.vidbg.graph.CanvasObject
import org.vidbg.graph.CanvasSlot
import org.vidbg.snapshot.Change
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.FontMetrics
import java.awt.GradientPaint
import java.awt.Paint
import java.awt.Point
import java.awt.Rectangle
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// The canvas's geometry: what's measured, how cards, rows and arrows are fitted and placed. Built
// once per layout; GraphCanvas only paints it and routes the mouse to it.

private const val MAX_GRID_COLUMNS = 8

/** Everything measured: fonts, their metrics and every size, already scaled for the current IDE zoom. */
internal class Metrics(component: JComponent) {
    val nameFont = JBUI.Fonts.smallFont()
    val typeFont = JBUI.Fonts.smallFont()
    val valueFont = JBUI.Fonts.label().biggerOn(2f).asBold()
    val addressFont = JBUI.Fonts.miniFont()
    val titleFont = JBUI.Fonts.smallFont().asBold()
    val rowFont = JBUI.Fonts.label()
    val nameMetrics: FontMetrics = component.getFontMetrics(nameFont)
    val typeMetrics: FontMetrics = component.getFontMetrics(typeFont)
    val valueMetrics: FontMetrics = component.getFontMetrics(valueFont)
    val addressMetrics: FontMetrics = component.getFontMetrics(addressFont)
    val titleMetrics: FontMetrics = component.getFontMetrics(titleFont)
    val rowMetrics: FontMetrics = component.getFontMetrics(rowFont)

    val pad = JBUI.scale(8)
    val gap = JBUI.scale(10)
    val columnGap = JBUI.scale(64)
    val sectionGap = JBUI.scale(14)
    val minWidth = JBUI.scale(100)
    val maxWidth = JBUI.scale(250)
    val badge = JBUI.scale(6)
    val badgeGap = JBUI.scale(4)
    val anchor = JBUI.scale(7)
    val dragThreshold = JBUI.scale(4)
    val arc = JBUIScale.scale(12f)
    val arrow = JBUIScale.scale(7f)
    val selectionGap = JBUIScale.scale(3f)

    /** The chevron icon — already scaled by the platform, like every icon. */
    val chevron = AllIcons.General.ChevronRight.iconWidth
    val chevronSlop = JBUI.scale(3)

    val rowHeight = max(nameMetrics.height, rowMetrics.height) + JBUI.scale(4)
    val rowGap = JBUI.scale(6)
    val rowInset = JBUI.scale(3)
    val bar = JBUI.scale(3)
    val barInset = JBUI.scale(4)
    val cellPad = JBUI.scale(6)
    val bodyPad = JBUI.scale(4)
    val dividerHeight = max(1, JBUI.scale(1))
    val maxNameColumn = JBUI.scale(90)

    /** Half the widest edge stroke, rounded up: what a curve's geometric bounds leave out. */
    val edgeMargin = JBUI.scale(3)

    /** What a card's paint reaches past its rectangle: the selection ring. */
    val cardMargin = JBUI.scale(6)

    /** The header: all of a collapsed card, the top of an expanded one. */
    val cardHeight = pad + nameMetrics.height + valueMetrics.height + addressMetrics.height + pad / 2

    val borderStroke = BasicStroke(JBUIScale.scale(1.5f))
    val dashedStroke = BasicStroke(
        JBUIScale.scale(1.5f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f,
        floatArrayOf(JBUIScale.scale(4f), JBUIScale.scale(3f)), 0f,
    )
    val selectionStroke = BasicStroke(JBUIScale.scale(2f))
    val edgeStroke = BasicStroke(JBUIScale.scale(1.2f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    val highlightedEdgeStroke = BasicStroke(JBUIScale.scale(2f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)

    /** The outline a selected arrow gets — the same focus color as a selected card's ring. */
    val edgeHaloStroke = BasicStroke(JBUIScale.scale(5f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
}

/** A card header's text. [fitted] cuts it to a card's width and measures what's right-aligned — once, at layout time. */
internal class Face(
    val name: String,
    val type: String,
    val value: String,
    val address: String,
    val kind: ValueKind,
    val change: Change?,
    /** A reference: [value] is the address it points to, and an arrow leaves the card. */
    val reference: Boolean,
    /** Has a chevron before its name. */
    val expandable: Boolean,
    val typeWidth: Int = 0,
    val addressWidth: Int = 0,
    val storage: Storage = Storage.LOCAL,
) {
    /** The card's colors: its value's kind — unless it's a static field or a global, which stand out as such. */
    val palette: CardStyle.Palette get() = CardStyle.palette(kind, storage)

    private fun leadWidth(m: Metrics): Int {
        val chevron = if (expandable) m.chevron + m.badgeGap else 0
        val badge = if (change == Change.ADDED || change == Change.CHANGED) m.badge + m.badgeGap else 0
        return chevron + badge
    }

    /** Wide enough for all its text, within [Metrics.minWidth]..[Metrics.maxWidth]. */
    fun width(m: Metrics): Int {
        val top = leadWidth(m) + m.nameMetrics.stringWidth(name) + m.gap + m.typeMetrics.stringWidth(type)
        val content = maxOf(top, m.valueMetrics.stringWidth(value), m.addressMetrics.stringWidth(address))
        return (content + 2 * m.pad).coerceIn(m.minWidth, m.maxWidth)
    }

    /**
     * Cut to [width]: what doesn't fit — only possible at the maximum width — ends in an ellipsis.
     * On the top row the type keeps whatever the name leaves free, and at least half the row.
     */
    fun fitted(width: Int, m: Metrics): Face {
        val inner = width - 2 * m.pad
        val row = inner - leadWidth(m) - m.gap
        val type = ellipsize(type, max(row - m.nameMetrics.stringWidth(name), row / 2), m.typeMetrics)
        val typeWidth = m.typeMetrics.stringWidth(type)
        val address = ellipsize(address, inner, m.addressMetrics)
        return Face(
            ellipsize(name, row - typeWidth, m.nameMetrics), type,
            ellipsize(value, inner, m.valueMetrics), address,
            kind, change, reference, expandable, typeWidth, m.addressMetrics.stringWidth(address), storage,
        )
    }
}

/**
 * One field or element of an expanded card, fitted and placed at layout time: [x], [y] are
 * relative to the card, so a moved card takes its rows along untouched. [valueX] is relative to
 * the row. [target] indexes the model's objects when the row is a pointer drawn as an arrow.
 * [index]: its place among the card's rows — the field's, the same layout after layout and pause
 * after pause (a class's fields keep their order; an element's is its index).
 */
internal class Row(
    val index: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val name: String,
    val value: String,
    val type: String,
    val valueX: Int,
    val typeWidth: Int,
    val kind: ValueKind,
    val change: Change?,
    val identity: ObjectIdentity?,
    val target: Int,
    val tooltip: String,
    /** A map entry's pointer key: its arrow, which leaves by the card's left side. */
    val keyTarget: Int = -1,
    /** Instead of [target]: the root card it points at (see [CanvasSlot.targetCard]). */
    val targetCard: Int = -1,
) {
    /** Its value's kind — or, pointing at a global or static variable, that one's warning colors. */
    val palette: CardStyle.Palette get() = CardStyle.palette(kind, identity?.storage ?: Storage.LOCAL)
}

/**
 * A laid-out card; its shape and gradients are rebuilt only when it moves. [key]: the identity of
 * the object the card shows or references, or the card itself for a plain value. [placeKey]: what
 * a moved card's place is remembered under — the same card in the same scene on a later pause.
 * [rows]: the fields shown while [expanded].
 */
internal class Box(
    rect: Rectangle,
    val face: Face,
    val key: Any,
    val placeKey: Any,
    val identity: ObjectIdentity?,
    val tooltip: String,
    val expandable: Boolean,
    val expanded: Boolean,
    val rows: List<Row>,
    m: Metrics,
) {
    var rect = rect
        private set

    /** Its height in the stack ([CanvasLayout.boxes]' order): a higher one is drawn over a lower one. */
    var z = 0

    /** Every edge touching this card — all that a move of it has to reroute. */
    val edges = ArrayList<Edge>(2)

    lateinit var shape: RoundRectangle2D.Float
        private set
    lateinit var fill: Paint
        private set
    lateinit var border: Paint
        private set

    init {
        build(m)
    }

    fun moveTo(x: Int, y: Int, m: Metrics) {
        rect = Rectangle(x, y, rect.width, rect.height)
        build(m)
    }

    fun chevronY(m: Metrics): Int = rect.y + m.pad + (m.nameMetrics.height - m.chevron) / 2

    fun chevronContains(point: Point, m: Metrics): Boolean {
        if (!expandable) return false
        val x = rect.x + m.pad
        val y = chevronY(m)
        return point.x in x - m.chevronSlop..x + m.chevron + m.chevronSlop && point.y in y - m.chevronSlop..y + m.chevron + m.chevronSlop
    }

    fun rowAt(point: Point, m: Metrics): Row? {
        if (rows.isEmpty()) return null
        val x = point.x - rect.x
        val y = point.y - rect.y
        return rows.firstOrNull { x >= it.x && x < it.x + it.width && y >= it.y && y < it.y + m.rowHeight }
    }

    private fun build(m: Metrics) {
        shape =RoundRectangle2D.Float(rect.x + 0.5f, rect.y + 0.5f, rect.width - 1f, rect.height - 1f, m.arc, m.arc)
        val palette = face.palette
        val x0 = rect.x.toFloat()
        val y0 = rect.y.toFloat()
        val x1 = rect.maxX.toFloat()
        val y1 = rect.maxY.toFloat()
        fill = GradientPaint(x0, y0, palette.fillStart, x1, y1, palette.fillEnd)
        border = GradientPaint(x0, y0, palette.start, x1, y1, palette.end)
    }
}

/**
 * A reference drawn from [from] — or from its [row], when the pointer is a field of an expanded
 * card — to [to], [route]d again, in place, only when one of its cards moves. It enters the
 * target at its header. From a card it leaves by the side facing the target: an S-curve right or
 * left when the cards are apart horizontally, down or up when only vertically. A row always
 * leaves sideways, level with itself. Cards that overlap — or a self reference — get a loop out
 * to the right instead. The gradient picks up where the source's color ends and runs into where
 * the target's begins; the arrowhead follows the final tangent.
 *
 * [fromLeft]: a map entry's key, whose row also has its value's arrow on the right — it leaves by
 * the left side instead, looping out left and into the target's left side unless that lies left.
 */
internal class Edge(val from: Box, val to: Box, val row: Row?, m: Metrics, private val fromLeft: Boolean = false) {
    val curve = Path2D.Float()
    val head = Path2D.Float()
    val headColor: Color = to.face.palette.start
    private val startColor: Color = (row?.palette ?: from.face.palette).end

    /** A pointer — a root reference or a field — leaves from a dot on the border; an object's summary arrows don't. */
    val anchored = row != null || from.face.reference

    lateinit var paint: Paint
        private set

    /** Where it leaves — where an anchor dot goes. */
    var startX = 0
        private set
    var startY = 0
        private set

    /** Everything it covers, stroke and anchor included — to skip it when outside the repaint clip. */
    var bounds = Rectangle()
        private set

    init {
        route(m)
    }

    fun route(m: Metrics) {
        val a = from.rect
        val b = to.rect
        val rowY = row?.let { a.y + it.y + m.rowHeight / 2f }
        val entryY = b.y + min(b.height, m.cardHeight) / 2f
        val sx: Float
        val sy: Float
        val ex: Float
        val ey: Float
        val c1x: Float
        val c1y: Float
        val c2x: Float
        val c2y: Float
        when {
            fromLeft && rowY != null -> {
                sx = a.x.toFloat()
                sy = rowY
                ey = entryY
                if (b.maxX < a.x) {
                    ex = b.maxX.toFloat()
                    val half = (sx - ex) / 2
                    c1x = sx - half
                    c2x = ex + half
                } else {
                    ex = b.x.toFloat()
                    c1x = min(sx, ex) - m.columnGap * 0.8f
                    c2x = c1x
                }
                c1y = sy
                c2y = ey
            }
            b.x > a.maxX || b.maxX < a.x -> {
                val right = b.x > a.maxX
                sx = (if (right) a.maxX else a.x.toDouble()).toFloat()
                ex = (if (right) b.x.toDouble() else b.maxX).toFloat()
                sy = rowY ?: a.centerY.toFloat()
                ey = entryY
                val half = (ex - sx) / 2
                c1x = sx + half
                c1y = sy
                c2x = ex - half
                c2y = ey
            }
            rowY == null && (b.y > a.maxY || b.maxY < a.y) -> {
                val down = b.y > a.maxY
                sx = a.centerX.toFloat()
                ex = b.centerX.toFloat()
                sy = (if (down) a.maxY else a.y.toDouble()).toFloat()
                ey = (if (down) b.y.toDouble() else b.maxY).toFloat()
                val half = (ey - sy) / 2
                c1x = sx
                c1y = sy + half
                c2x = ex
                c2y = ey - half
            }
            else -> {
                val reach = m.columnGap * 0.8f
                sx = a.maxX.toFloat()
                ex = b.maxX.toFloat()
                if (from === to && rowY == null) {
                    sy = a.y + a.height * 0.3f
                    ey = a.y + a.height * 0.7f
                    c1y = sy - a.height * 0.4f
                    c2y = ey + a.height * 0.4f
                } else {
                    sy = rowY ?: a.centerY.toFloat()
                    ey = entryY
                    c1y = sy
                    c2y = ey
                }
                c1x = max(sx, ex) + reach
                c2x = c1x
            }
        }
        curve.reset()
        curve.moveTo(sx, sy)
        curve.curveTo(c1x, c1y, c2x, c2y, ex, ey)
        startX = sx.roundToInt()
        startY = sy.roundToInt()

        val dx = ex - c2x
        val dy = ey - c2y
        val length = hypot(dx, dy).takeIf { it > 0f } ?: 1f
        val ux = dx / length
        val uy = dy / length
        val size = m.arrow
        head.reset()
        head.moveTo(ex, ey)
        head.lineTo(ex - ux * size - uy * size * 0.5f, ey - uy * size + ux * size * 0.5f)
        head.lineTo(ex - ux * size + uy * size * 0.5f, ey - uy * size - ux * size * 0.5f)
        head.closePath()

        // A near-zero span (a tight self loop) has no direction for a gradient.
        paint = if (hypot(ex - sx, ey - sy) >= 1f) GradientPaint(sx, sy, startColor, ex, ey, headColor) else headColor

        bounds = curve.bounds.union(head.bounds).apply { grow(m.edgeMargin + m.anchor, m.edgeMargin + m.anchor) }
    }
}

internal class Title(val text: String, val x: Int, val baseline: Int)

/** An expanded card's body: its rows, and the width and height it needs below the header. */
private class Body(val rows: List<Row>, val width: Int, val height: Int)

internal class CanvasLayout(
    /** In paint order: later cards are drawn over — and hit before — earlier ones; arrows go with their cards. */
    private val boxList: MutableList<Box>,
    val edges: List<Edge>,
    val size: Dimension,
    val metrics: Metrics,
) {
    val boxes: List<Box> get() = boxList

    /** Above every card's [Box.z]: what a raised card gets — no renumbering the rest. */
    private var top = 0

    init {
        stacked()
    }

    /** On top of every other card, its arrows with it — and stays there: selected, or dragged. */
    fun raise(box: Box) {
        if (boxList.remove(box)) {
            boxList += box
            box.z = top++
        }
    }

    /** Stacked as [rank] says, lowest first; equal ranks keep their laid-out order. */
    fun restack(rank: (Box) -> Int) {
        boxList.sortBy(rank)
        stacked()
    }

    /** Each card's [Box.z] its place in the stack. */
    private fun stacked() {
        boxList.forEachIndexed { i, box -> box.z = i }
        top = boxList.size
    }

    /**
     * Moves [box] and reroutes its edges; returns the area to repaint — where they were and are now.
     * Kept within the canvas — but past its left edge when not [keepIn]: on its way into the pool.
     */
    fun move(box: Box, x: Int, y: Int, keepIn: Boolean = true): Rectangle {
        val dirty = Rectangle(box.rect)
        for (edge in box.edges) dirty.add(edge.bounds)
        box.moveTo(if (keepIn) max(0, x) else x, max(0, y), metrics)
        dirty.add(box.rect)
        for (edge in box.edges) {
            edge.route(metrics)
            dirty.add(edge.bounds)
        }
        dirty.grow(metrics.cardMargin, metrics.cardMargin)
        size.width = max(size.width, box.rect.x + box.rect.width + metrics.columnGap)
        size.height = max(size.height, box.rect.y + box.rect.height + metrics.pad)
        return dirty
    }

    companion object {
        /**
         * Roots where the user put them ([moved]: dropped from the pool, or moved since); any other
         * (put here by a double click) down the left side, in its order, at the first free place —
         * no section titles: the pool has them. Each object next to the card that reached it first, wherever that card is:
         * a step to its right, level with it — several, one under another — the first free place at or
         * below that level. Breadth-first order puts the reaching card earlier, so it's always placed already.
         *
         * Each card is as wide as its text, capped (see [Face.width]); the tooltip has what the cap
         * cuts. The step right, though, is fixed — the maximum width: one card growing or shrinking
         * never shifts the cards beside it.
         *
         * A card the user [moved] goes where it was left; one not moved follows the card it hangs off,
         * to the next layout. Expanding a card rearranges nothing: places are taken by cards as if
         * collapsed, an expanded card's body overlapping what lies below.
         */
        fun of(model: CanvasModel, m: Metrics, moved: Map<Any, Point>, expanded: Set<ObjectIdentity>): CanvasLayout {
            val cards = model.sections.flatMap { it.slots }
            val cardFaces = cards.map(::faceOf)
            val step = m.maxWidth + m.columnGap

            val boxes = ArrayList<Box>(cards.size + model.objects.size)
            /** Places taken so far, every card's as if collapsed: where no later card goes. */
            val taken = ArrayList<Rectangle>(cards.size + model.objects.size)
            val keys = ArrayList<RootKey>(cards.size)
            model.sections.forEachIndexed { section, it -> it.slots.mapTo(keys) { slot -> RootKey(section, slot.name) } }
            // Those put somewhere first, then the rest around them.
            val rootRects = arrayOfNulls<Rectangle>(cards.size)
            for (put in booleanArrayOf(true, false)) {
                cards.indices.forEach { i ->
                    val at = moved[keys[i]]
                    if ((at != null) != put) return@forEach
                    val width = cardFaces[i].width(m)
                    val spot = if (at != null) Rectangle(at.x, at.y, width, m.cardHeight + m.gap) else Rectangle(m.pad, m.pad, width, m.cardHeight + m.gap).also { settle(it, taken) }
                    taken += spot
                    rootRects[i] = Rectangle(spot.x, spot.y, width, m.cardHeight)
                }
            }
            val cardBoxes = cards.mapIndexed { i, card ->
                val rect = rootRects[i]!!
                // A plain variable is keyed by its own memory: what pointers to it point at, for highlighting.
                Box(
                    rect, cardFaces[i].fitted(rect.width, m), card.identity ?: card.self ?: card, keys[i],
                    card.identity, tooltipOf(card), expandable = false, expanded = false, rows = emptyList(), m,
                ).also { boxes += it }
            }

            val objectBoxes = ArrayList<Box>(model.objects.size)
            for (obj in model.objects) {
                // Unread till expanded (on demand): expandable all the same — expanding it is what reads it.
                val expandable = obj.fields.isNotEmpty() || obj.pending
                val open = obj.fields.isNotEmpty() && obj.identity in expanded
                val face = faceOf(obj, expandable)
                val headerWidth = face.width(m)
                val body = if (open) bodyOf(obj, headerWidth, m) else null
                val width = body?.width ?: headerWidth
                val height = m.cardHeight + (body?.height ?: 0)

                // A step right of the card that reached it, level with its header, expanded or not —
                // never with the row leading here, which exists only while that card is expanded:
                // expanding it mustn't move its children. Taken there: below what took it.
                val parent = if (obj.fromCard >= 0) cardBoxes[obj.fromCard].rect else objectBoxes[obj.fromObject].rect
                val spot = Rectangle(parent.x + step, parent.y, width, m.cardHeight + m.gap)
                settle(spot, taken)
                val box = Box(
                    placed(Rectangle(spot.x, spot.y, width, height), moved[obj.identity]), face.fitted(width, m), obj.identity, obj.identity, obj.identity,
                    tooltipOf(obj), expandable, open, body?.rows.orEmpty(), m,
                )
                // Where it is — its own place, if moved: as if collapsed, its body free to overlap what's below.
                taken += Rectangle(box.rect.x, box.rect.y, width, m.cardHeight + m.gap)
                objectBoxes += box
                boxes += box
            }

            val edges = ArrayList<Edge>()
            fun connect(from: Box, to: Box, row: Row?, fromLeft: Boolean = false) {
                val edge = Edge(from, to, row, m, fromLeft)
                edges += edge
                from.edges += edge
                if (to !== from) to.edges += edge
            }
            cards.forEachIndexed { index, card ->
                if (card.target >= 0) connect(cardBoxes[index], objectBoxes[card.target], null)
                if (card.targetCard >= 0) connect(cardBoxes[index], cardBoxes[card.targetCard], null)
            }
            model.objects.forEachIndexed { index, obj ->
                val box = objectBoxes[index]
                if (box.expanded) {
                    for (row in box.rows) {
                        if (row.target >= 0) connect(box, objectBoxes[row.target], row)
                        if (row.keyTarget >= 0) connect(box, objectBoxes[row.keyTarget], row, fromLeft = true)
                        if (row.targetCard >= 0) connect(box, cardBoxes[row.targetCard], row)
                    }
                } else {
                    // Collapsed: one arrow per object (or root card) its hidden fields and keys point to, from the card itself.
                    val targets = LinkedHashSet<Box>()
                    for (field in obj.fields) {
                        if (field.target >= 0) targets += objectBoxes[field.target]
                        if (field.keyTarget >= 0) targets += objectBoxes[field.keyTarget]
                        if (field.targetCard >= 0) targets += cardBoxes[field.targetCard]
                    }
                    for (target in targets) connect(box, target, null)
                }
            }

            // Room on the right for edges looping back from the last column.
            val width = (boxes.maxOfOrNull { it.rect.x + it.rect.width } ?: 0) + m.columnGap
            val height = (boxes.maxOfOrNull { it.rect.y + it.rect.height } ?: 0) + m.pad
            return CanvasLayout(boxes, edges, Dimension(width, height), m)
        }

        private fun placed(home: Rectangle, at: Point?): Rectangle =
            if (at == null) home else Rectangle(at.x, at.y, home.width, home.height)

        /** [spot] moved down past every place [taken] it overlaps — to the first free one at or below where it was. */
        private fun settle(spot: Rectangle, taken: List<Rectangle>) {
            var moved = true
            while (moved) {
                moved = false
                for (place in taken) {
                    if (place.intersects(spot)) {
                        spot.y = place.y + place.height
                        moved = true
                    }
                }
            }
        }

        /**
         * Elements that are all plain values (no pointer among them) pack into a grid, row after
         * row — dense, like the memory they sit in. Anything else is a list, one line per field or
         * element: name, value, type.
         */
        private fun bodyOf(obj: CanvasObject, headerWidth: Int, m: Metrics): Body =
            if (obj.indexed && obj.fields.none { it.target >= 0 || it.keyTarget >= 0 || it.targetCard >= 0 }) gridBody(obj.fields, headerWidth, m) else listBody(obj.fields, obj.indexed, headerWidth, m)

        private fun listBody(fields: List<CanvasSlot>, indexed: Boolean, headerWidth: Int, m: Metrics): Body {
            val names = fields.map { rowName(it, indexed) }
            val values = fields.map(::shownValue)
            val types = fields.map { shortType(it.identity?.typeName ?: it.type) }
            val nameColumn = min(names.maxOf(m.nameMetrics::stringWidth), m.maxNameColumn)
            val valueX = m.bar + m.rowGap + nameColumn + m.rowGap
            val content = valueX + values.maxOf(m.rowMetrics::stringWidth) + m.rowGap + types.maxOf(m.typeMetrics::stringWidth)
            val width = max(headerWidth, content + 2 * m.pad).coerceIn(m.minWidth, m.maxWidth)
            val inner = width - 2 * m.pad
            val rows = fields.mapIndexed { index, field ->
                val type = ellipsize(types[index], inner / 3, m.typeMetrics)
                val typeWidth = m.typeMetrics.stringWidth(type)
                val valueRoom = inner - valueX - (if (type.isEmpty()) 0 else typeWidth + m.rowGap)
                Row(
                    index, m.pad, m.cardHeight + m.bodyPad + index * m.rowHeight, inner,
                    ellipsize(names[index], nameColumn, m.nameMetrics), ellipsize(values[index], valueRoom, m.rowMetrics), type,
                    valueX, typeWidth, field.kind, field.change, field.identity, field.target, tooltipOf(field), field.keyTarget, field.targetCard,
                )
            }
            return Body(rows, width, 2 * m.bodyPad + fields.size * m.rowHeight)
        }

        private fun gridBody(fields: List<CanvasSlot>, headerWidth: Int, m: Metrics): Body {
            val names = fields.map { rowName(it, indexed = true) }
            val values = fields.map(::shownValue)
            val valueX = m.bar + m.rowGap + names.maxOf(m.nameMetrics::stringWidth) + m.rowGap / 2
            val maxInner = m.maxWidth - 2 * m.pad
            val cell = min(valueX + values.maxOf(m.rowMetrics::stringWidth) + m.cellPad, maxInner)
            val columns = minOf(maxInner / cell, MAX_GRID_COLUMNS, fields.size)
            val width = max(headerWidth, columns * cell + 2 * m.pad).coerceIn(m.minWidth, m.maxWidth)
            val rows = fields.mapIndexed { index, field ->
                Row(
                    index, m.pad + index % columns * cell, m.cardHeight + m.bodyPad + index / columns * m.rowHeight, cell - m.cellPad,
                    names[index], ellipsize(values[index], cell - m.cellPad - valueX, m.rowMetrics), "",
                    valueX, 0, field.kind, field.change, field.identity, field.target, tooltipOf(field),
                )
            }
            val lines = (fields.size + columns - 1) / columns
            return Body(rows, width, 2 * m.bodyPad + lines * m.rowHeight)
        }
    }
}

/** `0` → `[0]`: elements read as indices; `[0]` and field names stay as they are. */
private fun rowName(slot: CanvasSlot, indexed: Boolean): String =
    if (indexed && slot.name.all(Char::isDigit)) "[${slot.name}]" else slot.name

/**
 * A pointer shows the address it holds; so does an object with no text of its own. Anything else,
 * its value. A map entry leads with its key.
 */
private fun shownValue(slot: CanvasSlot): String {
    val address = slot.identity?.label
    val value = slot.value.trim()
    val shown = if (address != null && (slot.target >= 0 || slot.targetCard >= 0 || value.isEmpty())) address else value
    return slot.key?.let { "${it.trim()} → $shown" } ?: shown
}

private fun faceOf(slot: CanvasSlot): Face {
    val value = shownValue(slot)
    // The corner: where the value itself lives (native `&x`), else a plain object value's (a String's) own
    // address — never repeating the value when that already is the address.
    val address = (slot.address ?: slot.identity?.label).takeIf { it != value }.orEmpty()
    return Face(
        name = slot.name, type = shortType(slot.identity?.typeName ?: slot.type), value = value, address = address,
        kind = slot.kind, change = slot.change, reference = slot.target >= 0 || slot.targetCard >= 0, expandable = false,
        // Its own storage first; else, a pointer to a global or static variable warns like it.
        storage = slot.storage.takeIf { it != Storage.LOCAL } ?: slot.identity?.storage ?: Storage.LOCAL,
    )
}

private fun faceOf(obj: CanvasObject, expandable: Boolean): Face {
    val type = shortType(obj.identity.typeName)
    // A plain object has no value text of its own (a collection has `size = 3`): its class name stands in.
    // Nameless — unless it's a global or static variable's own memory, which it's named and tinted as.
    return Face(
        name = obj.identity.name.orEmpty(), type = type, value = obj.value.trim().ifEmpty { type },
        address = obj.identity.label, kind = obj.kind, change = obj.change, reference = false, expandable = expandable,
        storage = obj.identity.storage,
    )
}

private fun tooltipOf(slot: CanvasSlot): String =
    listOfNotNull(slot.name, slot.identity?.typeName ?: slot.type, shownValue(slot).ifEmpty { null }).joinToString("  ·  ")

private fun tooltipOf(obj: CanvasObject): String =
    listOfNotNull(obj.identity.typeName, obj.value.trim().ifEmpty { null }, obj.identity.label.ifEmpty { null }).joinToString("  ·  ")

/** `java.util.ArrayList@1508` → `ArrayList`: the id is on the card already, the package is noise. */
internal fun shortType(type: String?): String = type?.substringBefore('@')?.substringAfterLast('.').orEmpty()

/** Cut to [width] pixels with an ellipsis, measuring char by char — one pass, no repeated full-string measuring. */
private fun ellipsize(text: String, width: Int, metrics: FontMetrics): String {
    if (metrics.stringWidth(text) <= width) return text
    val budget = width - metrics.stringWidth(ELLIPSIS)
    if (budget <= 0) return ""
    var used = 0
    var end = 0
    while (end < text.length) {
        val next = used + metrics.charWidth(text[end])
        if (next > budget) break
        used = next
        end++
    }
    return text.substring(0, end) + ELLIPSIS
}

private const val ELLIPSIS = "…"

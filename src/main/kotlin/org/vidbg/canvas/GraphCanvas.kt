package org.vidbg.canvas

import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueKind
import org.vidbg.graph.CanvasCard
import org.vidbg.graph.CanvasModel
import org.vidbg.graph.CanvasObject
import org.vidbg.snapshot.Change
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.FontMetrics
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Paint
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The scene as cards and arrows: roots in a column on the left, grouped by section, then the
 * objects they reach in columns by depth. Everything geometric — card shapes, gradients, curves,
 * arrowheads, fitted strings — is built once per layout (per model, theme or scale change);
 * painting, which runs on every scroll, hover and click, only draws what intersects the clip.
 *
 * Cards can be dragged. A drag rebuilds only the moved card and its own arrows and repaints only
 * the area they cover; where the card was left is remembered per scene, so the arrangement
 * survives stepping.
 */
class GraphCanvas : JComponent() {
    /** A card was clicked: the identity of the object it shows or references, null for a plain value or empty space. */
    var onSelect: ((ObjectIdentity?) -> Unit)? = null

    private var model = CanvasModel.EMPTY
    private var layout = CanvasLayout.of(model, Metrics(this), moved = emptyMap())

    /** The selected card's key: the identity of its object, or the card itself for a plain value. */
    private var selected: Any? = null

    /**
     * Where the user left cards, per scene ([CanvasModel.sceneKey]), by [Box.placeKey]. In
     * unscaled units, so a change of IDE zoom keeps the arrangement. Most recent scenes kept.
     */
    private val moved = object : LinkedHashMap<Any, HashMap<Any, Point>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, HashMap<Any, Point>>) = size > REMEMBERED_SCENES
    }

    private var drag: Drag? = null

    init {
        isOpaque = true
        autoscrolls = true // keeps drag events coming while the mouse is past the viewport, so it can scroll along
        toolTipText = "" // registers with the tooltip manager; the text comes per point from getToolTipText(event)
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val box = layout.hit(e.point)
                selected = box?.key
                repaint()
                onSelect?.invoke(box?.identity)
                drag = box?.let { Drag(it, e.x - it.rect.x, e.y - it.rect.y, e.point) }
            }

            override fun mouseDragged(e: MouseEvent) {
                val drag = drag ?: return
                // A click that wobbles a pixel or two is still a click, not a move.
                if (!drag.moving) {
                    if (abs(e.x - drag.origin.x) + abs(e.y - drag.origin.y) < layout.metrics.dragThreshold) return
                    drag.moving = true
                    layout.raise(drag.box)
                }
                val width = layout.size.width
                val height = layout.size.height
                repaint(layout.move(drag.box, e.x - drag.dx, e.y - drag.dy))
                // Dragged past the edge: the scroll pane must learn the canvas grew before it can scroll there.
                if (layout.size.width != width || layout.size.height != height) revalidate()
                scrollRectToVisible(Rectangle(e.x, e.y, 1, 1))
            }

            override fun mouseReleased(e: MouseEvent) {
                val drag = drag ?: return
                this@GraphCanvas.drag = null
                if (!drag.moving) return
                model.sceneKey?.let { scene ->
                    val scale = JBUIScale.scale(1f)
                    val at = Point((drag.box.rect.x / scale).roundToInt(), (drag.box.rect.y / scale).roundToInt())
                    moved.getOrPut(scene) { HashMap() }[drag.box.placeKey] = at
                }
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
    }

    fun setModel(model: CanvasModel) {
        // The same scene re-shown (its referrers arrived) comes with the very same model.
        if (model === this.model) return
        this.model = model
        relayout()
    }

    /** From outside (the inspector): select the card showing [identity] and scroll it into view. */
    fun select(identity: ObjectIdentity?) {
        selected = identity
        identity?.let(layout::rectOf)?.let(::scrollRectToVisible)
        repaint()
    }

    // Fonts and scale follow the theme and IDE zoom: measure again on every change.
    override fun updateUI() {
        super.updateUI()
        relayout()
    }

    override fun getPreferredSize(): Dimension = layout.size

    override fun getToolTipText(event: MouseEvent): String? = if (drag?.moving == true) null else layout.hit(event.point)?.tooltip

    private fun relayout() {
        drag = null
        val scale = JBUIScale.scale(1f)
        val scenePlaces = model.sceneKey?.let(moved::get).orEmpty()
        val places = scenePlaces.mapValues { (_, at) -> Point((at.x * scale).roundToInt(), (at.y * scale).roundToInt()) }
        layout = CanvasLayout.of(model, Metrics(this), places)
        revalidate()
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g)
            GraphicsUtil.setupAntialiasing(g)
            val clip = g.clipBounds ?: Rectangle(size)
            g.color = CardStyle.canvasBackground
            g.fill(clip)
            val m = layout.metrics

            g.font = m.titleFont
            g.color = CardStyle.secondary
            for (title in layout.titles) g.drawString(title.text, title.x, title.baseline)

            // Edges under the cards: an arrow ends at a card's border, not across its text.
            for (edge in layout.edges) {
                if (!clip.intersects(edge.bounds)) continue
                val highlighted = selected != null && (edge.from.key == selected || edge.to.key == selected)
                g.paint = edge.paint
                g.stroke = if (highlighted) m.highlightedEdgeStroke else m.edgeStroke
                g.draw(edge.curve)
                g.color = edge.headColor
                g.fill(edge.head)
            }
            for (box in layout.boxes) {
                if (clip.intersects(box.rect)) paintBox(g, box, box.key == selected, m)
            }
            // Anchors over the cards: a dot on the border where a reference leaves its card.
            for (edge in layout.edges) {
                if (!edge.from.face.reference || !clip.intersects(edge.bounds)) continue
                g.color = CardStyle.palette(edge.from.face.kind).accent
                g.fillOval(edge.startX - m.anchor / 2, edge.startY - m.anchor / 2, m.anchor, m.anchor)
            }
        } finally {
            g.dispose()
        }
    }

    private fun paintBox(g: Graphics2D, box: Box, isSelected: Boolean, m: Metrics) {
        val r = box.rect
        val face = box.face
        val removed = face.change == Change.REMOVED
        val composite = g.composite
        if (removed) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.45f)

        val palette = CardStyle.palette(face.kind)
        g.paint = box.fill
        g.fill(box.shape)
        g.paint = box.border
        g.stroke = if (removed) m.dashedStroke else m.borderStroke
        g.draw(box.shape)
        if (isSelected) {
            g.color = CardStyle.selection
            g.stroke = m.selectionStroke
            val grow = m.selectionGap
            g.draw(RoundRectangle2D.Float(r.x - grow, r.y - grow, r.width + 2 * grow, r.height + 2 * grow, m.arc + grow, m.arc + grow))
        }

        val left = r.x + m.pad
        val right = r.x + r.width - m.pad
        val topBaseline = r.y + m.pad + m.nameMetrics.ascent
        var nameX = left
        val badge = when (face.change) {
            Change.ADDED -> CardStyle.added
            Change.CHANGED -> CardStyle.changed
            else -> null
        }
        if (badge != null) {
            g.color = badge
            g.fillOval(left, topBaseline - m.nameMetrics.ascent / 2 - m.badge / 2, m.badge, m.badge)
            nameX += m.badge + m.badgeGap
        }
        g.font = m.nameFont
        g.color = CardStyle.foreground
        g.drawString(face.name, nameX, topBaseline)
        g.font = m.typeFont
        g.color = palette.accent
        g.drawString(face.type, right - face.typeWidth, topBaseline)

        g.font = m.valueFont
        g.color = palette.value
        g.drawString(face.value, left, r.y + m.pad + m.nameMetrics.height + m.valueMetrics.ascent)

        g.font = m.addressFont
        g.color = CardStyle.secondary
        g.drawString(face.address, right - face.addressWidth, r.y + r.height - m.pad / 2 - m.addressMetrics.descent)
        g.composite = composite
    }
}

/** A drag in progress: the card, where in it the mouse grabbed it, and where the press was. */
private class Drag(val box: Box, val dx: Int, val dy: Int, val origin: Point) {
    var moving = false
}

/** Everything measured: fonts, their metrics and every size, already scaled for the current IDE zoom. */
private class Metrics(component: JComponent) {
    val nameFont = JBUI.Fonts.smallFont()
    val typeFont = JBUI.Fonts.smallFont()
    val valueFont = JBUI.Fonts.label().biggerOn(2f).asBold()
    val addressFont = JBUI.Fonts.miniFont()
    val titleFont = JBUI.Fonts.smallFont().asBold()
    val nameMetrics: FontMetrics = component.getFontMetrics(nameFont)
    val typeMetrics: FontMetrics = component.getFontMetrics(typeFont)
    val valueMetrics: FontMetrics = component.getFontMetrics(valueFont)
    val addressMetrics: FontMetrics = component.getFontMetrics(addressFont)
    val titleMetrics: FontMetrics = component.getFontMetrics(titleFont)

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

    /** Half the widest edge stroke, rounded up: what a curve's geometric bounds leave out. */
    val edgeMargin = JBUI.scale(2)

    /** What a card's paint reaches past its rectangle: the selection ring. */
    val cardMargin = JBUI.scale(6)
    val cardHeight = pad + nameMetrics.height + valueMetrics.height + addressMetrics.height + pad / 2

    val borderStroke = BasicStroke(JBUIScale.scale(1.5f))
    val dashedStroke = BasicStroke(
        JBUIScale.scale(1.5f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f,
        floatArrayOf(JBUIScale.scale(4f), JBUIScale.scale(3f)), 0f,
    )
    val selectionStroke = BasicStroke(JBUIScale.scale(2f))
    val edgeStroke = BasicStroke(JBUIScale.scale(1.2f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    val highlightedEdgeStroke = BasicStroke(JBUIScale.scale(2f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
}

/** A card's text. [fitted] cuts it to a card's width and measures what's right-aligned — once, at layout time. */
private class Face(
    val name: String,
    val type: String,
    val value: String,
    val address: String,
    val kind: ValueKind,
    val change: Change?,
    /** A reference: [value] is the address it points to, and an arrow leaves the card. */
    val reference: Boolean,
    val typeWidth: Int = 0,
    val addressWidth: Int = 0,
) {
    private fun badgeWidth(m: Metrics) = if (change == Change.ADDED || change == Change.CHANGED) m.badge + m.badgeGap else 0

    /** Wide enough for all its text, within [Metrics.minWidth]..[Metrics.maxWidth]. */
    fun width(m: Metrics): Int {
        val top = badgeWidth(m) + m.nameMetrics.stringWidth(name) + m.gap + m.typeMetrics.stringWidth(type)
        val content = maxOf(top, m.valueMetrics.stringWidth(value), m.addressMetrics.stringWidth(address))
        return (content + 2 * m.pad).coerceIn(m.minWidth, m.maxWidth)
    }

    /**
     * Cut to [width]: what doesn't fit — only possible at the maximum width — ends in an ellipsis.
     * On the top row the type keeps whatever the name leaves free, and at least half the row.
     */
    fun fitted(width: Int, m: Metrics): Face {
        val inner = width - 2 * m.pad
        val row = inner - badgeWidth(m) - m.gap
        val type = ellipsize(type, max(row - m.nameMetrics.stringWidth(name), row / 2), m.typeMetrics)
        val typeWidth = m.typeMetrics.stringWidth(type)
        val address = ellipsize(address, inner, m.addressMetrics)
        return Face(
            ellipsize(name, row - typeWidth, m.nameMetrics), type,
            ellipsize(value, inner, m.valueMetrics), address,
            kind, change, reference, typeWidth, m.addressMetrics.stringWidth(address),
        )
    }
}

/**
 * A laid-out card; its shape and gradients are rebuilt only when it moves. [key]: the identity of
 * the object the card shows or references, or the card itself for a plain value. [placeKey]: what
 * a moved card's place is remembered under — the same card in the same scene on a later pause.
 */
private class Box(
    rect: Rectangle,
    val face: Face,
    val key: Any,
    val placeKey: Any,
    val identity: ObjectIdentity?,
    val tooltip: String,
    m: Metrics,
) {
    var rect = rect
        private set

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

    private fun build(m: Metrics) {
        shape = RoundRectangle2D.Float(rect.x + 0.5f, rect.y + 0.5f, rect.width - 1f, rect.height - 1f, m.arc, m.arc)
        val palette = CardStyle.palette(face.kind)
        val x0 = rect.x.toFloat()
        val y0 = rect.y.toFloat()
        val x1 = rect.maxX.toFloat()
        val y1 = rect.maxY.toFloat()
        fill = GradientPaint(x0, y0, palette.fillStart, x1, y1, palette.fillEnd)
        border = GradientPaint(x0, y0, palette.start, x1, y1, palette.end)
    }
}

/**
 * A reference drawn from [from] to [to], [route]d again — in place — only when one of its cards
 * moves. It leaves by the side facing the target and enters by the side facing back: an S-curve
 * right or left when the cards are apart horizontally, down or up when only vertically. Cards
 * that overlap — or a self reference — get a loop out to the right instead. The gradient picks
 * up where the source card's border ends and runs into where the target's begins; the arrowhead
 * follows the final tangent.
 */
private class Edge(val from: Box, val to: Box, m: Metrics) {
    val curve = Path2D.Float()
    val head = Path2D.Float()
    val headColor: Color = CardStyle.palette(to.face.kind).start
    private val startColor: Color = CardStyle.palette(from.face.kind).end

    lateinit var paint: Paint
        private set

    /** Where it leaves its card — where a reference's anchor dot goes. */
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
        val sx: Float
        val sy: Float
        val ex: Float
        val ey: Float
        val c1x: Float
        val c1y: Float
        val c2x: Float
        val c2y: Float
        when {
            b.x > a.maxX || b.maxX < a.x -> {
                val right = b.x > a.maxX
                sx = (if (right) a.maxX else a.x.toDouble()).toFloat()
                ex = (if (right) b.x.toDouble() else b.maxX).toFloat()
                sy = a.centerY.toFloat()
                ey = b.centerY.toFloat()
                val half = (ex - sx) / 2
                c1x = sx + half
                c1y = sy
                c2x = ex - half
                c2y = ey
            }
            b.y > a.maxY || b.maxY < a.y -> {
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
                if (from === to) {
                    sy = a.y + a.height * 0.3f
                    ey = a.y + a.height * 0.7f
                    c1y = sy - a.height * 0.4f
                    c2y = ey + a.height * 0.4f
                } else {
                    sy = a.centerY.toFloat()
                    ey = b.centerY.toFloat()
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

private class Title(val text: String, val x: Int, val baseline: Int)

/** A root card's place key: its section and name — stable across pauses, unlike the card object. */
private data class RootPlace(val section: Int, val name: String)

private class CanvasLayout(
    /** In paint order: later cards are drawn over — and hit before — earlier ones. */
    private val boxList: MutableList<Box>,
    val titles: List<Title>,
    val edges: List<Edge>,
    val size: Dimension,
    val metrics: Metrics,
) {
    val boxes: List<Box> get() = boxList

    /** Topmost first: objects are laid out after, and painted over, the root cards. */
    fun hit(point: Point): Box? = boxList.lastOrNull { it.rect.contains(point) }

    /** The object's own card when there is one, else a root card showing it. */
    fun rectOf(identity: ObjectIdentity): Rectangle? = boxList.lastOrNull { it.identity == identity }?.rect

    /** On top of every other card — the one being dragged must never slide under the rest. */
    fun raise(box: Box) {
        if (boxList.remove(box)) boxList += box
    }

    /** Moves [box] and reroutes its edges; returns the area to repaint — where they were and are now. */
    fun move(box: Box, x: Int, y: Int): Rectangle {
        val dirty = Rectangle(box.rect)
        for (edge in box.edges) dirty.add(edge.bounds)
        box.moveTo(max(0, x), max(0, y), metrics)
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
         * Roots stacked by section in column 0; each object in its column, as close as that column
         * allows to the card that reached it first — breadth-first order puts that card earlier,
         * so it's always placed already.
         *
         * Each card is as wide as its text, capped (see [Face.width]); the tooltip has what the cap
         * cuts. Columns, though, sit at fixed steps of the maximum width: one card growing or
         * shrinking between steps never shifts the other columns.
         *
         * A card the user [moved] goes where it was left, but everything else is placed as if it
         * hadn't moved: moving one card never rearranges the rest.
         */
        fun of(model: CanvasModel, m: Metrics, moved: Map<Any, Point>): CanvasLayout {
            val cards = model.sections.flatMap { it.cards }
            val cardFaces = cards.map(::faceOf)
            val objectFaces = model.objects.map(::faceOf)
            val columns = (model.objects.maxOfOrNull { it.column } ?: 0) + 1
            val columnX = IntArray(columns) { column -> m.pad + column * (m.maxWidth + m.columnGap) }

            val boxes = ArrayList<Box>(cards.size + model.objects.size)
            val titles = ArrayList<Title>()
            val cardBoxes = ArrayList<Box>(cards.size)
            /** Where each card would be unmoved: what later cards line up with. */
            val cardHomes = ArrayList<Rectangle>(cards.size)
            var y = m.pad
            var flat = 0
            model.sections.forEachIndexed { sectionIndex, section ->
                if (section.cards.isEmpty()) return@forEachIndexed
                titles += Title(section.title, m.pad, y + m.titleMetrics.ascent)
                y += m.titleMetrics.height + m.gap / 2
                for (card in section.cards) {
                    val face = cardFaces[flat++]
                    val home = Rectangle(columnX[0], y, face.width(m), m.cardHeight)
                    val placeKey = RootPlace(sectionIndex, card.name)
                    val box = Box(placed(home, moved[placeKey]), face.fitted(home.width, m), card.identity ?: card, placeKey, card.identity, tooltipOf(card), m)
                    cardHomes += home
                    cardBoxes += box
                    boxes += box
                    y += m.cardHeight + m.gap
                }
                y += m.sectionGap
            }

            val cursor = IntArray(columns) { m.pad }
            val objectBoxes = ArrayList<Box>(model.objects.size)
            val objectHomes = ArrayList<Rectangle>(model.objects.size)
            model.objects.forEachIndexed { index, obj ->
                val from = if (obj.fromCard >= 0) cardHomes[obj.fromCard] else objectHomes[obj.fromObject]
                val top = max(cursor[obj.column], from.y + from.height / 2 - m.cardHeight / 2)
                val face = objectFaces[index]
                val home = Rectangle(columnX[obj.column], top, face.width(m), m.cardHeight)
                cursor[obj.column] = top + m.cardHeight + m.gap
                val box = Box(placed(home, moved[obj.identity]), face.fitted(home.width, m), obj.identity, obj.identity, obj.identity, tooltipOf(obj), m)
                objectHomes += home
                objectBoxes += box
                boxes += box
            }

            val edges = ArrayList<Edge>()
            fun connect(from: Box, to: Box) {
                val edge = Edge(from, to, m)
                edges += edge
                from.edges += edge
                if (to !== from) to.edges += edge
            }
            cards.forEachIndexed { index, card -> if (card.target >= 0) connect(cardBoxes[index], objectBoxes[card.target]) }
            model.objects.forEachIndexed { index, obj -> for (target in obj.targets) connect(objectBoxes[index], objectBoxes[target]) }

            // Room on the right for edges looping back from the last column.
            val width = (boxes.maxOfOrNull { it.rect.x + it.rect.width } ?: 0) + m.columnGap
            val height = max(y, (boxes.maxOfOrNull { it.rect.y + it.rect.height } ?: 0) + m.pad)
            return CanvasLayout(boxes, titles, edges, Dimension(width, height), m)
        }

        private fun placed(home: Rectangle, at: Point?): Rectangle =
            if (at == null) home else Rectangle(at.x, at.y, home.width, home.height)
    }
}

private fun faceOf(card: CanvasCard): Face {
    // Only a card with an identity can have a target, so for a reference the address always exists.
    val address = card.identity?.let { "#${it.id}" }.orEmpty()
    val reference = card.target >= 0
    return Face(
        name = card.name,
        type = shortType(card.identity?.typeName ?: card.type),
        // A reference's value is the address it holds; a plain object value (a String) keeps its text and its own address.
        value = if (reference) address else card.value.trim(),
        address = if (reference) "" else address,
        kind = card.kind, change = card.change, reference = reference,
    )
}

private fun faceOf(obj: CanvasObject): Face {
    val type = shortType(obj.identity.typeName)
    // A plain object has no value text of its own (a collection has `size = 3`): until structures
    // get cards of their own, its class name stands in as the value.
    return Face(
        name = "", type = type, value = obj.value.trim().ifEmpty { type },
        address = "#${obj.identity.id}", kind = obj.kind, change = obj.change, reference = false,
    )
}

private fun tooltipOf(card: CanvasCard): String =
    listOfNotNull(card.name, card.identity?.typeName ?: card.type, card.value.trim().ifEmpty { null }).joinToString("  ·  ")

private fun tooltipOf(obj: CanvasObject): String =
    listOfNotNull(obj.identity.typeName, obj.value.trim().ifEmpty { null }, "#${obj.identity.id}").joinToString("  ·  ")

/** `java.util.ArrayList@1508` → `ArrayList`: the id is on the card already, the package is noise. */
private fun shortType(type: String?): String = type?.substringBefore('@')?.substringAfterLast('.').orEmpty()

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

private const val REMEMBERED_SCENES = 32

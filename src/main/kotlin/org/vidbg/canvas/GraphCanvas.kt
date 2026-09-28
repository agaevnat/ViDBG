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
import kotlin.math.hypot
import kotlin.math.max

/**
 * The scene as cards and arrows: roots in a column on the left, grouped by section, then the
 * objects they reach in columns by depth. Everything geometric — card shapes, gradients, curves,
 * arrowheads, fitted strings — is built once per layout (per model, theme or scale change);
 * painting, which runs on every scroll, hover and click, only draws what intersects the clip.
 */
class GraphCanvas : JComponent() {
    /** A card was clicked: the identity of the object it shows or references, null for a plain value or empty space. */
    var onSelect: ((ObjectIdentity?) -> Unit)? = null

    private var model = CanvasModel.EMPTY
    private var layout = CanvasLayout.of(model, Metrics(this))

    /** The selected card's key: the identity of its object, or the card itself for a plain value. */
    private var selected: Any? = null

    init {
        isOpaque = true
        toolTipText = "" // registers with the tooltip manager; the text comes per point from getToolTipText(event)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val box = layout.hit(e.point)
                selected = box?.key
                repaint()
                onSelect?.invoke(box?.identity)
            }
        })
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

    override fun getToolTipText(event: MouseEvent): String? = layout.hit(event.point)?.tooltip

    private fun relayout() {
        layout = CanvasLayout.of(model, Metrics(this))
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

        if (face.reference) {
            // The arrow's anchor: where the pointer "leaves" the card.
            g.color = palette.accent
            g.fillOval(r.x + r.width - m.anchor / 2, r.y + r.height / 2 - m.anchor / 2, m.anchor, m.anchor)
        }
        g.composite = composite
    }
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
    val arc = JBUIScale.scale(12f)
    val arrow = JBUIScale.scale(7f)
    val selectionGap = JBUIScale.scale(3f)

    /** Half the widest edge stroke, rounded up: what a curve's geometric bounds leave out. */
    val edgeMargin = JBUI.scale(2)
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
 * A laid-out card with its shape and gradients built once. [key]: the identity of the object the
 * card shows or references, or the card itself for a plain value.
 */
private class Box(val rect: Rectangle, val face: Face, val key: Any, val identity: ObjectIdentity?, val tooltip: String, m: Metrics) {
    val shape = RoundRectangle2D.Float(rect.x + 0.5f, rect.y + 0.5f, rect.width - 1f, rect.height - 1f, m.arc, m.arc)
    val fill: Paint
    val border: Paint

    init {
        val palette = CardStyle.palette(face.kind)
        val x1 = rect.maxX.toFloat()
        val y1 = rect.maxY.toFloat()
        fill = GradientPaint(rect.x.toFloat(), rect.y.toFloat(), palette.fillStart, x1, y1, palette.fillEnd)
        border = GradientPaint(rect.x.toFloat(), rect.y.toFloat(), palette.start, x1, y1, palette.end)
    }
}

/**
 * A reference drawn from [from] to [to], built once. A forward edge (to a later column) is an
 * S-curve from the source's right side into the target's left side. Anything else — same column,
 * earlier column, a self reference — loops out to the right and comes back into the target's
 * right side, so it never crosses cards. Its gradient picks up where the source card's border
 * ends and runs into where the target's begins; the arrowhead follows the curve's final tangent.
 */
private class Edge(val from: Box, val to: Box, m: Metrics) {
    val curve = Path2D.Float()
    val head = Path2D.Float()
    val paint: Paint
    val headColor: Color

    /** Everything it covers, stroke included — to skip it when outside the repaint clip. */
    val bounds: Rectangle

    init {
        val a = from.rect
        val b = to.rect
        val sx = a.maxX.toFloat()
        var sy = a.centerY.toFloat()
        val ex: Float
        var ey = b.centerY.toFloat()
        val c1x: Float
        val c2x: Float
        var c1y = sy
        var c2y = ey
        if (b.x > a.maxX) {
            ex = b.x.toFloat()
            val half = (ex - sx) / 2
            c1x = sx + half
            c2x = ex - half
        } else {
            ex = b.maxX.toFloat()
            val reach = m.columnGap * 0.8f
            c1x = sx + reach
            c2x = ex + reach
            if (from === to) {
                sy = a.y + a.height * 0.3f
                ey = a.y + a.height * 0.7f
                c1y = sy - a.height * 0.4f
                c2y = ey + a.height * 0.4f
            }
        }
        curve.moveTo(sx, sy)
        curve.curveTo(c1x, c1y, c2x, c2y, ex, ey)

        val dx = ex - c2x
        val dy = ey - c2y
        val length = hypot(dx, dy).takeIf { it > 0f } ?: 1f
        val ux = dx / length
        val uy = dy / length
        val size = m.arrow
        head.moveTo(ex, ey)
        head.lineTo(ex - ux * size - uy * size * 0.5f, ey - uy * size + ux * size * 0.5f)
        head.lineTo(ex - ux * size + uy * size * 0.5f, ey - uy * size - ux * size * 0.5f)
        head.closePath()

        headColor = CardStyle.palette(to.face.kind).start
        val start = CardStyle.palette(from.face.kind).end
        // A near-zero span (a tight self loop) has no direction for a gradient.
        paint = if (hypot(ex - sx, ey - sy) >= 1f) GradientPaint(sx, sy, start, ex, ey, headColor) else headColor

        bounds = curve.bounds.union(head.bounds)
        bounds.grow(m.edgeMargin, m.edgeMargin)
    }
}

private class Title(val text: String, val x: Int, val baseline: Int)

private class CanvasLayout(
    val boxes: List<Box>,
    val titles: List<Title>,
    val edges: List<Edge>,
    val size: Dimension,
    val metrics: Metrics,
) {
    /** Topmost first: objects are laid out after, and painted over, the root cards. */
    fun hit(point: Point): Box? = boxes.lastOrNull { it.rect.contains(point) }

    /** The object's own card when there is one, else a root card showing it. */
    fun rectOf(identity: ObjectIdentity): Rectangle? = boxes.lastOrNull { it.identity == identity }?.rect

    companion object {
        /**
         * Roots stacked by section in column 0; each object in its column, as close as that column
         * allows to the card that reached it first — breadth-first order puts that card earlier,
         * so it's always placed already.
         *
         * Each card is as wide as its text, capped (see [Face.width]); the tooltip has what the cap
         * cuts. Columns, though, sit at fixed steps of the maximum width: one card growing or
         * shrinking between steps never shifts the other columns.
         */
        fun of(model: CanvasModel, m: Metrics): CanvasLayout {
            val cards = model.sections.flatMap { it.cards }
            val cardFaces = cards.map(::faceOf)
            val objectFaces = model.objects.map(::faceOf)
            val columns = (model.objects.maxOfOrNull { it.column } ?: 0) + 1
            val columnX = IntArray(columns) { column -> m.pad + column * (m.maxWidth + m.columnGap) }

            val boxes = ArrayList<Box>(cards.size + model.objects.size)
            val titles = ArrayList<Title>()
            val cardBoxes = ArrayList<Box>(cards.size)
            var y = m.pad
            var flat = 0
            for (section in model.sections) {
                if (section.cards.isEmpty()) continue
                titles += Title(section.title, m.pad, y + m.titleMetrics.ascent)
                y += m.titleMetrics.height + m.gap / 2
                for (card in section.cards) {
                    val face = cardFaces[flat++]
                    val rect = Rectangle(columnX[0], y, face.width(m), m.cardHeight)
                    val box = Box(rect, face.fitted(rect.width, m), card.identity ?: card, card.identity, tooltipOf(card), m)
                    cardBoxes += box
                    boxes += box
                    y += m.cardHeight + m.gap
                }
                y += m.sectionGap
            }

            val cursor = IntArray(columns) { m.pad }
            val objectBoxes = ArrayList<Box>(model.objects.size)
            model.objects.forEachIndexed { index, obj ->
                val from = if (obj.fromCard >= 0) cardBoxes[obj.fromCard].rect else objectBoxes[obj.fromObject].rect
                val top = max(cursor[obj.column], from.y + from.height / 2 - m.cardHeight / 2)
                val face = objectFaces[index]
                val rect = Rectangle(columnX[obj.column], top, face.width(m), m.cardHeight)
                cursor[obj.column] = top + m.cardHeight + m.gap
                val box = Box(rect, face.fitted(rect.width, m), obj.identity, obj.identity, tooltipOf(obj), m)
                objectBoxes += box
                boxes += box
            }

            val edges = ArrayList<Edge>()
            cards.forEachIndexed { index, card -> if (card.target >= 0) edges += Edge(cardBoxes[index], objectBoxes[card.target], m) }
            model.objects.forEachIndexed { index, obj -> for (target in obj.targets) edges += Edge(objectBoxes[index], objectBoxes[target], m) }

            // Room on the right for edges looping back from the last column.
            val width = (boxes.maxOfOrNull { it.rect.x + it.rect.width } ?: 0) + m.columnGap
            val height = max(y, (boxes.maxOfOrNull { it.rect.y + it.rect.height } ?: 0) + m.pad)
            return CanvasLayout(boxes, titles, edges, Dimension(width, height), m)
        }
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

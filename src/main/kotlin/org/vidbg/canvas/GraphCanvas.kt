package org.vidbg.canvas

import com.intellij.icons.AllIcons
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.graph.CanvasModel
import org.vidbg.snapshot.Change
import java.awt.AlphaComposite
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The scene as cards and arrows: roots in a column on the left, grouped by section, then the
 * objects they reach in columns by depth. Everything geometric — card shapes, gradients, curves,
 * arrowheads, fitted strings — is built once per layout ([CanvasLayout]: per model, theme, scale
 * or expansion change); painting, which runs on every scroll, hover and click, only draws what
 * intersects the clip.
 *
 * An object card expands (chevron, or double click) into its fields — or its elements, as a grid
 * when they're all plain values. A field holding a pointer gets its own arrow from its row; a
 * collapsed card sends one arrow per object its hidden fields reference, from its border.
 *
 * Cards can be dragged. A drag rebuilds only the moved card and its own arrows and repaints only
 * the area they cover. Where cards were moved is remembered per scene — each function has its own
 * layout — and what was expanded per object, wherever it shows up: both survive stepping, and are
 * dropped with the debug session ([forgetSession]).
 */
class GraphCanvas : JComponent() {
    /** A card or row was clicked: the identity of the object it shows or references, null for a plain value or empty space. */
    var onSelect: ((ObjectIdentity?) -> Unit)? = null

    private var model = CanvasModel.EMPTY
    private var layout = CanvasLayout.of(model, Metrics(this), moved = emptyMap(), expanded = emptySet())

    /** The selected card's key: the identity of its object, or the card itself for a plain value. */
    private var selected: Any? = null

    /**
     * Per scene ([CanvasModel.sceneKey]): where the user left cards, in unscaled units so IDE zoom
     * keeps them, by [Box.placeKey]. The most recently shown scenes are kept.
     */
    private val moved = object : LinkedHashMap<Any, HashMap<Any, Point>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, HashMap<Any, Point>>) = size > REMEMBERED_SCENES
    }

    /**
     * Objects whose cards are expanded — per object, not per scene: it's the same object in memory
     * whichever function shows it, so opened once it stays open everywhere.
     */
    private val expanded = HashSet<ObjectIdentity>()

    private val scene: Any get() = model.sceneKey ?: NO_SCENE

    private var drag: Drag? = null

    init {
        isOpaque = true
        autoscrolls = true // keeps drag events coming while the mouse is past the viewport, so it can scroll along
        toolTipText = "" // registers with the tooltip manager; the text comes per point from getToolTipText(event)
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val box = layout.hit(e.point)
                if (box != null && box.chevronContains(e.point, layout.metrics)) {
                    toggle(box)
                    return
                }
                val row = box?.rowAt(e.point, layout.metrics)
                val identity = row?.identity ?: box?.identity
                selected = row?.identity ?: box?.key
                repaint()
                onSelect?.invoke(identity)
                drag = box?.let { Drag(it, e.x - it.rect.x, e.y - it.rect.y, e.point) }
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val box = layout.hit(e.point) ?: return
                if (box.expandable && !box.chevronContains(e.point, layout.metrics)) toggle(box)
            }

            override fun mouseDragged(e: MouseEvent) {
                val drag = drag ?: return
                if (!drag.moving) {
                    // A click that wobbles a pixel or two is still a click, not a move.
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
                val scale = JBUIScale.scale(1f)
                val at = Point((drag.box.rect.x / scale).roundToInt(), (drag.box.rect.y / scale).roundToInt())
                moved.getOrPut(scene) { HashMap() }[drag.box.placeKey] = at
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

    /**
     * The debug session ended: its layouts and expansions go too. They'd never match again — the
     * next session is another VM — yet they'd keep the dead VM's mirrors alive, and an object id
     * reused by the new VM could even pick up a stale expansion.
     */
    fun forgetSession() {
        moved.clear()
        expanded.clear()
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

    override fun getToolTipText(event: MouseEvent): String? {
        if (drag?.moving == true) return null
        val box = layout.hit(event.point) ?: return null
        return box.rowAt(event.point, layout.metrics)?.tooltip ?: box.tooltip
    }

    private fun toggle(box: Box) {
        val identity = box.identity ?: return
        if (!expanded.remove(identity)) expanded += identity
        relayout()
    }

    private fun relayout() {
        drag = null
        val scale = JBUIScale.scale(1f)
        val places = moved[scene].orEmpty().mapValues { (_, at) -> Point((at.x * scale).roundToInt(), (at.y * scale).roundToInt()) }
        layout = CanvasLayout.of(model, Metrics(this), places, expanded)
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
            if (layout.boxes.isEmpty()) {
                g.font = m.rowFont
                g.color = CardStyle.secondary
                g.drawString(EMPTY_TEXT, (width - m.rowMetrics.stringWidth(EMPTY_TEXT)) / 2, height / 3)
                return
            }

            g.font = m.titleFont
            g.color = CardStyle.secondary
            for (title in layout.titles) g.drawString(title.text, title.x, title.baseline)

            // Edges under the cards: an arrow ends at a card's border, not across its text.
            for (edge in layout.edges) {
                if (!clip.intersects(edge.bounds)) continue
                val highlighted = selected != null && (edge.from.key == selected || edge.to.key == selected || edge.row?.identity == selected)
                g.paint = edge.paint
                g.stroke = if (highlighted) m.highlightedEdgeStroke else m.edgeStroke
                g.draw(edge.curve)
                g.color = edge.headColor
                g.fill(edge.head)
            }
            for (box in layout.boxes) {
                if (clip.intersects(box.rect)) paintBox(g, box, m)
            }
            // Anchors over the cards: a dot on the border where a pointer leaves its card or row.
            for (edge in layout.edges) {
                if (!edge.anchored || !clip.intersects(edge.bounds)) continue
                g.color = CardStyle.palette(edge.row?.kind ?: edge.from.face.kind).accent
                g.fillOval(edge.startX - m.anchor / 2, edge.startY - m.anchor / 2, m.anchor, m.anchor)
            }
        } finally {
            g.dispose()
        }
    }

    private fun paintBox(g: Graphics2D, box: Box, m: Metrics) {
        val r = box.rect
        val face = box.face
        val removed = face.change == Change.REMOVED
        val composite = g.composite
        if (removed) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, REMOVED_ALPHA)

        val palette = CardStyle.palette(face.kind)
        g.paint = box.fill
        g.fill(box.shape)
        g.paint = box.border
        g.stroke = if (removed) m.dashedStroke else m.borderStroke
        g.draw(box.shape)
        if (box.key == selected) {
            g.color = CardStyle.selection
            g.stroke = m.selectionStroke
            val grow = m.selectionGap
            g.draw(RoundRectangle2D.Float(r.x - grow, r.y - grow, r.width + 2 * grow, r.height + 2 * grow, m.arc + grow, m.arc + grow))
        }

        val left = r.x + m.pad
        val right = r.x + r.width - m.pad
        val topBaseline = r.y + m.pad + m.nameMetrics.ascent
        var nameX = left
        if (box.expandable) {
            val icon = if (box.expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
            icon.paintIcon(this, g, left, box.chevronY(m))
            nameX += m.chevron + m.badgeGap
        }
        val badge = when (face.change) {
            Change.ADDED -> CardStyle.added
            Change.CHANGED -> CardStyle.changed
            else -> null
        }
        if (badge != null) {
            g.color = badge
            g.fillOval(nameX, topBaseline - m.nameMetrics.ascent / 2 - m.badge / 2, m.badge, m.badge)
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
        g.drawString(face.address, right - face.addressWidth, r.y + m.cardHeight - m.pad / 2 - m.addressMetrics.descent)

        if (box.rows.isNotEmpty()) {
            g.color = CardStyle.divider
            g.fillRect(r.x + m.pad, r.y + m.cardHeight, r.width - 2 * m.pad, m.dividerHeight)
            for (row in box.rows) paintRow(g, box, row, m)
        }
        g.composite = composite
    }

    /** A compact line: a bar in the value's color (or its change's), the name, the value, the type on the right. */
    private fun paintRow(g: Graphics2D, box: Box, row: Row, m: Metrics) {
        val x = box.rect.x + row.x
        val y = box.rect.y + row.y
        val composite = g.composite
        if (row.change == Change.REMOVED) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, REMOVED_ALPHA)
        val palette = CardStyle.palette(row.kind)
        if (row.identity != null && row.identity == selected) {
            g.color = CardStyle.rowSelection
            g.fillRoundRect(x - m.rowInset, y, row.width + 2 * m.rowInset, m.rowHeight, m.bar * 2, m.bar * 2)
        }
        g.color = when (row.change) {
            Change.ADDED -> CardStyle.added
            Change.CHANGED -> CardStyle.changed
            else -> palette.accent
        }
        g.fillRoundRect(x, y + m.barInset, m.bar, m.rowHeight - 2 * m.barInset, m.bar, m.bar)
        val nameBaseline = y + (m.rowHeight + m.nameMetrics.ascent - m.nameMetrics.descent) / 2
        val valueBaseline = y + (m.rowHeight + m.rowMetrics.ascent - m.rowMetrics.descent) / 2
        g.font = m.nameFont
        g.color = CardStyle.secondary
        g.drawString(row.name, x + m.bar + m.rowGap, nameBaseline)
        g.font = m.rowFont
        g.color = palette.value
        g.drawString(row.value, x + row.valueX, valueBaseline)
        if (row.type.isNotEmpty()) {
            g.font = m.typeFont
            g.color = palette.accent
            g.drawString(row.type, x + row.width - row.typeWidth, nameBaseline)
        }
        g.composite = composite
    }
}

private val NO_SCENE = Any()
private const val EMPTY_TEXT = "Pause a debug session to see its state"
private const val REMEMBERED_SCENES = 32
private const val REMOVED_ALPHA = 0.45f

/** A drag in progress: the card, where in it the mouse grabbed it, and where the press was. */
private class Drag(val box: Box, val dx: Int, val dy: Int, val origin: Point) {
    var moving = false
}


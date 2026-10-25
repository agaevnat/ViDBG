package org.vidbg.canvas

import com.intellij.icons.AllIcons
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.xml.util.XmlStringUtil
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
import java.awt.event.MouseWheelEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JViewport
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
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
 * Cards can be dragged, one or a Ctrl (Cmd) + click selection of them together. A drag rebuilds only the moved cards and their own arrows and repaints only
 * the area they cover. Where cards were moved is remembered per scene — each function has its own
 * layout — and what was expanded per object, wherever it shows up: both survive stepping, and are
 * dropped with the debug session ([forgetSession]).
 *
 * Ctrl (Cmd) + wheel zooms around the mouse; dragging empty space pans. Zoom is only a transform:
 * the layout stays in its own units, painting scales the graphics and the mouse is scaled back —
 * zooming never lays anything out again.
 */
class GraphCanvas : JComponent() {
    /** A card or row was clicked: the identity of the object it shows or references, null for a plain value or empty space. */
    var onSelect: ((ObjectIdentity?) -> Unit)? = null

    /** A card was expanded — where its pointers lead may not be read yet — or collapsed. */
    var onExpansionChanged: (() -> Unit)? = null

    private var model = CanvasModel.EMPTY
    private var layout = CanvasLayout.of(model, Metrics(this), moved = emptyMap(), expanded = emptySet())

    /**
     * The selected cards, by [Box.placeKey] — stable across layouts, so the selection survives
     * expanding and stepping. Ctrl (Cmd) + click adds or removes one; a drag moves them all.
     */
    private val group = LinkedHashSet<Any>()

    /** [Box.key]s of [group]'s cards: the objects they show, for the rows pointing at them. Follows every change of either. */
    private var groupKeys: Set<Any> = emptySet()

    /**
     * Or a pointer row, selected instead of a card: its own arrow and its target stand out, not
     * everything around the target — the target is only where the pointer leads. Remembered as
     * card + row index ([selectedRowAt]) and found again after every layout, so it survives
     * expanding, collapsing and stepping; null while its card is collapsed or gone.
     */
    private var selectedRow: Row? = null
    private var selectedRowAt: RowAt? = null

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

    /** The objects whose cards are expanded — whose pointers' targets every pause reads too. A copy: EDT only here. */
    fun expandedObjects(): Set<ObjectIdentity> = HashSet(expanded)

    private val scene: Any get() = model.sceneKey ?: NO_SCENE

    private var drag: Drag? = null

    /** Panning in progress: where the press was on screen, and the view position then. */
    private var pan: Pair<Point, Point>? = null

    /** View pixels per layout unit. */
    private var zoom = 1f

    init {
        isOpaque = true
        autoscrolls = true // keeps drag events coming while the mouse is past the viewport, so it can scroll along
        toolTipText = "" // registers with the tooltip manager; the text comes per point from getToolTipText(event)
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val at = toLayout(e.point)
                val box = layout.hit(at)
                if (box != null && box.chevronContains(at, layout.metrics)) {
                    toggle(box)
                    return
                }
                val additive = e.isControlDown || e.isMetaDown
                // Ctrl works on whole cards: a row can't be part of a group.
                val row = if (additive) null else box?.rowAt(at, layout.metrics)
                var collapseTo: Any? = null
                selectedRow = row?.takeIf { it.identity != null }
                selectedRowAt = selectedRow?.let { RowAt(box!!.key, it.index) }
                when {
                    additive -> if (box != null && !group.remove(box.placeKey)) group += box.placeKey
                    box == null || selectedRow != null -> group.clear()
                    // Pressed inside the group: kept whole so it can be dragged; a plain click narrows it on release.
                    box.placeKey in group -> if (group.size > 1) collapseTo = box.placeKey
                    else -> {
                        group.clear()
                        group += box.placeKey
                    }
                }
                groupChanged()
                onSelect?.invoke(if (additive && box?.placeKey !in group) null else row?.identity ?: box?.identity)
                drag = box?.let { grabbed ->
                    // A card grabbed outside the group (by a row) moves alone.
                    val members = if (grabbed.placeKey in group) layout.boxes.filter { it.placeKey in group } else listOf(grabbed)
                    Drag(members, members.map { Point(it.rect.x, it.rect.y) }, at, e.point, collapseTo)
                }
                pan = if (box == null) viewport?.let { e.locationOnScreen to it.viewPosition } else null
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val at = toLayout(e.point)
                val box = layout.hit(at) ?: return
                if (box.expandable && !box.chevronContains(at, layout.metrics)) toggle(box)
            }

            override fun mouseDragged(e: MouseEvent) {
                pan?.let { (origin, start) ->
                    // Screen coordinates: the view moving under the mouse doesn't feed back into the delta.
                    val screen = e.locationOnScreen
                    scrollTo(start.x - (screen.x - origin.x), start.y - (screen.y - origin.y))
                    return
                }
                val drag = drag ?: return
                if (!drag.moving) {
                    // A click that wobbles a pixel or two is still a click, not a move.
                    if (abs(e.x - drag.origin.x) + abs(e.y - drag.origin.y) < layout.metrics.dragThreshold) return
                    drag.moving = true
                    drag.members.forEach(layout::raise)
                }
                val width = layout.size.width
                val height = layout.size.height
                val at = toLayout(e.point)
                // One offset for the whole group, stopped at the top and left edges as a block — no card pushed out of formation.
                val dx = max(at.x - drag.press.x, -drag.minX)
                val dy = max(at.y - drag.press.y, -drag.minY)
                // Started from the first card's area, not an empty Rectangle: that one's (0, 0) would join the union.
                var dirty: Rectangle? = null
                drag.members.forEachIndexed { i, box ->
                    val area = layout.move(box, drag.starts[i].x + dx, drag.starts[i].y + dy)
                    dirty = dirty?.apply { add(area) } ?: area
                }
                dirty?.let { repaint(toView(it)) }
                // Dragged past the edge: the scroll pane must learn the canvas grew before it can scroll there.
                if (layout.size.width != width || layout.size.height != height) revalidate()
                scrollRectToVisible(Rectangle(e.x, e.y, 1, 1))
            }

            override fun mouseReleased(e: MouseEvent) {
                pan = null
                val drag = drag ?: return
                this@GraphCanvas.drag = null
                if (!drag.moving) {
                    drag.collapseTo?.let {
                        group.clear()
                        group += it
                        groupChanged()
                    }
                    return
                }
                val scale = JBUIScale.scale(1f)
                val places = moved.getOrPut(scene) { HashMap() }
                for (box in drag.members) {
                    places[box.placeKey] = Point((box.rect.x / scale).roundToInt(), (box.rect.y / scale).roundToInt())
                }
            }

            override fun mouseWheelMoved(e: MouseWheelEvent) {
                if (!e.isControlDown && !e.isMetaDown) {
                    // Not ours: a listener here would otherwise swallow the scroll pane's own scrolling.
                    parent?.dispatchEvent(SwingUtilities.convertMouseEvent(this@GraphCanvas, e, parent))
                    return
                }
                zoomAround(e.point, zoom * ZOOM_STEP.pow(-e.preciseWheelRotation.toFloat()))
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
    }

    private val viewport: JViewport? get() = parent as? JViewport

    /**
     * Zooms keeping the layout point under [point] (view coordinates) under the mouse: its new
     * view position minus the mouse's offset in the viewport is where the view has to scroll.
     */
    private fun zoomAround(point: Point, target: Float) {
        val next = target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (next == zoom) return
        val viewport = viewport
        val offsetX = point.x - (viewport?.viewPosition?.x ?: 0)
        val offsetY = point.y - (viewport?.viewPosition?.y ?: 0)
        val layoutX = point.x / zoom
        val layoutY = point.y / zoom
        zoom = next
        revalidate()
        viewport?.parent?.validate() // the new size must be in place before scrolling within it
        scrollTo((layoutX * zoom).roundToInt() - offsetX, (layoutY * zoom).roundToInt() - offsetY)
        repaint()
    }

    /** Scrolls the viewport to [x], [y], kept within the canvas. */
    private fun scrollTo(x: Int, y: Int) {
        val viewport = viewport ?: return
        val extent = viewport.extentSize
        val view = viewport.viewSize
        viewport.viewPosition = Point(x.coerceIn(0, max(0, view.width - extent.width)), y.coerceIn(0, max(0, view.height - extent.height)))
    }

    private fun toLayout(point: Point) = Point((point.x / zoom).toInt(), (point.y / zoom).toInt())

    private fun toView(rect: Rectangle) = Rectangle(
        floor(rect.x * zoom).toInt(), floor(rect.y * zoom).toInt(),
        ceil(rect.width * zoom).toInt() + 2, ceil(rect.height * zoom).toInt() + 2,
    )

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
        group.clear()
        selectedRow = null
        selectedRowAt = null
        groupChanged()
    }

    /** From outside (the inspector): select the card showing [identity] and scroll it into view. */
    fun select(identity: ObjectIdentity?) {
        val box = identity?.let(layout::boxOf)
        group.clear()
        box?.let { group += it.placeKey }
        selectedRow = null
        selectedRowAt = null
        groupChanged()
        box?.let { scrollRectToVisible(toView(it.rect)) }
    }

    /**
     * Everything on this scene whose name [pattern] finds: variables' cards, named objects (a
     * global's own memory), and every field or element of every object — collapsed ones too, from
     * the model, where names are whole (the layout's are cut to fit). One pass over the names, each
     * tested once — a regex can match any of them, so no index could skip one — stopping at [limit].
     */
    fun findCards(pattern: Regex, limit: Int): List<CardMatch> {
        val matches = ArrayList<CardMatch>()
        model.sections.forEachIndexed { section, it ->
            for (slot in it.slots) {
                if (!pattern.containsMatchIn(slot.name)) continue
                matches += CardMatch(slot.name, detailOf(slot.type, slot.value, slot.address), RootPlace(section, slot.name), field = -1)
                if (matches.size == limit) return matches
            }
        }
        for (obj in model.objects) {
            val name = obj.identity.name
            if (name != null && pattern.containsMatchIn(name)) {
                matches += CardMatch(name, detailOf(obj.identity.typeName, obj.value, obj.identity.label), obj.identity, field = -1)
                if (matches.size == limit) return matches
            }
            val owner = name ?: shortType(obj.identity.typeName)
            for ((index, field) in obj.fields.withIndex()) {
                if (!pattern.containsMatchIn(field.name)) continue
                val label = when {
                    field.name.all(Char::isDigit) -> "$owner[${field.name}]"
                    field.name.startsWith('[') -> owner + field.name
                    else -> "$owner.${field.name}"
                }
                val value = field.key?.let { "$it → ${field.value}" } ?: field.value
                matches += CardMatch(label, detailOf(field.type, value, obj.identity.label), obj.identity, index)
                if (matches.size == limit) return matches
            }
        }
        return matches
    }

    /** Centers [match] in view and selects it; a field's card is expanded to show its row. False when it's gone. */
    fun reveal(match: CardMatch): Boolean {
        if (match.field >= 0) {
            val identity = match.place as ObjectIdentity
            if (expanded.add(identity)) {
                relayout()
                onExpansionChanged?.invoke()
            }
            val box = layout.boxes.lastOrNull { it.placeKey == identity } ?: return false
            val row = box.rows.getOrNull(match.field) ?: return false
            group.clear()
            selectedRow = row
            selectedRowAt = RowAt(box.key, row.index)
            groupChanged()
            center(Rectangle(box.rect.x + row.x, box.rect.y + row.y, row.width, layout.metrics.rowHeight))
            onSelect?.invoke(row.identity)
        } else {
            val box = layout.boxes.lastOrNull { it.placeKey == match.place } ?: return false
            group.clear()
            group += box.placeKey
            selectedRow = null
            selectedRowAt = null
            groupChanged()
            center(box.rect)
            onSelect?.invoke(box.identity)
        }
        return true
    }

    /** Scrolls [rect] (layout units) to the middle of the view — the new size in place first, should a card have just expanded. */
    private fun center(rect: Rectangle) {
        val viewport = viewport ?: return scrollRectToVisible(toView(rect))
        viewport.parent?.validate()
        val r = toView(rect)
        scrollTo(r.x + r.width / 2 - viewport.extentSize.width / 2, r.y + r.height / 2 - viewport.extentSize.height / 2)
    }

    private fun groupChanged() {
        val selected = layout.boxes.filter { it.placeKey in group || selectedRow != null && it.key == selectedRow?.identity }
        groupKeys = if (group.isEmpty()) emptySet() else selected.filter { it.placeKey in group }.mapTo(HashSet()) { it.key }
        // Picked, a card comes over every other, its arrows with it, and stays there once let go —
        // after every layout too, which deals the cards out in their own order again.
        selected.forEach(layout::raise)
        repaint()
    }


    // Fonts and scale follow the theme and IDE zoom: measure again on every change.
    override fun updateUI() {
        super.updateUI()
        relayout()
    }

    /** The layout plus room past its right and bottom edges — somewhere to move cards to. */
    override fun getPreferredSize(): Dimension {
        val room = JBUI.scale(ROOM)
        return Dimension(((layout.size.width + room) * zoom).roundToInt(), ((layout.size.height + room) * zoom).roundToInt())
    }

    /**
     * Escaped and wrapped in HTML here: tooltips render text starting with `<html>` as HTML, and
     * these start with names the debugged program chose — in bytecode a field, local or class may
     * well be called `<html><img src=…>`. Escaped, it's only ever shown as text.
     */
    override fun getToolTipText(event: MouseEvent): String? {
        if (drag?.moving == true) return null
        val at = toLayout(event.point)
        val box = layout.hit(at) ?: return null
        val text = box.rowAt(at, layout.metrics)?.tooltip ?: box.tooltip
        return XmlStringUtil.wrapInHtml(XmlStringUtil.escapeString(text))
    }

    private fun toggle(box: Box) {
        val identity = box.identity ?: return
        val opening = !expanded.remove(identity)
        if (opening) expanded += identity
        relayout()
        onExpansionChanged?.invoke()
    }

    private fun relayout() {
        drag = null
        val scale = JBUIScale.scale(1f)
        val places = moved[scene].orEmpty().mapValues { (_, at) -> Point((at.x * scale).roundToInt(), (at.y * scale).roundToInt()) }
        layout = CanvasLayout.of(model, Metrics(this), places, expanded)
        // Rows are rebuilt with every layout: the selected one is found again where it was.
        selectedRow = selectedRowAt?.let { at -> layout.boxes.lastOrNull { it.key == at.box }?.rows?.getOrNull(at.index) }
        revalidate()
        groupChanged()
    }

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g)
            GraphicsUtil.setupAntialiasing(g)
            g.color = CardStyle.canvasBackground
            g.fill(g.clipBounds ?: Rectangle(size))
            val m = layout.metrics
            if (layout.boxes.isEmpty()) {
                g.font = m.rowFont
                g.color = CardStyle.secondary
                g.drawString(EMPTY_TEXT, (width - m.rowMetrics.stringWidth(EMPTY_TEXT)) / 2, height / 3)
                return
            }
            // From here on in layout units; the clip comes back in them too.
            g.scale(zoom.toDouble(), zoom.toDouble())
            val clip = g.clipBounds ?: Rectangle(layout.size)
            // Zoomed far out, text shrinks past reading yet is most of the painting cost, with the
            // most cards in view: shapes, bars and arrows alone still show the structure.
            val detailed = zoom >= DETAIL_ZOOM

            if (detailed) {
                g.font = m.titleFont
                g.color = CardStyle.secondary
                for (title in layout.titles) {
                    // A title is one line above its section, starting at the left: only its line's height matters.
                    if (title.baseline + m.titleMetrics.descent >= clip.y && title.baseline - m.titleMetrics.ascent <= clip.maxY) {
                        g.drawString(title.text, title.x, title.baseline)
                    }
                }
            }

            // Card by card, in their order, each with its arrows just under it: an arrow goes with the
            // upper of its two cards — over every card below that one, under it (it ends at its border,
            // not across its text). A raised card brings its arrows up with it.
            val order = HashMap<Box, Int>(layout.boxes.size * 2)
            layout.boxes.forEachIndexed { i, box -> order[box] = i }
            // A card's anchor dots stick out of it by half their size.
            val dot = m.anchor / 2.0
            layout.boxes.forEachIndexed { i, box ->
                for (edge in box.edges) {
                    val other = if (edge.from === box) edge.to else edge.from
                    if ((order[other] ?: -1) > i) continue // the other card is the upper: drawn with it
                    if (!isHighlighted(edge) && clip.intersects(edge.bounds)) paintEdge(g, edge, m, highlighted = false)
                }
                val r = box.rect
                if (clip.intersects(r.x - dot, r.y - dot, r.width + 2 * dot, r.height + 2 * dot)) paintBox(g, box, m, detailed, clip)
            }
            // The selection's arrows over everything, dots included, like a selected card's ring: never
            // lost in a bundle or under a card.
            if (group.isNotEmpty() || selectedRow != null) {
                for (edge in layout.edges) {
                    if (!isHighlighted(edge) || !clip.intersects(edge.bounds)) continue
                    paintEdge(g, edge, m, highlighted = true)
                    if (edge.anchored) paintAnchor(g, edge, m)
                }
            }
        } finally {
            g.dispose()
        }
    }

    /** An arrow of the selection: the selected row's own, or any from or into a selected card. */
    private fun isHighlighted(edge: Edge): Boolean {
        selectedRow?.let { return edge.row === it }
        // Asked of every edge on every paint: nothing selected — the usual case — costs no hashing.
        return group.isNotEmpty() && (edge.from.placeKey in group || edge.to.placeKey in group)
    }

    /** Ringed: a selected card, or where the selected row points. */
    private fun isRinged(box: Box): Boolean = group.isNotEmpty() && box.placeKey in group || box.key == selectedRow?.identity

    /**
     * Highlighted, an arrow gets the same focus-colored outline a selected card does: a wide halo
     * under the curve and around the head, the arrow's own gradient on top of it.
     */
    private fun paintEdge(g: Graphics2D, edge: Edge, m: Metrics, highlighted: Boolean) {
        if (highlighted) {
            g.color = CardStyle.selection
            g.stroke = m.edgeHaloStroke
            g.draw(edge.curve)
            g.draw(edge.head)
        }
        g.paint = edge.paint
        g.stroke = if (highlighted) m.highlightedEdgeStroke else m.edgeStroke
        g.draw(edge.curve)
        g.color = edge.headColor
        g.fill(edge.head)
    }

    /**
     * [detailed]: with its text; without, just the card's shape and its rows' bars — the look zoomed
     * far out. Only the rows within [clip] are painted: an expanded collection may run far past it.
     */
    private fun paintBox(g: Graphics2D, box: Box, m: Metrics, detailed: Boolean, clip: Rectangle) {
        val r = box.rect
        val removed = box.face.change == Change.REMOVED
        val composite = g.composite
        if (removed) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, REMOVED_ALPHA)

        g.paint = box.fill
        g.fill(box.shape)
        g.paint = box.border
        g.stroke = if (removed) m.dashedStroke else m.borderStroke
        g.draw(box.shape)
        if (isRinged(box)) {
            g.color = CardStyle.selection
            g.stroke = m.selectionStroke
            val grow = m.selectionGap
            g.draw(RoundRectangle2D.Float(r.x - grow, r.y - grow, r.width + 2 * grow, r.height + 2 * grow, m.arc + grow, m.arc + grow))
        }
        if (detailed) paintHeader(g, box, m)
        if (box.rows.isNotEmpty()) {
            g.color = CardStyle.divider
            g.fillRect(r.x + m.pad, r.y + m.cardHeight, r.width - 2 * m.pad, m.dividerHeight)
            // Rows are ordered top to bottom (a grid, line by line): relative bounds of what's visible, then a scan of just those.
            val top = clip.y - r.y - m.rowHeight
            val bottom = clip.maxY - r.y
            for (row in box.rows) {
                if (row.y < top) continue
                if (row.y > bottom) break
                paintRow(g, box, row, m, detailed)
            }
        }
        // Its anchors with it: a dot on the border where a pointer leaves the card or a row — under
        // whatever card lies over this one, like the rest of it.
        for (edge in box.edges) {
            if (edge.from === box && edge.anchored) paintAnchor(g, edge, m)
        }
        g.composite = composite
    }

    private fun paintAnchor(g: Graphics2D, edge: Edge, m: Metrics) {
        g.color = (edge.row?.palette ?: edge.from.face.palette).accent
        g.fillOval(edge.startX - m.anchor / 2, edge.startY - m.anchor / 2, m.anchor, m.anchor)
    }

    /** The header's text: chevron, change badge, name, type; the value; the address. */
    private fun paintHeader(g: Graphics2D, box: Box, m: Metrics) {
        val r = box.rect
        val face = box.face
        val palette = face.palette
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
    }

    /** A compact line: a bar in the value's color (or its change's), the name, the value, the type on the right. */
    private fun paintRow(g: Graphics2D, box: Box, row: Row, m: Metrics, detailed: Boolean) {
        val x = box.rect.x + row.x
        val y = box.rect.y + row.y
        val composite = g.composite
        if (row.change == Change.REMOVED) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, REMOVED_ALPHA)
        val palette = row.palette
        // The selected row itself; with cards selected, every row pointing at one of them.
        if (row === selectedRow || row.identity != null && row.identity in groupKeys) {
            g.color = CardStyle.rowSelection
            g.fillRoundRect(x - m.rowInset, y, row.width + 2 * m.rowInset, m.rowHeight, m.bar * 2, m.bar * 2)
        }
        g.color = when (row.change) {
            Change.ADDED -> CardStyle.added
            Change.CHANGED -> CardStyle.changed
            else -> palette.accent
        }
        g.fillRoundRect(x, y + m.barInset, m.bar, m.rowHeight - 2 * m.barInset, m.bar, m.bar)
        if (!detailed) {
            g.composite = composite
            return
        }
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
private const val MIN_ZOOM = 0.25f
private const val MAX_ZOOM = 3f

/** Below this zoom text is ~5px or less: not drawn at all. */
private const val DETAIL_ZOOM = 0.45f

/** Per wheel notch: ten notches take about 2.6×. */
private const val ZOOM_STEP = 1.1f

/** Free space past the last card, right and bottom, in unscaled pixels. */
private const val ROOM = 400

/**
 * A search hit: [label] names it (`a`, `globalNode`, `Node.next`), [detail] tells same-named ones
 * apart (type, value, address). [place]: its card's place key; [field]: its row there, or -1 for
 * the card itself.
 */
class CardMatch internal constructor(val label: String, val detail: String, internal val place: Any, internal val field: Int)

private fun detailOf(type: String?, value: String, address: String?): String =
    listOfNotNull(shortType(type).ifEmpty { null }, value.trim().ifEmpty { null }, address?.ifEmpty { null }).joinToString("  ·  ")

/** A row by where it sits: the key of its card and its index among the card's rows. */
private data class RowAt(val box: Any, val index: Int)

/**
 * A drag in progress: the cards it moves and where each started, the press in layout units and on
 * screen ([origin]), and the card a plain click inside a group narrows the selection to.
 */
private class Drag(val members: List<Box>, val starts: List<Point>, val press: Point, val origin: Point, val collapseTo: Any?) {
    var moving = false

    /** The group's top-left corner: how far it may go up and left. */
    val minX = starts.minOf { it.x }
    val minY = starts.minOf { it.y }
}


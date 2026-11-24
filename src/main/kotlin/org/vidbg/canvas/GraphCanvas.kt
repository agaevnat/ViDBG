package org.vidbg.canvas

import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import com.intellij.xml.util.XmlStringUtil
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.graph.CanvasModel
import org.vidbg.graph.RootKey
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
import javax.swing.JComponent
import javax.swing.JViewport
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The scene as cards and arrows: the variables the user put here from the pool ([place]), where
 * they were put, and the objects they reach, each next to the card that reached it. Everything
 * geometric — card shapes, gradients, curves, arrowheads, fitted strings — is built once per layout ([CanvasLayout]: per model, theme, scale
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
    /** A card was expanded — where its pointers lead may not be read yet — or collapsed. */
    var onExpansionChanged: (() -> Unit)? = null

    /** A variable was put on the canvas — its graph is to be read — or back into the pool. */
    var onPlacementChanged: (() -> Unit)? = null

    /** The pool beside it: a variable's card dropped there goes back into it. Set by the pool. */
    internal var pool: CardPool? = null

    /** A card carried between the canvas and the pool, over both: one for the two of them. */
    internal val carriedCard = CarriedCard()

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
     * Per scene, like [moved]: the variables the user put on the canvas. Every variable starts in
     * the pool; one put here stays, step after step, till dropped back into the pool.
     */
    private val placed = object : LinkedHashMap<Any, LinkedHashSet<RootKey>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, LinkedHashSet<RootKey>>) = size > REMEMBERED_SCENES
    }

    /** The variables on the canvas of scene [sceneKey] — only these are read past their own value. A copy: EDT only here. */
    fun placedRoots(sceneKey: Any?): Set<RootKey> = placed[sceneKey ?: NO_SCENE]?.let(::HashSet) ?: emptySet()

    /**
     * Cards dropped here from the pool, as they were carried — shown at once, at the drop, till the
     * read of the frame brings them (with their arrows). Not cards to touch yet: painted only.
     */
    private val provisional = LinkedHashMap<RootKey, Box>()

    /** Variables' cards dropped into the pool: gone at once, till the read of the frame leaves them out. */
    private val hidden = HashSet<RootKey>()

    /** View pixels per layout unit — what a card carried from the pool is sized by: as it will land. */
    internal val zoomScale: Float get() = zoom

    /**
     * Puts the variable [key] of the shown scene on the canvas — with its corner at [at] (on screen)
     * when dropped there, else where it would be laid out. [card]: as it was carried — shown there at
     * once, the real one coming with the read it's put here for.
     */
    internal fun place(key: RootKey, at: Point?, card: Box?) {
        if (at != null) {
            val inLayout = toLayout(Point(at).also { SwingUtilities.convertPointFromScreen(it, this) })
            val x = max(0, inLayout.x)
            val y = max(0, inLayout.y)
            val scale = JBUIScale.scale(1f)
            moved.getOrPut(scene) { HashMap() }[key] = Point((x / scale).roundToInt(), (y / scale).roundToInt())
            if (card != null) {
                provisional[key] = Box(Rectangle(x, y, card.rect.width, card.rect.height), card.face, key, key, null, card.tooltip, false, false, emptyList(), layout.metrics)
                repaint()
            }
        }
        hidden.remove(key)
        // Already on the canvas: only a drop moves it.
        if (placed.getOrPut(scene) { LinkedHashSet() }.add(key)) onPlacementChanged?.invoke() else if (at != null) relayout()
    }

    /** Back into the pool: the cards go at once, and with the next read whatever only they led to. */
    private fun unplace(keys: Collection<RootKey>) {
        val roots = placed[scene] ?: return
        if (roots.removeAll(keys.toSet())) {
            hidden += keys
            group.removeAll(keys.toSet())
            groupChanged()
            onPlacementChanged?.invoke()
        }
    }

    /** The card at [at] (layout units) — not one gone into the pool. */
    private fun hit(at: Point): Box? = layout.boxes.lastOrNull { it.rect.contains(at) && it.placeKey !in hidden }

    /** Whether [point] (on screen) is over the canvas's visible part — where a variable can be dropped. */
    fun acceptsDrop(point: Point): Boolean {
        val local = Point(point).also { SwingUtilities.convertPointFromScreen(it, this) }
        return visibleRect.contains(local)
    }


    /**
     * Objects whose cards are expanded — per object, not per scene: it's the same object in memory
     * whichever function shows it, so opened once it stays open everywhere. In the order expanded:
     * in a scene shown afresh, the last one's card is drawn over the earlier ones' ([restack]).
     */
    private val expanded = LinkedHashSet<ObjectIdentity>()

    /** The objects whose cards are expanded — whose pointers' targets every pause reads too. A copy: EDT only here. */
    fun expandedObjects(): Set<ObjectIdentity> = HashSet(expanded)

    private val scene: Any get() = model.sceneKey ?: NO_SCENE

    /** The scene [layout] was made for: its next layout tells what's new to it only within the same scene. */
    private var layoutScene: Any? = null

    private var drag: Drag? = null

    /** Panning in progress: where the press was on screen, and the view position then. */
    private var pan: Pan? = null

    /** View pixels per layout unit. */
    private var zoom = 1f

    init {
        isOpaque = true
        // Not Swing's autoscroll: once the mouse is past the visible part, it holds back the real drag
        // events and sends its own instead, ten a second — a card pressed against an edge, or carried
        // out over the pool, would crawl after the mouse. The canvas scrolls itself ([edgeScroll]).
        autoscrolls = false
        toolTipText = "" // registers with the tooltip manager; the text comes per point from getToolTipText(event)
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                // Picking here: whatever was picked in the pool no longer is.
                pool?.select(null)
                val at = toLayout(e.point)
                val box = hit(at)
                val additive = e.isControlDown || e.isMetaDown
                if (box == null) {
                    // Empty canvas: dragged, it pans and the selection stays; only a click clears it — on release.
                    pan = Pan(e.locationOnScreen, viewport?.viewPosition, additive)
                    return
                }
                if (box.chevronContains(at, layout.metrics)) {
                    toggle(box)
                    return
                }
                // Ctrl works on whole cards: a row can't be part of a group.
                val row = if (additive) null else box.rowAt(at, layout.metrics)
                var collapseTo: Any? = null
                selectedRow = row?.takeIf { it.identity != null }
                selectedRowAt = selectedRow?.let { RowAt(box.key, it.index) }
                when {
                    additive -> if (!group.remove(box.placeKey)) group += box.placeKey
                    selectedRow != null -> group.clear()
                    // Pressed inside the group: kept whole so it can be dragged; a plain click narrows it on release.
                    box.placeKey in group -> if (group.size > 1) collapseTo = box.placeKey
                    else -> {
                        group.clear()
                        group += box.placeKey
                    }
                }
                groupChanged()
                // A card grabbed outside the group (by a row) moves alone.
                val members = if (box.placeKey in group) layout.boxes.filter { it.placeKey in group } else listOf(box)
                drag = Drag(members, members.map { Point(it.rect.x, it.rect.y) }, at, e.point, collapseTo, box)
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val at = toLayout(e.point)
                val box = hit(at) ?: return
                if (box.expandable && !box.chevronContains(at, layout.metrics)) toggle(box)
            }

            override fun mouseDragged(e: MouseEvent) {
                pan?.let { pan ->
                    // Screen coordinates: the view moving under the mouse doesn't feed back into the delta.
                    val screen = e.locationOnScreen
                    val dx = screen.x - pan.origin.x
                    val dy = screen.y - pan.origin.y
                    // A click that wobbles a pixel or two is still a click, not a pan.
                    if (!pan.moving && abs(dx) + abs(dy) < layout.metrics.dragThreshold) return
                    pan.moving = true
                    pan.start?.let { scrollTo(it.x - dx, it.y - dy) }
                    return
                }
                val drag = drag ?: return
                if (!drag.moving) {
                    // A click that wobbles a pixel or two is still a click, not a move.
                    if (abs(e.x - drag.origin.x) + abs(e.y - drag.origin.y) < layout.metrics.dragThreshold) return
                    drag.moving = true
                    // A variable's card is lifted — carried over the window ([CarriedCard]) from the first
                    // move to the drop, exactly as a card carried in from the pool is: one way to carry a
                    // card, whichever way it goes. Its place here follows underneath, so its arrows do too.
                    drag.lifted = drag.grabbed.placeKey is RootKey
                    drag.members.forEach(layout::raise)
                }
                drag.mouse = e.locationOnScreen
                dragTo(drag, e.locationOnScreen)
                // Past the visible part — and not on its way into the pool — the canvas scrolls after it.
                val past = !visibleRect.contains(e.point) && !drag.overPool
                if (past) edgeScroll.start() else edgeScroll.stop()
            }

            override fun mouseReleased(e: MouseEvent) {
                pan?.let { pan ->
                    this@GraphCanvas.pan = null
                    if (!pan.moving) clickedEmpty(pan.additive)
                    return
                }
                val drag = drag ?: return
                this@GraphCanvas.drag = null
                edgeScroll.stop()
                if (!drag.moving) {
                    drag.collapseTo?.let {
                        group.clear()
                        group += it
                        groupChanged()
                    }
                    return
                }
                carriedCard.drop()
                // Dropped on the pool: the variables among them go back into it — there at once, as they
                // were here; objects can't, they stay.
                val toPool = if (drag.overPool) drag.members.mapNotNull { it.placeKey as? RootKey } else emptyList()
                for (key in toPool) {
                    val box = drag.members.first { it.placeKey == key }
                    pool?.arrive(key, model.sections.getOrNull(key.section)?.title.orEmpty(), box.face, box.tooltip)
                }
                // Whatever is left past the left edge — let go short of the pool, or an object carried
                // along — comes back in, the group's formation kept.
                val minX = drag.members.filter { it.placeKey !in toPool }.minOfOrNull { it.rect.x } ?: 0
                if (minX < 0) drag.members.forEach { if (it.placeKey !in toPool) layout.move(it, it.rect.x - minX, it.rect.y) }
                repaint()
                val scale = JBUIScale.scale(1f)
                val places = moved.getOrPut(scene) { HashMap() }
                for (box in drag.members) {
                    if (box.placeKey in toPool) continue
                    places[box.placeKey] = Point((box.rect.x / scale).roundToInt(), (box.rect.y / scale).roundToInt())
                }
                if (toPool.isNotEmpty()) unplace(toPool)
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

    /**
     * [drag]'s cards where the mouse at [screen] has them — moved by the mouse itself, or by the
     * view scrolling under a mouse held past the edge ([scrollAtEdge]).
     */
    private fun dragTo(drag: Drag, screen: Point) {
        val local = Point(screen).also { SwingUtilities.convertPointFromScreen(it, this) }
        drag.overPool = drag.lifted && pool?.accepts(screen) == true
        val width = layout.size.width
        val height = layout.size.height
        val at = toLayout(local)
        // One offset for the whole group, stopped at the top (and, unless it can go into the pool,
        // left) edge as a block — no card pushed out of formation.
        val dx = if (drag.lifted) at.x - drag.press.x else max(at.x - drag.press.x, -drag.minX)
        val dy = max(at.y - drag.press.y, -drag.minY)
        // Started from the first card's area, not an empty Rectangle: that one's (0, 0) would join the union.
        var dirty: Rectangle? = null
        drag.members.forEachIndexed { i, box ->
            val area = layout.move(box, drag.starts[i].x + dx, drag.starts[i].y + dy, keepIn = !drag.lifted)
            dirty = dirty?.apply { add(area) } ?: area
        }
        dirty?.let { repaint(toView(it)) }
        if (drag.lifted) {
            val corner = Point((drag.grabbed.rect.x * zoom).roundToInt(), (drag.grabbed.rect.y * zoom).roundToInt())
            SwingUtilities.convertPointToScreen(corner, this)
            carriedCard.carry(this, drag.grabbed, corner, zoom, CARRIED_ALPHA, layout.metrics, ringed = drag.grabbed.placeKey in group)
        }
        // Dragged past the edge: the scroll pane must learn the canvas grew before it can scroll there.
        if (layout.size.width != width || layout.size.height != height) revalidate()
    }

    /** While a dragged card's mouse is held past the visible part: the view scrolls toward it, the cards along. */
    private val edgeScroll = Timer(EDGE_SCROLL_MS) { scrollAtEdge() }

    /**
     * One step toward where the mouse is held past the edge — the farther past it, the faster, up to
     * a cap — then the cards to where the mouse now has them. Where the view can't scroll any more,
     * nothing happens: the mouse's own moves go on as ever.
     */
    private fun scrollAtEdge() {
        val drag = drag
        val viewport = viewport
        val mouse = drag?.mouse
        if (drag == null || viewport == null || mouse == null || drag.overPool) return edgeScroll.stop()
        val local = Point(mouse).also { SwingUtilities.convertPointFromScreen(it, this) }
        val visible = visibleRect
        val cap = JBUI.scale(EDGE_SCROLL_MAX)
        val dx = when {
            local.x < visible.x -> -min(visible.x - local.x, cap)
            local.x >= visible.maxX -> min(local.x - visible.maxX.toInt(), cap)
            else -> 0
        }
        val dy = when {
            local.y < visible.y -> -min(visible.y - local.y, cap)
            local.y >= visible.maxY -> min(local.y - visible.maxY.toInt(), cap)
            else -> 0
        }
        if (dx == 0 && dy == 0) return edgeScroll.stop()
        val before = viewport.viewPosition
        scrollTo(before.x + dx, before.y + dy)
        // Against the top or left edge: nothing to scroll — idle till the mouse moves again. Right and
        // down the canvas grows with the cards carried there: once it has, the next step scrolls on.
        if (viewport.viewPosition != before) dragTo(drag, mouse) else if (dx <= 0 && dy <= 0) edgeScroll.stop()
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
        // The same frame shown again (picked anew in the same pause) comes with the very same model.
        if (model === this.model) return
        if (model.sceneKey != this.model.sceneKey) {
            provisional.clear()
            hidden.clear()
        } else if (provisional.isNotEmpty() || hidden.isNotEmpty()) {
            // What a drop showed at once stays till a read knows it: a card put here, till it's laid
            // out; one sent to the pool, till it isn't.
            val shown = HashSet<RootKey>()
            model.sections.forEachIndexed { i, section -> section.slots.forEach { shown += RootKey(i, it.name) } }
            provisional.keys.retainAll { it !in shown }
            hidden.retainAll { it in shown }
        }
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
        placed.clear()
        provisional.clear()
        hidden.clear()
        expanded.clear()
        group.clear()
        selectedRow = null
        selectedRowAt = null
        groupChanged()
    }

    /**
     * Everything on this scene whose name [pattern] finds: variables' cards — on the canvas, then in
     * the pool — named objects (a global's own memory), and every field or element of every object —
     * collapsed ones too, from the model, where names are whole (the layout's are cut to fit). One
     * pass over the names, each tested once — a regex can match any of them, so no index could skip
     * one — stopping at [limit].
     */
    fun findCards(pattern: Regex, limit: Int): List<CardMatch> {
        val matches = ArrayList<CardMatch>()
        model.sections.forEachIndexed { section, it ->
            for (slot in it.slots) {
                if (!pattern.containsMatchIn(slot.name)) continue
                matches += CardMatch(slot.name, detailOf(slot.type, slot.value, slot.address), RootKey(section, slot.name), field = -1)
                if (matches.size == limit) return matches
            }
        }
        pool?.findCards(pattern, limit, matches)
        if (matches.size >= limit) return matches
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
        if (match.inPool) {
            // There, not here: nothing selected on the canvas meanwhile.
            clearSelection()
            return pool?.reveal(match.place as RootKey) == true
        }
        pool?.select(null)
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
        } else {
            val box = layout.boxes.lastOrNull { it.placeKey == match.place } ?: return false
            group.clear()
            group += box.placeKey
            selectedRow = null
            selectedRowAt = null
            groupChanged()
            center(box.rect)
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

    /** A click on the empty canvas: nothing selected any more — but with Ctrl, the group stays. */
    private fun clickedEmpty(additive: Boolean) {
        selectedRow = null
        selectedRowAt = null
        if (!additive) group.clear()
        groupChanged()
    }

    /** Something picked in the pool instead: nothing selected here. Nothing was: nothing to do. */
    internal fun clearSelection() {
        if (group.isEmpty() && selectedRow == null) return
        clickedEmpty(additive = false)
    }

    private fun groupChanged() {
        val selected = layout.boxes.filter { it.placeKey in group || selectedRow != null && it.key == selectedRow?.identity }
        groupKeys = if (group.isEmpty()) emptySet() else selected.filter { it.placeKey in group }.mapTo(HashSet()) { it.key }
        // Picked, a card comes over every other, its arrows with it, and stays there once let go —
        // after every layout too: the stacking goes on from the last one ([restack]).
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
        val box = hit(at) ?: return null
        val text = box.rowAt(at, layout.metrics)?.tooltip ?: box.tooltip
        return XmlStringUtil.wrapInHtml(XmlStringUtil.escapeString(text))
    }

    private fun toggle(box: Box) {
        val identity = box.identity ?: return
        // Expanded, it comes over every other card: what it's grown to show mustn't lie under them.
        val opened = !expanded.remove(identity)
        if (opened) expanded += identity
        relayout(raised = box.placeKey.takeIf { opened })
        onExpansionChanged?.invoke()
    }

    /** Lays the cards out again; [raised]'s card comes on top of the rest (only the selection over it). */
    private fun relayout(raised: Any? = null) {
        // A layout mid-drag (a pause came) ends the drag — its cards are rebuilt — and what it carried with it.
        if (drag != null) {
            carriedCard.drop()
            edgeScroll.stop()
        }
        drag = null
        val previous = layout.takeIf { layoutScene == scene }
        val scale = JBUIScale.scale(1f)
        val places = moved[scene].orEmpty().mapValues { (_, at) -> Point((at.x * scale).roundToInt(), (at.y * scale).roundToInt()) }
        layout = CanvasLayout.of(model, Metrics(this), places, expanded)
        layoutScene = scene
        restack(previous)
        raised?.let { key -> layout.boxes.lastOrNull { it.placeKey == key }?.let(layout::raise) }
        // Rows are rebuilt with every layout: the selected one is found again where it was.
        selectedRow = selectedRowAt?.let { at -> layout.boxes.lastOrNull { it.key == at.box }?.rows?.getOrNull(at.index) }
        revalidate()
        groupChanged()
    }

    /**
     * What's in front. Within the scene, the stacking goes on from [previous] (its last layout):
     * every card keeps its place in it, and the cards new since — a step created them, an expansion
     * revealed them — come over all of them, seen where they appear; nothing already there sinks.
     * A scene shown afresh starts from the laid-out order with the expanded cards over it, the
     * latest expanded topmost. The selection comes over everything ([groupChanged], right after).
     */
    private fun restack(previous: CanvasLayout?) {
        if (previous == null) {
            val byKey = layout.boxes.associateBy { it.placeKey }
            for (identity in expanded) byKey[identity]?.let(layout::raise)
            return
        }
        val rank = HashMap<Any, Int>(previous.boxes.size * 2)
        previous.boxes.forEachIndexed { i, box -> rank[box.placeKey] = i }
        layout.restack { rank[it.placeKey] ?: Int.MAX_VALUE }
    }

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g)
            GraphicsUtil.setupAntialiasing(g)
            g.color = CardStyle.canvasBackground
            g.fill(g.clipBounds ?: Rectangle(size))
            val m = layout.metrics
            val empty = layout.boxes.isEmpty() && provisional.isEmpty()
            if (empty) {
                g.font = m.rowFont
                g.color = CardStyle.secondary
                val text = if (model.pool.isEmpty()) EMPTY_TEXT else DROP_TEXT
                g.drawString(text, (width - m.rowMetrics.stringWidth(text)) / 2, height / 3)
            } else {
                // In layout units; the clip comes back in them too.
                val scene = g.create() as Graphics2D
                try {
                    scene.scale(zoom.toDouble(), zoom.toDouble())
                    paintScene(scene, m, scene.clipBounds ?: Rectangle(layout.size))
                } finally {
                    scene.dispose()
                }
            }
        } finally {
            g.dispose()
        }
    }

    private fun paintScene(g: Graphics2D, m: Metrics, clip: Rectangle) {
        // Zoomed far out, text shrinks past reading yet is most of the painting cost, with the
        // most cards in view: shapes, bars and arrows alone still show the structure.
        val detailed = zoom >= DETAIL_ZOOM

        // Card by card, in their order, each with its arrows just under it: an arrow goes with the
        // upper of its two cards — over every card below that one, under it (it ends at its border,
        // not across its text). A raised card brings its arrows up with it. Which card is the upper is
        // its [Box.z]: kept by the layout as cards are raised — nothing to index on every paint.
        // A card's anchor dots stick out of it by half their size.
        val dot = m.anchor / 2.0
        // Cards just dropped into the pool: not drawn, nor any arrow of theirs — usually none, nothing to test.
        val gone = hidden.takeIf { it.isNotEmpty() }
        for (box in layout.boxes) {
            if (gone != null && box.placeKey in gone) continue
            for (edge in box.edges) {
                val other = if (edge.from === box) edge.to else edge.from
                if (other.z > box.z) continue // the other card is the upper: drawn with it
                if (gone != null && other.placeKey in gone) continue
                if (!isHighlighted(edge) && clip.intersects(edge.bounds)) paintEdge(g, edge, m, highlighted = false)
            }
            val r = box.rect
            if (clip.intersects(r.x - dot, r.y - dot, r.width + 2 * dot, r.height + 2 * dot)) paintBox(g, box, m, detailed, clip)
        }
        // Cards just dropped here from the pool, where they were dropped, over everything: the real ones come with the read.
        for (box in provisional.values) {
            paintShell(g, box, m)
            if (detailed) paintHeader(g, box, m, this)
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
        // Lifted: drawn over the window, whole ([CarriedCard]) — only its arrows' dots here.
        if (drag?.lifted == true && box === drag?.grabbed) {
            for (edge in box.edges) if (edge.from === box && edge.anchored) paintAnchor(g, edge, m)
            return
        }
        val r = box.rect
        val composite = g.composite
        // Gone since the last read, or on its way back to the pool: faded.
        val alpha = when {
            box.face.change == Change.REMOVED -> REMOVED_ALPHA
            drag?.takeIf { it.overPool }?.members?.contains(box) == true -> CARRIED_ALPHA
            else -> 1f
        }
        if (alpha < 1f) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha)

        paintShell(g, box, m)
        if (isRinged(box)) paintRing(g, box, m)
        if (detailed) paintHeader(g, box, m, this)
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
private const val DROP_TEXT = "Drag variables here from the list on the left"
private const val REMEMBERED_SCENES = 32

private const val REMOVED_ALPHA = 0.45f
private const val MIN_ZOOM = 0.25f
private const val MAX_ZOOM = 3f

/** Below this zoom text is ~5px or less: not drawn at all. */
private const val DETAIL_ZOOM = 0.45f

/** Per wheel notch: ten notches take about 2.6×. */
private const val ZOOM_STEP = 1.1f

/** Edge scrolling: a step per tick, about 60 a second; at most this far (unscaled px) per step — however far past the edge the mouse is. */
private const val EDGE_SCROLL_MS = 16
private const val EDGE_SCROLL_MAX = 24

/** Free space past the last card, right and bottom, in unscaled pixels. */
private const val ROOM = 400

/**
 * A search hit: [label] names it (`a`, `globalNode`, `Node.next`), [detail] tells same-named ones
 * apart (type, value, address — and that it's in the pool). [place]: its card's place key; [field]:
 * its row there, or -1 for the card itself. [inPool]: a variable's card in the pool, not on the canvas.
 */
class CardMatch internal constructor(
    val label: String,
    val detail: String,
    internal val place: Any,
    internal val field: Int,
    internal val inPool: Boolean = false,
)

private fun detailOf(type: String?, value: String, address: String?): String =
    listOfNotNull(shortType(type).ifEmpty { null }, value.trim().ifEmpty { null }, address?.ifEmpty { null }).joinToString("  ·  ")

/** A row by where it sits: the key of its card and its index among the card's rows. */
private data class RowAt(val box: Any, val index: Int)

/**
 * A drag in progress: the cards it moves and where each started, the press in layout units and on
 * screen ([origin]), the card a plain click inside a group narrows the selection to, and the card
 * the mouse holds ([grabbed]).
 */
private class Drag(val members: List<Box>, val starts: List<Point>, val press: Point, val origin: Point, val collapseTo: Any?, val grabbed: Box) {
    var moving = false

    /** Over the pool: letting go returns the variables among these. */
    var overPool = false

    /** [grabbed] — a variable's card — is carried over the window ([CarriedCard]): not drawn by the canvas meanwhile. */
    var lifted = false

    /** Where the mouse last was, on screen: what scrolling at the edge moves the cards after. */
    var mouse: Point? = null

    /** Where in [grabbed] the mouse holds it, in layout units — how the pool shows it under the mouse. */
    val grab = Point(press.x - grabbed.rect.x, press.y - grabbed.rect.y)

    /** The group's top-left corner: how far it may go up and left. */
    val minX = starts.minOf { it.x }
    val minY = starts.minOf { it.y }
}

/**
 * A press on the empty canvas: on screen ([origin]), the view position then ([start]; null without
 * a viewport — nothing to pan), and whether Ctrl was down. Moved, it pans; let go unmoved, a click.
 */
private class Pan(val origin: Point, val start: Point?, val additive: Boolean) {
    var moving = false
}


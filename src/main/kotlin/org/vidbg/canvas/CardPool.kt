package org.vidbg.canvas

import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.util.ui.GraphicsUtil
import com.intellij.xml.util.XmlStringUtil
import org.vidbg.graph.PoolEntry
import org.vidbg.graph.RootKey
import java.awt.AlphaComposite
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JViewport
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The variables not on the canvas, as the cards they'd be there — the same faces, colors and change
 * badges, kept up to date; nothing past a variable's own value is read. A card dragged out onto the
 * canvas (or double-clicked) goes there, its graph read; a variable's card dragged back here returns.
 *
 * Carried either way, a card is the same one thing: lifted over the window ([CarriedCard]) at the
 * canvas's size from the first move to the drop. And where it's dropped it is at once — here, or
 * gone from here — not only once the frame is read again ([leaving], [arriving]).
 */
class CardPool(private val canvas: GraphCanvas) : JComponent(), Scrollable {
    private var entries: List<PoolEntry> = emptyList()

    /** The scene [entries] are of ([org.vidbg.graph.CanvasModel.sceneKey]). */
    private var scene: Any? = null

    /** Put on the canvas from here: not shown, till a read of the frame no longer lists them here. */
    private val leaving = HashSet<RootKey>()

    /** Dropped back here from the canvas: shown, till a read of the frame lists them here itself. */
    private val arriving = LinkedHashMap<RootKey, Item>()

    private var metrics = Metrics(this)
    private var items: List<Item> = emptyList()

    /** [items]' cards, in the same order. */
    private var boxes: List<Box> = emptyList()
    private var titles: List<Title> = emptyList()
    private var contentHeight = 0

    /** The width [boxes] were fitted to: a card is never wider than the pool. */
    private var laidOutWidth = -1

    /** A card of the pool pressed, maybe to be carried out. */
    private var press: Press? = null

    /** The card picked here — clicked, or found by the search: ringed, as on the canvas. One at a time, there or here. */
    private var selected: RootKey? = null

    /** A watch's card asked to go: its expression is to be removed from the watches. */
    var onRemoveWatch: ((String) -> Unit)? = null

    init {
        isOpaque = true
        toolTipText = "" // registers with the tooltip manager; the text comes per point from getToolTipText(event)
        canvas.pool = this
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val index = indexAt(e.point).takeIf { it >= 0 }
                select(index?.let { items[it].key })
                if (index == null) return
                // Picked here: nothing is on the canvas.
                canvas.clearSelection()
                val item = items[index]
                // A watch's card: its own menu, to remove it. Nothing to carry.
                if (SwingUtilities.isRightMouseButton(e)) {
                    if (item.watch) watchMenu(item.key.name).show(this@CardPool, e.x, e.y)
                    return
                }
                val box = boxes[index]
                press = Press(item, e.locationOnScreen, Point(e.x - box.rect.x, e.y - box.rect.y))
            }

            override fun mouseDragged(e: MouseEvent) {
                val press = press ?: return
                if (!press.moving) {
                    if (abs(e.xOnScreen - press.origin.x) + abs(e.yOnScreen - press.origin.y) < metrics.dragThreshold) return
                    press.moving = true
                    // The card as the canvas will have it: its full width, the canvas's zoom.
                    val item = press.item
                    val width = item.face.width(metrics)
                    press.carried = Box(Rectangle(0, 0, width, metrics.cardHeight), item.face.fitted(width, metrics), item.key, item.key, null, item.tooltip, false, false, emptyList(), metrics)
                    repaintCard(item.key)
                }
                canvas.carriedCard.carry(this@CardPool, press.carried!!, press.corner(e, canvas.zoomScale), canvas.zoomScale, CARRIED_ALPHA, metrics)
            }

            override fun mouseReleased(e: MouseEvent) {
                val press = press ?: return
                this@CardPool.press = null
                if (!press.moving) return
                canvas.carriedCard.drop()
                repaintCard(press.item.key)
                if (!canvas.acceptsDrop(e.locationOnScreen)) return
                leave(press.item.key)
                canvas.place(press.item.key, press.corner(e, canvas.zoomScale), press.carried)
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                val index = indexAt(e.point).takeIf { it >= 0 } ?: return
                val key = items[index].key
                leave(key)
                canvas.place(key, at = null, card = null)
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
    }

    /**
     * The pool of the shown frame. What was put on the canvas or dropped back here waits for the
     * read that knows it; the same pool as shown, with nothing waiting resolved: nothing to do.
     */
    fun show(pool: List<PoolEntry>, sceneKey: Any?) {
        // Another scene's variables: nothing of this one's waits for them.
        if (sceneKey != scene) {
            scene = sceneKey
            leaving.clear()
            arriving.clear()
            selected = null
        }
        // Usually nothing waits: nothing to look up.
        val resolved = (leaving.isNotEmpty() || arriving.isNotEmpty()) && pool.mapTo(HashSet()) { it.key }.let { keys ->
            leaving.retainAll(keys) or arriving.keys.retainAll { it !in keys }
        }
        if (pool == entries && !resolved) return
        entries = pool
        changed()
    }

    /** A variable's card dropped back here from the canvas: here at once, as it was there. */
    internal fun arrive(key: RootKey, sectionTitle: String, face: Face, tooltip: String) {
        arriving[key] = Item(key, sectionTitle, face, tooltip)
        changed()
    }

    /** Put on the canvas: gone from here at once. */
    private fun leave(key: RootKey) {
        leaving += key
        arriving.remove(key)
        changed()
    }

    private fun changed() {
        relayout()
        revalidate()
        repaint()
    }

    /** The cards here whose variable's name [pattern] finds, added to [into] till it holds [limit]. */
    internal fun findCards(pattern: Regex, limit: Int, into: MutableList<CardMatch>) {
        for (item in items) {
            if (into.size >= limit) return
            if (!pattern.containsMatchIn(item.key.name)) continue
            val detail = listOf(POOL, item.face.type, item.face.value).filter { it.isNotEmpty() }.joinToString("  ·  ")
            into += CardMatch(item.key.name, detail, item.key, field = -1, inPool = true)
        }
    }

    /** Picks the card of [key] and scrolls it to the middle of the pool. False when it's gone from here. */
    internal fun reveal(key: RootKey): Boolean {
        val box = boxes.firstOrNull { it.placeKey == key } ?: return false
        select(key)
        val viewport = parent as? JViewport ?: return true.also { scrollRectToVisible(box.rect) }
        val y = box.rect.y + box.rect.height / 2 - viewport.extentSize.height / 2
        viewport.viewPosition = Point(0, y.coerceIn(0, max(0, height - viewport.extentSize.height)))
        return true
    }

    /** Picks the card of [key] — none for null — ringing it as on the canvas. */
    internal fun select(key: RootKey?) {
        if (key == selected) return
        selected?.let(::repaintCard)
        selected = key
        key?.let(::repaintCard)
    }

    /** Whether [point] (on screen) is over the pool — all its viewport, below the last card too: where a variable's card dropped goes back. */
    internal fun accepts(point: Point): Boolean {
        val area = parent as? JViewport ?: this
        val local = Point(point).also { SwingUtilities.convertPointFromScreen(it, area) }
        return area.visibleRect.contains(local)
    }

    private fun indexAt(point: Point): Int = boxes.indexOfLast { it.rect.contains(point) }

    /** The card of variable [key], wherever the pool has it now — a pool may be laid out again mid-drag. */
    private fun repaintCard(key: RootKey) {
        val box = boxes.firstOrNull { it.placeKey == key } ?: return
        repaint(Rectangle(box.rect).apply { grow(metrics.cardMargin, metrics.cardMargin) })
    }

    /**
     * Section by section, as on the canvas: its title, then its variables' cards, one under another —
     * one just dropped back at the end of its section. Each as wide as its text (capped like the
     * canvas's), and never wider than the pool.
     */
    private fun relayout() {
        val m = metrics
        val shown = ArrayList<Item>(entries.size + arriving.size)
        for (entry in entries) if (entry.key !in leaving && entry.key !in arriving) shown += itemOf(entry)
        shown += arriving.values
        shown.sortBy { it.key.section } // stable: each section's own order kept
        val room = max(m.minWidth, width - 2 * m.pad)
        val boxes = ArrayList<Box>(shown.size)
        val titles = ArrayList<Title>()
        var y = m.pad
        var section = -1
        for (item in shown) {
            if (item.key.section != section) {
                if (section >= 0) y += m.sectionGap
                section = item.key.section
                titles += Title(item.sectionTitle, m.pad, y + m.titleMetrics.ascent)
                y += m.titleMetrics.height + m.gap / 2
            }
            val cardWidth = min(item.face.width(m), room)
            boxes += Box(Rectangle(m.pad, y, cardWidth, m.cardHeight), item.face.fitted(cardWidth, m), item.key, item.key, null, item.tooltip, false, false, emptyList(), m)
            y += m.cardHeight + m.gap
        }
        this.items = shown
        this.boxes = boxes
        this.titles = titles
        contentHeight = y + m.pad
        laidOutWidth = width
    }

    private fun itemOf(entry: PoolEntry): Item {
        val value = entry.value.trim()
        // The corner as on the canvas — never repeating the value when that already is the address.
        val face = Face(
            name = entry.key.name, type = shortType(entry.type), value = value, address = entry.address?.takeIf { it != value }.orEmpty(),
            kind = entry.kind, change = entry.change, reference = false, expandable = false, storage = entry.storage,
        )
        return Item(entry.key, entry.sectionTitle, face, listOfNotNull(entry.key.name, entry.type, value.ifEmpty { null }).joinToString("  ·  "), entry.watch)
    }

    private fun watchMenu(expression: String) = JBPopupMenu().apply {
        add(JMenuItem("Remove Watch").apply { addActionListener { onRemoveWatch?.invoke(expression) } })
    }

    // Cards are fitted to the width: laid out again only when it changes — their heights never do.
    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        super.setBounds(x, y, width, height)
        if (width != laidOutWidth) relayout()
    }

    // Fonts and scale follow the theme and IDE zoom: measured again on every change.
    override fun updateUI() {
        super.updateUI()
        metrics = Metrics(this)
        relayout()
    }

    override fun getPreferredSize() = Dimension(metrics.minWidth + 2 * metrics.pad, contentHeight)

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = metrics.cardHeight / 2
    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width
    override fun getScrollableTracksViewportWidth() = true

    // Filling the viewport when shorter: one background, and a drop anywhere in it lands here.
    override fun getScrollableTracksViewportHeight() = (parent as? JViewport)?.let { it.height > contentHeight } ?: false

    override fun getToolTipText(event: MouseEvent): String? {
        if (press?.moving == true) return null
        val index = indexAt(event.point).takeIf { it >= 0 } ?: return null
        return XmlStringUtil.wrapInHtml(XmlStringUtil.escapeString(boxes[index].tooltip))
    }

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g)
            GraphicsUtil.setupAntialiasing(g)
            g.color = CardStyle.canvasBackground
            val clip = g.clipBounds ?: Rectangle(size)
            g.fill(clip)
            val m = metrics
            if (items.isEmpty()) {
                g.font = m.rowFont
                g.color = CardStyle.secondary
                g.drawString(EMPTY_TEXT, (width - m.rowMetrics.stringWidth(EMPTY_TEXT)) / 2, m.pad + m.rowMetrics.ascent)
            }
            g.font = m.titleFont
            g.color = CardStyle.secondary
            for (title in titles) g.drawString(title.text, title.x, title.baseline)
            val taken = press?.takeIf { it.moving }?.item?.key
            for (box in boxes) {
                if (!clip.intersects(box.rect)) continue
                // The card being carried out stays in its place, faded: where it's from.
                val composite = g.composite
                if (box.placeKey == taken) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, LEFT_ALPHA)
                paintShell(g, box, m)
                if (box.placeKey == selected) paintRing(g, box, m)
                paintHeader(g, box, m, this)
                g.composite = composite
            }
        } finally {
            g.dispose()
        }
    }

    /** A variable's card here: its face unfitted — fitted to the pool, or to the canvas when carried. */
    /** [watch]: a watch expression's card — removable here. */
    private class Item(val key: RootKey, val sectionTitle: String, val face: Face, val tooltip: String, val watch: Boolean = false)

    /**
     * A press on the card of [item] — the variable itself, not its place: the pool may be laid out
     * again mid-drag — the press on screen, where in the card it's held; and, once it moves, the card
     * [carried] as the canvas will have it.
     */
    private class Press(val item: Item, val origin: Point, val grab: Point) {
        var moving = false
        var carried: Box? = null

        /** The carried card's corner on screen, held where it was grabbed — [scale]d like the canvas. */
        fun corner(e: MouseEvent, scale: Float) = Point(e.xOnScreen - (grab.x * scale).roundToInt(), e.yOnScreen - (grab.y * scale).roundToInt())
    }
}

private const val EMPTY_TEXT = "No variables"

/** How a search hit in the pool says where it is. */
private const val POOL = "in pool"

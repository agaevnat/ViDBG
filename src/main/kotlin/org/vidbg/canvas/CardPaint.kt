package org.vidbg.canvas

import com.intellij.icons.AllIcons
import com.intellij.util.ui.GraphicsUtil
import org.vidbg.snapshot.Change
import java.awt.AlphaComposite
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JLayeredPane
import javax.swing.SwingUtilities
import kotlin.math.ceil

// A card's own painting — shared by the canvas and the pool, so a card looks the same in both.

/** The card's body: its gradient fill and border — dashed for a variable gone since the last read. */
internal fun paintShell(g: Graphics2D, box: Box, m: Metrics) {
    g.paint = box.fill
    g.fill(box.shape)
    g.paint = box.border
    g.stroke = if (box.face.change == Change.REMOVED) m.dashedStroke else m.borderStroke
    g.draw(box.shape)
}

/** The selection's ring around the card, a gap away from its border. */
internal fun paintRing(g: Graphics2D, box: Box, m: Metrics) {
    val r = box.rect
    g.color = CardStyle.selection
    g.stroke = m.selectionStroke
    val grow = m.selectionGap
    g.draw(RoundRectangle2D.Float(r.x - grow, r.y - grow, r.width + 2 * grow, r.height + 2 * grow, m.arc + grow, m.arc + grow))
}

/** The header's text: chevron, change badge, name, type; the value; the address. [c]: what icons paint for. */
internal fun paintHeader(g: Graphics2D, box: Box, m: Metrics, c: Component) {
    val r = box.rect
    val face = box.face
    val palette = face.palette
    val left = r.x + m.pad
    val right = r.x + r.width - m.pad
    val topBaseline = r.y + m.pad + m.nameMetrics.ascent
    var nameX = left
    if (box.expandable) {
        val icon = if (box.expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
        icon.paintIcon(c, g, left, box.chevronY(m))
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

/**
 * A card on its way between the pool and the canvas: over everything in the window — the divider
 * between them too — on its drag layer, and only while it's carried. One card, drawn whole, one size
 * wherever it is: [scale]d as where it's carried from draws it. Not a mouse target: the drag's events
 * keep going to where it started.
 */
internal class CarriedCard : JComponent() {
    /** The card carried, and its copy at the origin — rebuilt only when another card is carried. */
    private var source: Box? = null
    private var box: Box? = null
    private var metrics: Metrics? = null
    private var scale = 1f
    private var alpha = 1f
    private var ringed = false

    /** [card], with its corner at [corner] on screen, over [owner]'s window; [ringed] while it's selected. */
    fun carry(owner: JComponent, card: Box, corner: Point, scale: Float, alpha: Float, m: Metrics, ringed: Boolean = false) {
        val layered = SwingUtilities.getRootPane(owner)?.layeredPane ?: return
        if (card !== source || m !== metrics) {
            source = card
            metrics = m
            box = Box(Rectangle(0, 0, card.rect.width, card.rect.height), card.face, card.key, card.placeKey, null, card.tooltip, false, false, emptyList(), m)
            repaint()
        }
        if (scale != this.scale || alpha != this.alpha || ringed != this.ringed) {
            this.scale = scale
            this.alpha = alpha
            this.ringed = ringed
            repaint()
        }
        if (parent !== layered) layered.add(this, JLayeredPane.DRAG_LAYER)
        val margin = ceil(m.cardMargin * scale).toInt()
        val at = Point(corner).also { SwingUtilities.convertPointFromScreen(it, layered) }
        // Moving it repaints where it was and where it is — nothing else.
        setBounds(at.x - margin, at.y - margin, ceil(card.rect.width * scale).toInt() + 2 * margin, ceil(card.rect.height * scale).toInt() + 2 * margin)
    }

    /** Carried no more: off the window. */
    fun drop() {
        val layered = parent ?: return
        val area = bounds
        layered.remove(this)
        layered.repaint(area.x, area.y, area.width, area.height)
        source = null
        box = null
    }

    /** Header only, at [alpha]; its ring as on the canvas. */
    override fun paintComponent(graphics: Graphics) {
        val box = box ?: return
        val m = metrics ?: return
        val g = graphics.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g)
            GraphicsUtil.setupAntialiasing(g)
            val margin = ceil(m.cardMargin * scale).toDouble()
            g.translate(margin, margin)
            g.scale(scale.toDouble(), scale.toDouble())
            if (alpha < 1f) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha)
            paintShell(g, box, m)
            if (ringed) paintRing(g, box, m)
            paintHeader(g, box, m, this)
        } finally {
            g.dispose()
        }
    }
}

/** A card while it's carried away: left in place, faded — where it was taken from. */
internal const val LEFT_ALPHA = 0.35f

/** A card carried where it would go: almost there, not yet. */
internal const val CARRIED_ALPHA = 0.85f

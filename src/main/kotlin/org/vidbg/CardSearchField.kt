package org.vidbg

import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import org.vidbg.canvas.CardMatch
import org.vidbg.canvas.GraphCanvas
import java.awt.Dimension
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** Most matches listed at once: the rest are found by typing more. */
private const val MAX_MATCHES = 200

/**
 * Finds a card by name: what's typed is a regex (case-insensitive, matching anywhere in the name —
 * plain text works as is; an invalid pattern is taken literally). Matches drop down under the
 * field; ↑/↓ move through them without leaving it, Enter or a click takes one to [GraphCanvas.reveal].
 */
internal class CardSearchField(private val canvas: GraphCanvas) : SearchTextField(false) {
    private val matches = DefaultListModel<CardMatch>()
    private val list = JBList(matches).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = MatchRenderer()
    }
    private var popup: JBPopup? = null

    init {
        textEditor.emptyText.text = "Find a card (regex)"
        addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = search()
        })
        textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> move(1)
                    KeyEvent.VK_UP -> move(-1)
                    KeyEvent.VK_ENTER -> if (!choose()) search()
                    KeyEvent.VK_ESCAPE -> if (popup?.isVisible == true) close() else return
                    else -> return
                }
                e.consume()
            }
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                list.locationToIndex(e.point).takeIf { it >= 0 }?.let { list.selectedIndex = it }
                choose()
            }
        })
    }

    /** Ctrl+F: here, with what was typed before selected — ready to be replaced or refined. */
    fun focus() {
        textEditor.requestFocusInWindow()
        textEditor.selectAll()
        search()
    }

    private fun search() {
        val query = text.trim()
        matches.clear()
        if (query.isEmpty()) return close()
        val pattern = runCatching { Regex(query, RegexOption.IGNORE_CASE) }.getOrElse { Regex(Regex.escape(query), RegexOption.IGNORE_CASE) }
        matches.addAll(canvas.findCards(pattern, MAX_MATCHES))
        if (matches.isEmpty) return close()
        list.selectedIndex = 0
        showMatches()
    }

    private fun move(by: Int) {
        if (matches.isEmpty) return
        val next = (list.selectedIndex + by).coerceIn(0, matches.size() - 1)
        list.selectedIndex = next
        list.ensureIndexIsVisible(next)
    }

    /** False when the match is gone — the scene changed since it was listed. */
    private fun choose(): Boolean {
        val match = list.selectedValue ?: return false
        if (!canvas.reveal(match)) return false
        close()
        return true
    }

    /** Never takes focus from the field: typing goes on while the list follows. Resized to what it lists. */
    private fun showMatches() {
        list.visibleRowCount = minOf(matches.size(), 12)
        val shown = popup
        if (shown != null && shown.isVisible) {
            shown.pack(true, true)
            return
        }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(JBScrollPane(list), null)
            .setRequestFocus(false)
            .setFocusable(false)
            .setCancelOnClickOutside(true)
            .setResizable(true)
            .setMinSize(Dimension(width, 0))
            .createPopup()
            .also { it.showUnderneathOf(this) }
    }

    private fun close() {
        popup?.cancel()
        popup = null
    }

    /** Plain text: names come from the debugged program — never rendered as HTML. */
    private class MatchRenderer : ColoredListCellRenderer<CardMatch>() {
        override fun customizeCellRenderer(list: JList<out CardMatch>, value: CardMatch, index: Int, selected: Boolean, hasFocus: Boolean) {
            append(value.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            if (value.detail.isNotEmpty()) append("  ${value.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}

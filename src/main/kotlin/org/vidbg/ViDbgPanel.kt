package org.vidbg

import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import org.vidbg.canvas.GraphCanvas
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.scene.Scene
import org.vidbg.snapshot.Change
import org.vidbg.snapshot.VariableSnapshot
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel

class ViDbgPanel : JPanel(BorderLayout()) {
    private val sceneModel = DefaultComboBoxModel<Entry>()
    private val sceneCombo = ComboBox(sceneModel)
    private val frameModel = DefaultComboBoxModel<Entry>()
    private val frameCombo = ComboBox(frameModel)
    private val variablesModel = DefaultListModel<VariableSnapshot>()
    private val variablesList = JBList(variablesModel)
    private val canvas = GraphCanvas()
    private val search = CardSearchField(canvas)

    private var onSceneSelected: ((Int) -> Unit)? = null
    private var onFrameSelected: ((Int) -> Unit)? = null
    private var applyingSceneUpdate = false

    /** Set while one side follows the other's selection, so the follow doesn't echo back. */
    private var syncingSelection = false

    init {
        // Thread and frame names come from the debugged program; a JLabel-based renderer would
        // render one starting with `<html>` as HTML. These draw text as text, like the inspector.
        sceneCombo.renderer = PlainTextRenderer()
        frameCombo.renderer = PlainTextRenderer()
        sceneCombo.addActionListener {
            if (!applyingSceneUpdate && sceneCombo.selectedIndex >= 0) {
                onSceneSelected?.invoke(sceneCombo.selectedIndex)
            }
        }
        frameCombo.addActionListener {
            if (!applyingSceneUpdate && frameCombo.selectedIndex >= 0) {
                onFrameSelected?.invoke(frameCombo.selectedIndex)
            }
        }
        variablesList.cellRenderer = RowRenderer()
        variablesList.emptyText.text = "No suspended debug session"
        variablesList.addListSelectionListener {
            // Highlighting depends on the selection, but a selection change only repaints the two rows involved.
            variablesList.repaint()
            if (!syncingSelection) following { canvas.select(variablesList.selectedValue?.identity) }
        }
        canvas.onSelect = { identity ->
            following {
                val row = identity?.let { id -> (0 until variablesModel.size()).firstOrNull { variablesModel[it].identity == id } } ?: -1
                if (row >= 0) {
                    variablesList.selectedIndex = row
                    variablesList.ensureIndexIsVisible(row)
                } else {
                    variablesList.clearSelection()
                }
            }
        }

        val splitter = OnePixelSplitter(true, "ViDBG.canvas.proportion", 0.65f)
        splitter.firstComponent = JBScrollPane(canvas)
        splitter.secondComponent = JBScrollPane(variablesList)
        // Thread, then the frame of its stack, then the card search: equal thirds, side by side.
        val header = JPanel(GridLayout(1, 3, JBUI.scale(4), 0))
        header.add(sceneCombo)
        header.add(frameCombo)
        header.add(search)
        add(header, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
        // The IDE's own Find shortcut (whatever the keymap binds it to), anywhere in the panel.
        DumbAwareAction.create { search.focus() }.registerCustomShortcutSet(CommonShortcuts.getFind(), this)
    }

    private inline fun following(action: () -> Unit) {
        syncingSelection = true
        try {
            action()
        } finally {
            syncingSelection = false
        }
    }

    fun bindSceneSelection(callback: (Int) -> Unit) {
        onSceneSelected = callback
    }

    fun bindFrameSelection(callback: (Int) -> Unit) {
        onFrameSelected = callback
    }

    fun bindExpansion(callback: (ObjectIdentity) -> Unit) {
        canvas.onExpand = callback
    }

    fun expandedObjects(): Set<ObjectIdentity> = canvas.expandedObjects()

    fun renderScenes(scenes: List<Scene>, selected: Int, frame: Int) {
        applyingSceneUpdate = true
        try {
            sceneModel.removeAllElements()
            for (scene in scenes) {
                val deadlock = if (scene.deadlock.isNotEmpty()) "⚠ DEADLOCK " else ""
                val current = if (scene.isCurrent) " (stopped here)" else ""
                sceneModel.addElement(Entry("$deadlock${scene.threadName}$current"))
            }
            if (selected in scenes.indices) sceneCombo.selectedIndex = selected

            frameModel.removeAllElements()
            val frames = scenes.getOrNull(selected)?.frames.orEmpty()
            frameModel.addAll(frames.map(::Entry))
            if (frame in frames.indices) frameCombo.selectedIndex = frame
        } finally {
            applyingSceneUpdate = false
        }
    }

    fun forgetSession() = canvas.forgetSession()

    fun renderView(view: SceneView) {
        variablesModel.clear()
        variablesModel.addAll(view.rows)
        canvas.setModel(view.canvas)
    }

    /**
     * A combo entry, equal only to itself: frames of a recursion share one title (`depthSum:19, …`),
     * and a combo picking by equal titles would always land on the first of them.
     */
    private class Entry(val title: String)

    private class PlainTextRenderer : ColoredListCellRenderer<Entry>() {
        override fun customizeCellRenderer(list: JList<out Entry>, value: Entry?, index: Int, selected: Boolean, hasFocus: Boolean) {
            append(value?.title.orEmpty())
        }
    }

    /**
     * Rows reaching the selected row's object are bold: its fields' back-references and every other
     * path to it — the referrers within what's shown, at no cost.
     */
    private inner class RowRenderer : ColoredListCellRenderer<VariableSnapshot>() {
        override fun customizeCellRenderer(
            list: JList<out VariableSnapshot>,
            row: VariableSnapshot,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            val (name1, type, value, scope, identity, depth, change, backReference) = row
            val marker = when (change) {
                Change.ADDED -> "+ "
                Change.CHANGED -> "~ "
                Change.REMOVED -> "− "
                null -> "   "
            }
            val indent = "    ".repeat(depth)
            val scopePrefix = scope?.let { "[$it] " }.orEmpty()
            val typePrefix = type?.let { "$it " }.orEmpty()
            val identitySuffix = identity?.label?.takeIf { it.isNotEmpty() }?.let { " [$it]" }.orEmpty()
            val body = when {
                backReference -> "$name1 → ${identity?.label}"
                value.isEmpty() -> "$typePrefix$name1$identitySuffix"
                else -> "$typePrefix$name1 = $value$identitySuffix"
            }
            val focus = list.selectedValue?.identity
            val attributes = when {
                change == Change.REMOVED -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                identity != null && identity == focus -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
            }
            append("$marker$indent$scopePrefix$body", attributes)
        }
    }
}

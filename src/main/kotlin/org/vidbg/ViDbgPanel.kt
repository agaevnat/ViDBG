package org.vidbg

import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.vidbg.canvas.CardPool
import org.vidbg.canvas.GraphCanvas
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.graph.CanvasModel
import org.vidbg.graph.RootKey
import org.vidbg.scene.Scene
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JList
import javax.swing.JPanel

/** The thread, its frame and the card search on top; below, the pool beside the canvas. */
class ViDbgPanel : JPanel(BorderLayout()) {
    private val sceneModel = DefaultComboBoxModel<Entry>()
    private val sceneCombo = ComboBox(sceneModel)
    private val frameModel = DefaultComboBoxModel<Entry>()
    private val frameCombo = ComboBox(frameModel)
    private val canvas = GraphCanvas()
    private val pool = CardPool(canvas)
    private val search = CardSearchField(canvas)

    /** Above the pool: a watch expression typed here is added on Enter. */
    private val watchField = JBTextField().apply {
        emptyText.text = "Add a watch: an expression, Enter"
        addActionListener {
            val expression = text.trim()
            if (expression.isNotEmpty()) onAddWatch?.invoke(expression)
            text = ""
        }
    }
    private var onAddWatch: ((String) -> Unit)? = null

    private var onSceneSelected: ((Int) -> Unit)? = null
    private var onFrameSelected: ((Int) -> Unit)? = null
    private var applyingSceneUpdate = false

    init {
        // Thread and frame names come from the debugged program; a JLabel-based renderer would
        // render one starting with `<html>` as HTML. These draw text as text.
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

        // The pool beside the canvas: variables are dragged from one to the other.
        val board = OnePixelSplitter(false, "ViDBG.pool.proportion", 0.2f)
        board.firstComponent = JPanel(BorderLayout()).apply {
            add(watchField, BorderLayout.NORTH)
            add(JBScrollPane(pool), BorderLayout.CENTER)
        }
        board.secondComponent = JBScrollPane(canvas)
        // Thread, then the frame of its stack, then the card search: equal thirds, side by side —
        // and in the corner, small, the version: what a screenshot of a problem should show.
        val pickers = JPanel(GridLayout(1, 3, JBUI.scale(4), 0))
        pickers.add(sceneCombo)
        pickers.add(frameCombo)
        pickers.add(search)
        val version = JBLabel(pluginVersion, UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER).apply {
            border = JBUI.Borders.emptyLeft(8)
            toolTipText = "ViDBG $pluginVersion"
        }
        val header = JPanel(BorderLayout())
        header.add(pickers, BorderLayout.CENTER)
        header.add(version, BorderLayout.EAST)
        add(header, BorderLayout.NORTH)
        add(board, BorderLayout.CENTER)
        // The IDE's own Find shortcut (whatever the keymap binds it to), anywhere in the panel.
        DumbAwareAction.create { search.focus() }.registerCustomShortcutSet(CommonShortcuts.getFind(), this)
    }

    fun bindSceneSelection(callback: (Int) -> Unit) {
        onSceneSelected = callback
    }

    fun bindFrameSelection(callback: (Int) -> Unit) {
        onFrameSelected = callback
    }

    /** A card expanded or collapsed, a variable put on the canvas or back into the pool: what's read changes. */
    fun bindCanvasChanges(callback: () -> Unit) {
        canvas.onExpansionChanged = callback
        canvas.onPlacementChanged = callback
    }

    /** Watches added in the field above the pool; removed from a watch card's menu in it. */
    fun bindWatches(add: (String) -> Unit, remove: (String) -> Unit) {
        onAddWatch = add
        pool.onRemoveWatch = remove
    }

    fun expandedObjects(): Set<ObjectIdentity> = canvas.expandedObjects()

    fun placedRoots(sceneKey: Any?): Set<RootKey> = canvas.placedRoots(sceneKey)

    /**
     * A deadlocked thread names its cycle (`⚠ DEADLOCK main → Thread-0 → main`): each blocked on a
     * lock the next one holds.
     */
    fun renderScenes(scenes: List<Scene>, selected: Int, frame: Int) {
        applyingSceneUpdate = true
        try {
            sceneModel.removeAllElements()
            for (scene in scenes) {
                val deadlock = if (scene.deadlock.isEmpty()) "" else "⚠ DEADLOCK ${(scene.deadlock + scene.deadlock.first()).joinToString(" → ")} · "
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

    fun renderView(view: CanvasModel) {
        canvas.setModel(view)
        pool.show(view.pool, view.sceneKey)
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
}

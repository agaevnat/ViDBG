package org.vidbg

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import org.vidbg.scene.Scene
import org.vidbg.snapshot.Change
import org.vidbg.snapshot.VariableSnapshot
import java.awt.BorderLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListModel
import javax.swing.JPanel

class ViDbgPanel : JPanel(BorderLayout()) {
    private val sceneModel = DefaultComboBoxModel<String>()
    private val sceneCombo = ComboBox(sceneModel)
    private val variablesModel = DefaultListModel<String>()
    private val variablesList = JBList(variablesModel)

    private var onSceneSelected: ((Int) -> Unit)? = null
    private var applyingSceneUpdate = false

    init {
        sceneCombo.addActionListener {
            if (!applyingSceneUpdate && sceneCombo.selectedIndex >= 0) {
                onSceneSelected?.invoke(sceneCombo.selectedIndex)
            }
        }
        add(sceneCombo, BorderLayout.NORTH)
        add(JBScrollPane(variablesList), BorderLayout.CENTER)
    }

    fun bindSceneSelection(callback: (Int) -> Unit) {
        onSceneSelected = callback
    }

    fun renderScenes(scenes: List<Scene>, selected: Int) {
        applyingSceneUpdate = true
        try {
            sceneModel.removeAllElements()
            for (scene in scenes) {
                sceneModel.addElement(if (scene.isCurrent) "${scene.threadName} (stopped here)" else scene.threadName)
            }
            if (selected in scenes.indices) sceneCombo.selectedIndex = selected
        } finally {
            applyingSceneUpdate = false
        }
    }

    fun renderVariables(variables: List<VariableSnapshot>) {
        variablesModel.clear()
        for ((name1, type, value, scope, identity, depth, change, backReference) in variables) {
            val marker = when (change) {
                Change.ADDED -> "+ "
                Change.CHANGED -> "~ "
                Change.REMOVED -> "− "
                null -> "   "
            }
            val indent = "    ".repeat(depth)
            val scopePrefix = scope?.let { "[$it] " }.orEmpty()
            val typePrefix = type?.let { "$it " }.orEmpty()
            val identitySuffix = identity?.let { " [#${it.id}]" }.orEmpty()
            val body = if (backReference) "$name1 → #${identity?.id}" else "$typePrefix$name1 = $value$identitySuffix"
            variablesModel.addElement("$marker$indent$scopePrefix$body")
        }
    }
}

package org.vidbg

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import java.awt.event.HierarchyEvent

class ViDbgToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ViDbgPanel()
        val state = project.service<ViDbgState>()
        state.onScenesChanged = panel::renderScenes
        state.onViewChanged = panel::renderView
        state.onSessionEnded = panel::forgetSession
        panel.bindSceneSelection { index -> state.selectScene(index) }
        panel.bindFrameSelection { depth -> state.selectFrame(depth) }
        state.openedObjects = panel::expandedObjects
        state.placedRoots = panel::placedRoots
        panel.bindCanvasChanges { state.canvasChanged() }
        panel.bindWatches(state::addWatch, state::removeWatch)
        // Hidden tool window, other tab, collapsed stripe: nothing is read from the debugger then.
        panel.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) state.setVisible(panel.isShowing)
        }

        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(listOf(ReportIssueAction()))
    }
}

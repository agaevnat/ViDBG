package org.vidbg

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.ValueEnricher
import org.vidbg.scene.Scene
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.snapshot.collectVariables

@Service(Service.Level.PROJECT)
class ViDbgState(private val project: Project) {
    // Panels attach after data may have already arrived (tool window opened late, debugger
    // callbacks land on background threads) — every callback set here is (a) replayed
    // immediately with whatever's cached and (b) always invoked on the EDT, never assumed.
    var onScenesChanged: ((scenes: List<Scene>, selected: Int) -> Unit)? = null
        set(value) {
            field = value
            if (value != null && scenes.isNotEmpty()) runOnEdt { value(scenes, selected) }
        }

    var onVariablesChanged: ((List<VariableSnapshot>) -> Unit)? = null
        set(value) {
            field = value
            value?.let { callback -> runOnEdt { callback(variables) } }
        }

    private var scenes: List<Scene> = emptyList()
    private var variables: List<VariableSnapshot> = emptyList()
    private var enricher: ValueEnricher? = null
    private var selected = 0

    fun publishScenes(scenes: List<Scene>, enricher: ValueEnricher?) {
        this.scenes = scenes
        this.enricher = enricher
        selectScene(scenes.indexOfFirst { it.isCurrent }.coerceAtLeast(0))
    }

    fun selectScene(index: Int) {
        if (index !in scenes.indices) return
        selected = index
        runOnEdt { onScenesChanged?.invoke(scenes, selected) }
        val scene = scenes[selected]
        val extras = scene.locks.asSnapshots("Locks") + scene.referrers.asSnapshots("Referrers of this")
        scene.topFrame.collectVariables(project, enricher) { result ->
            variables = extras + result
            runOnEdt { onVariablesChanged?.invoke(variables) }
        }
    }

    private fun List<FormattedEntry>.asSnapshots(scope: String): List<VariableSnapshot> =
        map { entry -> VariableSnapshot(entry.name, entry.type, entry.value, false, scope, entry.identity) }

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }
}

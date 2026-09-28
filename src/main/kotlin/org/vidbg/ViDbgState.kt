package org.vidbg

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.ValueEnricher
import org.vidbg.scene.Scene
import org.vidbg.snapshot.Join
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.snapshot.collectGlobals
import org.vidbg.snapshot.collectVariables
import java.util.concurrent.ConcurrentHashMap

/**
 * Every field here is touched on the EDT only. Debugger callbacks arrive on arbitrary threads,
 * so each entry point hops to the EDT first; async results hop back before touching anything.
 */
@Service(Service.Level.PROJECT)
class ViDbgState(private val project: Project) {
    // Panels attach after data may have already arrived (tool window opened late) — every
    // callback set here is replayed immediately with whatever's cached.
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
    private var constants: MutableMap<String, VariableSnapshot> = ConcurrentHashMap()
    private var pause = PauseCache()
    private var selected = 0

    /** Bumped by every selection; an async result carrying an older value is stale and dropped. */
    private var latestRequest = 0

    /** [constants] lives as long as the debug session; everything else here is per pause. */
    fun publishScenes(scenes: List<Scene>, enricher: ValueEnricher?, constants: MutableMap<String, VariableSnapshot>) = runOnEdt {
        this.scenes = scenes
        this.enricher = enricher
        this.constants = constants
        pause = PauseCache()
        selectScene(scenes.indexOfFirst { it.isCurrent }.coerceAtLeast(0))
    }

    /** Presentation settings changed mid-pause (renderers, HotSwap): same scenes, values re-read. */
    fun refresh() = runOnEdt {
        pause = PauseCache()
        selectScene(selected)
    }

    fun selectScene(index: Int) {
        ThreadingAssertions.assertEventDispatchThread()
        if (index !in scenes.indices) return
        selected = index
        onScenesChanged?.invoke(scenes, selected)

        val request = ++latestRequest
        // Captured rather than re-read: a response arriving after the next pause lands in its own
        // pause's (by then unused) cache instead of polluting the current one.
        val pause = pause
        pause.variables[index]?.let { cached ->
            show(request, cached)
            return
        }

        val scene = scenes[index]
        val extras = scene.locks.asSnapshots("Locks") + scene.referrers.asSnapshots("Referrers of this")
        val join = Join<List<VariableSnapshot>>(2) { (locals, globals) ->
            val all = extras + locals + globals
            pause.variables[index] = all
            show(request, all)
        }
        scene.topFrame.collectVariables(enricher) { join.put(0, it) }
        globalsOf(scene.topFrame, pause, constants) { join.put(1, it) }
    }

    /** Static values are the same from every thread: one evaluation per file per pause, shared by all its scenes. */
    private fun globalsOf(
        frame: XStackFrame,
        pause: PauseCache,
        constants: MutableMap<String, VariableSnapshot>,
        onDone: (List<VariableSnapshot>) -> Unit,
    ) {
        val enricher = enricher
        val file = frame.sourcePosition?.file
        if (enricher == null || file == null) {
            onDone(emptyList())
            return
        }
        pause.globals[file]?.let {
            onDone(it)
            return
        }
        frame.collectGlobals(enricher.globalDeclarationsOf(project, frame), enricher, constants) { globals ->
            pause.globals[file] = globals
            onDone(globals)
        }
    }

    /** Only the latest selection reaches the panel — rapid switching or a new pause supersedes it. */
    private fun show(request: Int, list: List<VariableSnapshot>) = runOnEdt {
        if (request != latestRequest) return@runOnEdt
        variables = list
        onVariablesChanged?.invoke(list)
    }

    private fun List<FormattedEntry>.asSnapshots(scope: String): List<VariableSnapshot> =
        map { entry -> VariableSnapshot(entry.name, entry.type, entry.value, false, scope, entry.identity) }

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }
}

/** Everything read during one pause. Valid only while the VM stays suspended; replaced wholesale on the next pause. */
private class PauseCache {
    val variables = ConcurrentHashMap<Int, List<VariableSnapshot>>()
    val globals = ConcurrentHashMap<VirtualFile, List<VariableSnapshot>>()
}

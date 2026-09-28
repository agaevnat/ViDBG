package org.vidbg

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.ValueEnricher
import org.vidbg.graph.RootSection
import org.vidbg.graph.rows
import org.vidbg.graph.scan
import org.vidbg.scene.Scene
import org.vidbg.snapshot.Join
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.snapshot.collectGlobals
import org.vidbg.snapshot.collectVariables
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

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
    private var caches = SessionCaches()
    private var pause = PauseCache()
    private var selected = 0

    /** Bumped by every selection; an async result carrying an older value is stale and dropped. */
    private var latestRequest = 0

    /**
     * Graph scans of one pause run one at a time: a node another scan claimed must be fully read
     * before it's reused. Restarted on every pause — a scan left over from the previous one may
     * never finish (its XValues died with the resume, and the platform needn't answer them), and it
     * can't harm the new pause anyway: it writes nothing once the graph has moved on.
     */
    private var scanTail: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    fun publishScenes(scenes: List<Scene>, enricher: ValueEnricher?, caches: SessionCaches) = runOnEdt {
        this.scenes = scenes
        this.enricher = enricher
        this.caches = caches
        startPause()
        selectScene(scenes.indexOfFirst { it.isCurrent }.coerceAtLeast(0))
    }

    /** Presentation settings changed mid-pause (renderers, HotSwap): same scenes, everything re-read. */
    fun refresh() = runOnEdt {
        startPause()
        selectScene(selected)
    }

    private fun startPause() {
        caches.graph.newPause()
        pause = PauseCache()
        scanTail = CompletableFuture.completedFuture(Unit)
    }

    fun selectScene(index: Int) {
        ThreadingAssertions.assertEventDispatchThread()
        if (index !in scenes.indices) return
        selected = index
        onScenesChanged?.invoke(scenes, selected)

        val request = ++latestRequest
        // Captured rather than re-read: results arriving after the next pause land in their own
        // pause's (by then unused) cache and graph pause instead of polluting the current ones.
        val pause = pause
        pause.rows[index]?.let { cached ->
            show(request, cached)
            return
        }
        val enricher = enricher
        val caches = caches
        val graph = caches.graph
        val pauseNo = graph.pause

        val scene = scenes[index]
        val extras = scene.locks.asSnapshots("Locks") + scene.referrers.asSnapshots("Referrers of this")
        val join = Join<List<Resolved>>(2) { (frameChildren, globals) ->
            // Line expressions go last: they mostly re-reach objects the variables already show,
            // so the graph hangs under the real variable and these become back-references.
            val (lineValues, locals) = frameChildren.partition { it.xValue != null && enricher?.isLineExpression(it.xValue) == true }
            val sections = listOf(
                RootSection(locals, scene.key),
                RootSection(globals, scene.topFrame.sourcePosition?.file?.let(::GlobalsScope)),
                // Not diffed: which expressions the platform shows changes with every line.
                RootSection(lineValues.map { Resolved(it.snapshot.copy(scope = "On this line"), it.xValue) }, diffKey = null),
            )
            enqueueScan { done ->
                graph.scan(pauseNo, sections.flatMap { it.roots }, enricher) {
                    val rows = extras + graph.rows(sections, pauseNo)
                    pause.rows[index] = rows
                    show(request, rows)
                    done()
                }
            }
        }
        scene.topFrame.collectVariables(enricher) { join.put(0, it) }
        globalsOf(scene.topFrame, pause, enricher, caches) { join.put(1, it) }
    }

    /** Static values are the same from every thread: one evaluation per file per pause, shared by all its scenes. */
    private fun globalsOf(
        frame: XStackFrame,
        pause: PauseCache,
        enricher: ValueEnricher?,
        caches: SessionCaches,
        onDone: (List<Resolved>) -> Unit,
    ) {
        val file = frame.sourcePosition?.file
        if (enricher == null || file == null) {
            onDone(emptyList())
            return
        }
        pause.globals[file]?.let {
            onDone(it)
            return
        }
        frame.collectGlobals(enricher.globalDeclarationsOf(project, frame), enricher, caches.constants) { globals ->
            pause.globals[file] = globals
            onDone(globals)
        }
    }

    private fun enqueueScan(scan: (done: () -> Unit) -> Unit) = runOnEdt {
        // Never let one stuck or failed scan stall every later one in the pause: past the timeout
        // the next scan starts anyway, and simply skips whatever the stuck one had claimed.
        val finished = CompletableFuture<Unit>().completeOnTimeout(Unit, SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val previous = scanTail
        scanTail = finished
        // Async on a pooled thread: an already-completed `previous` would otherwise run the scan
        // right here on the EDT, and a scan makes JDI calls.
        previous.whenCompleteAsync({ _, _ ->
            try {
                scan { finished.complete(Unit) }
            } catch (e: Throwable) {
                finished.complete(Unit)
                throw e
            }
        }, AppExecutorUtil.getAppExecutorService())
    }

    /** Only the latest selection reaches the panel — rapid switching or a new pause supersedes it. */
    private fun show(request: Int, list: List<VariableSnapshot>) = runOnEdt {
        if (request != latestRequest) return@runOnEdt
        variables = list
        onVariablesChanged?.invoke(list)
    }

    private fun List<FormattedEntry>.asSnapshots(scope: String): List<VariableSnapshot> =
        map { entry -> VariableSnapshot(entry.name, entry.type, entry.value, scope, entry.identity) }

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }
}

private const val SCAN_TIMEOUT_SECONDS = 10L

/** Diff scope of the globals declared in [file] — the same set whichever of its scenes shows them. */
private data class GlobalsScope(val file: VirtualFile)

/** Everything read during one pause. Valid only while the VM stays suspended; replaced wholesale on the next pause. */
private class PauseCache {
    val rows = ConcurrentHashMap<Int, List<VariableSnapshot>>()
    val globals = ConcurrentHashMap<VirtualFile, List<Resolved>>()
}

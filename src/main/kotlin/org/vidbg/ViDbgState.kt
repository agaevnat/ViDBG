package org.vidbg

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.ValueEnricher
import org.vidbg.graph.CanvasModel
import org.vidbg.graph.RootSection
import org.vidbg.graph.canvas
import org.vidbg.graph.rows
import org.vidbg.graph.scan
import org.vidbg.scene.Scene
import org.vidbg.scene.collectScenes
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
 *
 * Nothing is read from the debugger while the panel isn't showing: a pause is only noted, and
 * read once the panel shows while it lasts. Change markers then compare with the last pause that
 * was actually read — "since you last looked".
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

    var onViewChanged: ((SceneView) -> Unit)? = null
        set(value) {
            field = value
            value?.let { callback -> runOnEdt { callback(view) } }
        }

    /** The debug session stopped: whatever the panel remembers about it is to be dropped. */
    var onSessionEnded: (() -> Unit)? = null

    private var scenes: List<Scene> = emptyList()
    private var view = SceneView.EMPTY
    private var source: PauseSource? = null
    private var pause = PauseCache()
    private var selected = 0

    private var visible = false

    /** A pause not read yet: nobody was looking when it came. */
    private var pending: PauseSource? = null

    /** The pause that was read was invalidated (renderer settings) while nobody was looking. */
    private var stale = false

    /** Bumped by every pause and resume; scenes collected for an older one are dropped. */
    private var generation = 0

    /** Bumped by every selection; an async result carrying an older value is stale and dropped. */
    private var latestRequest = 0

    /**
     * Graph scans of one pause run one at a time: a node another scan claimed must be fully read
     * before it's reused. Restarted on every pause — a scan left over from the previous one may
     * never finish (its XValues died with the resume, and the platform needn't answer them), and it
     * can't harm the new pause anyway: it writes nothing once the graph has moved on.
     */
    private var scanTail: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    fun onPaused(session: XDebugSession, process: XDebugProcess, enricher: ValueEnricher?, caches: SessionCaches) = runOnEdt {
        generation++
        stale = false
        pending = PauseSource(session, process, enricher, caches)
        if (visible) readPending()
    }

    /** Resumed: whatever was pending or loaded belongs to a pause that's gone. */
    fun onResumed() = runOnEdt {
        generation++
        pending = null
        source = null
        stale = false
    }

    /**
     * Stopped: like a resume that never pauses again, but what's shown goes as well — a finished
     * session's state must not look like a live one — and what was remembered for it too.
     */
    fun onStopped() = runOnEdt {
        onResumed()
        latestRequest++ // a scan still finishing must not bring the old view back
        scenes = emptyList()
        view = SceneView.EMPTY
        pause = PauseCache()
        onScenesChanged?.invoke(scenes, 0)
        onViewChanged?.invoke(view)
        onSessionEnded?.invoke()
    }

    /** Presentation settings changed mid-pause (renderers, HotSwap): same scenes, everything re-read. */
    fun onSettingsChanged() = runOnEdt {
        if (source == null) return@runOnEdt
        if (visible) refresh() else stale = true
    }

    fun setVisible(visible: Boolean) = runOnEdt {
        this.visible = visible
        if (!visible) return@runOnEdt
        if (pending != null) {
            readPending()
        } else if (stale) {
            stale = false
            refresh()
        }
    }

    private fun readPending() {
        val source = pending ?: return
        pending = null
        val generation = generation
        source.session.collectScenes(source.process, source.enricher) { scenes ->
            runOnEdt { if (generation == this.generation) publishScenes(scenes, source) }
        }
    }

    private fun publishScenes(scenes: List<Scene>, source: PauseSource) {
        this.scenes = scenes
        this.source = source
        startPause()
        selectScene(scenes.indexOfFirst { it.isCurrent }.coerceAtLeast(0))
    }

    private fun refresh() {
        startPause()
        selectScene(selected)
    }

    private fun startPause() {
        source?.caches?.graph?.newPause()
        pause = PauseCache()
        scanTail = CompletableFuture.completedFuture(Unit)
    }

    fun selectScene(index: Int) {
        ThreadingAssertions.assertEventDispatchThread()
        val source = source ?: return
        if (index !in scenes.indices) return
        selected = index
        onScenesChanged?.invoke(scenes, selected)

        val request = ++latestRequest
        // Captured rather than re-read: results arriving after the next pause land in their own
        // pause's (by then unused) cache and graph pause instead of polluting the current ones.
        val pause = pause
        findReferrers(source, pause, index)
        if (pause.rows.containsKey(index)) {
            show(request, pause, index)
            return
        }
        val enricher = source.enricher
        val graph = source.caches.graph
        val pauseNo = graph.pause

        val scene = scenes[index]
        val join = Join<List<Resolved>>(2) { (frameChildren, globals) ->
            // Line expressions go last: they mostly re-reach objects the variables already show,
            // so the graph hangs under the real variable and these become back-references.
            val (lineValues, locals) = frameChildren.partition { it.xValue != null && enricher?.isLineExpression(it.xValue) == true }
            val sections = listOf(
                RootSection(scene.frameTitle.ifEmpty { "Frame" }, locals, scene.key),
                RootSection("Globals", globals, scene.topFrame.sourcePosition?.file?.let(::GlobalsScope)),
                // Not diffed: which expressions the platform shows changes with every line.
                RootSection("On this line", lineValues.map { Resolved(it.snapshot.copy(scope = "On this line"), it.xValue) }, diffKey = null),
            )
            enqueueScan { done ->
                graph.scan(pauseNo, sections.flatMap { it.roots }, enricher) {
                    // Canvas first: show() fires on rows, and must find the canvas already there.
                    pause.canvas[index] = graph.canvas(sections, pauseNo, scene.key)
                    pause.rows[index] = graph.rows(sections, pauseNo)
                    show(request, pause, index)
                    done()
                }
            }
        }
        scene.topFrame.collectVariables(enricher) { join.put(0, it) }
        globalsOf(scene.topFrame, pause, source) { join.put(1, it) }
    }

    /**
     * A full heap walk (see [ValueEnricher.referrersOf]), so only for a scene actually shown, once
     * per pause. Queued behind the scene's own reads; the answer joins its rows whenever it arrives.
     */
    private fun findReferrers(source: PauseSource, pause: PauseCache, index: Int) {
        val enricher = source.enricher ?: return
        val scene = scenes.getOrNull(index) ?: return
        if (!pause.referrersRequested.add(index)) return

        enricher.referrersOf(source.process, scene.topFrame, MAX_REFERRERS) { found ->
            pause.referrers[index] = when {
                found == null -> listOf(note("unavailable: no `this` here, or the debugger can't tell"))
                found.isEmpty() -> listOf(note("none found"))
                else -> found.asSnapshots(REFERRERS_SCOPE)
            }
            runOnEdt { if (pause === this.pause && selected == index) show(latestRequest, pause, index) }
        }
    }

    /** Static values are the same from every thread: one evaluation per file per pause, shared by all its scenes. */
    private fun globalsOf(frame: XStackFrame, pause: PauseCache, source: PauseSource, onDone: (List<Resolved>) -> Unit) {
        val enricher = source.enricher
        val file = frame.sourcePosition?.file
        if (enricher == null || file == null) {
            onDone(emptyList())
            return
        }
        pause.globals[file]?.let {
            onDone(it)
            return
        }
        frame.collectGlobals(enricher.globalDeclarationsOf(project, frame), enricher, source.caches.constants) { globals ->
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
    private fun show(request: Int, pause: PauseCache, index: Int) = runOnEdt {
        if (request != latestRequest) return@runOnEdt
        val rows = pause.rows[index] ?: return@runOnEdt
        val scene = scenes.getOrNull(index) ?: return@runOnEdt
        view = SceneView(scene.headerRows() + pause.referrers[index].orEmpty() + rows, pause.canvas[index] ?: CanvasModel.EMPTY)
        onViewChanged?.invoke(view)
    }

    /**
     * The deadlock first (`main → Thread-0 → main`: each blocked on a lock the next one holds),
     * carrying the lock this thread is blocked on — selecting it highlights that lock's rows.
     */
    private fun Scene.headerRows(): List<VariableSnapshot> {
        val lockRows = (locks.owned + listOfNotNull(locks.blockedOn, locks.waitingOn)).asSnapshots("Locks")
        if (deadlock.isEmpty()) return lockRows
        val cycle = (deadlock + deadlock.first()).joinToString(" → ")
        return listOf(VariableSnapshot(cycle, type = null, value = "", scope = "Deadlock", identity = locks.blockedOn?.identity)) + lockRows
    }

    private fun List<FormattedEntry>.asSnapshots(scope: String): List<VariableSnapshot> =
        map { entry -> VariableSnapshot(entry.name, entry.type, entry.value, scope, entry.identity) }

    private fun note(text: String) = VariableSnapshot(text, type = null, value = "", scope = REFERRERS_SCOPE, identity = null)

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }
}

private const val SCAN_TIMEOUT_SECONDS = 10L
private const val MAX_REFERRERS = 5
private const val REFERRERS_SCOPE = "Referrers of this"

/** What the panel shows for the selected scene: the inspector's rows and the canvas. */
class SceneView(val rows: List<VariableSnapshot>, val canvas: CanvasModel) {
    companion object {
        val EMPTY = SceneView(emptyList(), CanvasModel.EMPTY)
    }
}

/** Where a pause came from — enough to read it later, while it lasts. */
private class PauseSource(
    val session: XDebugSession,
    val process: XDebugProcess,
    val enricher: ValueEnricher?,
    val caches: SessionCaches,
)

/** Diff scope of the globals declared in [file] — the same set whichever of its scenes shows them. */
private data class GlobalsScope(val file: VirtualFile)

/** Everything read during one pause. Valid only while the VM stays suspended; replaced wholesale on the next pause. */
private class PauseCache {
    val rows = ConcurrentHashMap<Int, List<VariableSnapshot>>()
    val canvas = ConcurrentHashMap<Int, CanvasModel>()
    val globals = ConcurrentHashMap<VirtualFile, List<Resolved>>()
    val referrers = ConcurrentHashMap<Int, List<VariableSnapshot>>()

    /** EDT only. */
    val referrersRequested = HashSet<Int>()
}

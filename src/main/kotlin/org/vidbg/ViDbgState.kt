package org.vidbg

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.graph.CanvasModel
import org.vidbg.graph.RootKey
import org.vidbg.graph.RootSection
import org.vidbg.graph.canvas
import org.vidbg.graph.scan
import org.vidbg.scene.Scene
import org.vidbg.scene.SceneFrame
import org.vidbg.scene.collectScenes
import org.vidbg.scene.platformKeyOf
import org.vidbg.scene.sceneFrame
import org.vidbg.snapshot.Join
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.collectGlobals
import org.vidbg.snapshot.collectVariables
import org.vidbg.snapshot.collectWatches
import org.vidbg.snapshot.pathOf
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
 *
 * What's shown is one frame of one scene (thread): its top frame when the scene is picked, or
 * any frame down its call stack picked after that.
 */
@Service(Service.Level.PROJECT)
class ViDbgState(private val project: Project) {
    // Panels attach after data may have already arrived (tool window opened late) — every
    // callback set here is replayed immediately with whatever's cached.
    var onScenesChanged: ((scenes: List<Scene>, selected: Int, frame: Int) -> Unit)? = null
        set(value) {
            field = value
            if (value != null && scenes.isNotEmpty()) runOnEdt { value(scenes, selected, selectedFrame) }
        }

    /** What the panel shows for the selected frame: the canvas, and the pool in it. */
    var onViewChanged: ((CanvasModel) -> Unit)? = null
        set(value) {
            field = value
            value?.let { callback -> runOnEdt { callback(view) } }
        }

    /** The debug session stopped: whatever the panel remembers about it is to be dropped. */
    var onSessionEnded: (() -> Unit)? = null

    /** The objects whose cards are expanded on the canvas: their pointers' targets are read on every scan (see [scan]). */
    var openedObjects: () -> Set<ObjectIdentity> = { emptySet() }

    /** The variables on the canvas of a scene (by its key): only their graphs are read (see [scan]). */
    var placedRoots: (Any?) -> Set<RootKey> = { emptySet() }

    private var scenes: List<Scene> = emptyList()
    private var view = CanvasModel.EMPTY
    private var source: PauseSource? = null
    private var pause = PauseCache()
    private var selected = 0

    /** Depth of the shown frame in the selected scene's stack: 0 is its top. */
    private var selectedFrame = 0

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

    /** The watch expressions the shown frame was read with — what [refreshWatches] compares against. */
    private var watched: List<String> = emptyList()

    /** The project's watch expressions, as added in the pool, in order. */
    fun watches(): List<String> = PropertiesComponent.getInstance(project).getList(WATCHES_KEY).orEmpty()

    /** A watch added: remembered for the project, and evaluated in the shown frame right away. */
    fun addWatch(expression: String) = runOnEdt {
        val watches = watches()
        if (expression in watches) return@runOnEdt
        PropertiesComponent.getInstance(project).setList(WATCHES_KEY, watches + expression)
        refreshWatches()
    }

    /** A watch removed: forgotten, and gone from the shown frame. */
    fun removeWatch(expression: String) = runOnEdt {
        val watches = watches()
        if (expression !in watches) return@runOnEdt
        PropertiesComponent.getInstance(project).setList(WATCHES_KEY, watches - expression)
        refreshWatches()
    }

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
        view = CanvasModel.EMPTY
        pause = PauseCache()
        onScenesChanged?.invoke(scenes, 0, 0)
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

    /** A thread picked: its top frame — in the IDE's debugger too. */
    fun selectScene(index: Int) = select(index, depth = 0, followInIde = true)

    /** A frame picked down the selected thread's call stack — in the IDE's debugger too. */
    fun selectFrame(depth: Int) = select(selected, depth, followInIde = true)

    /**
     * A card expanded or collapsed, or a variable put on the canvas or back into the pool: the shown
     * frame is scanned and projected again. Expanded, a pointer of it leading past what was read
     * gets its target read — a card further; a group of internals shows, or hides. Put on the
     * canvas, a variable's graph is read. The scan reads nothing it read already: past that, only
     * the projection is redone.
     */
    fun canvasChanged() = runOnEdt {
        val source = source ?: return@runOnEdt
        val ref = FrameRef(selected, selectedFrame)
        val roots = pause.roots[ref] ?: return@runOnEdt
        scan(latestRequest, pause, ref, roots, source)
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
        select(scenes.indexOfFirst { it.isCurrent }.coerceAtLeast(0), depth = 0)
    }

    private fun refresh() {
        startPause()
        select(selected, selectedFrame)
    }

    private fun startPause() {
        source?.caches?.graph?.newPause()
        pause = PauseCache()
        scanTail = CompletableFuture.completedFuture(Unit)
    }

    /**
     * Shows frame [depth] of scene [index]. The top frame was resolved with the scene; any other
     * is resolved on the debugger's thread when first picked in a pause, then kept for the pause.
     *
     * [followInIde]: picked here by the user, so the IDE's debugger switches to it as well — its
     * editor opens the frame's file at the execution line, its Frames and Variables views follow —
     * exactly as picking it in the IDE's own Frames view does. Not on a pause: the IDE is already there.
     */
    private fun select(index: Int, depth: Int, followInIde: Boolean = false) {
        ThreadingAssertions.assertEventDispatchThread()
        val source = source ?: return
        val scene = scenes.getOrNull(index) ?: return
        if (depth !in scene.frames.indices) return
        selected = index
        selectedFrame = depth
        onScenesChanged?.invoke(scenes, index, depth)

        val request = ++latestRequest
        // Captured rather than re-read: results arriving after the next pause land in their own
        // pause's (by then unused) cache and graph pause instead of polluting the current ones.
        val pause = pause
        val ref = FrameRef(index, depth)
        val known = when {
            depth == 0 -> scene.top
            // Frames from the platform came resolved, all of them.
            scene.platformFrames.isNotEmpty() -> scene.platformFrames[depth].let {
                SceneFrame(it, scene.frames[depth], source.enricher.platformKeyOf(scene.stack, it))
            }
            else -> pause.frames[ref]
        }
        fun follow(frame: SceneFrame) {
            if (followInIde) source.session.setCurrentStackFrame(scene.stack, frame.frame, depth == 0)
        }
        if (known != null) {
            follow(known)
            load(request, pause, ref, known, source)
            return
        }
        val enricher = source.enricher ?: return
        enricher.onDebuggerThread(source.process) {
            val frame = enricher.sceneFrame(source.process, scene.stack, depth) ?: return@onDebuggerThread
            runOnEdt {
                pause.frames[ref] = frame
                if (request == latestRequest) {
                    follow(frame)
                    load(request, pause, ref, frame, source)
                }
            }
        }
    }

    private fun load(request: Int, pause: PauseCache, ref: FrameRef, frame: SceneFrame, source: PauseSource) {
        if (pause.canvas.containsKey(ref)) {
            show(request, pause, ref)
            return
        }
        val enricher = source.enricher

        val thread = scenes.getOrNull(ref.scene)?.threadName.orEmpty()
        // Counted from the stack's bottom: the same call stays at it while calls come and go above.
        val fromBottom = (scenes.getOrNull(ref.scene)?.frames?.size ?: 0) - ref.depth
        val path = pathOf(thread, fromBottom, frame.key)
        val watches = watchExpressions()
        watched = watches.map { it.expression }

        val join = Join<List<Resolved>>(3) { (frameChildren, watchValues, globals) ->
            // Line expressions go last: they mostly re-reach objects the variables already show,
            // so the graph hangs under the real variable and these become back-references.
            val (lineValues, locals) = frameChildren.partition { it.xValue != null && enricher?.isLineExpression(it.xValue) == true }
            val sections = listOf(
                RootSection(frame.title.ifEmpty { "Frame" }, locals, frame.key),
                watchesSection(watchValues, frame, locals, globals),
                RootSection("Globals", globals, frame.frame.sourcePosition?.file?.let(::GlobalsScope)),
                // Not diffed: which expressions the platform shows changes with every line.
                RootSection("On this line", lineValues.map { Resolved(it.snapshot.copy(scope = "On this line"), it.xValue) }, diffKey = null),
            )
            runOnEdt {
                scan(request, pause, ref, FrameRoots(sections, frame, path), source)
                // A watch added or removed while the frame was being read: evaluated now.
                if (watches() != watched) refreshWatches()
            }
        }
        frame.frame.collectVariables(enricher, roots = true, path = path) { join.put(0, it) }
        frame.frame.collectWatches(watches, enricher, path) { join.put(1, it) }
        globalsOf(frame.frame, pause, source) { join.put(2, it) }
    }

    /**
     * A watch that is just a global's or static's name — `counter`, `Main.counter` — with no local of
     * that name in the frame to mean instead, is that variable: tinted like it, even a plain number
     * with no object to share the tint through.
     */
    private fun watchesSection(values: List<Resolved>, frame: SceneFrame, locals: List<Resolved>, globals: List<Resolved>): RootSection {
        val localNames = locals.mapTo(HashSet()) { it.snapshot.name }
        val globalByName = globals.associateBy { it.snapshot.name }
        val tinted = values.map { watch ->
            val s = watch.snapshot
            val global = globalByName[s.name]?.takeIf { s.storage == Storage.LOCAL && s.name !in localNames }
            if (global == null) watch else Resolved(s.copy(storage = global.snapshot.storage), watch.xValue)
        }
        return RootSection("Watches", tinted, frame.key?.let(::WatchesScope), watches = true)
    }

    /**
     * The project's watches as expressions for the frame's own evaluator — in its language, as the
     * IDE's Evaluate dialog would take them. ViDBG keeps its own list: the platform's Watches view
     * has no public API to read.
     */
    private fun watchExpressions(): List<XExpression> {
        val util = XDebuggerUtil.getInstance()
        return watches().map { util.createExpression(it, null, null, EvaluationMode.EXPRESSION) }
    }

    /**
     * The watch list changed: only the shown frame's watches are evaluated again and its graph
     * rescanned, reading nothing it read already; any other frame's view of this pause is dropped,
     * to be read afresh when shown.
     */
    private fun refreshWatches() {
        val source = source ?: return
        if (pending != null) return
        val watches = watchExpressions()
        val expressions = watches.map { it.expression }
        if (expressions == watched) return
        val ref = FrameRef(selected, selectedFrame)
        // Still being read (with the old list): its reading ends by comparing again.
        val roots = pause.roots[ref] ?: return
        watched = expressions
        for (cache in listOf(pause.canvas, pause.roots)) cache.keys.removeIf { it != ref }
        val pause = pause
        val request = latestRequest
        roots.frame.frame.collectWatches(watches, source.enricher, roots.path) { values ->
            runOnEdt {
                if (pause !== this.pause || request != latestRequest) return@runOnEdt
                val locals = roots.sections.first().roots
                val globals = roots.sections.firstOrNull { it.title == "Globals" }?.roots.orEmpty()
                val sections = roots.sections.map { if (it.watches) watchesSection(values, roots.frame, locals, globals) else it }
                scan(request, pause, ref, FrameRoots(sections, roots.frame, roots.path), source)
            }
        }
    }

    /**
     * The graph from [roots] on the canvas — with the cards expanded there opened further —
     * projected for the canvas. A variable in the pool isn't read past its own value.
     */
    private fun scan(request: Int, pause: PauseCache, ref: FrameRef, roots: FrameRoots, source: PauseSource) {
        pause.roots[ref] = roots
        val graph = source.caches.graph
        val pauseNo = graph.pause
        val opened = openedObjects()
        val placed = placedRoots(roots.frame.key)
        val onCanvas = roots.sections.flatMapIndexed { i, section -> section.roots.filter { RootKey(i, it.snapshot.name) in placed } }
        enqueueScan { done ->
            graph.scan(pauseNo, onCanvas, source.enricher, roots.frame.frame, opened) {
                pause.canvas[ref] = graph.canvas(roots.sections, pauseNo, roots.frame.key, opened, placed)
                show(request, pause, ref)
                done()
            }
        }
    }

    /** Static values are the same from every thread: one evaluation per file per pause, shared by all its frames. */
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
        // Finding them asks the VM which classes are loaded: on the debugger's own thread.
        enricher.onDebuggerThread(source.process) {
            frame.collectGlobals(enricher.globalDeclarationsOf(project, frame), enricher, source.caches.constants) { globals ->
                pause.globals[file] = globals
                onDone(globals)
            }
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
    private fun show(request: Int, pause: PauseCache, ref: FrameRef) = runOnEdt {
        if (request != latestRequest) return@runOnEdt
        view = pause.canvas[ref] ?: return@runOnEdt
        onViewChanged?.invoke(view)
    }

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }
}

private const val SCAN_TIMEOUT_SECONDS = 10L

/** Where the project keeps its watch expressions. */
private const val WATCHES_KEY = "org.vidbg.watches"

/** Where a pause came from — enough to read it later, while it lasts. */
private class PauseSource(
    val session: XDebugSession,
    val process: XDebugProcess,
    val enricher: ValueEnricher?,
    val caches: SessionCaches,
)

/** Frame [depth] of scene [scene] in the current pause — what everything read for a frame is cached by. */
private data class FrameRef(val scene: Int, val depth: Int)

/** A frame's root variables by section, the frame (its key: what its canvas layout is kept under), and its [pathOf]. */
private class FrameRoots(val sections: List<RootSection>, val frame: SceneFrame, val path: Long)

/** Diff scope of a frame's watches: the same list, compared with the frame's previous read. */
private data class WatchesScope(val frame: Any)

/** Diff scope of the globals declared in [file] — the same set whichever of its frames shows them. */
private data class GlobalsScope(val file: VirtualFile)

/** Everything read during one pause. Valid only while the VM stays suspended; replaced wholesale on the next pause. */
private class PauseCache {
    val canvas = ConcurrentHashMap<FrameRef, CanvasModel>()
    val globals = ConcurrentHashMap<VirtualFile, List<Resolved>>()

    /** What a shown frame's scan started from: to scan again, further, when a card is expanded. */
    val roots = ConcurrentHashMap<FrameRef, FrameRoots>()

    /** Frames below the top, resolved when first picked. */
    val frames = ConcurrentHashMap<FrameRef, SceneFrame>()
}

package org.vidbg

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.ThreadingAssertions
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.impl.XDebugSessionImpl
import com.intellij.xdebugger.impl.XDebuggerWatchesManagerImpl
import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ThreadLocks
import org.vidbg.enrich.ValueEnricher
import org.vidbg.graph.CanvasModel
import org.vidbg.graph.RootSection
import org.vidbg.graph.canvas
import org.vidbg.graph.rows
import org.vidbg.graph.scan
import org.vidbg.scene.Scene
import org.vidbg.scene.SceneFrame
import org.vidbg.scene.collectScenes
import org.vidbg.scene.platformKeyOf
import org.vidbg.scene.sceneFrame
import org.vidbg.snapshot.Join
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.snapshot.collectGlobals
import org.vidbg.snapshot.collectVariables
import org.vidbg.snapshot.collectWatches
import org.vidbg.snapshot.pathOf
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.swing.Timer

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
class ViDbgState(private val project: Project) : Disposable {
    // Panels attach after data may have already arrived (tool window opened late) — every
    // callback set here is replayed immediately with whatever's cached.
    var onScenesChanged: ((scenes: List<Scene>, selected: Int, frame: Int) -> Unit)? = null
        set(value) {
            field = value
            if (value != null && scenes.isNotEmpty()) runOnEdt { value(scenes, selected, selectedFrame) }
        }

    var onViewChanged: ((SceneView) -> Unit)? = null
        set(value) {
            field = value
            value?.let { callback -> runOnEdt { callback(view) } }
        }

    /** The debug session stopped: whatever the panel remembers about it is to be dropped. */
    var onSessionEnded: (() -> Unit)? = null

    /** The objects whose cards are expanded on the canvas: their pointers' targets are read on every scan (see [scan]). */
    var openedObjects: () -> Set<ObjectIdentity> = { emptySet() }

    private var scenes: List<Scene> = emptyList()
    private var view = SceneView.EMPTY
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

    /** The watch expressions the shown frame was read with — what [pollWatches] compares against. */
    private var watched: List<String> = emptyList()

    /** Ticks only while the panel shows: nobody looking, nothing to keep up to date. */
    private val watchPoll = Timer(WATCH_POLL_MS) { pollWatches() }

    override fun dispose() = watchPoll.stop()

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
        if (visible) watchPoll.start() else watchPoll.stop()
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
     * A card expanded or collapsed: the shown frame is scanned and projected again. Expanded, a
     * pointer of it leading past what was read gets its target read — a card further; a group of
     * internals shows, or hides. The scan reads nothing it read already: past that, only the
     * projection is redone.
     */
    fun expansionChanged() = runOnEdt {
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
        findLocks(source, pause, ref.scene)
        findReferrers(source, pause, ref, frame)
        if (pause.rows.containsKey(ref)) {
            show(request, pause, ref)
            return
        }
        val enricher = source.enricher

        val thread = scenes.getOrNull(ref.scene)?.threadName.orEmpty()
        // Counted from the stack's bottom: the same call stays at it while calls come and go above.
        val fromBottom = (scenes.getOrNull(ref.scene)?.frames?.size ?: 0) - ref.depth
        val path = pathOf(thread, fromBottom, frame.key)
        val watches = watchesOf(source.session)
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
            runOnEdt { scan(request, pause, ref, FrameRoots(sections, frame, path), source) }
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
        return RootSection("Watches", tinted, frame.key?.let(::WatchesScope))
    }

    /**
     * The IDE's watches of the session's run configuration — the same list its Watches view shows
     * and edits — less the ones paused there. Internal platform API: if it changes, no watches.
     */
    private fun watchesOf(session: XDebugSession): List<XExpression> = runCatching {
        val configuration = (session as? XDebugSessionImpl)?.sessionData?.configurationName ?: return emptyList()
        XDebuggerWatchesManagerImpl.getInstance(project).getWatchEntries(configuration).filterNot { it.isPaused }.map { it.expression }
    }.getOrDefault(emptyList())

    /**
     * The platform tells no one when a watch is added or removed, so while a pause is shown, the
     * list is compared with the one read — a map lookup and a few strings a second. Changed, only
     * the shown frame's watches are evaluated again and its graph rescanned, reading nothing it
     * read already; any other frame's view of this pause is dropped, to be read afresh when shown.
     */
    private fun pollWatches() {
        val source = source ?: return
        if (pending != null) return
        val watches = watchesOf(source.session)
        val expressions = watches.map { it.expression }
        if (expressions == watched) return
        val ref = FrameRef(selected, selectedFrame)
        // Still being read (with the old list): the next tick finds the change again.
        val roots = pause.roots[ref] ?: return
        watched = expressions
        for (cache in listOf(pause.rows, pause.canvas, pause.roots)) cache.keys.removeIf { it != ref }
        val pause = pause
        val request = latestRequest
        roots.frame.frame.collectWatches(watches, source.enricher, roots.path) { values ->
            runOnEdt {
                if (pause !== this.pause || request != latestRequest) return@runOnEdt
                val locals = roots.sections.first().roots
                val globals = roots.sections.firstOrNull { it.title == "Globals" }?.roots.orEmpty()
                val sections = roots.sections.map { if (it.title == "Watches") watchesSection(values, roots.frame, locals, globals) else it }
                scan(request, pause, ref, FrameRoots(sections, roots.frame, roots.path), source)
            }
        }
    }

    /** The graph from [roots] — with the cards expanded on the canvas opened further — projected for the canvas and the inspector. */
    private fun scan(request: Int, pause: PauseCache, ref: FrameRef, roots: FrameRoots, source: PauseSource) {
        pause.roots[ref] = roots
        val graph = source.caches.graph
        val pauseNo = graph.pause
        val opened = openedObjects()
        enqueueScan { done ->
            graph.scan(pauseNo, roots.sections.flatMap { it.roots }, source.enricher, roots.frame.frame, opened) {
                // Canvas first: show() fires on rows, and must find the canvas already there.
                pause.canvas[ref] = graph.canvas(roots.sections, pauseNo, roots.frame.key, opened)
                pause.rows[ref] = graph.rows(roots.sections, pauseNo)
                show(request, pause, ref)
                done()
            }
        }
    }

    /**
     * A full heap walk (see [ValueEnricher.referrersOf]), so only for a frame actually shown, once
     * per pause. Queued behind the frame's own reads; the answer joins its rows whenever it arrives.
     */
    private fun findReferrers(source: PauseSource, pause: PauseCache, ref: FrameRef, frame: SceneFrame) {
        val enricher = source.enricher ?: return
        if (!pause.referrersRequested.add(ref)) return

        enricher.referrersOf(source.process, frame.frame, MAX_REFERRERS) { found ->
            pause.referrers[ref] = when {
                found == null -> listOf(note("unavailable: no `this` here, or the debugger can't tell"))
                found.isEmpty() -> listOf(note("none found"))
                else -> found.asSnapshots(REFERRERS_SCOPE)
            }
            runOnEdt { if (pause === this.pause && selected == ref.scene && selectedFrame == ref.depth) show(latestRequest, pause, ref) }
        }
    }

    /**
     * A thread's locks, when not read with its scene (only blocked threads' are, for deadlocks):
     * one round trip, for a thread actually shown, once per pause. They join its rows on arrival.
     */
    private fun findLocks(source: PauseSource, pause: PauseCache, index: Int) {
        val enricher = source.enricher ?: return
        val scene = scenes.getOrNull(index) ?: return
        if (scene.locks != null || !pause.locksRequested.add(index)) return

        enricher.onDebuggerThread(source.process) {
            val locks = enricher.locksOf(source.process, scene.stack)
            runOnEdt {
                pause.locks[index] = locks
                if (pause === this.pause && selected == index) show(latestRequest, pause, FrameRef(index, selectedFrame))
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
        val rows = pause.rows[ref] ?: return@runOnEdt
        val scene = scenes.getOrNull(ref.scene) ?: return@runOnEdt
        val locks = scene.locks ?: pause.locks[ref.scene] ?: ThreadLocks.NONE
        view = SceneView(scene.headerRows(locks) + pause.referrers[ref].orEmpty() + rows, pause.canvas[ref] ?: CanvasModel.EMPTY)
        onViewChanged?.invoke(view)
    }

    /**
     * The deadlock first (`main → Thread-0 → main`: each blocked on a lock the next one holds),
     * carrying the lock this thread is blocked on — selecting it highlights that lock's rows.
     * Both are the thread's, so shown whichever of its frames is.
     */
    private fun Scene.headerRows(locks: ThreadLocks): List<VariableSnapshot> {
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
private const val WATCH_POLL_MS = 1000
private const val MAX_REFERRERS = 5
private const val REFERRERS_SCOPE = "Referrers of this"

/** What the panel shows for the selected frame: the inspector's rows and the canvas. */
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
    val rows = ConcurrentHashMap<FrameRef, List<VariableSnapshot>>()
    val canvas = ConcurrentHashMap<FrameRef, CanvasModel>()
    val globals = ConcurrentHashMap<VirtualFile, List<Resolved>>()
    val referrers = ConcurrentHashMap<FrameRef, List<VariableSnapshot>>()

    /** What a shown frame's scan started from: to scan again, further, when a card is expanded. */
    val roots = ConcurrentHashMap<FrameRef, FrameRoots>()

    /** Frames below the top, resolved when first picked. */
    val frames = ConcurrentHashMap<FrameRef, SceneFrame>()

    /** Threads' locks read when shown, by scene. */
    val locks = ConcurrentHashMap<Int, ThreadLocks>()

    /** EDT only. */
    val referrersRequested = HashSet<FrameRef>()

    /** EDT only. */
    val locksRequested = HashSet<Int>()
}

package org.vidbg.graph

import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueKind
import org.vidbg.snapshot.GroupValue
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.VariableSnapshot
import java.util.concurrent.ConcurrentHashMap

/** A node or scope unread for this many pauses is forgotten, releasing its identity anchors (JDI mirrors). */
private const val FORGET_AFTER_PAUSES = 5

/**
 * The object graph of one debug session: `identity → node`, kept across pauses so each pause is a
 * re-read of known nodes rather than a rebuild, and each node can be diffed against its own
 * previous read no matter which path or thread reached it.
 */
class SessionGraph {
    internal val nodes = ConcurrentHashMap<ObjectIdentity, GraphNode>()
    private val scopes = ConcurrentHashMap<Any, ScopeRecord>()

    @Volatile
    internal var pause = 0
        private set

    /** Nodes already read this pause, by any scan. Replaced — not cleared — so a stale scan can't claim into the new pause. */
    @Volatile
    internal var readThisPause: MutableSet<ObjectIdentity> = ConcurrentHashMap.newKeySet()
        private set

    fun newPause() {
        pause++
        readThisPause = ConcurrentHashMap.newKeySet()
        val forgetBefore = pause - FORGET_AFTER_PAUSES
        val iterator = nodes.values.iterator()
        for (node in iterator) {
            // Last pause's XValues are dead after a resume; drop them rather than keep platform objects alive.
            if (node.lastReadPause < forgetBefore) iterator.remove() else node.children = emptyList()
        }
        scopes.values.removeIf { it.pause < forgetBefore }
    }

    /**
     * A scope's [roots] (a scene's locals, a file's globals) against the previous pause the scope
     * was shown in. Recorded once per pause: a later call in the same pause (another scene of the
     * same file, showing the very same list) gets the same answer. Another list under the same key
     * in that pause — a frame the key can't tell apart from the recorded one (a recursive call's
     * lower frame: same thread, same method) — gets no markers: the recorded diff indexes the other
     * list, and could run past this one's end.
     */
    internal fun scopeDiff(key: Any, roots: List<VariableSnapshot>, pauseNo: Int): Diff<VariableSnapshot>? {
        val record = scopes.compute(key) { _, old ->
            when {
                old == null -> ScopeRecord(roots, pauseNo, diff = null)
                old.pause == pauseNo -> old
                else -> ScopeRecord(roots, pauseNo, diff(roots, old.roots, ::rootKey, ::rootDiffers))
            }
        }!!
        return record.diff.takeIf { record.roots === roots || record.roots == roots }
    }
}

/** One object. Fields hold only identities of other objects — the graph's edges — never nodes. */
internal class GraphNode(val identity: ObjectIdentity) {
    @Volatile var fields: List<GraphField> = emptyList()
        private set

    /**
     * [fields] against this object's previous read (any earlier pause) — computed once per read,
     * whatever number of scenes then show the node, and the previous read is dropped right away.
     * A node read for the first time gets no markers: a newly created object can't be told from
     * one not scanned before, and shows up as a changed reference in the field now pointing at it.
     */
    @Volatile var diff: Diff<GraphField>? = null
        private set

    /** The live children from [lastReadPause]'s read, to continue a scan through this node within that pause. */
    @Volatile var children: List<Resolved> = emptyList()

    @Volatile var lastReadPause = -1
        private set

    /** Once per pause at most: scans claim a node before reading it. */
    fun recordRead(read: List<Resolved>, pauseNo: Int) {
        val fresh = read.map {
            GraphField(
                it.snapshot.name, it.snapshot.type, it.snapshot.value, it.snapshot.identity, it.snapshot.kind,
                group = it.xValue is GroupValue, deferred = it.snapshot.deferred,
            )
        }
        diff = diff(fresh, fields.takeIf { lastReadPause >= 0 }, GraphField::name) { before, now ->
            before.value != now.value || before.target != now.target
        }
        fields = fresh
        children = read
        lastReadPause = pauseNo
    }
}

/**
 * [group]: it leads to a group of internals ([GroupValue]) — shown only on demand. [deferred]: its
 * target is read only once its card is expanded — till then, a card to expand.
 */
internal class GraphField(
    val name: String,
    val type: String?,
    val value: String,
    val target: ObjectIdentity?,
    val kind: ValueKind,
    val group: Boolean = false,
    val deferred: Boolean = false,
)

/** Group ("Static") plus name: the same name may appear in two groups of one frame. */
private fun rootKey(root: VariableSnapshot): Any = root.scope to root.name

private fun rootDiffers(before: VariableSnapshot, now: VariableSnapshot): Boolean =
    before.value != now.value || before.identity != now.identity

private class ScopeRecord(val roots: List<VariableSnapshot>, val pause: Int, val diff: Diff<VariableSnapshot>?)

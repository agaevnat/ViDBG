package org.vidbg.graph

import org.vidbg.enrich.ObjectIdentity
import org.vidbg.snapshot.Change
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.VariableSnapshot
import java.util.concurrent.ConcurrentHashMap

/** A node unread for this many pauses is forgotten, releasing its identity anchor (JDI mirror). */
private const val FORGET_AFTER_PAUSES = 5

/**
 * The object graph of one debug session: `identity → node`, kept across pauses so each pause is a
 * re-read of known nodes rather than a rebuild, and each node can be diffed against its own
 * previous read no matter which path or thread reached it.
 */
class SessionGraph {
    internal val nodes = ConcurrentHashMap<ObjectIdentity, GraphNode>()
    private val roots = ConcurrentHashMap<String, RootRecord>()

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
        nodes.values.removeIf { it.lastReadPause < pause - FORGET_AFTER_PAUSES }
        // Last pause's XValues are dead after a resume; drop them rather than keep platform objects alive.
        nodes.values.forEach { it.children = emptyList() }
    }

    /**
     * Change of a root (a global) since the previous pause it was seen in, keyed by [key]. Read
     * once per pause however many scenes show it: later calls in the same pause get the same answer.
     */
    internal fun rootChange(key: String, snapshot: VariableSnapshot, pauseNo: Int): Change? {
        val record = roots.compute(key) { _, old ->
            when {
                old == null -> RootRecord(snapshot, previous = null, pauseNo)
                old.pause == pauseNo -> old
                else -> RootRecord(snapshot, previous = old.current, pauseNo)
            }
        }!!
        val previous = record.previous ?: return null
        return if (previous.value != snapshot.value || previous.identity != snapshot.identity) Change.CHANGED else null
    }
}

/** One object. Fields hold only identities of other objects — the graph's edges — never nodes. */
internal class GraphNode(val identity: ObjectIdentity) {
    @Volatile var fields: List<GraphField> = emptyList()

    /** [fields] as of this node's previous read (any earlier pause); null if never read before. */
    @Volatile var previousFields: List<GraphField>? = null

    /** The live children from [lastReadPause]'s read, to continue a scan through this node within that pause. */
    @Volatile var children: List<Resolved> = emptyList()

    @Volatile var lastReadPause = -1

    fun recordRead(read: List<Resolved>, pauseNo: Int) {
        if (lastReadPause != pauseNo) previousFields = if (lastReadPause >= 0) fields else null
        fields = read.map { GraphField(it.snapshot.name, it.snapshot.type, it.snapshot.value, it.snapshot.identity) }
        children = read
        lastReadPause = pauseNo
    }

    /**
     * Compared with the same object's previous read. A node read for the first time gets no marker:
     * we can't tell a newly created object from one that simply wasn't scanned before — a new
     * object shows up as a changed reference in whatever field now points at it.
     */
    fun changeOf(field: GraphField): Change? {
        val previous = previousFields ?: return null
        val before = previous.firstOrNull { it.name == field.name } ?: return Change.ADDED
        return if (before.value != field.value || before.target != field.target) Change.CHANGED else null
    }
}

internal data class GraphField(val name: String, val type: String?, val value: String, val target: ObjectIdentity?)

private class RootRecord(val current: VariableSnapshot, val previous: VariableSnapshot?, val pause: Int)

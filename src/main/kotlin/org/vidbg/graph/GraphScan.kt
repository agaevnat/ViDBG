package org.vidbg.graph

import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.GroupValue
import org.vidbg.snapshot.Join
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.collectVariables

/**
 * Hops from a root (local/global) whose fields are still read automatically. A wrapper's hop is
 * free ([isWrapper]); past the limit, an object is read only when a card the user opened points at it.
 */
private const val MAX_DEPTH = 5

/** Nodes one scan may read — bounds the cost of a pause however big the reachable heap is. */
private const val MAX_NODES_PER_SCAN = 300

/**
 * Reads the object graph reachable from [roots], breadth first, one level at a time. Breadth
 * first so the node budget goes to the structure nearest the variables rather than down one
 * long chain (a linked list would eat it whole). All reads of a level go out together.
 *
 * Each node is read at most once per pause, whichever scan gets there first: another scene's
 * scan that reaches the same object just links to it. Scans must therefore run one after
 * another (the caller serializes them) so a claimed node's read is always finished — and a scan
 * repeated in the same pause reads only what the earlier one didn't reach.
 *
 * [opened]: objects whose cards the user expanded. Whatever their fields point at is read however
 * deep they are — how a structure longer than the limit (a linked list) is followed, a card at a time.
 */
internal fun SessionGraph.scan(
    pauseNo: Int,
    roots: List<Resolved>,
    enricher: ValueEnricher?,
    frame: XStackFrame?,
    opened: Set<ObjectIdentity>,
    onDone: () -> Unit,
) {
    if (pause != pauseNo) {
        onDone()
        return
    }
    val claims = readThisPause
    // Only touched between levels, and levels run strictly one after another — no locking needed.
    val seen = HashSet<ObjectIdentity>()
    var budget = MAX_NODES_PER_SCAN

    fun admit(candidates: List<Resolved>, depth: Int, into: MutableList<Hop>) {
        for (candidate in candidates) {
            val identity = candidate.snapshot.identity ?: continue
            // Read on demand only: its card expanded (shown till then as a card to expand, unread).
            if (candidate.snapshot.deferred && identity !in opened) continue
            // A node only for what will be read: a leaf (String, box) or an object past the budget has nothing to keep.
            if (budget > 0 && candidate.isExpandable(enricher) && seen.add(identity)) {
                nodes.computeIfAbsent(identity) { GraphNode(it) }
                budget--
                into += Hop(candidate, depth)
            }
        }
    }

    fun level(frontier: List<Hop>) {
        if (frontier.isEmpty() || pause != pauseNo) {
            onDone()
            return
        }
        val toRead = frontier.filter { claims.add(it.value.snapshot.identity!!) }
        val join = Join<Unit>(toRead.size) {
            val next = ArrayList<Hop>()
            if (pause == pauseNo) {
                for (parent in frontier) {
                    val node = nodes[parent.value.snapshot.identity]?.takeIf { it.lastReadPause == pauseNo } ?: continue
                    var depth = if (node.isWrapper()) parent.depth else parent.depth + 1
                    val open = node.identity in opened
                    if (open) depth = minOf(depth, MAX_DEPTH - 1)
                    if (depth >= MAX_DEPTH) continue
                    // A group of internals (Python's "Special Variables") only when asked for: read
                    // while its owner's card is expanded, and what's in it while its own is.
                    if (parent.value.xValue is GroupValue && !open) continue
                    admit(node.children.filter { open || it.xValue !is GroupValue }, depth, next)
                }
            }
            level(next)
        }
        toRead.forEachIndexed { index, hop ->
            val node = nodes.getValue(hop.value.snapshot.identity!!)
            read(node, hop.value.xValue!!, pauseNo, enricher, frame, deferred = hop.value.snapshot.deferred) { join.put(index, Unit) }
        }
    }

    level(ArrayList<Hop>().also { admit(roots, depth = 0, into = it) })
}

/** A value on the scan's frontier, [depth] hops from its root. */
private class Hop(val value: Resolved, val depth: Int)

/**
 * Just a wrapper around one other object — `Rc`, `RefCell`, a `Weak`, an `AtomicReference`: its one
 * field is that object, of another type. Its hop costs nothing, so a structure behind wrappers is
 * read as far as a bare one. Another type only: a chain of one type (a linked list) still pays.
 */
private fun GraphNode.isWrapper(): Boolean =
    fields.singleOrNull()?.target?.let { it.typeName != identity.typeName } == true

/**
 * [deferred]: the node is read on demand ([org.vidbg.snapshot.VariableSnapshot.deferred]) — and so
 * is everything reached through it: a level per card expanded, never the scan's way down.
 */
private fun SessionGraph.read(
    node: GraphNode,
    value: XValue,
    pauseNo: Int,
    enricher: ValueEnricher?,
    frame: XStackFrame?,
    deferred: Boolean,
    done: () -> Unit,
) {
    // Its id as its children's path: only read when no adapter identifies them (see collectVariables).
    value.collectVariables(enricher, path = node.identity.id, frame = frame) { read ->
        val children = if (!deferred) read else read.map { if (it.snapshot.deferred) it else Resolved(it.snapshot.copy(deferred = true), it.xValue) }
        // A scan outliving its pause must not write last pause's values over the new one's.
        if (pause == pauseNo) node.recordRead(children, pauseNo)
        done()
    }
}

// Any object is read, whatever hasChildren said: the JVM computes it asynchronously and may
// report `false` before the real answer. An object with nothing inside just reads as empty.
private fun Resolved.isExpandable(enricher: ValueEnricher?): Boolean =
    snapshot.identity != null && xValue != null && enricher?.isOpaque(xValue) != true

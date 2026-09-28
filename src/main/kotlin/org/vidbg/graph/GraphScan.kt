package org.vidbg.graph

import com.intellij.xdebugger.frame.XValue
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.Join
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.collectVariables

/** Hops from a root (local/global) whose fields are still read automatically. */
private const val MAX_DEPTH = 3

/** Nodes one scan may read — bounds the cost of a pause however big the reachable heap is. */
private const val MAX_NODES_PER_SCAN = 300

/**
 * Reads the object graph reachable from [roots], breadth first, one level at a time. Breadth
 * first so the node budget goes to the structure nearest the variables rather than down one
 * long chain (a linked list would eat it whole). All reads of a level go out together.
 *
 * Each node is read at most once per pause, whichever scan gets there first: another scene's
 * scan that reaches the same object just links to it. Scans must therefore run one after
 * another (the caller serializes them) so a claimed node's read is always finished.
 */
internal fun SessionGraph.scan(pauseNo: Int, roots: List<Resolved>, enricher: ValueEnricher?, onDone: () -> Unit) {
    if (pause != pauseNo) {
        onDone()
        return
    }
    val claims = readThisPause
    // Only touched between levels, and levels run strictly one after another — no locking needed.
    val seen = HashSet<ObjectIdentity>()
    var budget = MAX_NODES_PER_SCAN

    fun admit(candidates: List<Resolved>): List<Resolved> {
        val admitted = mutableListOf<Resolved>()
        for (candidate in candidates) {
            val identity = candidate.snapshot.identity ?: continue
            // A node only for what will be read: a leaf (String, box) or an object past the budget has nothing to keep.
            if (budget > 0 && candidate.isExpandable(enricher) && seen.add(identity)) {
                nodes.computeIfAbsent(identity) { GraphNode(it) }
                budget--
                admitted += candidate
            }
        }
        return admitted
    }

    fun level(frontier: List<Resolved>, depth: Int) {
        if (frontier.isEmpty() || pause != pauseNo) {
            onDone()
            return
        }
        val toRead = frontier.filter { claims.add(it.snapshot.identity!!) }
        val join = Join<Unit>(toRead.size) {
            val next = if (depth + 1 < MAX_DEPTH && pause == pauseNo) {
                admit(frontier.flatMap { parent ->
                    nodes[parent.snapshot.identity]?.takeIf { it.lastReadPause == pauseNo }?.children.orEmpty()
                })
            } else {
                emptyList()
            }
            level(next, depth + 1)
        }
        toRead.forEachIndexed { index, item ->
            read(nodes.getValue(item.snapshot.identity!!), item.xValue!!, pauseNo, enricher) { join.put(index, Unit) }
        }
    }

    level(admit(roots), depth = 0)
}

private fun SessionGraph.read(node: GraphNode, value: XValue, pauseNo: Int, enricher: ValueEnricher?, done: () -> Unit) {
    value.collectVariables(enricher) { children ->
        // A scan outliving its pause must not write last pause's values over the new one's.
        if (pause == pauseNo) node.recordRead(children, pauseNo)
        done()
    }
}

// Any object is read, whatever hasChildren said: the JVM computes it asynchronously and may
// report `false` before the real answer. An object with nothing inside just reads as empty.
private fun Resolved.isExpandable(enricher: ValueEnricher?): Boolean =
    snapshot.identity != null && xValue != null && enricher?.isOpaque(xValue) != true

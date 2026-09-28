package org.vidbg.graph

import org.vidbg.enrich.ObjectIdentity
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.VariableSnapshot

/**
 * Flattens what [scan] read into display rows: each root, then its object's fields depth first,
 * as paths (`ring.next.value`). An object already shown becomes a back-reference row instead of
 * being repeated — which is also what keeps a cycle from printing forever.
 */
internal fun SessionGraph.rows(roots: List<Resolved>, pauseNo: Int): List<VariableSnapshot> {
    val shown = HashSet<ObjectIdentity>()
    val rows = mutableListOf<VariableSnapshot>()

    fun walk(identity: ObjectIdentity, path: String, depth: Int) {
        val node = nodes[identity]?.takeIf { it.lastReadPause == pauseNo } ?: return
        for (field in node.fields) {
            val fieldPath = when {
                field.name.startsWith("[") -> "$path${field.name}"
                field.name.all(Char::isDigit) -> "$path[${field.name}]" // array/list elements come named "0", "1", …
                else -> "$path.${field.name}"
            }
            val target = field.target
            val row = VariableSnapshot(
                name = fieldPath, type = field.type, value = field.value, hasChildren = false, scope = null,
                identity = target, depth = depth, change = node.changeOf(field),
                backReference = target != null && target in shown,
            )
            rows += row
            if (target != null && !row.backReference) {
                shown += target
                walk(target, fieldPath, depth + 1)
            }
        }
    }

    for (root in roots) {
        val snapshot = root.snapshot
        // Globals have a session-wide name, so their change is tracked here. Locals need a stable
        // key for their scene (thread) first.
        val change = if (snapshot.scope == "Globals") rootChange("Globals:${snapshot.name}", snapshot, pauseNo) else null
        val identity = snapshot.identity
        val backReference = identity != null && identity in shown
        rows += snapshot.copy(change = change, backReference = backReference)
        if (identity != null && !backReference) {
            shown += identity
            walk(identity, snapshot.name, depth = 1)
        }
    }
    return rows
}

package org.vidbg.graph

import org.vidbg.enrich.ObjectIdentity
import org.vidbg.snapshot.Change
import org.vidbg.snapshot.Resolved
import org.vidbg.snapshot.VariableSnapshot

/**
 * A run of roots shown together under [title]. [diffKey] identifies the scope across pauses (a
 * scene's locals, a file's globals) so its roots get change markers; null shows them without any.
 */
internal class RootSection(val title: String, val roots: List<Resolved>, val diffKey: Any?)

/**
 * Flattens what [scan] read into display rows: each root, then its object's fields depth first,
 * as paths (`ring.next.value`). An object already shown becomes a back-reference row instead of
 * being repeated — which is also what keeps a cycle from printing forever. Whatever disappeared
 * since the previous read follows as [Change.REMOVED] rows: roots at the end of their section,
 * fields after the fields of their object.
 */
internal fun SessionGraph.rows(sections: List<RootSection>, pauseNo: Int): List<VariableSnapshot> {
    val shown = HashSet<ObjectIdentity>()
    val rows = mutableListOf<VariableSnapshot>()

    fun walk(identity: ObjectIdentity, path: String, depth: Int) {
        val node = nodes[identity]?.takeIf { it.lastReadPause == pauseNo } ?: return
        val diff = node.diff
        node.fields.forEachIndexed { index, field ->
            val fieldPath = fieldPath(path, field.name)
            val target = field.target
            val backReference = target != null && target in shown
            rows += VariableSnapshot(
                name = fieldPath, type = field.type, value = field.value, scope = null,
                identity = target, depth = depth, change = diff?.changeAt(index), backReference = backReference, kind = field.kind,
            )
            if (target != null && !backReference) {
                shown += target
                walk(target, fieldPath, depth + 1)
            }
        }
        diff?.removed?.forEach { field ->
            rows += VariableSnapshot(
                name = fieldPath(path, field.name), type = field.type, value = field.value,
                scope = null, identity = field.target, depth = depth, change = Change.REMOVED, kind = field.kind,
            )
        }
    }

    for (section in sections) {
        val diff = section.diffKey?.let { key -> scopeDiff(key, section.roots.map { it.snapshot }, pauseNo) }
        section.roots.forEachIndexed { index, root ->
            val snapshot = root.snapshot
            val identity = snapshot.identity
            val backReference = identity != null && identity in shown
            rows += snapshot.copy(change = diff?.changeAt(index), backReference = backReference)
            if (identity != null && !backReference) {
                shown += identity
                walk(identity, snapshot.name, depth = 1)
            }
        }
        diff?.removed?.forEach { rows += it.copy(change = Change.REMOVED) }
    }
    return rows
}

private fun fieldPath(path: String, name: String): String = when {
    name.startsWith("[") -> "$path$name"
    name.all(Char::isDigit) -> "$path[$name]" // array/list elements come named "0", "1", …
    else -> "$path.$name"
}

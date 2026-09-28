package org.vidbg.graph

import org.vidbg.snapshot.Change

/**
 * One read of named entries (an object's fields, a scope's roots) against the previous read of
 * the same object or scope. [changes] parallels the current entries, null where unchanged.
 */
internal class Diff<E>(private val changes: Array<Change?>?, val removed: List<E>) {
    fun changeAt(index: Int): Change? = changes?.get(index)
}

/**
 * Null when there's nothing to mark — the common case, so an unchanged read costs no memory — and
 * when [previous] is null: a first read has nothing to compare with. While both reads list the
 * same keys in the same order (an object's fields, an array that kept its length) entries are
 * compared by position, without building a lookup table.
 */
internal fun <E> diff(current: List<E>, previous: List<E>?, key: (E) -> Any, differs: (before: E, now: E) -> Boolean): Diff<E>? {
    if (previous == null) return null
    var changes: Array<Change?>? = null
    fun mark(index: Int, change: Change) {
        (changes ?: arrayOfNulls<Change>(current.size).also { changes = it })[index] = change
    }

    if (current.size == previous.size && current.indices.all { key(current[it]) == key(previous[it]) }) {
        for (i in current.indices) if (differs(previous[i], current[i])) mark(i, Change.CHANGED)
        return changes?.let { Diff(it, emptyList()) }
    }

    val before = previous.associateBy(key)
    val present = HashSet<Any>(current.size)
    current.forEachIndexed { i, entry ->
        val entryKey = key(entry)
        present += entryKey
        val old = before[entryKey]
        if (old == null) mark(i, Change.ADDED) else if (differs(old, entry)) mark(i, Change.CHANGED)
    }
    val removed = previous.filter { key(it) !in present }
    return if (changes == null && removed.isEmpty()) null else Diff(changes, removed)
}

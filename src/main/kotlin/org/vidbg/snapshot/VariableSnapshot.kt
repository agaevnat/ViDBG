package org.vidbg.snapshot

import org.vidbg.enrich.ObjectIdentity

/** One displayed row. */
data class VariableSnapshot(
    val name: String,
    val type: String?,
    val value: String,
    val hasChildren: Boolean,
    /** Null for the container's own locals; the group name (e.g. "Static") when pulled from an XValueGroup. */
    val scope: String?,
    val identity: ObjectIdentity?,
    /** Nesting level in the object graph: 0 for a root (local/global), n for a field n hops away. */
    val depth: Int = 0,
    /** How this row differs from the same object's previous read; null when unchanged or unknown. */
    val change: Change? = null,
    /** The object was already shown above — this row only points at it instead of repeating it. */
    val backReference: Boolean = false,
)

enum class Change { ADDED, CHANGED }

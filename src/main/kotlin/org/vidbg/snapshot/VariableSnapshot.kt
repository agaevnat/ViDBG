package org.vidbg.snapshot

import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueKind

/** One displayed row. */
data class VariableSnapshot(
    val name: String,
    val type: String?,
    val value: String,
    /** Null for the container's own locals; the group name (e.g. "Static") when pulled from an XValueGroup. */
    val scope: String?,
    val identity: ObjectIdentity?,
    /** Nesting level in the object graph: 0 for a root (local/global), n for a field n hops away. */
    val depth: Int = 0,
    /** How this row differs from the previous read of its object or scope; null when unchanged or unknown. */
    val change: Change? = null,
    /** The object was already shown above — this row only points at it instead of repeating it. */
    val backReference: Boolean = false,
    val kind: ValueKind = ValueKind.OTHER,
    /** Where the value itself lives (native: `&x`), for display; roots only, null where unknown or no such concept. */
    val address: String? = null,
    /** Roots only: a class's static field or a global, which tints the card. */
    val storage: Storage = Storage.LOCAL,
    /** Roots only: the variable's own memory (see [org.vidbg.enrich.Located.self]) — what a pointer to it points at. */
    val self: ObjectIdentity? = null,
    /** Its object is read only once its card is expanded ([org.vidbg.enrich.ValueEnricher.isDeferred]). */
    val deferred: Boolean = false,
)

/** [REMOVED] rows carry the last value seen before the variable, field or element disappeared. */
enum class Change { ADDED, CHANGED, REMOVED }

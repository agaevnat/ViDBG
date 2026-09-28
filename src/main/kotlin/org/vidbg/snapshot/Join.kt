package org.vidbg.snapshot

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * Joins [size] async results that may arrive on any thread, in any order — debugger callbacks
 * give no threading guarantee. Each slot counts once: a repeated callback for the same slot
 * (a presentation updated after an async renderer finishes) just overwrites it. [onComplete]
 * runs exactly once, on whichever thread fills the last slot, with results in slot order.
 */
internal class Join<T>(size: Int, private val onComplete: (List<T>) -> Unit) {
    private val slots = arrayOfNulls<Any>(size)
    private val filled = AtomicIntegerArray(size)
    private val remaining = AtomicInteger(size)

    init {
        if (size == 0) onComplete(emptyList())
    }

    fun put(slot: Int, value: T) {
        slots[slot] = value
        if (filled.compareAndSet(slot, 0, 1) && remaining.decrementAndGet() == 0) {
            @Suppress("UNCHECKED_CAST")
            onComplete(slots.map { it as T })
        }
    }
}

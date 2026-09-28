package org.vidbg.scene

import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.ThreadLocks

/**
 * One suspended thread's execution line: its top frame + whatever locals/globals are visible from there.
 * [key] is equal across pauses for the same thread in the same function (see
 * [org.vidbg.enrich.ValueEnricher.sceneKeyOf]); null when the debugger can't tell.
 */
data class Scene(
    val threadName: String,
    val isCurrent: Boolean,
    val topFrame: XStackFrame,
    /** The frame as the IDE's frames list shows it (`mainTask:31, Main`). */
    val frameTitle: String,
    val key: Any?,
    val locks: ThreadLocks = ThreadLocks.NONE,
    /**
     * The deadlock this thread is part of, as thread names starting with its own: each is blocked
     * on a lock the next one holds, and the last on one the first holds. Empty when there's none.
     */
    val deadlock: List<String> = emptyList(),
)

package org.vidbg.scene

import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.FormattedEntry

/**
 * One suspended thread's execution line: its top frame + whatever locals/globals are visible from there.
 * [key] is equal across pauses for the same thread in the same function (see
 * [org.vidbg.enrich.ValueEnricher.sceneKeyOf]); null when the debugger can't tell.
 */
data class Scene(
    val threadName: String,
    val isCurrent: Boolean,
    val topFrame: XStackFrame,
    val key: Any?,
    val locks: List<FormattedEntry> = emptyList(),
    val referrers: List<FormattedEntry> = emptyList(),
)

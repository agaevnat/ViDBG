package org.vidbg.enrich

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue

data class ObjectIdentity(val id: Long, val typeName: String)

/** A value read straight from the debugger backend (JDI) with no XValue behind it to lazily resolve — already formatted. */
data class FormattedEntry(val name: String, val type: String?, val value: String, val identity: ObjectIdentity?)

/**
 * One implementation per debugger backend (JVM/JDI today). The platform's own XValue/XStackFrame
 * layer already covers every language for free; this seam only exists for details a specific
 * debugger exposes beyond that (e.g. real object identity for a reference graph, or resolving
 * "globals" — a concept the generic XDebugger API has no notion of at all).
 *
 * Dispatches on [XDebugProcess], not [com.intellij.xdebugger.XDebugSession] — during
 * XDebuggerManagerListener#processStarted the session's back-reference to its process isn't
 * settled yet, so `session.debugProcess` can NPE there. The process instance is always safe.
 */
interface ValueEnricher {
    fun isApplicable(process: XDebugProcess): Boolean
    fun identityOf(value: XValue): ObjectIdentity?

    /** Declared type when the platform's own presentation omits it (e.g. primitives, String). */
    fun typeOf(value: XValue): String? = null

    /** Static/global values declared in the frame's source file, not just used by it. Optional. */
    fun globalsOf(project: Project, frame: XStackFrame, onDone: (List<Pair<String, XValue>>) -> Unit) {
        onDone(emptyList())
    }

    /**
     * Bypass for [XExecutionStack.getTopFrame]/getTopFrameAsync when the platform's own
     * accessor never resolves (confirmed for the JVM debugger — see [org.vidbg.scene.collectScenes]).
     * Null means "can't resolve this stack" — its scene is simply dropped, not shown broken.
     */
    fun resolveTopFrame(process: XDebugProcess, stack: XExecutionStack): XStackFrame? = null

    /** False to exclude a thread's scene entirely (e.g. runtime housekeeping threads with no interesting state). */
    fun isRelevantThread(displayName: String): Boolean = true

    /** Monitors this thread owns or is blocked waiting on. Optional — most debuggers won't have this concept. */
    fun locksOf(process: XDebugProcess, stack: XExecutionStack): List<FormattedEntry> = emptyList()

    /**
     * Objects holding a live reference to the scene's `this` — the reverse of expanding its own
     * fields. Optional — most debuggers won't have this concept either.
     *
     * Cost: on the JVM this is a full walk of the reachable heap (JVMTI FollowReferences). [max]
     * only cuts the walk short once that many referrers are found; a typical object has fewer,
     * so in practice every call walks the whole heap. Callers must limit how often it runs.
     */
    fun referrersOf(process: XDebugProcess, stack: XExecutionStack, max: Int): List<FormattedEntry> = emptyList()

    companion object {
        val EP_NAME: ExtensionPointName<ValueEnricher> =
            ExtensionPointName.create("org.vidbg.valueEnricher")

        fun forProcess(process: XDebugProcess): ValueEnricher? =
            EP_NAME.extensionList.firstOrNull { it.isApplicable(process) }
    }
}

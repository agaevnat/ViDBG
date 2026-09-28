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
 * A global/static declared in a frame's source file. [expression] evaluates it from that frame;
 * [key] identifies it for the whole debug session. [isConstant]: its displayed value can never
 * change during the session (JVM: a static final primitive; C++ would be a const scalar, barring
 * const_cast), so the first value read may be reused instead of evaluating it on every pause.
 */
data class GlobalDeclaration(val expression: String, val displayName: String, val key: String, val isConstant: Boolean)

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

    /**
     * Statics/globals declared in the frame's source file, not just used by it. Only finding them
     * is language-specific; the caller evaluates them through the frame's own evaluator. Optional.
     */
    fun globalDeclarationsOf(project: Project, frame: XStackFrame): List<GlobalDeclaration> = emptyList()

    /**
     * Bypass for [XExecutionStack.getTopFrame]/getTopFrameAsync when the platform's own
     * accessor never resolves (confirmed for the JVM debugger — see [org.vidbg.scene.collectScenes]).
     * Null means "can't resolve this stack" — its scene is simply dropped, not shown broken.
     */
    fun resolveTopFrame(process: XDebugProcess, stack: XExecutionStack): XStackFrame? = null

    /** False to exclude a thread's scene entirely (e.g. runtime housekeeping threads with no interesting state). */
    fun isRelevantThread(stack: XExecutionStack): Boolean = true

    /** Monitors this thread owns or is blocked waiting on. Optional — most debuggers won't have this concept. */
    fun locksOf(process: XDebugProcess, stack: XExecutionStack): List<FormattedEntry> = emptyList()

    /**
     * Objects holding a live reference to [frame]'s `this` — the reverse of expanding its own
     * fields. Works for any frame, not just a thread's top one. Optional — most debuggers won't
     * have this concept either.
     *
     * Cost: on the JVM this is a full walk of the reachable heap (JVMTI FollowReferences). [max]
     * only cuts the walk short once that many referrers are found; a typical object has fewer,
     * so in practice every call walks the whole heap. Callers must limit how often it runs.
     */
    fun referrersOf(frame: XStackFrame, max: Int): List<FormattedEntry> = emptyList()

    companion object {
        val EP_NAME: ExtensionPointName<ValueEnricher> =
            ExtensionPointName.create("org.vidbg.valueEnricher")

        fun forProcess(process: XDebugProcess): ValueEnricher? =
            EP_NAME.extensionList.firstOrNull { it.isApplicable(process) }
    }
}

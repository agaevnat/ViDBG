package org.vidbg.enrich

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue

/**
 * Identity of an object in the debugged program — the dedup and diff key of the object graph.
 * For C/C++ this would be (address, type): a struct and its first member share an address.
 *
 * [anchor] keeps [id] stable while this identity is held. On the JVM it's the JDI mirror: JDI
 * only disposes an object id once its mirror is garbage collected on the debugger side, so
 * holding the mirror gives the same object the same id across pauses. Not part of equality.
 * [label] is how the id is shown: the JVM's object id, or a native address in hex. [name] and
 * [storage]: an object that is a global or static variable's own memory (native: found by its
 * address) — named and tinted like that variable, whichever pointer leads to it.
 */
class ObjectIdentity(
    val id: Long,
    val typeName: String,
    @Suppress("unused") private val anchor: Any? = null,
    val label: String = "#$id",
    val name: String? = null,
    val storage: Storage = Storage.LOCAL,
) {
    override fun equals(other: Any?): Boolean = other is ObjectIdentity && other.id == id && other.typeName == typeName
    override fun hashCode(): Int = 31 * id.hashCode() + typeName.hashCode()
    override fun toString(): String = label
}

/** What a value is — for how it's drawn, not its exact type. A reference has the kind of the object it references. */
enum class ValueKind { NUMBER, BOOLEAN, TEXT, NULL, OBJECT, ARRAY, OTHER }

/** Where a root variable lives: a function's own, a class's static field, or a global — the last two tint its card. */
enum class Storage { LOCAL, STATIC, GLOBAL }

/**
 * What [ValueEnricher.locate] finds out about one value. [address], [storage] and [self]: roots only.
 * [self]: the variable's own memory as an identity (native: its address and type) — what a pointer
 * to the variable itself has as its target; the same as [identity] for a struct held by value.
 */
class Located(
    val identity: ObjectIdentity?,
    val address: String? = null,
    val storage: Storage = Storage.LOCAL,
    val self: ObjectIdentity? = null,
)

/** A value read straight from the debugger backend (JDI) with no XValue behind it to lazily resolve — already formatted. */
data class FormattedEntry(
    val name: String,
    val type: String?,
    val value: String,
    val identity: ObjectIdentity?,
    val kind: ValueKind = ValueKind.OTHER,
)

/**
 * A thread's locks. [blockedOn]: a lock it's trying to acquire, held by another thread — the
 * edge deadlock detection follows. [waitingOn]: a lock it released to wait for a signal on
 * (JVM: inside Object.wait()); no one blocks it from taking the lock, so it's no such edge.
 */
data class ThreadLocks(val owned: List<FormattedEntry>, val blockedOn: FormattedEntry?, val waitingOn: FormattedEntry?) {
    companion object {
        val NONE = ThreadLocks(emptyList(), null, null)
    }
}

/**
 * A global/static declared in a frame's source file. [expression] evaluates it from that frame;
 * [key] identifies it for the whole debug session. [isConstant]: its displayed value can never
 * change during the session (JVM: a static final primitive; C++ would be a const scalar, barring
 * const_cast), so the first value read may be reused instead of evaluating it on every pause.
 * [storage]: a class's static field, or a true global.
 */
data class GlobalDeclaration(
    val expression: String,
    val displayName: String,
    val key: String,
    val isConstant: Boolean,
    val storage: Storage = Storage.GLOBAL,
)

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

    /**
     * [identityOf] for a whole batch (one container's children), [onDone] once, in order, on any
     * thread. [parent]: the value whose children these are; null for a frame's locals or globals.
     * For [roots], also each value's own location as shown (native: `&x`; none on the JVM) and its
     * [Storage] — what only a root card shows. The default asks each value; a debugger where
     * finding these costs a round trip (native: evaluating `&x`) overrides this to make the whole
     * batch one trip. [frame]: the frame the values were read in — where to evaluate anything about
     * them (PHP: their object ids); null when unknown.
     */
    fun locate(values: List<XValue>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) =
        onDone(values.map { Located(identityOf(it), storage = if (roots) storageOf(it) else Storage.LOCAL) })

    /** A root's [Storage], when cheap to tell from the value alone (the default [locate] asks it). */
    fun storageOf(value: XValue): Storage = Storage.LOCAL

    /**
     * Children [parent] has but its listing left out — the JVM's null array elements, which IDEA's
     * "Hide null elements in arrays and collections" (on by default) drops — to be merged in by
     * name, so a value is drawn as it is in memory, not as the IDE filtered it. [shown]: the names
     * listed; [complete]: the listing reached its end rather than stopping at the debugger's child
     * limit (past which nothing is known). [onDone] once, on any thread. Default: none.
     */
    fun hiddenChildren(parent: XValue, shown: List<String>, complete: Boolean, onDone: (List<FormattedEntry>) -> Unit) =
        onDone(emptyList())

    /** Declared type when the platform's own presentation omits it (e.g. primitives, String). */
    fun typeOf(value: XValue): String? = null

    /**
     * The type a value is shown with, given its presentation's own [shown] — which a debugger may
     * have dressed up (GoLand's `Node | 0xc000010000`: the address is the card's corner, not its
     * type). Default: [shown], else [typeOf].
     */
    fun displayType(value: XValue, shown: String?): String? = shown ?: typeOf(value)

    /** From the debugger's own type information, never guessed from display text. */
    fun kindOf(value: XValue): ValueKind = ValueKind.OTHER

    /**
     * True for values whose children are implementation noise rather than structure — the graph
     * shows them as a leaf even though the debugger could expand them (JVM: a String's byte[]).
     */
    fun isOpaque(value: XValue): Boolean = false

    /**
     * True for values read only when their card is expanded, one level at a time — as the IDE's own
     * Variables view reads every value: where reading one runs code in the program that may harm it
     * (.NET reflection's objects: their property getters can bring the runtime down). Shown as a
     * card all the same, its fields still unread. Asked once the value's presentation is computed.
     */
    fun isDeferred(value: XValue): Boolean = false

    /**
     * True for a frame child that isn't a variable but an expression the debugger evaluated on
     * its own because the current line uses it (JVM: `ring.value` in `ring.value++`). Listed with
     * the locals yet not one of them, so it's shown apart and after them.
     */
    fun isLineExpression(value: XValue): Boolean = false

    /**
     * Statics/globals declared in the frame's source file, not just used by it. Only finding them
     * is language-specific; the caller evaluates them through the frame's own evaluator. Optional.
     *
     * Must leave out whatever evaluating would make the program run code of its own — on the JVM,
     * a class not loaded yet: the evaluator would load it, and loading runs its static initializer.
     * Called on the debugger's thread ([onDebuggerThread]).
     */
    fun globalDeclarationsOf(project: Project, frame: XStackFrame): List<GlobalDeclaration> = emptyList()

    /**
     * The frame [depth] calls down [stack] (0: the top) — a bypass for [XExecutionStack.getTopFrame]
     * and the like, whose platform implementation never resolves for the JVM debugger (see
     * [org.vidbg.scene.collectScenes]). Null means "can't resolve it": a top frame's scene is then
     * simply dropped, not shown broken. Called on the debugger's thread ([onDebuggerThread]).
     */
    fun resolveFrame(process: XDebugProcess, stack: XExecutionStack, depth: Int): XStackFrame? = null

    /**
     * How the top [max] frames of [stack] are named (like [frameTitleOf]), top first — the call
     * stack to pick a frame from. Must be cheap: it's read for every thread on every pause. Empty:
     * only the top frame is offered. Called on the debugger's thread.
     */
    fun frameTitlesOf(stack: XExecutionStack, max: Int): List<String> = emptyList()

    /**
     * Runs [action] where frames, values and threads of [process] may be touched. Most debuggers
     * don't care (the default runs it right away); the JVM's confines them to its own thread. If
     * the process resumes first, [action] may never run at all.
     */
    fun onDebuggerThread(process: XDebugProcess, action: () -> Unit) = action()

    /**
     * A key equal across pauses for the same thread in the same function — what makes a scene's
     * locals comparable with their previous read. Null (the default) means no stable key: that
     * scene's locals are shown without change markers rather than diffed against the wrong ones.
     */
    fun sceneKeyOf(stack: XExecutionStack, frame: XStackFrame): Any? = null

    /** False to exclude a thread's scene entirely (e.g. runtime housekeeping threads with no interesting state). */
    fun isRelevantThread(stack: XExecutionStack): Boolean = true

    /**
     * [isRelevantThread] for a thread listed through the platform's own [frames], once they're
     * known — for debuggers whose threads can't be told apart by name (native: the OS's worker
     * threads, with no frame of the program's own code). The current thread is always kept.
     */
    fun isRelevantStack(stack: XExecutionStack, frames: List<XStackFrame>): Boolean = true

    /**
     * The frame as the IDE's frames list names it (`mainTask:31, Main`), when the frame's own
     * presentation can't give it. Null: use [XStackFrame.customizePresentation].
     */
    fun frameTitleOf(frame: XStackFrame): String? = null

    /** The thread's own name, without the state and ids a stack's display name adds. */
    fun threadNameOf(stack: XExecutionStack): String? = null

    /** Monitors this thread owns, is blocked on or waits on. Optional — most debuggers won't have this concept. */
    fun locksOf(process: XDebugProcess, stack: XExecutionStack): ThreadLocks = ThreadLocks.NONE

    /**
     * The thread is blocked acquiring a lock — the only kind of thread a deadlock is made of. Asked
     * of every thread on every pause, so it must be cheap: only these have their [locksOf] read up
     * front, to find deadlocks; any other thread's are read when it's shown.
     */
    fun isBlockedOnLock(stack: XExecutionStack): Boolean = false

    /**
     * Objects anywhere in the heap holding a live reference to [frame]'s `this` — the reverse of
     * expanding its own fields. [onDone] gets null when that can't be answered (no `this` in the
     * frame, or the debugger has no such concept — the default), and may be called on any thread.
     *
     * Cost: on the JVM this is a full walk of the reachable heap (JVMTI FollowReferences). [max]
     * only cuts the walk short once that many referrers are found; a typical object has fewer,
     * so in practice every call walks the whole heap. Callers must limit how often it runs.
     */
    fun referrersOf(process: XDebugProcess, frame: XStackFrame, max: Int, onDone: (List<FormattedEntry>?) -> Unit) = onDone(null)

    companion object {
        val EP_NAME: ExtensionPointName<ValueEnricher> =
            ExtensionPointName.create("org.vidbg.valueEnricher")

        fun forProcess(process: XDebugProcess): ValueEnricher? =
            EP_NAME.extensionList.firstOrNull { it.isApplicable(process) }
    }
}

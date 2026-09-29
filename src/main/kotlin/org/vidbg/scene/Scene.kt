package org.vidbg.scene

import com.intellij.ui.SimpleColoredText
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import org.vidbg.enrich.ThreadLocks
import org.vidbg.enrich.ValueEnricher

/**
 * One suspended thread: its call stack, and whatever locals/globals are visible from the frame
 * shown — [top] unless another of [frames] is picked. [frames] names every frame, top first; only
 * the top one is resolved up front, any other when it's picked.
 */
data class Scene(
    val threadName: String,
    val isCurrent: Boolean,
    val stack: XExecutionStack,
    val top: SceneFrame,
    val frames: List<String>,
    /**
     * Read up front only for a thread blocked on a lock ([ValueEnricher.isBlockedOnLock]) — all a
     * deadlock is made of; null for any other, whose locks are read when it's shown.
     */
    val locks: ThreadLocks? = null,
    /**
     * The deadlock this thread is part of, as thread names starting with its own: each is blocked
     * on a lock the next one holds, and the last on one the first holds. Empty when there's none.
     */
    val deadlock: List<String> = emptyList(),
    /**
     * Every frame of [frames], already resolved — when they came from the platform's own
     * [XExecutionStack.computeStackFrames] rather than a [ValueEnricher]; empty otherwise.
     */
    val platformFrames: List<XStackFrame> = emptyList(),
)

/**
 * One frame of a scene's stack, ready to read. [title]: as the IDE's frames list names it
 * (`mainTask:31, Main`). [key]: equal across pauses for the same thread in the same function (see
 * [ValueEnricher.sceneKeyOf]) — what its change markers and its canvas layout are kept under;
 * null when the debugger can't tell.
 */
class SceneFrame(val frame: XStackFrame, val title: String, val key: Any?)

/**
 * [SceneFrame.key] of a frame from the platform's own list: the adapter's, else the frame's equality
 * object — what the platform keeps a frame's variables tree by between steps, but that may not name
 * the function (CLion's is thread + depth: `main` and a call it steps into would share one key).
 */
fun ValueEnricher?.platformKeyOf(stack: XExecutionStack, frame: XStackFrame): Any? =
    this?.sceneKeyOf(stack, frame) ?: frame.equalityObject

/** Frame [depth] of [stack], or null if it can't be resolved. On the debugger's thread ([ValueEnricher.onDebuggerThread]). */
fun ValueEnricher.sceneFrame(process: XDebugProcess, stack: XExecutionStack, depth: Int): SceneFrame? =
    resolveFrame(process, stack, depth)?.let { frame ->
        // Else the platform's own frame label, rendered from what the frame already holds.
        val title = frameTitleOf(frame) ?: SimpleColoredText().also(frame::customizePresentation).texts.joinToString("")
        SceneFrame(frame, title, sceneKeyOf(stack, frame))
    }

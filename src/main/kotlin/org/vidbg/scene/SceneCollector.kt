package org.vidbg.scene

import com.intellij.ui.SimpleColoredText
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.Join
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One scene per suspended thread — the platform already tracks the list, we just filter it.
 *
 * A thread's frames come one of two ways. A debugger with its own [ValueEnricher] may resolve
 * them itself ([ValueEnricher.resolveFrame]) — the JVM's does, going straight to JDI, because
 * there the platform's [XExecutionStack.getTopFrame]/getTopFrameAsync never resolve on our path
 * (they rely on a frame cache only the platform's own tree UI fills). Every other debugger — or
 * one whose enricher can't — gets the platform's own [XExecutionStack.computeStackFrames], the
 * very call the IDE's Frames view is built on: that's what makes the plugin work for any language.
 *
 * [XSuspendContext.XExecutionStackContainer.addExecutionStack] can be called several times with
 * partial batches before the final one (`last = true`) — each call's list is only that batch,
 * not the cumulative set, so stacks are accumulated across calls.
 */
fun XDebugSession.collectScenes(process: XDebugProcess, enricher: ValueEnricher?, onDone: (List<Scene>) -> Unit) {
    val suspendContext = suspendContext
    if (suspendContext == null) {
        onDone(emptyList())
        return
    }
    val active = suspendContext.activeExecutionStack
    val allStacks = mutableListOf<XExecutionStack>()
    val finished = AtomicBoolean()
    fun finish() {
        if (finished.compareAndSet(false, true)) resolveScenes(process, allStacks.toList(), active, enricher, onDone)
    }

    suspendContext.computeExecutionStacks(object : XSuspendContext.XExecutionStackContainer {
        override fun addExecutionStack(stacks: MutableList<out XExecutionStack>, last: Boolean) {
            allStacks += stacks.filter { enricher?.isRelevantThread(it) ?: true }
            if (last) finish()
        }

        override fun errorOccurred(errorMessage: String) = finish()
    })
}

/** Frames offered per thread, top first. */
private const val MAX_FRAMES = 500

/** How long a debugger may take to list a thread's frames before that thread is left out. */
private const val FRAMES_TIMEOUT_SECONDS = 5L

private fun resolveScenes(
    process: XDebugProcess,
    stacks: List<XExecutionStack>,
    active: XExecutionStack?,
    enricher: ValueEnricher?,
    onDone: (List<Scene>) -> Unit,
) {
    // One slot per thread, in the platform's order: resolved right here, or when its frames arrive.
    val join = Join<Scene?>(stacks.size) { resolved -> onDone(withDeadlocks(resolved.filterNotNull(), enricher)) }
    stacks.forEachIndexed { index, stack ->
        val top = enricher?.sceneFrame(process, stack, depth = 0)
        if (top != null) {
            // Capped: a runaway recursion is thousands of frames, on every pause, in one combo box.
            val frames = enricher.frameTitlesOf(stack, MAX_FRAMES).ifEmpty { listOf(top.title) }
            // Only a blocked thread can be in a deadlock: any other's locks aren't worth their round trip.
            val locks = if (enricher.isBlockedOnLock(stack)) enricher.locksOf(process, stack) else null
            join.put(index, Scene(stack.displayName, stack === active, stack, top, frames, locks = locks))
        } else {
            stack.platformFrames(MAX_FRAMES) { frames ->
                val keep = frames.isNotEmpty() && (stack === active || enricher?.isRelevantStack(stack, frames) != false)
                join.put(index, if (keep) platformScene(stack, stack === active, frames, enricher) else null)
            }
        }
    }
}

/**
 * A scene from the platform's own frames — all of them already resolved, so picking any is free.
 * [SceneFrame.key]: see [platformKeyOf]; null when neither the adapter nor the debugger gives one.
 */
private fun platformScene(stack: XExecutionStack, isCurrent: Boolean, frames: List<XStackFrame>, enricher: ValueEnricher?): Scene {
    val titles = frames.map { frame -> SimpleColoredText().also(frame::customizePresentation).texts.joinToString("") }
    val top = SceneFrame(frames[0], titles[0], enricher.platformKeyOf(stack, frames[0]))
    return Scene(stack.displayName, isCurrent, stack, top, titles, platformFrames = frames)
}

/**
 * The platform's frames of this stack, top first, up to [max] — batched like the stacks
 * themselves. Ends at the last batch, an error, or the timeout: a debugger that never answers
 * costs its one thread, not the whole list of scenes.
 */
private fun XExecutionStack.platformFrames(max: Int, onDone: (List<XStackFrame>) -> Unit) {
    val frames = ArrayList<XStackFrame>()
    val finished = AtomicBoolean()
    fun finish() {
        if (finished.compareAndSet(false, true)) onDone(synchronized(frames) { frames.take(max) })
    }
    AppExecutorUtil.getAppScheduledExecutorService().schedule(::finish, FRAMES_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    computeStackFrames(0, object : XExecutionStack.XStackFrameContainer {
        override fun addStackFrames(stackFrames: MutableList<out XStackFrame>, last: Boolean) {
            if (finished.get()) return
            val enough = synchronized(frames) {
                frames += stackFrames
                frames.size >= max
            }
            if (last || enough) finish()
        }

        override fun errorOccurred(errorMessage: String) = finish()

        // Past the end (or the timeout), further batches are of no use: the debugger may stop sending them.
        override fun isObsolete(): Boolean = finished.get()
    })
}

private fun withDeadlocks(scenes: List<Scene>, enricher: ValueEnricher?): List<Scene> {
    val deadlocks = findDeadlocks(scenes)
    if (deadlocks.isEmpty()) return scenes
    val names = HashMap<Int, String>()
    fun nameOf(index: Int) = names.getOrPut(index) { scenes[index].stack.let { enricher?.threadNameOf(it) ?: it.displayName } }
    return scenes.mapIndexed { index, scene ->
        deadlocks[index]?.let { cycle -> scene.copy(deadlock = cycle.map(::nameOf)) } ?: scene
    }
}

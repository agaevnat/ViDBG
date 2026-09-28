package org.vidbg.scene

import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XSuspendContext
import org.vidbg.enrich.ValueEnricher

/**
 * One scene per suspended thread — the platform already tracks the list, we just filter it.
 *
 * [XExecutionStack.getTopFrame]/[getTopFrameAsync] never resolve for the JVM debugger in this
 * platform build, not even for the thread that's actually stopped at the breakpoint: both rely
 * on an internal frame cache only the platform's own tree UI populates (via a private
 * `initTopFrame()` nobody calls on our path), so their futures wait for something that never
 * happens. [ValueEnricher.resolveFrame] bypasses that entirely — the JVM implementation goes
 * straight to JDI (`ThreadReferenceProxyImpl.frame(0)`), which is what a topFrame accessor
 * should have done in the first place.
 *
 * [XSuspendContext.XExecutionStackContainer.addExecutionStack] can be called several times with
 * partial batches before the final one (`last = true`) — each call's list is only that batch,
 * not the cumulative set, so stacks are accumulated across calls.
 */
fun XDebugSession.collectScenes(process: XDebugProcess, enricher: ValueEnricher?, onDone: (List<Scene>) -> Unit) {
    val suspendContext = suspendContext
    if (suspendContext == null || enricher == null) {
        onDone(emptyList())
        return
    }
    val active = suspendContext.activeExecutionStack
    val allStacks = mutableListOf<XExecutionStack>()

    suspendContext.computeExecutionStacks(object : XSuspendContext.XExecutionStackContainer {
        override fun addExecutionStack(stacks: MutableList<out XExecutionStack>, last: Boolean) {
            allStacks += stacks.filter { enricher.isRelevantThread(it) }
            if (last) onDone(resolveScenes(process, allStacks, active, enricher))
        }

        override fun errorOccurred(errorMessage: String) = onDone(resolveScenes(process, allStacks, active, enricher))
    })
}

/** Frames offered per thread, top first. */
private const val MAX_FRAMES = 500

private fun resolveScenes(
    process: XDebugProcess,
    stacks: List<XExecutionStack>,
    active: XExecutionStack?,
    enricher: ValueEnricher,
): List<Scene> {
    val scenes = stacks.mapNotNull { stack ->
        enricher.sceneFrame(process, stack, depth = 0)?.let { top ->
            // Capped: a runaway recursion is thousands of frames, on every pause, in one combo box.
            val frames = enricher.frameTitlesOf(stack, MAX_FRAMES).ifEmpty { listOf(top.title) }
            // Every other thread's locks cost a round trip each: read only once it's shown.
            val locks = if (enricher.isBlockedOnLock(stack)) enricher.locksOf(process, stack) else null
            Scene(stack.displayName, stack === active, stack, top, frames, locks)
        }
    }
    val deadlocks = findDeadlocks(scenes)
    if (deadlocks.isEmpty()) return scenes
    val names = HashMap<Int, String>()
    fun nameOf(index: Int) = names.getOrPut(index) { scenes[index].stack.let { enricher.threadNameOf(it) ?: it.displayName } }
    return scenes.mapIndexed { index, scene ->
        deadlocks[index]?.let { cycle -> scene.copy(deadlock = cycle.map(::nameOf)) } ?: scene
    }
}

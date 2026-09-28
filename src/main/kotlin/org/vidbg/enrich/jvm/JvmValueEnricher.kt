package org.vidbg.enrich.jvm

import com.intellij.debugger.engine.JavaDebugProcess
import com.intellij.debugger.engine.JavaExecutionStack
import com.intellij.debugger.engine.JavaStackFrame
import com.intellij.debugger.engine.JavaValue
import com.intellij.debugger.ui.impl.watch.StackFrameDescriptorImpl
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiModifier
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.ObjectReference
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueEnricher

/** JVM housekeeping threads with no interpretable Java frame of interest — never worth a scene. */
private val JVM_HOUSEKEEPING_THREADS = setOf(
    "Attach Listener", "Common-Cleaner", "Finalizer", "Reference Handler",
    "Signal Dispatcher", "Notification Thread",
    "IntelliJ Debugger Helper Thread", "IntelliJ Debugger Overhead Detector Coarse Timer",
)

class JvmValueEnricher : ValueEnricher {
    override fun isApplicable(process: XDebugProcess): Boolean =
        process is JavaDebugProcess

    override fun isRelevantThread(displayName: String): Boolean =
        displayName.substringBefore('@').trim('"') !in JVM_HOUSEKEEPING_THREADS

    override fun identityOf(value: XValue): ObjectIdentity? {
        val jdiValue = (value as? JavaValue)?.descriptor?.value as? ObjectReference ?: return null
        return identityOf(jdiValue)
    }

    override fun typeOf(value: XValue): String? =
        (value as? JavaValue)?.descriptor?.type?.name()

    override fun resolveTopFrame(process: XDebugProcess, stack: XExecutionStack): XStackFrame? {
        val javaProcess = process as? JavaDebugProcess ?: return null
        val javaStack = stack as? JavaExecutionStack ?: return null
        val debugProcess = javaProcess.debuggerSession.process

        return try {
            val frameProxy = javaStack.threadProxy.frame(0) ?: return null
            val descriptor = StackFrameDescriptorImpl(frameProxy)
            // createStackFrames is only non-null for languages needing multiple logical frames
            // per physical one (e.g. Kotlin coroutines); for a plain Java frame it's null by
            // design, and the platform's own JavaExecutionStack falls back exactly like this.
            debugProcess.positionManager.createStackFrames(descriptor)?.firstOrNull()
                ?: JavaStackFrame(descriptor, false)
        } catch (e: Exception) {
            null
        }
    }

    override fun locksOf(process: XDebugProcess, stack: XExecutionStack): List<FormattedEntry> {
        val javaStack = stack as? JavaExecutionStack ?: return emptyList()
        val thread = javaStack.threadProxy.threadReference
        val vm = thread.virtualMachine()

        return try {
            val entries = mutableListOf<FormattedEntry>()
            if (vm.canGetOwnedMonitorInfo()) {
                val owned = thread.ownedMonitors()
                owned.forEachIndexed { index, monitor ->
                    val name = if (owned.size == 1) "owns" else "owns[$index]"
                    entries += FormattedEntry(name, monitor.referenceType().name(), monitor.toString(), identityOf(monitor))
                }
            }
            if (vm.canGetCurrentContendedMonitor()) {
                thread.currentContendedMonitor()?.let { monitor ->
                    entries += FormattedEntry("waitingOn", monitor.referenceType().name(), monitor.toString(), identityOf(monitor))
                }
            }
            entries
        } catch (e: IncompatibleThreadStateException) {
            emptyList()
        }
    }

    override fun referrersOf(process: XDebugProcess, stack: XExecutionStack, max: Int): List<FormattedEntry> {
        val javaStack = stack as? JavaExecutionStack ?: return emptyList()

        return try {
            // Re-derive the frame proxy rather than threading it through from resolveTopFrame —
            // keeps this capability self-contained like locksOf, at the cost of one extra (cheap)
            // JDI round trip.
            val frameProxy = javaStack.threadProxy.frame(0) ?: return emptyList()
            val self = frameProxy.thisObject() ?: return emptyList()
            val vm = self.virtualMachine()
            if (!vm.canGetInstanceInfo()) return emptyList()

            self.referringObjects(max.toLong()).mapIndexed { index, referrer ->
                FormattedEntry("referrerOfThis[$index]", referrer.referenceType().name(), referrer.toString(), identityOf(referrer))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun identityOf(ref: ObjectReference): ObjectIdentity =
        ObjectIdentity(ref.uniqueID(), ref.referenceType().name())

    override fun globalsOf(project: Project, frame: XStackFrame, onDone: (List<Pair<String, XValue>>) -> Unit) {
        val position = frame.sourcePosition
        val evaluator = frame.evaluator

        if (position == null || evaluator == null) {
            onDone(emptyList())
            return
        }

        // Every static field declared anywhere in this source file — not just the current
        // method's own class — evaluated the same way a user would type it in Evaluate Expression.
        // PSI access needs a read action; sessionPaused (our caller's caller) runs on the
        // debugger's own command thread, not the EDT, so nothing here can assume otherwise.
        val targets = ReadAction.computeBlocking<List<Pair<String, String>>, RuntimeException> {
            val psiFile = PsiManager.getInstance(project).findFile(position.file) as? PsiJavaFile
                ?: return@computeBlocking emptyList()
            // Java's implicit-class syntax (JEP 445/477) has no name the evaluator can resolve
            // as a type — "Main.counter" fails with "cannot find local variable 'Main'" — so a
            // field belonging to the frame's own (possibly-implicit) class is evaluated
            // unqualified, exactly as if typed at that point in the source. Only fields from
            // other classes declared in the file need the "ClassName." prefix.
            val currentClass = psiFile.findElementAt(position.offset)?.let {
                PsiTreeUtil.getParentOfType(it, PsiClass::class.java)
            }

            psiFile.classes.flatMap { it.andInnerClasses() }.flatMap { psiClass ->
                val isCurrent = psiClass == currentClass
                val qualifiedName = psiClass.qualifiedName
                if (!isCurrent && qualifiedName == null) return@flatMap emptyList()

                psiClass.fields
                    .filter { it.hasModifierProperty(PsiModifier.STATIC) }
                    .map { field ->
                        val expression = if (isCurrent) field.name else "$qualifiedName.${field.name}"
                        expression to "${psiClass.name}.${field.name}"
                    }
            }
        }

        if (targets.isEmpty()) {
            onDone(emptyList())
            return
        }

        val results = arrayOfNulls<Pair<String, XValue>>(targets.size)
        var remaining = targets.size

        targets.forEachIndexed { index, (expression, displayName) ->
            evaluator.evaluate(expression, object : XDebuggerEvaluator.XEvaluationCallback {
                override fun evaluated(value: XValue) {
                    results[index] = displayName to value
                    if (--remaining == 0) onDone(results.filterNotNull())
                }

                override fun errorOccurred(errorMessage: String) {
                    if (--remaining == 0) onDone(results.filterNotNull())
                }
            }, position)
        }
    }
}

private fun PsiClass.andInnerClasses(): List<PsiClass> = listOf(this) + innerClasses.flatMap { it.andInnerClasses() }

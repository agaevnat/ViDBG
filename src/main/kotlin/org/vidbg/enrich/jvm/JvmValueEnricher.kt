package org.vidbg.enrich.jvm

import com.intellij.debugger.engine.JavaDebugProcess
import com.intellij.debugger.engine.JavaExecutionStack
import com.intellij.debugger.engine.JavaStackFrame
import com.intellij.debugger.engine.JavaValue
import com.intellij.debugger.engine.evaluation.EvaluateException
import com.intellij.debugger.engine.DebuggerManagerThreadImpl
import com.intellij.debugger.impl.PrioritizedTask
import com.intellij.debugger.settings.NodeRendererSettings
import com.intellij.debugger.settings.ViewsGeneralSettings
import com.intellij.debugger.ui.impl.watch.FieldDescriptorImpl
import com.intellij.debugger.ui.impl.watch.StackFrameDescriptorImpl
import com.intellij.debugger.ui.impl.watch.WatchItemDescriptor
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.util.ClassUtil
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.sun.jdi.ArrayReference
import com.sun.jdi.ArrayType
import com.sun.jdi.BooleanType
import com.sun.jdi.CharType
import com.sun.jdi.ClassType
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.InternalException
import com.sun.jdi.InvalidStackFrameException
import com.sun.jdi.Location
import com.sun.jdi.ObjectCollectedException
import com.sun.jdi.ObjectReference
import com.sun.jdi.PrimitiveType
import com.sun.jdi.ThreadReference
import com.sun.jdi.VMDisconnectedException
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.GlobalDeclaration
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ThreadLocks
import org.vidbg.enrich.ValueEnricher
import org.vidbg.enrich.ValueKind

/** Values shown as a leaf: their fields (a String's byte[] and hash, a box's value) are noise. Enums too. */
private val OPAQUE_TYPES = setOf(
    "java.lang.String", "java.lang.Class",
    "java.lang.Boolean", "java.lang.Byte", "java.lang.Character", "java.lang.Short",
    "java.lang.Integer", "java.lang.Long", "java.lang.Float", "java.lang.Double",
)

private val BOXED_NUMBERS = setOf(
    "java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long", "java.lang.Float", "java.lang.Double",
)

/** JVM housekeeping threads with no interpretable Java frame of interest — never worth a scene. */
private val JVM_HOUSEKEEPING_THREADS = setOf(
    "Attach Listener", "Common-Cleaner", "Finalizer", "Reference Handler",
    "Signal Dispatcher", "Notification Thread",
    "IntelliJ Debugger Helper Thread", "IntelliJ Debugger Overhead Detector Coarse Timer",
)

class JvmValueEnricher : ValueEnricher {
    override fun isApplicable(process: XDebugProcess): Boolean =
        process is JavaDebugProcess

    // The real thread name (cached by the proxy after the first read), not a parse of the
    // platform's display string, whose format is its own business.
    override fun isRelevantThread(stack: XExecutionStack): Boolean = jdiOr(true) {
        val name = (stack as? JavaExecutionStack)?.threadProxy?.name() ?: return@jdiOr true
        name !in JVM_HOUSEKEEPING_THREADS
    }

    override fun identityOf(value: XValue): ObjectIdentity? = jdiOr(null) {
        val jdiValue = (value as? JavaValue)?.descriptor?.value as? ObjectReference ?: return@jdiOr null
        identityOf(jdiValue)
    }

    override fun typeOf(value: XValue): String? = jdiOr(null) {
        (value as? JavaValue)?.descriptor?.type?.name()
    }

    override fun kindOf(value: XValue): ValueKind = jdiOr(ValueKind.OTHER) {
        val descriptor = (value as? JavaValue)?.descriptor ?: return@jdiOr ValueKind.OTHER
        val jdiValue = descriptor.value ?: return@jdiOr ValueKind.NULL
        when (val type = jdiValue.type()) {
            is BooleanType -> ValueKind.BOOLEAN
            is CharType -> ValueKind.TEXT
            is PrimitiveType -> ValueKind.NUMBER
            is ArrayType -> ValueKind.ARRAY
            else -> when (type.name()) {
                "java.lang.String", "java.lang.Character" -> ValueKind.TEXT
                "java.lang.Boolean" -> ValueKind.BOOLEAN
                in BOXED_NUMBERS -> ValueKind.NUMBER
                else -> ValueKind.OBJECT
            }
        }
    }

    // A frame's "Static" group lists its class's static fields as field descriptors. No JDWP: the field is already known.
    override fun storageOf(value: XValue): Storage =
        if (((value as? JavaValue)?.descriptor as? FieldDescriptorImpl)?.field?.isStatic == true) Storage.STATIC else Storage.LOCAL

    // Real locals, `this` and arguments have their own descriptors; the platform's extra
    // "values used on this line" are created as watch items.
    override fun isLineExpression(value: XValue): Boolean =
        (value as? JavaValue)?.descriptor is WatchItemDescriptor

    override fun isOpaque(value: XValue): Boolean = jdiOr(false) {
        val type = (value as? JavaValue)?.descriptor?.type ?: return@jdiOr false
        type.name() in OPAQUE_TYPES || (type as? ClassType)?.isEnum == true
    }

    // frame(depth) loads the thread's whole stack into the proxy's cache on first use, so every
    // further frame — and frameTitlesOf — costs no JDWP round trip.
    override fun resolveFrame(process: XDebugProcess, stack: XExecutionStack, depth: Int): XStackFrame? = jdiOr(null) {
        val javaProcess = process as? JavaDebugProcess ?: return@jdiOr null
        val threadProxy = (stack as? JavaExecutionStack)?.threadProxy ?: return@jdiOr null
        if (depth >= threadProxy.frameCount()) return@jdiOr null
        val frameProxy = threadProxy.frame(depth) ?: return@jdiOr null
        val descriptor = StackFrameDescriptorImpl(frameProxy)
        // createStackFrames is only non-null for languages needing multiple logical frames per
        // physical one (e.g. Kotlin coroutines); for a plain Java frame it's null by design, and
        // the platform's own JavaExecutionStack falls back exactly like this.
        javaProcess.debuggerSession.process.positionManager.createStackFrames(descriptor)?.firstOrNull()
            ?: JavaStackFrame(descriptor, false)
    }

    // Thread by its JDWP id (never reused within a VM), function by its Method mirror — a type
    // member, stable for the whole session unlike object mirrors. A recursive call is the same
    // scene as its caller: its locals are diffed against the caller's, as a step into it shows them.
    override fun sceneKeyOf(stack: XExecutionStack, frame: XStackFrame): Any? = jdiOr(null) {
        val thread = (stack as? JavaExecutionStack)?.threadProxy?.threadReference ?: return@jdiOr null
        val method = (frame as? JavaStackFrame)?.stackFrameProxy?.location()?.method() ?: return@jdiOr null
        thread.uniqueID() to method
    }

    // A frame made by resolveFrame has a fresh descriptor whose label was never computed, so its
    // customizePresentation renders nothing; the frame's JDI location has everything the label would.
    override fun frameTitleOf(frame: XStackFrame): String? = jdiOr(null) {
        (frame as? JavaStackFrame)?.stackFrameProxy?.location()?.let(::titleOf)
    }

    // Locations come with the stack in the same JDWP reply, so naming frames is only formatting.
    override fun frameTitlesOf(stack: XExecutionStack, max: Int): List<String> = jdiOr(emptyList()) {
        val frames = (stack as? JavaExecutionStack)?.threadProxy?.frames() ?: return@jdiOr emptyList()
        frames.take(max).map { frame -> jdiOr("?") { titleOf(frame.location()) } }
    }

    // The proxy's status is JDI's, cached for the suspension — no round trip.
    override fun isBlockedOnLock(stack: XExecutionStack): Boolean =
        (stack as? JavaExecutionStack)?.threadProxy?.status() == ThreadReference.THREAD_STATUS_MONITOR

    /**
     * IDEA's array renderer skips null elements while "Hide null elements in arrays and
     * collections" is on — the default — keeping the others' indices: `0, 2, 3` of five. The gaps
     * are read back from the array itself: one JDWP call for the range the renderer covered (from
     * its start index to the last element listed, or to the end when the listing was complete),
     * and only when something is missing from it. Collections keep the filter: their elements
     * aren't an array to read.
     */
    override fun hiddenChildren(parent: XValue, shown: List<String>, complete: Boolean, onDone: (List<FormattedEntry>) -> Unit) {
        val javaValue = parent as? JavaValue
        val array = javaValue?.let { jdiOr(null) { it.descriptor.value as? ArrayReference } }
        if (array == null || !ViewsGeneralSettings.getInstance().HIDE_NULL_ARRAY_ELEMENTS) return onDone(emptyList())
        val listed = shown.mapNotNullTo(HashSet()) { it.toIntOrNull() }
        val start = NodeRendererSettings.getInstance().arrayRenderer.START_INDEX
        val read = Runnable {
            onDone(jdiOr(emptyList()) {
                val end = if (complete) array.length() else (listed.maxOrNull() ?: -1) + 1
                if (end - start <= listed.size) return@jdiOr emptyList()
                val type = (array.referenceType() as? ArrayType)?.componentTypeName()
                val values = array.getValues(start, end - start)
                (start until end).filter { it !in listed && values[it - start] == null }
                    .map { FormattedEntry(it.toString(), type, "null", identity = null, kind = ValueKind.NULL) }
            })
        }
        // Children arrive on the debugger's thread; anywhere else, JDI has to be reached through it.
        if (DebuggerManagerThreadImpl.isManagerThread()) read.run() else javaValue.evaluationContext.managerThread.schedule(PrioritizedTask.Priority.NORMAL, read)
    }

    override fun onDebuggerThread(process: XDebugProcess, action: () -> Unit) {
        val debugProcess = (process as? JavaDebugProcess)?.debuggerSession?.process ?: return action()
        debugProcess.managerThread.schedule(PrioritizedTask.Priority.NORMAL, action)
    }

    /** As the IDE's frames list names a frame: `mainTask:31, Main`. */
    private fun titleOf(location: Location): String =
        "${location.method().name()}:${location.lineNumber()}, ${location.declaringType().name().substringAfterLast('.')}"

    override fun threadNameOf(stack: XExecutionStack): String? = jdiOr(null) {
        (stack as? JavaExecutionStack)?.threadProxy?.name()
    }

    override fun locksOf(process: XDebugProcess, stack: XExecutionStack): ThreadLocks = jdiOr(ThreadLocks.NONE) {
        val thread = (stack as? JavaExecutionStack)?.threadProxy?.threadReference ?: return@jdiOr ThreadLocks.NONE
        val vm = thread.virtualMachine()
        val owned = if (vm.canGetOwnedMonitorInfo()) thread.ownedMonitors() else emptyList()
        // For a thread the debugger suspended, status() is what it was doing before — cached by
        // JDI for the suspension and already read by the IDE for its thread list, so free. It
        // also separates the two cases the contended-monitor call mixes: a monitor being entered
        // (synchronized) and one waited on inside Object.wait(). A running or sleeping thread has
        // neither, so that round trip is skipped for it.
        val status = thread.status()
        val blocked = status == ThreadReference.THREAD_STATUS_MONITOR
        val contended = if ((blocked || status == ThreadReference.THREAD_STATUS_WAIT) && vm.canGetCurrentContendedMonitor()) {
            thread.currentContendedMonitor()
        } else {
            null
        }
        ThreadLocks(
            owned = owned.mapIndexed { index, monitor -> objectEntry(if (owned.size == 1) "owns" else "owns[$index]", monitor) },
            blockedOn = contended?.takeIf { blocked }?.let { objectEntry("blockedOn", it) },
            waitingOn = contended?.takeUnless { blocked }?.let { objectEntry("waitingOn", it) },
        )
    }

    // No value text: JDI's toString ("instance of X(id=N)") only repeats the type and the identity.
    private fun objectEntry(name: String, ref: ObjectReference) =
        FormattedEntry(name, ref.referenceType().name(), "", identityOf(ref))

    override fun referrersOf(process: XDebugProcess, frame: XStackFrame, max: Int, onDone: (List<FormattedEntry>?) -> Unit) {
        val debugProcess = (process as? JavaDebugProcess)?.debuggerSession?.process
        // The frame's own proxy — no second frame(0) round trip, and any frame of the stack works.
        val proxy = (frame as? JavaStackFrame)?.stackFrameProxy
        if (debugProcess == null || proxy == null) {
            onDone(null)
            return
        }
        // Frame proxies only work on the debugger's own thread. LOW: whatever the IDE already
        // queued (its own views, stepping) goes first — once started, the walk blocks them all.
        // If the VM resumes first the command is dropped, and onDone is simply never called.
        debugProcess.managerThread.schedule(PrioritizedTask.Priority.LOW) {
            onDone(jdiOr(null) {
                val self = proxy.thisObject() ?: return@jdiOr null
                if (!self.virtualMachine().canGetInstanceInfo()) return@jdiOr null
                self.referringObjects(max.toLong()).mapIndexed { index, referrer -> objectEntry("referrerOfThis[$index]", referrer) }
            })
        }
    }

    // The mirror itself is the anchor: held by the identity, JDI never disposes its id.
    private fun identityOf(ref: ObjectReference): ObjectIdentity =
        ObjectIdentity(ref.uniqueID(), ref.referenceType().name(), anchor = ref)

    override fun globalDeclarationsOf(project: Project, frame: XStackFrame): List<GlobalDeclaration> {
        val position = frame.sourcePosition ?: return emptyList()

        // Each declaration with the JVM name of a class to check is loaded first — null for the
        // frame's own class: running in it, it's loaded by definition.
        // PSI access needs a read action; this runs on the debugger's own thread, not the EDT.
        val candidates = ReadAction.computeBlocking<List<Pair<GlobalDeclaration, String?>>, RuntimeException> {
            val psiFile = PsiManager.getInstance(project).findFile(position.file) as? PsiJavaFile
                ?: return@computeBlocking emptyList()
            // Java's implicit-class syntax (JEP 445/477) has no name the evaluator can resolve
            // as a type — "Main.counter" fails with "cannot find local variable 'Main'" — so a
            // field belonging to the frame's own (possibly-implicit) class is evaluated
            // unqualified, exactly as if typed at that point in the source. Only fields from
            // other classes declared in the file need the "ClassName." prefix. That's the one
            // part depending on where the frame is; everything else comes from the file cache.
            val currentClass = psiFile.findElementAt(position.offset)?.let {
                PsiTreeUtil.getParentOfType(it, PsiClass::class.java)
            }

            staticsOf(psiFile).flatMap { statics ->
                val isCurrent = statics.psiClass == currentClass
                if (!isCurrent && statics.qualifiedName == null) return@flatMap emptyList()

                statics.fields.map { field ->
                    GlobalDeclaration(
                        expression = if (isCurrent) field.name else "${statics.qualifiedName}.${field.name}",
                        displayName = "${statics.psiClass.name}.${field.name}",
                        key = "${statics.qualifiedName ?: statics.psiClass.name}.${field.name}",
                        isConstant = field.isConstant,
                        // The JVM has no globals: all of these are classes' static fields.
                        storage = Storage.STATIC,
                    ) to statics.jvmName.takeUnless { isCurrent }
                }
            }
        }

        // A class not loaded yet is left out: evaluating its field would make the evaluator load
        // it — Class.forName(name, initialize = true) in the program, running its static
        // initializer: the program's own code, run just because the panel was looked at. Asked
        // outside the read action: it's a JDWP round trip, once per class.
        val vm = (frame as? JavaStackFrame)?.stackFrameProxy?.virtualMachine
        val loaded = HashMap<String, Boolean>()
        return candidates.mapNotNull { (declaration, owner) ->
            val isLoaded = owner == null || vm != null && loaded.getOrPut(owner) { jdiOr(false) { vm.classesByName(owner).isNotEmpty() } }
            declaration.takeIf { isLoaded }
        }
    }
}

/** [jvmName]: the name the VM knows the class by (`Main$Node`), unlike the source's `Main.Node`. */
private class ClassStatics(val psiClass: PsiClass, val qualifiedName: String?, val jvmName: String?, val fields: List<StaticField>)
private class StaticField(val name: String, val isConstant: Boolean)

/**
 * Every static field declared anywhere in [file] — depends only on the source, never on the run,
 * so it's computed once and cached on the file; the platform drops it as soon as the file changes.
 */
private fun staticsOf(file: PsiJavaFile): List<ClassStatics> = CachedValuesManager.getCachedValue(file, CachedValueProvider {
    val statics = file.classes.flatMap { it.andInnerClasses() }.map { psiClass ->
        ClassStatics(
            psiClass,
            psiClass.qualifiedName,
            ClassUtil.getJVMClassName(psiClass),
            psiClass.fields
                .filter { it.hasModifierProperty(PsiModifier.STATIC) }
                .map { StaticField(it.name, it.isSessionConstant()) },
        )
    }
    CachedValueProvider.Result.create(statics, file)
})

// A final primitive can't change once its class is initialized. A final String can't either, but
// its JDWP object id isn't stable across pauses (ids may be disposed and reissued), so caching it
// would risk showing a stale #id — it's re-read every pause instead.
private fun PsiField.isSessionConstant(): Boolean =
    hasModifierProperty(PsiModifier.FINAL) && type is PsiPrimitiveType

private fun PsiClass.andInnerClasses(): List<PsiClass> = listOf(this) + innerClasses.flatMap { it.andInnerClasses() }

/**
 * JDI calls on a suspended VM still fail for ordinary reasons — the VM exited, an object was
 * collected, a thread resumed or its frame went stale — and those just mean "no data". Anything
 * else is a bug or a control-flow signal (the platform's ProcessCanceledException) and must
 * propagate instead of being silently turned into an empty result.
 */
private inline fun <T> jdiOr(fallback: T, block: () -> T): T = try {
    block()
} catch (e: Exception) {
    when (e) {
        is EvaluateException, is IncompatibleThreadStateException, is VMDisconnectedException,
        is ObjectCollectedException, is InvalidStackFrameException, is InternalException,
        is UnsupportedOperationException -> fallback
        else -> throw e
    }
}

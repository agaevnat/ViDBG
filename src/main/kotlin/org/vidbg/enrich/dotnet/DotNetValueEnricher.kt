package org.vidbg.enrich.dotnet

import com.intellij.openapi.application.ReadAction
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import com.jetbrains.rider.debugger.DotNetDebugProcess
import com.jetbrains.rider.debugger.DotNetExecutionStack
import com.jetbrains.rider.debugger.DotNetNamedValue
import com.jetbrains.rider.debugger.DotNetStackFrame
import com.jetbrains.rider.debugger.IDotNetValue
import com.jetbrains.rider.model.debuggerWorker.ObjectPropertiesProxy
import com.jetbrains.rider.model.debuggerWorker.TypeTag
import com.jetbrains.rider.model.debuggerWorker.ValueFlags
import org.vidbg.enrich.Located
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.enrich.ValueKind
import org.vidbg.snapshot.Join
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon

/**
 * .NET (Rider). Every value Rider shows carries its debugger's record of it: flags (null, a string,
 * an array), its object's actual type, and either a primitive's bits or — tagged [TypeTag.Address]
 * — the object's address. So an object's identity is (address, type), already at hand: nothing is
 * evaluated. A struct, held by value, has none: it's identified by where it is, like Go's.
 *
 * The garbage collector may move an object between two pauses: then it's a new identity — a card
 * that loses its place and its change markers. Never within a pause: the arrows are exact.
 */
class DotNetValueEnricher : ValueEnricher {
    /**
     * Per debug session (dies with it), per `type.member`: whether it's a static — the compiler's
     * decision, the same at every pause. So a watch is checked at its first pause only.
     */
    private val statics: MutableMap<XDebugProcess, MutableMap<String, Boolean>> = Collections.synchronizedMap(WeakHashMap())

    override fun isApplicable(process: XDebugProcess): Boolean = process is DotNetDebugProcess

    override fun identityOf(value: XValue): ObjectIdentity? {
        val properties = propertiesOf(value) ?: return null
        // A string is an object too, but shown as its text, as everywhere: not a card of its own.
        if (ValueFlags.IsString in properties.valueFlags) return null
        val address = properties.primitiveValueOrId.takeIf { it.type == TypeTag.Address }?.bytes?.takeIf { it != 0L } ?: return null
        return ObjectIdentity(address, properties.instanceType.clrFullName, label = "0x" + java.lang.Long.toHexString(address))
    }

    /**
     * A root's [Storage]: a frame's own variables Rider names as such (a [DotNetNamedValue]) — locals.
     * A watch is a bare value, and Rider's record doesn't tell a static field from a local. So it's
     * read again through its type: `runs` as the frame's class's `Test.S07Globals.runs`,
     * `Registry.Shared` as written. That reads a value only if it's a static field or property — a
     * local or an instance field isn't the type's to read. A plain member access, no method call:
     * Rider runs it even in the implicit evaluations a plugin's are (method calls it doesn't).
     * One evaluation per watch: one failing mustn't fail the others.
     */
    override fun locate(values: List<XValue>, shown: List<VariableSnapshot>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) {
        val members = if (!roots || frame?.evaluator == null) emptyList() else values.indices.mapNotNull { i ->
            val value = values[i]
            if (value !is IDotNetValue || value is DotNetNamedValue) return@mapNotNull null
            memberOf(value.objectProxy.physicalName, value.objectProxy.parentTag)?.let { i to it }
        }
        // Only watches are asked about, among roots only: an object's fields, batch after batch, skip all of it.
        val known = if (members.isEmpty()) null else (frame as? DotNetStackFrame)?.session?.debugProcess?.let { process ->
            synchronized(statics) { statics.getOrPut(process) { ConcurrentHashMap() } }
        }
        val join = Join<Boolean>(members.size) { answers ->
            val static = members.indices.filter { answers[it] }.mapTo(HashSet()) { members[it].first }
            onDone(List(values.size) { Located(identityOf(values[it]), storage = if (it in static) Storage.STATIC else Storage.LOCAL) })
        }
        members.forEachIndexed { n, (_, member) ->
            val key = "${member.owner}.${member.name}"
            known?.get(key)?.let { return@forEachIndexed join.put(n, it) }
            askStatic(frame!!.evaluator!!, frame, member) { answer ->
                // No answer (Rider never filled the result in) isn't remembered: asked again next pause.
                if (answer != null) known?.put(key, answer)
                join.put(n, answer == true)
            }
        }
    }

    /**
     * Whether `type.name` reads a value — then it's the type's static field or property. Written
     * `owner.name` by the user, the owner may be a variable (`toGlobal.Next`, an instance's field):
     * first `typeof(owner)` — an operator, no call — must read, for the owner to be a type at all.
     * Null: no answer.
     */
    private fun askStatic(evaluator: XDebuggerEvaluator, frame: XStackFrame, member: Member, onDone: (Boolean?) -> Unit) {
        val readsMember = { reads(evaluator, frame, "${member.owner}.${member.name}", onDone) }
        if (member.ownerIsType) readsMember() else reads(evaluator, frame, "typeof(${member.owner})") { isType ->
            if (isType == true) readsMember() else onDone(isType)
        }
    }

    /** Whether [expression] evaluates to a value, rather than an error or a message in its place. Null: no answer. */
    private fun reads(evaluator: XDebuggerEvaluator, frame: XStackFrame, expression: String, onDone: (Boolean?) -> Unit) {
        val callback = object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(result: XValue) = isValue(result, onDone)
            override fun errorOccurred(errorMessage: String) = onDone(false)
        }
        // The evaluator may parse the expression into PSI first, which takes a read action.
        ReadAction.computeBlocking<Unit, RuntimeException> { evaluator.evaluate(expression, callback, frame.sourcePosition) }
    }

    /** A static's possible place: [owner], a type for sure if it's the frame's own class ([ownerIsType]). */
    private class Member(val owner: String, val name: String, val ownerIsType: Boolean)

    /**
     * Reflection's own objects — a `System.Type` (every record's hidden `EqualityContract` is one),
     * a `MethodInfo` — read only when their cards are expanded, a level at a time, as Rider's own
     * view does. Listing an object's members in .NET runs its property getters in the program, and
     * some of a `RuntimeType`'s insides bring the runtime itself down ("Internal CLR error" in its
     * function-pointer cache) — reached only by expanding down to it, as in Rider.
     */
    override fun isDeferred(value: XValue): Boolean {
        val type = propertiesOf(value)?.instanceType?.clrFullName ?: return false
        // Rider names a type short or in full (`Node`, `Test.Node`): `RuntimeType` and its insides
        // (`RuntimeType+RuntimeTypeCache`, whose getter it is that crashes), and reflection's own types.
        val simple = type.substringAfterLast('.').substringAfterLast('+')
        return "RuntimeType" in type || simple in REFLECTION || type.startsWith("System.Reflection.")
    }

    /** By the record: its flags, else a primitive's tag. */
    override fun kindOf(value: XValue): ValueKind {
        val properties = propertiesOf(value) ?: return ValueKind.OTHER
        val flags = properties.valueFlags
        return when {
            ValueFlags.IsNull in flags -> ValueKind.NULL
            ValueFlags.IsString in flags -> ValueKind.TEXT
            ValueFlags.IsArray in flags -> ValueKind.ARRAY
            else -> when (properties.primitiveValueOrId.type) {
                TypeTag.Bool -> ValueKind.BOOLEAN
                TypeTag.Char -> ValueKind.TEXT
                TypeTag.Address -> ValueKind.OBJECT
                TypeTag.NotSupported -> ValueKind.OTHER
                else -> ValueKind.NUMBER
            }
        }
    }

    // Thread + method, like the JVM's thread + method: the OS thread, and the method by its
    // module's id and its token in it — known for every frame, whether its source is loaded or not
    // (Rider's own frame equality reads `…:unknown` for a frame down the stack whose file isn't yet).
    override fun sceneKeyOf(stack: XExecutionStack, frame: XStackFrame): Any? {
        val method = (frame as? DotNetStackFrame)?.frameProxy ?: return null
        val thread = (stack as? DotNetExecutionStack)?.threadProxy?.threadId ?: return null
        return Triple(thread, method.moduleId?.mvid ?: return null, method.methodToken)
    }

    private companion object {
        /** Reflection's types by their short names — what a `System.Type`, an assembly, a member's info is. */
        val REFLECTION = setOf(
            "Type", "TypeInfo", "MemberInfo", "MethodBase", "MethodInfo", "ConstructorInfo", "FieldInfo", "PropertyInfo",
            "EventInfo", "ParameterInfo", "Module", "Assembly", "RuntimeMethodInfo", "RuntimeConstructorInfo",
            "RuntimeFieldInfo", "RtFieldInfo", "MdFieldInfo", "RuntimePropertyInfo", "RuntimeEventInfo",
            "RuntimeParameterInfo", "RuntimeModule", "RuntimeAssembly",
        )

        val IDENTIFIER = Regex("""[A-Za-z_][\w]*""")

        /**
         * The type and member a watch's text names: `Registry.Shared` — that type; a bare `runs` —
         * the frame's own class (its tag: `Frame#Test.S07Globals.Run`). Null for anything else (an
         * expression, a member of a variable: no static to look for).
         */
        fun memberOf(text: String?, frameTag: String?): Member? {
            val parts = text?.trim()?.split('.') ?: return null
            if (parts.isEmpty() || !parts.all(IDENTIFIER::matches)) return null
            if (parts.size > 1) return Member(parts.dropLast(1).joinToString("."), parts.last(), ownerIsType = false)
            // The CLR's name of a nested class (`Outer+Inner`) is `Outer.Inner` in C#.
            val frameClass = frameTag?.removePrefix("Frame#")?.substringBeforeLast('.', "")?.replace('+', '.')?.takeIf { it.isNotEmpty() } ?: return null
            return Member(frameClass, parts.single(), ownerIsType = true)
        }

        /** How long Rider may take to fill a result's record before it's taken as no value. */
        const val RECORD_WAIT_MS = 2000L

        /**
         * Whether an evaluation's result is a value, not a message in its place ("cannot access…",
         * "Implicit evaluation is disabled") — told by Rider's record of it, filled as its
         * presentation is computed, possibly only on a later report than the first.
         */
        fun isValue(value: XValue, onDone: (Boolean?) -> Unit) {
            val done = AtomicBoolean()
            var timeout: ScheduledFuture<*>? = null
            fun deliver(isValue: Boolean?) {
                if (!done.compareAndSet(false, true)) return
                timeout?.cancel(false) // answered: the wait for no answer is over
                onDone(isValue)
            }
            fun check() {
                val properties = (value as? IDotNetValue)?.objectProperties ?: return
                deliver(properties is ObjectPropertiesProxy)
            }
            timeout = AppExecutorUtil.getAppScheduledExecutorService().schedule({ deliver(null) }, RECORD_WAIT_MS, TimeUnit.MILLISECONDS)
            value.computePresentation(object : XValueNode {
                override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) = check()
                override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) = check()
                override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
            }, XValuePlace.TREE)
        }

        /** Filled once the value's presentation is computed — which is before any of this is asked. */
        fun propertiesOf(value: XValue): ObjectPropertiesProxy? = (value as? IDotNetValue)?.objectProperties as? ObjectPropertiesProxy
    }
}

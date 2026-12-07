package org.vidbg.enrich.go

import com.goide.dlv.DlvDebugProcess
import com.goide.dlv.DlvStackFrame
import com.goide.dlv.DlvXValue
import com.goide.dlv.protocol.DlvApi
import com.goide.psi.GoFile
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiManager
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import org.vidbg.enrich.GlobalDeclaration
import org.vidbg.enrich.Located
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.enrich.ValueKind
import java.math.BigInteger

/**
 * Go over Delve (GoLand). Every value GoLand shows carries Delve's own record of it
 * ([DlvApi.Variable]): where it lives, its type and kind, and a pointer's target — so, as natively,
 * an object's identity is (address, type), all of it already at hand: nothing is evaluated.
 *
 * GoLand follows pointers: a pointer's value holds the record of what it points at (a `*Node`'s is
 * the `Node`), the pointer itself only behind it ([DlvXValue.getTopFollowedPointer]); a nil one, a
 * record at address zero — which only GoLand's own [DlvXValue.isNil] tells from a real value.
 */
class GoValueEnricher : ValueEnricher {
    override fun isApplicable(process: XDebugProcess): Boolean = process is DlvDebugProcess

    // A followed pointer's record is its target's: that, whatever it is — `&counter` points at an int.
    override fun identityOf(value: XValue): ObjectIdentity? {
        val dlv = value as? DlvXValue ?: return null
        if (dlv.isNil) return null
        val variable = dlv.variable
        return if (dlv.topFollowedPointer != null) variable.addr.address()?.let { identity(it, variable.type) } else identityOf(variable)
    }

    /** For roots, also where each lives — a pointer's own place, not its target's — and that memory as an object: what `p := &x` points at. */
    override fun locate(values: List<XValue>, shown: List<VariableSnapshot>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) =
        onDone(values.map { value ->
            val own = if (roots) ownVariable(value) else null
            val at = own?.addr.address()
            Located(identityOf(value), at?.let(::hex), self = at?.let { identity(it, own?.type) })
        })

    // GoLand's type reads `Node | 0xc000010000`; Delve's is the type alone — the pointer's own (`*main.Node`).
    override fun displayType(value: XValue, shown: String?): String? = ownVariable(value)?.type ?: shown

    override fun kindOf(value: XValue): ValueKind {
        val dlv = value as? DlvXValue ?: return ValueKind.OTHER
        return if (dlv.isNil) ValueKind.NULL else kindOf(dlv.variable)
    }

    /**
     * The package's variables declared in the frame's file — GoLand lists none among a frame's
     * locals. Evaluated unqualified, as written in the file; reading a variable runs no Go code.
     */
    override fun globalDeclarationsOf(project: Project, frame: XStackFrame): List<GlobalDeclaration> {
        val file = frame.sourcePosition?.file ?: return emptyList()
        return ReadAction.computeBlocking<List<GlobalDeclaration>, RuntimeException> {
            val goFile = PsiManager.getInstance(project).findFile(file) as? GoFile ?: return@computeBlocking emptyList()
            goFile.vars.mapNotNull { variable ->
                val name = variable.name?.takeUnless { it == "_" } ?: return@mapNotNull null
                // The key only tells declarations apart for the session: the file and the name do.
                GlobalDeclaration(name, name, key = "${file.path}:$name", isConstant = false, storage = Storage.GLOBAL)
            }
        }
    }

    // Goroutine + function, like the JVM's thread + method; Delve's frame equality is the function alone.
    override fun sceneKeyOf(stack: XExecutionStack, frame: XStackFrame): Any? =
        (frame as? DlvStackFrame)?.let { it.goroutineId to it.equalityObject }

    private companion object {
        /** The value's own record: the pointer itself, where GoLand followed one to its target. */
        fun ownVariable(value: XValue): DlvApi.Variable? = (value as? DlvXValue)?.let { it.topFollowedPointer ?: it }?.variable

        /**
         * The object a value is or points to: a pointer's target (its one child, the dereference);
         * an interface's dynamic value; a slice's backing array (two slices of one array are one
         * object); a struct, array, map or channel itself. A scalar, a string or nil is none.
         */
        fun identityOf(variable: DlvApi.Variable): ObjectIdentity? = when {
            variable.isPtr -> variable.children?.firstOrNull()?.let { target ->
                target.addr.address()?.let { identity(it, target.type ?: variable.type?.removePrefix("*")) }
            }
            variable.isInterface -> variable.children?.firstOrNull()?.let(::identityOf)
            variable.isSlice || variable.isMap || variable.isChan ->
                (variable.base.address() ?: variable.addr.address())?.let { identity(it, variable.type) }
            variable.isStructure || variable.isArray -> variable.addr.address()?.let { identity(it, variable.type) }
            else -> null
        }

        /** By Delve's kind of the value — a pointer or an interface has the kind of what it holds, nil none. */
        fun kindOf(variable: DlvApi.Variable): ValueKind = when {
            variable.isPtr || variable.isInterface ->
                variable.children?.firstOrNull()?.takeIf { it.addr.address() != null }?.let(::kindOf) ?: ValueKind.NULL
            variable.isBool -> ValueKind.BOOLEAN
            variable.isNumber -> ValueKind.NUMBER
            variable.isString -> ValueKind.TEXT
            variable.isSlice || variable.isArray -> ValueKind.ARRAY
            variable.isStructure || variable.isMap || variable.isChan -> ValueKind.OBJECT
            else -> ValueKind.OTHER
        }

        /** Null for no address: Delve's zero, or none given. */
        fun BigInteger?.address(): Long? = this?.takeIf { it.signum() != 0 }?.toLong()

        fun identity(address: Long, type: String?) = ObjectIdentity(address, type.orEmpty(), label = hex(address))

        fun hex(address: Long): String = "0x" + java.lang.Long.toHexString(address)
    }
}

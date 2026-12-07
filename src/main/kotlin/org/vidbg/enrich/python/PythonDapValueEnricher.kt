package org.vidbg.enrich.python

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.platform.dap.DapStructuredVariable
import com.intellij.platform.dap.xdebugger.AbstractDapXValue
import com.intellij.platform.dap.xdebugger.DapXDebugProcess
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import org.vidbg.enrich.GlobalDeclaration
import org.vidbg.enrich.Located
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.enrich.ValueKind
import org.vidbg.snapshot.Join
import java.util.Collections
import java.util.WeakHashMap

/**
 * Python over debugpy, through PyCharm's Debug Adapter Protocol client. A DAP variable carries its
 * type and an expression reaching it, but no object id — so a container's `id()` (in CPython, its
 * address) is asked of the frame's evaluator: one evaluation for a whole batch. DAP evaluates in
 * the frame asked, so a frame down the stack is answered as well as the top one.
 */
class PythonDapValueEnricher : ValueEnricher {
    /** Per frame — one pause's — where its roots live: its variables, globals and watches ask alike. */
    private val storages: MutableMap<XStackFrame, (String) -> Storage> = Collections.synchronizedMap(WeakHashMap())

    /**
     * A DAP debug process whose expressions are Python — PyCharm's own process class is the
     * platform's internal business; the language its evaluator speaks tells it as well.
     */
    override fun isApplicable(process: XDebugProcess): Boolean =
        process is DapXDebugProcess && process.editorsProvider.fileType.name == PYTHON

    override fun identityOf(value: XValue): ObjectIdentity? = null

    override fun kindOf(value: XValue): ValueKind {
        val variable = (value as? AbstractDapXValue)?.variable ?: return ValueKind.OTHER
        return kindOfType(variable.type, container = variable is DapStructuredVariable)
    }

    /** The frame's file's globals and statics, from the Python plugin's PSI ([PythonSource]); none without it. */
    override fun globalDeclarationsOf(project: Project, frame: XStackFrame): List<GlobalDeclaration> =
        PythonSource.get()?.globalDeclarationsOf(project, frame) ?: emptyList()

    override fun locate(values: List<XValue>, shown: List<VariableSnapshot>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) {
        val storageOf = if (roots && frame != null) storages.getOrPut(frame) { rootStorage(frame) } else { _ -> Storage.LOCAL }
        fun result(identityAt: (Int) -> ObjectIdentity?) =
            onDone(List(values.size) { Located(identityAt(it), storage = storageOf((values[it] as? XNamedValue)?.name.orEmpty())) })
        val none = { result { null } }
        val evaluator = frame?.evaluator ?: return none()
        // A container with an expression reaching it: what can be shared, so what has an identity.
        val reach = values.map { value ->
            val variable = (value as? AbstractDapXValue)?.variable
            variable?.evaluateName?.takeIf { variable is DapStructuredVariable && it.isNotBlank() }
        }
        val asked = reach.indices.filter { reach[it] != null }
        if (asked.isEmpty()) return none()

        val chunks = asked.chunked(CHUNK)
        val join = Join<List<Long?>>(chunks.size) { answers ->
            val identities = arrayOfNulls<ObjectIdentity>(values.size)
            chunks.forEachIndexed { c, chunk ->
                chunk.forEachIndexed { n, i ->
                    val id = answers[c].getOrNull(n) ?: return@forEachIndexed
                    val type = (values[i] as AbstractDapXValue).variable.type.orEmpty()
                    identities[i] = ObjectIdentity(id, type, label = "0x" + java.lang.Long.toHexString(id))
                }
            }
            result { identities[it] }
        }
        chunks.forEachIndexed { c, chunk -> ask(evaluator, frame, chunk.map { reach[it]!! }) { join.put(c, it) } }
    }

    /** Where a root variable of [frame] lives, from the Python plugin's PSI ([PythonSource]); a local without it. */
    private fun rootStorage(frame: XStackFrame): (String) -> Storage =
        PythonSource.get()?.rootStorage(frame) ?: { Storage.LOCAL }

    /**
     * The `id()` of each of [expressions], in one evaluation. Should one of them raise, the batch
     * fails as a whole: then each is asked on its own, and only the failing one stays unknown.
     */
    private fun ask(evaluator: XDebuggerEvaluator, frame: XStackFrame, expressions: List<String>, onDone: (List<Long?>) -> Unit) {
        val expression = "','.join(str(id(v)) for v in (${expressions.joinToString("") { "($it), " }}))"
        val callback = object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(result: XValue) {
                val text = (result as? AbstractDapXValue)?.variable?.value?.trim()?.removeSurrounding("'")?.removeSurrounding("\"")
                val ids = text?.split(',')?.map { it.trim().toLongOrNull() }
                onDone(ids?.takeIf { it.size == expressions.size } ?: List(expressions.size) { null })
            }

            override fun errorOccurred(errorMessage: String) {
                if (expressions.size == 1) return onDone(listOf(null))
                val join = Join<Long?>(expressions.size, onDone)
                expressions.forEachIndexed { n, single -> ask(evaluator, frame, listOf(single)) { join.put(n, it.single()) } }
            }
        }
        // The evaluator may parse the expression into PSI first, which takes a read action.
        ReadAction.computeBlocking<Unit, RuntimeException> { evaluator.evaluate(expression, callback, frame.sourcePosition) }
    }

    private companion object {
        /** Values per evaluation: its answer is a string, which the adapter may cut past some length. */
        const val CHUNK = 32

        /** The Python file type's name. */
        const val PYTHON = "Python"
    }
}

/** A Python value's kind by its type's name — the same for pydevd and debugpy. */
internal fun kindOfType(type: String?, container: Boolean): ValueKind = when (type) {
    "bool" -> ValueKind.BOOLEAN
    "int", "float", "complex", "Decimal", "Fraction" -> ValueKind.NUMBER
    "str", "bytes", "bytearray" -> ValueKind.TEXT
    "NoneType" -> ValueKind.NULL
    "list", "tuple", "range", "array", "ndarray", "deque" -> ValueKind.ARRAY
    else -> if (container) ValueKind.OBJECT else ValueKind.OTHER
}

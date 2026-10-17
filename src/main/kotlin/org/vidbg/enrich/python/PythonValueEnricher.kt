package org.vidbg.enrich.python

import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XValue
import com.jetbrains.python.debugger.PyDebugProcess
import com.jetbrains.python.debugger.PyDebugValue
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueEnricher
import org.vidbg.enrich.ValueKind

/**
 * Python over pydevd — PyCharm's older debugger, still behind some run configurations (debugpy
 * over DAP is [PythonDapValueEnricher]). Every value carries pydevd's record of it: its type,
 * whether it holds anything, and its object's `id()` — in CPython, the object's address. So an
 * object's identity is (id, type), already at hand: nothing is evaluated.
 */
class PythonValueEnricher : ValueEnricher {
    override fun isApplicable(process: XDebugProcess): Boolean = process is PyDebugProcess

    /** A container — an object with anything inside: what can be shared, pointed at, changed in place. */
    override fun identityOf(value: XValue): ObjectIdentity? {
        val py = value as? PyDebugValue ?: return null
        if (!py.isContainer) return null
        val id = py.id?.toLongOrNull() ?: return null
        return ObjectIdentity(id, py.qualifiedType ?: py.type.orEmpty(), label = "0x" + java.lang.Long.toHexString(id))
    }

    override fun kindOf(value: XValue): ValueKind {
        val py = value as? PyDebugValue ?: return ValueKind.OTHER
        return kindOfType(py.type, py.isContainer)
    }
}

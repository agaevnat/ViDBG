package org.vidbg.enrich.ruby

import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XValue
import org.jetbrains.plugins.ruby.ruby.debugger.impl.RubyDebugProcess
import org.jetbrains.plugins.ruby.ruby.debugger.values.RubyArrayValue
import org.jetbrains.plugins.ruby.ruby.debugger.values.RubyDebugValue
import org.rubyforge.debugcommons.model.RubyValue
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.enrich.ValueKind

/**
 * Ruby (RubyMine, over ruby-debug-ide / debase). Every value RubyMine shows carries the debugger
 * protocol's record of its variable: the object's `object_id`, its class, and where the variable
 * lives — global, class variable, constant, instance or local. So an object's identity is
 * (object_id, class), and a root's storage is told outright: nothing is evaluated.
 *
 * The record is private to RubyMine's value ([RubyDebugValue]'s `myValue`): read reflectively. If
 * that ever fails, values just go unidentified.
 */
class RubyValueEnricher : ValueEnricher {
    override fun isApplicable(process: XDebugProcess): Boolean = process is RubyDebugProcess

    /**
     * Any object but a plain value (a number, true/false/nil, a symbol, a string — shown as itself):
     * an instance, an array, a hash, a Set, whatever RubyMine draws it as (a Set comes as a one-line
     * "primitive", nothing to expand) — what can be shared. Labelled `#object_id`, as Ruby itself
     * reports it: since 2.7 a sequence number, not an address — the address (in `inspect`'s
     * `#<Point:0x…>`) may move with GC compaction.
     */
    override fun identityOf(value: XValue): ObjectIdentity? {
        val record = (value as? RubyDebugValue)?.let(::recordOf) ?: return null
        val type = record.referenceTypeName.orEmpty()
        if (type in NUMBERS || type in PLAIN) return null
        val id = parseId(record.owner.objectId) ?: return null
        return ObjectIdentity(id, type, label = "#$id")
    }

    /** By its class: what Ruby says it is, not how RubyMine happens to draw it. */
    override fun kindOf(value: XValue): ValueKind {
        if (value is RubyArrayValue) return ValueKind.ARRAY
        val type = (value as? RubyDebugValue)?.let(::recordOf)?.referenceTypeName ?: return ValueKind.OTHER
        return when (type) {
            in NUMBERS -> ValueKind.NUMBER
            "TrueClass", "FalseClass" -> ValueKind.BOOLEAN
            "NilClass" -> ValueKind.NULL
            "String", "Symbol" -> ValueKind.TEXT
            in COLLECTIONS -> ValueKind.ARRAY
            else -> ValueKind.OBJECT
        }
    }

    /** As the protocol tells: `$global`; a class variable `@@x` or a constant — the class's; else local. */
    override fun storageOf(value: XValue): Storage {
        val variable = (value as? RubyDebugValue)?.let(::recordOf)?.owner ?: return Storage.LOCAL
        return when {
            variable.isGlobal -> Storage.GLOBAL
            variable.isClass || variable.isConstant -> Storage.STATIC
            else -> Storage.LOCAL
        }
    }

    private companion object {
        val NUMBERS = setOf("Integer", "Float", "Rational", "Complex", "BigDecimal", "Fixnum", "Bignum")

        /** Values shown as themselves, never shared as objects: booleans, nil, text. */
        val PLAIN = setOf("TrueClass", "FalseClass", "NilClass", "String", "Symbol")

        /** Element containers besides Array: drawn as arrays. */
        val COLLECTIONS = setOf("Set", "SortedSet")

        /** RubyMine's value keeps the protocol's record to itself. Null if it can't be read. */
        val VALUE = runCatching { RubyDebugValue::class.java.getDeclaredField("myValue").apply { isAccessible = true } }.getOrNull()

        fun recordOf(value: RubyDebugValue): RubyValue? = runCatching { VALUE?.get(value) as? RubyValue }.getOrNull()

        /** The protocol's `objectId`: the object_id, signed hex (`+0x62c8`) or decimal, as the debugger gem writes it. */
        fun parseId(text: String?): Long? {
            val id = text?.trim()?.removePrefix("+")?.takeIf { it.isNotEmpty() } ?: return null
            return if (id.startsWith("0x", ignoreCase = true)) id.substring(2).toULongOrNull(16)?.toLong() else id.toLongOrNull()
        }
    }
}

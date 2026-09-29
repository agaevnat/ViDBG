package org.vidbg.enrich.cidr

import com.intellij.openapi.util.Key
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XValue
import com.jetbrains.cidr.execution.debugger.CidrDebugProcess
import com.jetbrains.cidr.execution.debugger.backend.DebuggerDriver
import com.jetbrains.cidr.execution.debugger.backend.LLValue.TypeClass
import com.jetbrains.cidr.execution.debugger.backend.LLValueData
import com.jetbrains.cidr.execution.debugger.evaluation.CidrPhysicalValue
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueEnricher
import org.vidbg.enrich.ValueKind
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The native debugger (CLion, RustRover: C, C++, Rust over GDB/LLDB). An object's identity is
 * (address, type): a pointer holding X and the struct at X share it — that's the arrow. A struct
 * and its first member share an address too, but not a type.
 */
class CidrValueEnricher : ValueEnricher {
    override fun isApplicable(process: XDebugProcess): Boolean = process is CidrDebugProcess

    override fun identityOf(value: XValue): ObjectIdentity? = null

    /**
     * A pointer carries its target's address in its own value — free. Anything else with children
     * (struct, array, container) has no address in its data (GDB leaves [LLValueData] and the type
     * class without one), so it's found as `&(expr)`; with [withAddresses], so is every other value,
     * for its own location. All of the batch's in one command, and as few evaluations as can be
     * trusted: a frame's locals from [rootAddresses], elements of an array from [elementAddresses].
     *
     * A made-up value — a child of a pretty-printed one ([LLValueData.isSynthetic] marks the
     * printed value, not its children), like a map's `m[0]`, or anything below such a child — is
     * never evaluated: its expression isn't real C++, and evaluating it could run code in the
     * program (a map's operator[] inserts the key). It has no address to show; an object gets
     * [syntheticIdentity]. A pointer among them still points for free.
     */
    override fun identitiesOf(
        values: List<XValue>,
        parent: XValue?,
        withAddresses: Boolean,
        onDone: (identities: List<ObjectIdentity?>, addresses: List<String?>?) -> Unit,
    ) {
        val madeUp = (parent as? CidrPhysicalValue)?.let { it.getUserData(MADE_UP) == true || it.preparedData()?.isSynthetic == true } == true
        val identities = arrayOfNulls<ObjectIdentity>(values.size)
        val addresses = if (withAddresses) arrayOfNulls<String>(values.size) else null
        val lookups = ArrayList<Int>()
        // Whether the evaluated address also is the value's identity: a struct's, not a pointer's own.
        val isObject = BooleanArray(values.size)
        values.forEachIndexed { i, value ->
            val physical = value as? CidrPhysicalValue ?: return@forEachIndexed
            val data = physical.preparedData() ?: return@forEachIndexed
            val type = physical.getVar().type
            if (data.isPointer) {
                if (!data.isNullPointer && pointerKind(type) == ValueKind.OBJECT) {
                    identities[i] = addressOf(data)?.let { identity(it, pointeeType(type)) }
                }
            } else {
                isObject[i] = data.mayHaveChildren()
            }
            if (madeUp) {
                // Passed down: its own children are read with it as their parent.
                physical.putUserData(MADE_UP, true)
                if (isObject[i]) identities[i] = syntheticIdentity(physical.process, physical.getEvaluationExpression(false), ownType(type))
                return@forEachIndexed
            }
            if (withAddresses || isObject[i]) lookups += i
        }
        if (lookups.isEmpty()) return onDone(identities.asList(), addresses?.asList())

        val targets = lookups.map { values[it] as CidrPhysicalValue }
        targets[0].process.postCommand(CidrDebugProcess.DebuggerCommand { driver ->
            val found = if (withAddresses) rootAddresses(targets, driver) else elementAddresses(targets, driver)
            lookups.forEachIndexed { n, i ->
                val address = found[n] ?: return@forEachIndexed
                addresses?.set(i, hex(address))
                if (isObject[i]) identities[i] = identity(address, ownType(targets[n].getVar().type))
            }
        }).whenComplete { _, _ -> onDone(identities.asList(), addresses?.asList()) }
    }

    /**
     * A frame's locals sit at fixed offsets from the frame's base, so one local where it was last
     * time — the anchor — means they all are: the rest come from the frame's last read, and only
     * the anchor costs an evaluation. Otherwise (recursion, another call of the function) all are
     * evaluated and remembered afresh. The debugger gives no frame address to key on directly.
     *
     * An array is always evaluated: it may be a VLA, whose storage moves while the frame stays.
     * What's remembered is only what's in scope now — a variable of a closed block drops out.
     * Runs on the debugger's command thread, as does every other access to the cache.
     */
    private fun rootAddresses(values: List<CidrPhysicalValue>, driver: DebuggerDriver): List<Long?> {
        val stackFrame = values[0].frame ?: return values.map { evaluateAddress(it, driver) }
        val frame = stackFrame.frame
        val key = FrameKey(stackFrame.threadId, frame.index, frame.function)
        val cache = frameCache(values[0].process)
        val last = cache[key]
        val now = HashMap<String, Long>()
        var anchored: Boolean? = null // decided by the first value that can be remembered
        val found = values.map { value ->
            if (value.getVar().type.endsWith(']')) return@map evaluateAddress(value, driver)
            val expression = value.getEvaluationExpression(false)
            val address = (if (anchored == true) last?.get(expression) else null) ?: evaluateAddress(value, driver)
            if (address != null) {
                if (anchored == null) anchored = last?.get(expression) == address
                now[expression] = address
            }
            address
        }
        cache[key] = now
        return found
    }

    /**
     * Elements of one array (`p[0]`, `p[1]`, … of one type, in a row) lie a fixed stride apart:
     * the first two give it, the middle and last confirm it — four evaluations instead of one per
     * element. Anything that doesn't line up (a deque's separate blocks) is evaluated one by one.
     */
    private fun elementAddresses(values: List<CidrPhysicalValue>, driver: DebuggerDriver): List<Long?> {
        val found = arrayOfNulls<Long>(values.size)
        fun at(n: Int): Long? = found[n] ?: evaluateAddress(values[n], driver).also { found[n] = it }

        if (values.size >= LINEAR_MIN && isRun(values)) {
            val first = at(0)
            val second = at(1)
            val middle = at(values.size / 2)
            val last = at(values.size - 1)
            if (first != null && second != null && middle != null && last != null) {
                val stride = second - first
                if (stride > 0 && middle == first + values.size / 2 * stride && last == first + (values.size - 1) * stride) {
                    return List(values.size) { first + it * stride }
                }
            }
        }
        return List(values.size, ::at)
    }

    /** Whether [values] are `p[k]`, `p[k + 1]`, … of one array `p` and one type. */
    private fun isRun(values: List<CidrPhysicalValue>): Boolean {
        val type = values[0].getVar().type
        var prefix: String? = null
        var next = -1
        for (value in values) {
            val expression = value.getEvaluationExpression(false)
            if (!expression.endsWith(']') || value.getVar().type != type) return false
            val open = expression.lastIndexOf('[')
            val index = expression.substring(open + 1, expression.length - 1).toIntOrNull() ?: return false
            val base = expression.substring(0, open)
            if (prefix == null) prefix = base else if (base != prefix || index != next) return false
            next = index + 1
        }
        return true
    }

    override fun kindOf(value: XValue): ValueKind {
        val physical = value as? CidrPhysicalValue ?: return ValueKind.OTHER
        val v = physical.getVar()
        val data = physical.preparedData()
        // The type class isn't always filled in (GDB leaves it null), so the declared type and the
        // value's data decide; the type class only confirms.
        val type = v.type
        return when {
            data?.isPointer == true || type.endsWith('*') ->
                if (data?.isNullPointer == true) ValueKind.NULL else pointerKind(type)
            isString(type) -> ValueKind.TEXT
            type.endsWith(']') -> ValueKind.ARRAY
            v.typeClass == TypeClass.CLASS_STRUCT || data?.mayHaveChildren() == true -> ValueKind.OBJECT
            data == null && v.typeClass != TypeClass.BUILTIN -> ValueKind.OTHER
            else -> builtinKind(type)
        }
    }

    /** A string's children are its buffer and length: implementation, not structure. */
    override fun isOpaque(value: XValue): Boolean = value is CidrPhysicalValue && isString(value.getVar().type)

    /** A frame of a thread, by what the debugger tells of it: its depth and function. */
    private data class FrameKey(val threadId: Long, val index: Int, val function: String?)

    private companion object {
        /** Arrays shorter than this are evaluated element by element: it costs no more than confirming a stride. */
        const val LINEAR_MIN = 5

        /** The frames a process's locals were last found in; frames not shown for a while give way. */
        const val REMEMBERED_FRAMES = 64

        val FRAME_ADDRESSES = Key.create<MutableMap<FrameKey, Map<String, Long>>>("vidbg.frameAddresses")

        /** Per debug process — gone with it. Only touched on the debugger's command thread: no locking. */
        fun frameCache(process: CidrDebugProcess): MutableMap<FrameKey, Map<String, Long>> =
            process.getUserData(FRAME_ADDRESSES) ?: object : LinkedHashMap<FrameKey, Map<String, Long>>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FrameKey, Map<String, Long>>) = size > REMEMBERED_FRAMES
            }.also { process.putUserData(FRAME_ADDRESSES, it) }

        /** `&(expr)`; null for what has no address (a register variable, a bit-field): no identity, no corner. */
        fun evaluateAddress(value: CidrPhysicalValue, driver: DebuggerDriver): Long? = runCatching {
            addressOf(value.createEvaluationContext(driver, null).evaluateData("&(${value.getEvaluationExpression(false)})"))
        }.getOrNull()

        /** Filled once the value's presentation is computed — which is before any of this is asked. */
        fun CidrPhysicalValue.preparedData(): LLValueData? = if (isValueDataAvailable) getPreparedVarData() else null

        fun addressOf(data: LLValueData): Long? = runCatching { data.pointerAddress?.unsignedLongValue }.getOrNull()

        fun hex(address: Long): String = "0x" + java.lang.Long.toHexString(address)

        fun identity(address: Long, type: String) = ObjectIdentity(address, type, label = hex(address))

        /** On a value: its expression is made up (see [identitiesOf]). Lives and dies with the value — one pause. */
        val MADE_UP = Key.create<Boolean>("vidbg.madeUp")

        /**
         * Made-up values' identities: same expression and type, same id, pause after pause.
         * Negative — no user-space address is — so never one of a real object's.
         */
        val SYNTHETIC_IDS = Key.create<ConcurrentHashMap<String, Long>>("vidbg.syntheticIds")
        val NEXT_SYNTHETIC_ID = AtomicLong()

        /** Per debug process, like [frameCache]; asked on any thread. No address to show: the label stays empty. */
        fun syntheticIdentity(process: CidrDebugProcess, expression: String, type: String): ObjectIdentity {
            val ids = process.putUserDataIfAbsent(SYNTHETIC_IDS, ConcurrentHashMap())
            return ObjectIdentity(ids.computeIfAbsent("$type|$expression") { NEXT_SYNTHETIC_ID.decrementAndGet() }, type, label = "")
        }

        /** `const struct Node`, `Node &` and `Node` are one type for matching a pointer or reference with its target. */
        fun ownType(type: String): String =
            type.trim().removePrefix("const ").removePrefix("struct ").removeSuffix("&").removeSuffix("&").trim()

        /** C++ and Rust strings — shown as their text, never as the buffer behind it. */
        fun isString(type: String): Boolean = ownType(type).let {
            it in STRING_TYPES || it.startsWith("std::basic_string") || it.startsWith("std::__cxx11::basic_string") ||
                it.startsWith("std::basic_string_view")
        }

        val STRING_TYPES = setOf(
            "std::string", "std::wstring", "std::u8string", "std::u16string", "std::u32string",
            "std::string_view", "std::wstring_view", "alloc::string::String", "&str", "str",
        )

        fun pointeeType(pointer: String): String = ownType(pointer.trim().removeSuffix("*"))

        /** C strings are text; any other pointer is drawn as the object it points at. */
        fun pointerKind(type: String): ValueKind =
            if (pointeeType(type) in CHAR_TYPES) ValueKind.TEXT else ValueKind.OBJECT

        fun builtinKind(type: String): ValueKind = when (ownType(type)) {
            "bool", "_Bool" -> ValueKind.BOOLEAN
            in CHAR_TYPES -> ValueKind.TEXT
            else -> ValueKind.NUMBER
        }

        val CHAR_TYPES = setOf("char", "signed char", "unsigned char", "wchar_t", "char8_t", "char16_t", "char32_t")
    }
}

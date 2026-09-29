package org.vidbg.enrich.cidr

import com.intellij.openapi.util.Key
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.jetbrains.cidr.execution.debugger.CidrDebugProcess
import com.jetbrains.cidr.execution.debugger.CidrStackFrame
import com.jetbrains.cidr.execution.debugger.backend.DebuggerDriver
import com.jetbrains.cidr.execution.debugger.backend.LLValue.TypeClass
import com.jetbrains.cidr.execution.debugger.backend.LLValueData
import com.jetbrains.cidr.execution.debugger.evaluation.CidrPhysicalValue
import org.vidbg.enrich.Located
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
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

    // A thread with no frame of the project's own code — an OS worker (Windows' TppWorkerThread)
    // or a runtime's — has nothing of the program's to show. CLion tells user code by the source file.
    override fun isRelevantStack(stack: XExecutionStack, frames: List<XStackFrame>): Boolean =
        frames.any { (it as? CidrStackFrame)?.isUserCode == true }

    // Thread + function, like the JVM's thread + method: CLion's own frame key is thread + depth,
    // which `main` and a function it steps into would share. A recursive call is its caller's scene.
    override fun sceneKeyOf(stack: XExecutionStack, frame: XStackFrame): Any? {
        val cidrFrame = frame as? CidrStackFrame ?: return null
        return cidrFrame.threadId to (cidrFrame.frame.function ?: return null)
    }

    /**
     * A pointer carries its target's address in its own value — free. Anything else with children
     * (struct, array, container) has no address in its data (GDB leaves [LLValueData] and the type
     * class without one), so it's found as `&(expr)`; for [roots], so is every other value, for its
     * own location. All of the batch's in one command, and as few evaluations as can be trusted: a
     * frame's locals from [rootAddresses], elements of an array from [elementAddresses].
     *
     * Any of these addresses in the program's static memory is then named ([symbolAt]): an object
     * there is a global or static variable's own memory, and a root there tells its [Storage]. Stack
     * and heap addresses never are, and cost nothing.
     *
     * A made-up value — a child of a pretty-printed one ([LLValueData.isSynthetic] marks the
     * printed value, not its children), like a map's `m[0]`, or anything below such a child — is
     * never evaluated: its expression isn't real C++, and evaluating it could run code in the
     * program (a map's operator[] inserts the key). It has no address to show; an object gets
     * [syntheticIdentity]. A pointer among them still points for free.
     */
    override fun locate(values: List<XValue>, parent: XValue?, roots: Boolean, onDone: (List<Located>) -> Unit) {
        val madeUp = (parent as? CidrPhysicalValue)?.let { it.getUserData(MADE_UP) == true || it.preparedData()?.isSynthetic == true } == true
        val identities = arrayOfNulls<ObjectIdentity>(values.size)
        val addresses = arrayOfNulls<Long>(values.size)
        val storages = arrayOfNulls<Storage>(values.size)
        fun done() = onDone(List(values.size) { i ->
            Located(identities[i], addresses[i]?.takeIf { roots }?.let(::hex), storages[i] ?: Storage.LOCAL)
        })
        val lookups = ArrayList<Int>()
        // Whether the evaluated address also is the value's identity: a struct's, not a pointer's own.
        val isObject = BooleanArray(values.size)
        // The object each value is or points to, and its type: what its identity is made of.
        val objectAt = arrayOfNulls<Long>(values.size)
        val objectType = arrayOfNulls<String>(values.size)
        var process: CidrDebugProcess? = null
        values.forEachIndexed { i, value ->
            val physical = value as? CidrPhysicalValue ?: return@forEachIndexed
            process = physical.process
            val data = physical.preparedData() ?: return@forEachIndexed
            val type = physical.getVar().type
            if (data.isPointer) {
                if (!data.isNullPointer && pointerKind(type) == ValueKind.OBJECT) {
                    objectAt[i] = addressOf(data)
                    objectType[i] = pointeeType(type)
                    // Unnamed for now, so the arrow stays even if naming it fails.
                    identities[i] = objectAt[i]?.let { identity(it, pointeeType(type)) }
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
            if (roots || isObject[i]) lookups += i
        }
        val owner = process ?: return done()
        // Static memory unknown yet (the first batch), or a pointer into it: a command is needed even with nothing to evaluate.
        val regions = owner.getUserData(STATIC_REGIONS)
        if (lookups.isEmpty() && regions != null && objectAt.none { it != null && regions.contains(it) }) return done()

        val context = values.first { it is CidrPhysicalValue } as CidrPhysicalValue
        val targets = lookups.map { values[it] as CidrPhysicalValue }
        owner.postCommand(CidrDebugProcess.DebuggerCommand { driver ->
            if (targets.isNotEmpty()) {
                val found = if (roots) rootAddresses(targets, driver) else elementAddresses(targets, driver)
                lookups.forEachIndexed { n, i ->
                    val address = found[n] ?: return@forEachIndexed
                    addresses[i] = address
                    if (isObject[i]) {
                        objectAt[i] = address
                        objectType[i] = ownType(targets[n].getVar().type)
                        identities[i] = identity(address, objectType[i]!!)
                    }
                }
            }
            val static = staticRegions(owner, driver)
            for (i in values.indices) {
                val at = objectAt[i]
                if (at != null && static.contains(at)) symbolAt(owner, driver, at, context)?.let { identities[i] = identity(at, objectType[i]!!, it) }
                if (!roots) continue
                // A root's own storage: only when the symbol there is the variable itself — a reference's
                // address is its referent's, which may well be some other global.
                val own = addresses[i]
                if (own != null && static.contains(own)) {
                    val symbol = symbolAt(owner, driver, own, context)
                    if (symbol?.name == (values[i] as? CidrPhysicalValue)?.getVar()?.name) storages[i] = symbol?.storage
                }
            }
        }).whenComplete { _, _ -> done() }
    }

    /**
     * The global or static variable at [address], when it starts there (`info symbol` — GDB's; on
     * LLDB it fails and nothing is named). Its [Storage] from its name: inside a function
     * (`bump()::calls`) a static local, drawn as a local; qualified by a type (`Counter::shared`,
     * `sizeof(Counter)` evaluates) a class's static member; else a global. An address inside a
     * variable (an element, a field) is its memory too — tinted, but not named after it.
     *
     * A symbol in static memory never moves: asked once per address per debug process.
     */
    private fun symbolAt(process: CidrDebugProcess, driver: DebuggerDriver, address: Long, context: CidrPhysicalValue): StaticSymbol? {
        val cache = symbolCache(process)
        if (cache.containsKey(address)) return cache[address]
        val answer = runCatching { driver.executeInterpreterCommand("info symbol ${hex(address)}") }.getOrNull()
        val match = answer?.lineSequence()?.firstOrNull()?.trim()?.let(SYMBOL::matchEntire)
        val symbol = match?.let {
            val name = it.groupValues[1]
            val qualifier = name.substringBeforeLast("::", "")
            val storage = when {
                '(' in name -> Storage.LOCAL
                qualifier.isNotEmpty() && isType(process, driver, qualifier, context) -> Storage.STATIC
                else -> Storage.GLOBAL
            }
            val startsHere = it.groupValues[2].isEmpty()
            StaticSymbol(if (startsHere) name else null, storage)
        }
        cache[address] = symbol
        return symbol
    }

    /** Whether [name] is a type (`sizeof` evaluates) rather than a namespace; once per name per debug process. */
    private fun isType(process: CidrDebugProcess, driver: DebuggerDriver, name: String, context: CidrPhysicalValue): Boolean =
        typeCache(process).getOrPut(name) { runCatching { context.createEvaluationContext(driver, null).evaluateData("sizeof($name)") }.isSuccess }

    /**
     * Where the program's static memory is: every allocated section that isn't code (`.data`,
     * `.bss`, `.rdata`, …) of every loaded module — the debugger's own module list, the same for
     * GDB and LLDB. Read once per debug process; a module loaded later isn't in it.
     */
    private fun staticRegions(process: CidrDebugProcess, driver: DebuggerDriver): StaticRegions {
        process.getUserData(STATIC_REGIONS)?.let { return it }
        val ranges = runCatching { driver.loadedModules }.getOrNull().orEmpty().flatMap { module ->
            runCatching { driver.getModuleSections(module) }.getOrNull().orEmpty()
                .filter { "ALLOC" in it.flags && "CODE" !in it.flags }
                .map { it.range.start.unsignedLongValue..it.range.endInclusive.unsignedLongValue }
        }
        return StaticRegions(ranges).also { process.putUserData(STATIC_REGIONS, it) }
    }

    /**
     * A frame's locals sit at fixed offsets from the frame's base, so the frame where it was last
     * time — the anchor — means they all are: they come from the frame's last read, and only the
     * anchor costs evaluations. Otherwise (recursion, another call of the function) all are
     * evaluated and remembered afresh. The debugger gives no frame address to key on directly.
     *
     * The anchor is two witnesses, both unchanged: the stack pointer, and the first variable. The
     * variable alone could be a static local or a global — the same address in every call; the
     * stack pointer alone could match another call's after an alloca. Neither is fooled by both.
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
        val sp = runCatching { addressOf(values[0].createEvaluationContext(driver, null).evaluateData("\$sp")) }.getOrNull()
        sp?.let { now[STACK_POINTER] = it }
        // Decided by the first value that can be remembered — unless the stack pointer already said no.
        var anchored: Boolean? = if (sp != null && last?.get(STACK_POINTER) == sp) null else false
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

    /** A global or static variable found at an address; [name] only when it starts there. */
    private class StaticSymbol(val name: String?, val storage: Storage)

    private class StaticRegions(private val ranges: List<LongRange>) {
        fun contains(address: Long): Boolean = ranges.any { address in it }
    }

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

        /** Not a variable name — `$` can't start one: the frame cache's entry for the stack pointer. */
        const val STACK_POINTER = "\$sp"

        /** Written once on the command thread, then read on any: an immutable list. */
        val STATIC_REGIONS = Key.create<StaticRegions>("vidbg.staticRegions")

        /** Command thread only, like the rest below: no locking. A null value: nothing there (a string literal). */
        val SYMBOLS = Key.create<HashMap<Long, StaticSymbol?>>("vidbg.symbols")
        val TYPES = Key.create<HashMap<String, Boolean>>("vidbg.types")

        fun symbolCache(process: CidrDebugProcess): HashMap<Long, StaticSymbol?> =
            process.getUserData(SYMBOLS) ?: HashMap<Long, StaticSymbol?>().also { process.putUserData(SYMBOLS, it) }

        fun typeCache(process: CidrDebugProcess): HashMap<String, Boolean> =
            process.getUserData(TYPES) ?: HashMap<String, Boolean>().also { process.putUserData(TYPES, it) }

        /** `globalNode in section .data of …` or `globalArr + 16 in section .data of …`; anything else names nothing. */
        val SYMBOL = Regex("""(.+?)(?: \+ (\d+))? in section \S+.*""")

        /**
         * `&(expression)` in [value]'s frame — its own expression by default; null for what has no
         * address (a register variable, a bit-field): no identity, no corner.
         */
        fun evaluateAddress(value: CidrPhysicalValue, driver: DebuggerDriver, expression: String = value.getEvaluationExpression(false)): Long? =
            runCatching { addressOf(value.createEvaluationContext(driver, null).evaluateData("&($expression)")) }.getOrNull()

        /** Filled once the value's presentation is computed — which is before any of this is asked. */
        fun CidrPhysicalValue.preparedData(): LLValueData? = if (isValueDataAvailable) getPreparedVarData() else null

        fun addressOf(data: LLValueData): Long? = runCatching { data.pointerAddress?.unsignedLongValue }.getOrNull()

        fun hex(address: Long): String = "0x" + java.lang.Long.toHexString(address)

        fun identity(address: Long, type: String, symbol: StaticSymbol? = null) =
            ObjectIdentity(address, type, label = hex(address), name = symbol?.name, storage = symbol?.storage ?: Storage.LOCAL)

        /** On a value: its expression is made up (see [locate]). Lives and dies with the value — one pause. */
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

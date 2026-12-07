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
import org.vidbg.snapshot.VariableSnapshot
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
        return cidrFrame.threadId to cidrFrame.frame.function
    }

    /**
     * A pointer carries its target's address in its own value — free. Anything else with children
     * (struct, array, container) has no address in its data (GDB leaves [LLValueData] and the type
     * class without one), so it's found as `&(expr)`; for [roots], so is every other value, for its
     * own location. LLDB gives every value's location with it ([knownAddress]): nothing to evaluate.
     * GDB's are all of the batch's in one command, and as few evaluations as can be trusted: a
     * frame's locals from [rootAddresses], elements of an array from [elementAddresses].
     *
     * Any of these addresses in the program's static memory is then named ([symbolAt]): an object
     * there is a global or static variable's own memory, and a root there tells its [Storage]. Stack
     * and heap addresses never are, and cost nothing.
     *
     * A made-up value — a child of a pretty-printed one ([LLValueData.isSynthetic] marks the
     * printed value, not its children), like a map's `m[0]`, or anything below such a child — is
     * never evaluated: its expression isn't real C++, and evaluating it could run code in the
     * program (a map's operator[] inserts the key). It has no address to show; an object is
     * identified by where the debugger says it lives (LLDB does), else gets [syntheticIdentity]. A
     * pointer among them still points for free.
     */
    override fun locate(values: List<XValue>, shown: List<VariableSnapshot>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) {
        val madeUp = (parent as? CidrPhysicalValue)?.let { it.getUserData(MADE_UP) == true || it.preparedData()?.isSynthetic == true } == true
        val identities = arrayOfNulls<ObjectIdentity>(values.size)
        val addresses = arrayOfNulls<Long>(values.size)
        val storages = arrayOfNulls<Storage>(values.size)
        fun done() = onDone(List(values.size) { i ->
            val own = addresses[i]?.takeIf { roots }
            // Its own memory, typed as a pointer to it would see it: `int* p = &x` finds `x` here.
            val self = own?.let { address -> (values[i] as? CidrPhysicalValue)?.let { identity(address, ownType(it.getVar().type)) } }
            Located(identities[i], own?.let(::hex), storages[i] ?: Storage.LOCAL, self)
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
                if (!data.isNullPointer) {
                    val target = addressOf(data)
                    val pointee = pointeeType(type)
                    // A C string's memory too, never read ([isOpaque]) nor named: the canvas links it
                    // to what's drawn there (`char* p = buf` — buf's card), else it stays just text.
                    if (pointerKind(type) == ValueKind.OBJECT) {
                        objectAt[i] = target
                        objectType[i] = pointee
                    }
                    // Unnamed for now, so the arrow stays even if naming it fails.
                    identities[i] = target?.let { identity(it, pointee) }
                }
            } else {
                isObject[i] = data.mayHaveChildren()
            }
            // Where it lives, when the debugger says so with the value — LLDB does, GDB doesn't: nothing to evaluate.
            val known = knownAddress(physical)
            if (known != null) {
                addresses[i] = known
                if (isObject[i]) {
                    objectAt[i] = known
                    objectType[i] = ownType(type)
                    identities[i] = identity(known, objectType[i]!!)
                }
            }
            if (madeUp) {
                // Passed down: its own children are read with it as their parent.
                physical.putUserData(MADE_UP, true)
                if (isObject[i] && known == null) identities[i] = syntheticIdentity(physical.process, physical.getEvaluationExpression(false), ownType(type))
                return@forEachIndexed
            }
            if (known == null && (roots || isObject[i])) lookups += i
        }
        val owner = process ?: return done()
        // Static memory unknown yet (the first batch), or an address in it to name: a command is needed even with nothing to evaluate.
        val regions = owner.getUserData(STATIC_REGIONS)
        if (lookups.isEmpty() && regions != null && !regions.containsAny(objectAt) && !(roots && regions.containsAny(addresses))) return done()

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
                if (at != null && static.contains(at)) symbolAt(owner, driver, at, context, objectType[i])?.let { identities[i] = identity(at, objectType[i]!!, it) }
                if (!roots) continue
                // A root's own storage: only when the symbol there is the variable itself — a reference's
                // address is its referent's, which may well be some other global.
                val own = addresses[i]
                val variable = (values[i] as? CidrPhysicalValue)?.getVar()
                if (own != null && variable != null && static.contains(own)) {
                    val symbol = symbolAt(owner, driver, own, context, ownType(variable.type))
                    if (symbol?.name == variable.name) storages[i] = symbol.storage
                }
            }
        }).whenComplete { _, _ -> done() }
    }

    /**
     * The global or static variable at [address] (GDB's `info symbol`, LLDB's `image lookup`), its
     * [Storage] by [storageOf]. Named only when it starts there: an address inside a variable (an
     * element, a field) is its memory too — tinted, but not named after it. [type]: what's expected
     * there (a pointer's target type), to recognize the right variable when GDB names a linker's
     * label instead.
     *
     * A symbol in static memory never moves: asked once per address per debug process.
     */
    private fun symbolAt(process: CidrDebugProcess, driver: DebuggerDriver, address: Long, context: CidrPhysicalValue, type: String?): StaticSymbol? {
        val cache = process.cache(SYMBOLS) { HashMap() }
        if (cache.containsKey(address)) return cache[address]
        val symbol = if (isLldb(process, driver)) lldbSymbolAt(process, driver, address, context) else gdbSymbolAt(process, driver, address, context, type)
        cache[address] = symbol
        return symbol
    }

    /**
     * `image lookup -v -a`: the symbol's range — whether the variable starts at [address] — and its
     * name, which from a PDB carries the type before it (`int Registry::shared`). No linker labels to
     * get around: LLDB names the symbol whose range holds the address. Only a variable counts — a
     * string literal has a symbol too (`` `string' ``), but no address to evaluate.
     */
    private fun lldbSymbolAt(process: CidrDebugProcess, driver: DebuggerDriver, address: Long, context: CidrPhysicalValue): StaticSymbol? {
        val answer = runCatching { driver.executeInterpreterCommand("image lookup -v -a ${hex(address)}") }.getOrNull() ?: return null
        val match = LLDB_SYMBOL.find(answer) ?: return null
        val name = withoutType(match.groupValues[2]).takeIf { hasDebugInfo(driver, it, context) } ?: return null
        return StaticSymbol(name.takeIf { match.groupValues[1].toULong(16).toLong() == address }, storageOf(process, driver, name, context))
    }

    private fun gdbSymbolAt(process: CidrDebugProcess, driver: DebuggerDriver, address: Long, context: CidrPhysicalValue, type: String?): StaticSymbol? {
        val answer = runCatching { driver.executeInterpreterCommand("info symbol ${hex(address)}") }.getOrNull()
        val match = answer?.lineSequence()?.firstOrNull()?.trim()?.let(SYMBOL::matchEntire)
        // A linker's label (`__data_start__`) can share the address with the variable GDB should have
        // named: only a name with debug info is the program's variable. Else one of the project's
        // own variables of the expected type is found there, if any.
        var name = match?.groupValues?.get(1)?.takeIf { hasDebugInfo(driver, it, context) }
        var startsHere = match?.groupValues?.get(2)?.isEmpty() == true
        if (name == null && type != null) {
            name = projectVariables(process, driver, type).firstOrNull { variableAddress(process, driver, it, context) == address }
            startsHere = name != null
        }
        return when {
            name != null -> StaticSymbol(name.takeIf { startsHere }, storageOf(process, driver, name, context))
            // Static memory all the same: tinted, unnamed — never named wrongly.
            match != null -> StaticSymbol(null, Storage.GLOBAL)
            else -> null
        }
    }

    /**
     * Which debugger [driver] is, once per debug process. By its class's name: neither driver class
     * is in the debugger API this is built against, and a language's own driver extends one of them.
     */
    private fun isLldb(process: CidrDebugProcess, driver: DebuggerDriver): Boolean = process.cache(LLDB) {
        generateSequence<Class<*>>(driver.javaClass) { it.superclass }.any { it.simpleName == "LLDBDriver" }
    }

    /**
     * A variable's [Storage] by its name: inside a function (`bump()::calls`, MSVC's
     * `` `void __cdecl bump(void)'::`2'::calls ``) a static local, drawn as a local; qualified by a
     * type (`Counter::shared`, `sizeof(Counter)` evaluates) a class's static member; else
     * (`globalNode`, `nm::rndskf`) a global.
     */
    private fun storageOf(process: CidrDebugProcess, driver: DebuggerDriver, name: String, context: CidrPhysicalValue): Storage {
        val qualifier = name.substringBeforeLast("::", "")
        return when {
            '(' in name -> Storage.LOCAL
            qualifier.isNotEmpty() && isType(process, driver, qualifier, context) -> Storage.STATIC
            else -> Storage.GLOBAL
        }
    }

    /** `&(name)`, once per name per debug process — only ever asked for the project's own variables. */
    private fun variableAddress(process: CidrDebugProcess, driver: DebuggerDriver, name: String, context: CidrPhysicalValue): Long? =
        process.cache(VARIABLE_ADDRESSES) { HashMap() }.getOrPut(name) { evaluateAddress(context, driver, name) ?: NO_ADDRESS }.takeIf { it != NO_ADDRESS }

    /**
     * Whether [name] is a variable with debug info: GDB types a linker's label `<data variable, no
     * debug info>`. One evaluation, asked once per address (its result is cached with the symbol).
     */
    private fun hasDebugInfo(driver: DebuggerDriver, name: String, context: CidrPhysicalValue): Boolean {
        val type = runCatching { context.createEvaluationContext(driver, null).evaluate("&($name)").type }.getOrNull() ?: return false
        return "no debug info" !in type
    }

    /**
     * The project's own variables of [type] with debug info (GDB's `info variables -n -q -t ^type$`),
     * declared in files under the project's root.
     * Only ever asked when GDB named a linker's label; once per type per debug process. Filtered by
     * type, as the whole list (every library's debug info) takes a second to print.
     */
    private fun projectVariables(process: CidrDebugProcess, driver: DebuggerDriver, type: String): List<String> =
        process.cache(PROJECT_VARIABLES) { HashMap() }.getOrPut(type) {
            val root = process.session.project.basePath?.replace('\\', '/') ?: return@getOrPut emptyList()
            val listing = runCatching { driver.executeInterpreterCommand("info variables -n -q -t ^${gdbRegex(type)}$") }.getOrNull().orEmpty()
            val names = ArrayList<String>()
            var inProject = false
            for (line in listing.lineSequence()) {
                if (line.startsWith("File ")) {
                    inProject = line.removePrefix("File ").removeSuffix(":").replace('\\', '/').startsWith(root, ignoreCase = true)
                    continue
                }
                if (inProject) DECLARATION.matchEntire(line.trim())?.let { names += it.groupValues[2] }
            }
            names
        }

    /**
     * Whether [name] is a type (`sizeof` gives a size) rather than a namespace; once per name per
     * debug process. A size, not just no exception: a failed evaluation may come back as data.
     */
    private fun isType(process: CidrDebugProcess, driver: DebuggerDriver, name: String, context: CidrPhysicalValue): Boolean =
        process.cache(TYPES) { HashMap() }.getOrPut(name) {
            val size = runCatching { context.createEvaluationContext(driver, null).evaluateData("sizeof($name)").value }.getOrNull()
            size?.trim()?.toLongOrNull()?.let { it > 0 } == true
        }

    /**
     * Where the program's static memory is: every data section (`.data`, `.bss`, `.rdata`, …) of
     * every loaded module — the debugger's own module list. GDB flags one `ALLOC` (and `.bss` only
     * that), LLDB `DATA`; code is `CODE` in both. Read once per debug process; a module loaded later
     * isn't in it.
     */
    private fun staticRegions(process: CidrDebugProcess, driver: DebuggerDriver): StaticRegions = process.cache(STATIC_REGIONS) {
        StaticRegions(runCatching { driver.loadedModules }.getOrNull().orEmpty().flatMap { module ->
            runCatching { driver.getModuleSections(module) }.getOrNull().orEmpty()
                .filter { ("ALLOC" in it.flags || "DATA" in it.flags) && "CODE" !in it.flags }
                .map { it.range.start.unsignedLongValue..it.range.endInclusive.unsignedLongValue }
        })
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
        val stackFrame = values[0].frame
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

    /** A string's children are its buffer and length: implementation, not structure. A C string's, its first character. */
    override fun isOpaque(value: XValue): Boolean {
        val type = (value as? CidrPhysicalValue)?.getVar()?.type ?: return false
        return isString(type) || type.trimEnd().endsWith('*') && pointerKind(type) == ValueKind.TEXT
    }

    /** A frame of a thread, by what the debugger tells of it: its depth and function. */
    private data class FrameKey(val threadId: Long, val index: Int, val function: String?)

    /** A global or static variable found at an address; [name] only when it starts there. */
    private class StaticSymbol(val name: String?, val storage: Storage)

    private class StaticRegions(private val ranges: List<LongRange>) {
        fun contains(address: Long): Boolean = ranges.any { address in it }
        fun containsAny(addresses: Array<Long?>): Boolean = addresses.any { it != null && contains(it) }
    }

    private companion object {
        /** Arrays shorter than this are evaluated element by element: it costs no more than confirming a stride. */
        const val LINEAR_MIN = 5

        /** The frames a process's locals were last found in; frames not shown for a while give way. */
        const val REMEMBERED_FRAMES = 64

        /**
         * The caches below, each per debug process — gone with it. Only touched on the debugger's
         * command thread (but [STATIC_REGIONS], written once there and then only read): no locking.
         * Inline: each use compiles to the lookup itself — no call, no lambda object.
         */
        inline fun <T : Any> CidrDebugProcess.cache(key: Key<T>, create: () -> T): T = getUserData(key) ?: create().also { putUserData(key, it) }

        val FRAME_ADDRESSES = Key.create<MutableMap<FrameKey, Map<String, Long>>>("vidbg.frameAddresses")

        fun frameCache(process: CidrDebugProcess): MutableMap<FrameKey, Map<String, Long>> = process.cache(FRAME_ADDRESSES) {
            object : LinkedHashMap<FrameKey, Map<String, Long>>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FrameKey, Map<String, Long>>) = size > REMEMBERED_FRAMES
            }
        }

        /** Not a variable name — `$` can't start one: the frame cache's entry for the stack pointer. */
        const val STACK_POINTER = "\$sp"

        /** Written once on the command thread, then read on any: an immutable list. */
        val STATIC_REGIONS = Key.create<StaticRegions>("vidbg.staticRegions")

        /** By address; a null value: nothing there (a string literal). */
        val SYMBOLS = Key.create<HashMap<Long, StaticSymbol?>>("vidbg.symbols")

        /** Whether the debugger is LLDB rather than GDB. */
        val LLDB = Key.create<Boolean>("vidbg.lldb")

        /** By qualifier: whether it's a type. */
        val TYPES = Key.create<HashMap<String, Boolean>>("vidbg.types")

        /** By type: the project's own variables of it. */
        val PROJECT_VARIABLES = Key.create<HashMap<String, List<String>>>("vidbg.projectVariables")

        /** By name; [NO_ADDRESS] when it has none. */
        val VARIABLE_ADDRESSES = Key.create<HashMap<String, Long>>("vidbg.variableAddresses")

        /** A variable whose address can't be evaluated: remembered too, so it isn't asked again. */
        const val NO_ADDRESS = -1L

        /** `globalNode in section .data of …` or `globalArr + 16 in section .data of …`; anything else names nothing. */
        val SYMBOL = Regex("""(.+?)(?: \+ (\d+))? in section \S+.*""")

        /** `Symbol: id = {0x41}, range = [0x7ff6da9c701c-0x7ff6da9c7020), name="int Registry::shared"` of `image lookup -v`. */
        val LLDB_SYMBOL = Regex("""Symbol: id = \{[^}]*}, range = \[0x([0-9a-fA-F]+)-0x[0-9a-fA-F]+\), name="([^"]*)"""")

        /**
         * A symbol's name without the type a PDB puts before it: after its last space outside
         * brackets (`int Registry::shared`, `struct Node * ptr`, `Foo<struct Bar>::x`). A name with
         * no type (DWARF's) has none.
         */
        fun withoutType(symbol: String): String {
            var depth = 0
            var start = 0
            symbol.forEachIndexed { i, c ->
                when (c) {
                    '<', '(', '[' -> depth++
                    '>', ')', ']' -> depth--
                    ' ' -> if (depth == 0) start = i + 1
                }
            }
            return symbol.substring(start)
        }

        /** [text] as a GDB regex matching itself: a type's `*`, `[`, `(` and the like escaped. */
        fun gdbRegex(text: String): String = text.replace(Regex("""[.\[\]()*+?^$|\\{}]"""), """\\$0""")

        /**
         * A line of `info variables`: `25:	Node globalNode;`, `9:	int nm::rndskf;`, `static const char x[3];` —
         * type, then the (qualified) name after a space, `*` or `&`. A template's member (`…<…>::id`) doesn't match: skipped.
         */
        val DECLARATION = Regex("""\d+:\s+(?:static\s+)?(.+?[\s*&])((?:[A-Za-z_]\w*::)*[A-Za-z_]\w*)(?:\[[^\]]*\])*;""")

        /**
         * `&(expression)` in [value]'s frame — its own expression by default; null for what has no
         * address (a register variable, a bit-field): no identity, no corner.
         */
        /**
         * Where [value] lives as the debugger gave it with the value — LLDB does, GDB leaves it out.
         * Not for a reference: `&(ref)` is its referent's address, and this may be the reference's own.
         */
        fun knownAddress(value: CidrPhysicalValue): Long? {
            val variable = value.getVar()
            return variable.address?.takeIf { it != 0L && it != -1L && !variable.type.trimEnd().endsWith('&') }
        }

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

        /**
         * What a pointer's type points at. The debugger gives a type only as its text — no target type
         * of a pointer — so it's read by the language's own syntax: C's `Node*`, Rust's prefixes.
         */
        fun pointeeType(pointer: String): String {
            val type = pointer.trim()
            val prefix = RUST_POINTERS.firstOrNull(type::startsWith)
            return ownType(if (prefix != null) type.substring(prefix.length) else type.removeSuffix("*"))
        }

        /** Longest first: `&mut ` before `&`. */
        val RUST_POINTERS = listOf("*mut ", "*const ", "&mut ", "&")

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

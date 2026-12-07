package org.vidbg.enrich.php

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.ProjectManager
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.jetbrains.php.debug.common.PhpDebugProcess
import com.jetbrains.php.lang.psi.elements.Function
import com.jetbrains.php.lang.psi.elements.Global
import org.vidbg.enrich.Located
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.enrich.ValueKind
import org.vidbg.snapshot.Join
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.snapshot.textOf
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * PHP over Xdebug (PhpStorm), by the debugger's public API alone: what a value is, it says in the
 * type it shows — a class's name for an object, `array[3]` for an array — but no address of
 * anything. PHP numbers every live object, though: `spl_object_id`, the `#3` of `var_dump`. That's
 * an object's identity, asked of the frame's evaluator for objects only, one evaluation for a whole
 * batch (a frame's locals, an object's properties). Arrays are values in PHP, not shared objects:
 * each path to one is its own card, no evaluation needed.
 *
 * Reaching a value to ask must run no code of the program's: a property is read from the object
 * cast to an array — its raw property table, whatever the visibility — so a magic `__get` is never called.
 *
 * Xdebug evaluates in the top frame only. A frame further down can't be asked — but while it's
 * down there, it isn't running: no variable of its own can come to hold another object. So its
 * variables keep the answers read while it was on top, kept per call (its depth from the stack's
 * bottom, and the frame's equality: file, function). Their objects' insides can still change under
 * the frames above: those aren't answered from memory, nor asked (the top frame would answer for a
 * variable of its own of the same name) — the core identifies them by path instead.
 */
class PhpValueEnricher : ValueEnricher {
    /** Where each value read so far is: the expression reaching it, for its children's. Dies with the values. */
    private val places: MutableMap<XValue, Place> = Collections.synchronizedMap(WeakHashMap())

    /** Per debug session (dies with it), per call: each of its variables' identity, when last read on top. */
    private val calls: MutableMap<XDebugSession, MutableMap<Any, MutableMap<String, ObjectIdentity>>> =
        Collections.synchronizedMap(WeakHashMap())

    /** Per frame — one pause's — its place in its session's stack, and where its roots live. */
    private val frames: MutableMap<XStackFrame, FrameAt> = Collections.synchronizedMap(WeakHashMap())
    private val storages: MutableMap<XStackFrame, (String) -> Storage> = Collections.synchronizedMap(WeakHashMap())

    override fun isApplicable(process: XDebugProcess): Boolean = process is PhpDebugProcess<*>

    override fun identityOf(value: XValue): ObjectIdentity? = null

    override fun locate(values: List<XValue>, shown: List<VariableSnapshot>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) {
        val at = frame?.let(::frameAt)
        val storageOf = if (roots && frame != null && at != null) storages.getOrPut(frame) { rootStorage(frame, at.session) } else { _ -> Storage.LOCAL }
        val identities = arrayOfNulls<ObjectIdentity>(values.size)
        val result = { onDone(List(values.size) { Located(identities[it], storage = storageOf(shown[it].name)) }) }
        if (frame == null || at == null) return result()
        val call = frame.equalityObject?.let { (at.size - at.depth) to it } ?: return result()
        if (at.depth != 0) {
            if (roots) callsOf(at.session)[call]?.let { known -> shown.forEachIndexed { i, s -> identities[i] = known[s.name] } }
            return result()
        }
        val base = parent?.let { places[it] ?: return result() }
        val known = if (roots) callsOf(at.session).getOrPut(call) { ConcurrentHashMap() } else null
        // What each is, by the type it shows: an array is placed now, an object asked its number.
        val objects = ArrayList<Int>()
        val access = arrayOfNulls<String>(values.size)
        shown.forEachIndexed { i, s ->
            // What it held before (an object, since become a number) mustn't outlive this read.
            known?.remove(s.name)
            val type = s.type.orEmpty()
            val composite = s.kind == ValueKind.OBJECT || s.kind == ValueKind.OTHER
            val isArray = composite && ARRAY.matches(type)
            val isObject = !isArray && s.kind == ValueKind.OBJECT && type.isNotEmpty()
            if (!isArray && !isObject) return@forEachIndexed
            val expression = accessOf(s.name, base) ?: return@forEachIndexed
            access[i] = expression
            if (isObject) {
                objects += i
            } else {
                places[values[i]] = Place(expression, isArray = true)
                // Per call and path: the same expression in another function is another array.
                identities[i] = ObjectIdentity(31L * call.hashCode() + expression.hashCode(), "array", label = "").also { known?.put(s.name, it) }
            }
        }
        val evaluator = frame.evaluator
        if (objects.isEmpty() || evaluator == null) return result()

        val chunks = objects.chunked(CHUNK)
        val join = Join<List<Long?>>(chunks.size) { answers ->
            chunks.forEachIndexed { c, chunk ->
                chunk.forEachIndexed { n, i ->
                    val id = answers[c].getOrNull(n) ?: return@forEachIndexed
                    places[values[i]] = Place(access[i]!!, isArray = false)
                    identities[i] = ObjectIdentity(id, shown[i].type.orEmpty(), label = "#$id").also { known?.put(shown[i].name, it) }
                }
            }
            result()
        }
        chunks.forEachIndexed { c, chunk -> ask(evaluator, frame, chunk.map { access[it]!! }) { join.put(c, it) } }
    }

    /**
     * [frame]'s place: its debug session, its depth from the top, its stack's size. PhpStorm's stack
     * hands out its very frame objects, top first — the frame is found among them. Remembered for the
     * frame (one pause's); null when it's in no PHP session's stack.
     */
    private fun frameAt(frame: XStackFrame): FrameAt? {
        frames[frame]?.let { return it }
        for (project in ProjectManager.getInstance().openProjects) {
            for (session in XDebuggerManager.getInstance(project).debugSessions) {
                if (session.debugProcess !is PhpDebugProcess<*>) continue
                val stack = session.suspendContext?.activeExecutionStack ?: continue
                val all = framesOf(stack)
                val depth = all.indexOfFirst { it === frame }
                if (depth >= 0) return FrameAt(session, depth, all.size).also { frames[frame] = it }
            }
        }
        return null
    }

    /**
     * Where a root variable of [frame] lives: everything at the script's top level (no function
     * around the line) and whatever its function binds with `global $x` is a global; `::`, a method
     * frame's static properties of its class, is static. Superglobals, there in every frame, aren't
     * tinted, nor is a function's `static $x` — a local that keeps its value, as in C++.
     */
    private fun rootStorage(frame: XStackFrame, session: XDebugSession): (String) -> Storage {
        val (main, bound) = scopeOf(frame, session)
        return { name ->
            when {
                name == "::" -> Storage.STATIC
                name.startsWith("\$_") || name == "\$GLOBALS" -> Storage.LOCAL
                main || name in bound -> Storage.GLOBAL
                else -> Storage.LOCAL
            }
        }
    }

    /**
     * Whether [frame] runs at the script's top level — no function around its line — and the
     * variables its function binds with `global` (not a closure's inside it), `$`-prefixed as Xdebug names them.
     */
    private fun scopeOf(frame: XStackFrame, session: XDebugSession): Pair<Boolean, Set<String>> {
        val position = frame.sourcePosition ?: return false to emptySet()
        return ReadAction.computeBlocking<Pair<Boolean, Set<String>>, RuntimeException> {
            val file = PsiManager.getInstance(session.project).findFile(position.file) ?: return@computeBlocking false to emptySet()
            val function = PsiTreeUtil.getParentOfType(file.findElementAt(position.offset), Function::class.java)
                ?: return@computeBlocking true to emptySet()
            false to PsiTreeUtil.findChildrenOfType(function, Global::class.java)
                .filter { PsiTreeUtil.getParentOfType(it, Function::class.java) == function }
                .flatMapTo(HashSet()) { global -> global.variables.map { "\$${it.name}" } }
        }
    }

    private fun callsOf(session: XDebugSession): MutableMap<Any, MutableMap<String, ObjectIdentity>> =
        synchronized(calls) { calls.getOrPut(session) { ConcurrentHashMap() } }

    /**
     * The `spl_object_id` of each of [expressions] — objects, by the type they show — in one
     * evaluation: `spl_object_id(e1) . ',' . spl_object_id(e2)`, no closure (PhpStorm's evaluator
     * refuses one using a variable of its own) and no `try` (refused too). Should one still fail —
     * an object gone since it was read — the batch is asked value by value: only that one stays unknown.
     */
    private fun ask(evaluator: XDebuggerEvaluator, frame: XStackFrame, expressions: List<String>, onDone: (List<Long?>) -> Unit) {
        val expression = expressions.joinToString(" . ',' . ") { "spl_object_id($it)" }
        val callback = object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(result: XValue) = result.textOf { text ->
                val ids = text.trim().removeSurrounding("\"").removeSurrounding("'").split(',').map { it.trim().toLongOrNull() }
                onDone(ids.takeIf { it.size == expressions.size } ?: List(expressions.size) { null })
            }

            override fun errorOccurred(errorMessage: String) {
                if (expressions.size == 1) return onDone(listOf(null))
                val join = Join<Long?>(expressions.size, onDone)
                expressions.forEachIndexed { n, single -> ask(evaluator, frame, listOf(single)) { join.put(n, it.single()) } }
            }
        }
        // PhpStorm's evaluator parses the expression into PSI first (to check it's safe to run):
        // that needs a read action, and this runs on whatever thread the values were read on.
        ReadAction.computeBlocking<Unit, RuntimeException> { evaluator.evaluate(expression, callback, frame.sourcePosition) }
    }

    private class Place(val expression: String, val isArray: Boolean)

    /** A frame's place: its debug session, its depth from the top, its stack's size. */
    private class FrameAt(val session: XDebugSession, val depth: Int, val size: Int)

    private companion object {
        /** Objects per evaluation: its answer — their numbers, a few digits each — is a string, which Xdebug cuts past its length limit. */
        const val CHUNK = 64

        /** The type PhpStorm shows an array with: its type, then its size — `array[3]`. */
        val ARRAY = Regex(""".*\[\d+]""")

        val VARIABLE = Regex("""\$[A-Za-z_\x80-￿][\w\x80-￿]*""")

        /** [stack]'s frames, top first — PhpStorm's hands them over at once. */
        fun framesOf(stack: XExecutionStack): List<XStackFrame> {
            val all = ArrayList<XStackFrame>()
            stack.computeStackFrames(0, object : XExecutionStack.XStackFrameContainer {
                override fun addStackFrames(stackFrames: List<XStackFrame>, last: Boolean) {
                    all += stackFrames
                }

                override fun errorOccurred(errorMessage: String) = Unit
            })
            return all
        }

        /**
         * A PHP expression reaching the value named [name], ending in `?? null` (see [ask]): a root by
         * its name (`$a`); an element by its key (`$a[0]`, `$a['k']`); a property from the object's
         * raw property table — the object cast to an array, whatever the visibility, no magic
         * `__get` — under the key that is its name, alone or after the `\0Class\0` or `\0*\0` a
         * private or protected one is kept under (found by `preg_grep`: no visibility to know). A
         * static property (`::x`) isn't in the object: null.
         */
        fun accessOf(name: String, base: Place?): String? {
            if (base == null) return name.takeIf(VARIABLE::matches)?.let { "$it ?? null" }
            val at = "(${base.expression})"
            if (base.isArray) return "$at[${if (name.toLongOrNull() != null) name else quote(name)}] ?? null"
            if (name.startsWith("::")) return null
            // A parent's private property is shown `*Parent*name`.
            val property = name.substringAfterLast('*')
            val table = "((array) $at)"
            return "$table[current(preg_grep('/(^|\\x00)' . preg_quote(${quote(property)}, '/') . '$/', array_keys($table)))] ?? null"
        }

        /** A double-quoted PHP string — `\0` can only be written in one: `\`, `"`, `$` escaped, a NUL as `\x00`. */
        fun quote(text: String): String = buildString {
            append('"')
            for (c in text) when (c) {
                '\\', '"', '$' -> append('\\').append(c)
                '\u0000' -> append("\\x00")
                else -> append(c)
            }
            append('"')
        }
    }
}

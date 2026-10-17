package org.vidbg.enrich.php

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.jetbrains.php.debug.common.PhpDebugProcess
import com.jetbrains.php.debug.common.PhpStackFrame
import com.jetbrains.php.debug.xdebug.dbgp.model.DbgpProperty
import com.jetbrains.php.debug.xdebug.debugger.XdebugValue
import com.jetbrains.php.lang.psi.elements.Function
import com.jetbrains.php.lang.psi.elements.Global
import org.vidbg.enrich.Located
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.Join
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * PHP over Xdebug (PhpStorm). Xdebug's record of each value tells what it is — an object of which
 * class, an array, or a scalar — but no address of anything. PHP numbers every live object, though:
 * `spl_object_id`, the `#3` of `var_dump`. That's an object's identity, asked of the frame's
 * evaluator for objects only, one evaluation for a whole batch (a frame's locals, an object's
 * properties). Arrays are values in PHP, not shared objects: each path to one is its own card, no
 * evaluation needed.
 *
 * Reaching a value to ask must run no code of the program's: a property is read from the object
 * cast to an array — its raw property table, whatever the visibility — so a magic `__get` is never called.
 *
 * Xdebug evaluates in the top frame only. A frame further down can't be asked — but while it's
 * down there, it isn't running: no variable of its own can come to hold another object. So its
 * variables keep the answers read while it was on top, kept per call ([PhpStackFrame.getEqualityObject]:
 * its depth from the stack's bottom, file, function). Their objects' insides can still change
 * under the frames above: those aren't answered from memory, nor asked (the top frame would answer
 * for a variable of its own of the same name) — the core identifies them by path instead.
 */
class PhpValueEnricher : ValueEnricher {
    /** Where each value read so far is: the expression reaching it, for its children's. Dies with the values. */
    private val places: MutableMap<XValue, Place> = Collections.synchronizedMap(WeakHashMap())

    /** Per debug process (dies with it), per call: each of its variables' identity, when last read on top. */
    private val calls: MutableMap<PhpDebugProcess<*>, MutableMap<Any, MutableMap<String, ObjectIdentity>>> =
        Collections.synchronizedMap(WeakHashMap())

    /** Per frame — one pause's — where its roots live: its variables, then its watches, ask alike. */
    private val storages: MutableMap<PhpStackFrame<*>, (String) -> Storage> = Collections.synchronizedMap(WeakHashMap())

    override fun isApplicable(process: XDebugProcess): Boolean = process is PhpDebugProcess<*>

    override fun identityOf(value: XValue): ObjectIdentity? = null

    override fun locate(values: List<XValue>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) {
        val shown = frame as? PhpStackFrame<*>
        val storageOf = if (roots && shown != null) storages.getOrPut(shown) { rootStorage(shown) } else { _ -> Storage.LOCAL }
        val identities = arrayOfNulls<ObjectIdentity>(values.size)
        val result = { onDone(List(values.size) { Located(identities[it], storage = storageOf(values[it].name())) }) }
        if (shown == null) return result()
        val call = callOf(shown) ?: return result()
        if (shown.depth != 0) {
            if (roots) callsOf(shown)[call]?.let { known -> values.forEachIndexed { i, value -> identities[i] = known[value.name()] } }
            return result()
        }
        val base = parent?.let { places[it] ?: return result() }
        val known = if (roots) callsOf(shown).getOrPut(call) { ConcurrentHashMap() } else null
        // Xdebug's record says what each is: an array is placed now, an object asked its number.
        val objects = ArrayList<Int>()
        val access = arrayOfNulls<String>(values.size)
        values.forEachIndexed { i, value ->
            // What it held before (an object, since become a number) mustn't outlive this read.
            known?.remove(value.name())
            val xdebug = value as? XdebugValue ?: return@forEachIndexed
            val record = recordOf(xdebug) ?: return@forEachIndexed
            val expression = (if (record.isObject || record.isArray) accessOf(xdebug, base) else null) ?: return@forEachIndexed
            access[i] = expression
            if (record.isObject) {
                objects += i
            } else {
                places[value] = Place(expression, isArray = true)
                // Per call and path: the same expression in another function is another array.
                identities[i] = ObjectIdentity(31L * call.hashCode() + expression.hashCode(), "array", label = "").also { known?.put(value.name(), it) }
            }
        }
        val evaluator = shown.evaluator
        if (objects.isEmpty() || evaluator == null) return result()

        val chunks = objects.chunked(CHUNK)
        val join = Join<List<Long?>>(chunks.size) { answers ->
            chunks.forEachIndexed { c, chunk ->
                chunk.forEachIndexed { n, i ->
                    val id = answers[c].getOrNull(n) ?: return@forEachIndexed
                    val type = recordOf(values[i] as XdebugValue)?.getClassName(CHARSET).orEmpty()
                    places[values[i]] = Place(access[i]!!, isArray = false)
                    identities[i] = ObjectIdentity(id, type, label = "#$id").also { known?.put(values[i].name(), it) }
                }
            }
            result()
        }
        chunks.forEachIndexed { c, chunk -> ask(evaluator, shown, chunk.map { access[it]!! }) { join.put(c, it) } }
    }

    /**
     * Where a root variable of [frame] lives: everything at the script's top level (`{main}`) and
     * whatever its function binds with `global $x` is a global; `::`, a method frame's static
     * properties of its class, is static. Superglobals, there in every frame, aren't tinted, nor is a
     * function's `static $x` — a local that keeps its value, as in C++.
     */
    private fun rootStorage(frame: PhpStackFrame<*>): (String) -> Storage {
        val main = frame.functionName == "{main}"
        val bound = if (main) emptySet() else globalsBoundIn(frame)
        return { name ->
            when {
                name == "::" -> Storage.STATIC
                name.startsWith("\$_") || name == "\$GLOBALS" -> Storage.LOCAL
                main || name in bound -> Storage.GLOBAL
                else -> Storage.LOCAL
            }
        }
    }

    /** The variables [frame]'s own function binds with `global` (not a closure's inside it), `$`-prefixed as Xdebug names them. */
    private fun globalsBoundIn(frame: PhpStackFrame<*>): Set<String> {
        val position = frame.sourcePosition ?: return emptySet()
        val project = frame.debugProcess.session.project
        return ReadAction.computeBlocking<Set<String>, RuntimeException> {
            val file = PsiManager.getInstance(project).findFile(position.file) ?: return@computeBlocking emptySet()
            val function = PsiTreeUtil.getParentOfType(file.findElementAt(position.offset), Function::class.java)
                ?: return@computeBlocking emptySet()
            PsiTreeUtil.findChildrenOfType(function, Global::class.java)
                .filter { PsiTreeUtil.getParentOfType(it, Function::class.java) == function }
                .flatMapTo(HashSet()) { global -> global.variables.map { "\$${it.name}" } }
        }
    }

    private fun callsOf(frame: PhpStackFrame<*>): MutableMap<Any, MutableMap<String, ObjectIdentity>> =
        synchronized(calls) { calls.getOrPut(frame.debugProcess) { ConcurrentHashMap() } }

    /**
     * The `spl_object_id` of each of [expressions] — objects, as Xdebug's record says — in one
     * evaluation: `spl_object_id(e1) . ',' . spl_object_id(e2)`, no closure (PhpStorm's evaluator
     * refuses one using a variable of its own) and no `try` (refused too). Should one still fail —
     * an object gone since its record was read — the batch is asked value by value: only that one
     * stays unknown.
     */
    private fun ask(evaluator: XDebuggerEvaluator, frame: XStackFrame, expressions: List<String>, onDone: (List<Long?>) -> Unit) {
        val expression = expressions.joinToString(" . ',' . ") { "spl_object_id($it)" }
        val callback = object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(result: XValue) {
                val text = (result as? XdebugValue)?.value?.value()?.removeSurrounding("\"")?.removeSurrounding("'")
                val ids = text?.split(',')?.map { it.toLongOrNull() }
                onDone(ids?.takeIf { it.size == expressions.size } ?: List(expressions.size) { null })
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

    private companion object {
        // Not an XNamedValue: Xdebug's values carry their names themselves.
        fun XValue.name(): String = (this as? XdebugValue)?.name.orEmpty()

        /**
         * Which call [frame] is, the same from pause to pause while it lasts: its depth from the
         * stack's bottom, and the frame's own equality (file, function). PhpStorm's equality has a
         * depth from the bottom too, but never filled in (-1): a recursive call's frames would share it.
         * The stack's size is its list of frames, already read — handed over at once.
         */
        fun callOf(frame: PhpStackFrame<*>): Any? {
            val equality = frame.equalityObject ?: return null
            var size = -1
            frame.debugProcess.session.suspendContext?.activeExecutionStack?.computeStackFrames(0, object : XExecutionStack.XStackFrameContainer {
                override fun addStackFrames(stackFrames: List<XStackFrame>, last: Boolean) {
                    size = maxOf(size, 0) + stackFrames.size
                }

                override fun errorOccurred(errorMessage: String) = Unit
            })
            return if (size < 0) equality else (size - frame.depth) to equality
        }

        /** Objects per evaluation: its answer — their numbers, a few digits each — is a string, which Xdebug cuts past its length limit. */
        const val CHUNK = 64

        /** What Xdebug's record decodes a class name with, when it came base64-encoded. */
        const val CHARSET = "UTF-8"

        val VARIABLE = Regex("""\$[A-Za-z_\x80-￿][\w\x80-￿]*""")

        /**
         * A PHP expression reaching [value], ending in `?? null` (see [ask]): a root by its name
         * (`$a`); an element by its key (`$a[0]`, `$a['k']`); a property as an object cast to an
         * array lists it — the raw property table, whatever the visibility, no magic `__get`: by its
         * name if public, `\0*\0name` if protected, `\0Class\0name` if private to Class (its own, or
         * the parent Xdebug names it after: `*Parent*name`).
         */
        fun accessOf(value: XdebugValue, base: Place?): String? {
            if (base == null) return value.name.takeIf(VARIABLE::matches)?.let { "$it ?? null" }
            val name = value.shortName
            val at = "(${base.expression})"
            if (base.isArray) return "$at[${if (name.toLongOrNull() != null) name else quote(name)}] ?? null"
            val facet = facetOf(value)
            if (name.startsWith("::") || "static" in facet) return null // a static property: not in the object
            val property = name.substringAfterLast('*')
            val key = when {
                "private" in facet -> {
                    val owner = name.takeIf { it.startsWith('*') && it.indexOf('*', 1) > 0 }?.substring(1)?.substringBefore('*')
                    "\u0000${owner ?: value.myParentClassName ?: return null}\u0000$property"
                }
                "protected" in facet -> "\u0000*\u0000$property"
                else -> property
            }
            return "((array) $at)[${quote(key)}] ?? null"
        }

        /**
         * Xdebug's record of the value — what it is, its class, a property's visibility. Private to
         * PhpStorm's value; null if unreadable, and then the value goes unidentified.
         */
        private val PROPERTY = runCatching { XdebugValue::class.java.getDeclaredField("myProperty").apply { isAccessible = true } }.getOrNull()

        fun recordOf(value: XdebugValue): DbgpProperty? = runCatching { PROPERTY?.get(value) as? DbgpProperty }.getOrNull()

        fun facetOf(value: XdebugValue): String = runCatching { recordOf(value)?.facet }.getOrNull().orEmpty()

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

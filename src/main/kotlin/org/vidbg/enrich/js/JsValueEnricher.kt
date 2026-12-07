package org.vidbg.enrich.js

import com.intellij.javascript.debugger.JavaScriptDebugProcess
import com.intellij.openapi.util.Key
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebuggerBundle
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueGroup
import org.jetbrains.debugger.ScopeVariablesGroup
import org.jetbrains.debugger.VariableView
import org.jetbrains.debugger.values.ValueType
import org.jetbrains.wip.WipObject
import org.jetbrains.wip.WipVm
import org.jetbrains.concurrency.Promise
import org.jetbrains.wip.protocol.runtime.CallArgument
import org.jetbrains.wip.protocol.runtime.CallFunctionOn
import org.vidbg.enrich.Located
import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueEnricher
import org.vidbg.snapshot.VariableSnapshot
import org.vidbg.enrich.ValueKind

/**
 * JavaScript / TypeScript (WebStorm and the like, over V8's inspector protocol). A frame's
 * variables come as its scopes — Local, Closure, Module, Global; the Global scope (and a
 * library's) is the runtime's own: all of `globalThis`, hundreds of built-ins. One card, read once
 * expanded — as the IDE keeps it collapsed. So is every object's prototype.
 *
 * An object's identity is a number of our own: V8 tells no address, the protocol's object ids are
 * handles (a new one per pause), and its heap object ids exist only once a heap snapshot or
 * allocation tracking — both heavy — has numbered the heap. So a `WeakMap` in the program, held
 * by our own handle (no global of the program's touched, nothing kept alive), numbers each object
 * the first time it's asked: the same object, the same number, for the whole session. A primitive
 * has none: it's a value, not an object in the heap.
 */
class JsValueEnricher : ValueEnricher {
    override fun isApplicable(process: XDebugProcess): Boolean = process is JavaScriptDebugProcess<*>

    override fun identityOf(value: XValue): ObjectIdentity? = null

    /** A batch's objects numbered in one call — one trip for all. */
    override fun locate(values: List<XValue>, shown: List<VariableSnapshot>, parent: XValue?, roots: Boolean, frame: XStackFrame?, onDone: (List<Located>) -> Unit) {
        val objects = ArrayList<Int>()
        val handles = ArrayList<String>()
        var vm: WipVm? = null
        values.forEachIndexed { i, value ->
            val view = value as? VariableView ?: return@forEachIndexed
            val obj = view.getValue() as? WipObject ?: return@forEachIndexed
            if (obj.type !in OBJECTS) return@forEachIndexed
            val handle = obj.refId ?: return@forEachIndexed
            vm = vm ?: view.vm as? WipVm
            objects += i
            handles += handle
        }
        val owner = vm
        if (owner == null) return onDone(values.map { Located(null) })
        fun done(ids: List<Long>?) {
            val identities = arrayOfNulls<ObjectIdentity>(values.size)
            ids?.forEachIndexed { n, id ->
                if (id <= 0) return@forEachIndexed
                val i = objects[n]
                val type = ((values[i] as VariableView).getValue() as WipObject).className.orEmpty()
                identities[i] = ObjectIdentity(id, type, label = "@$id")
            }
            onDone(identities.map { Located(it) })
        }
        numbering(owner, handles.first()).onProcessed { map ->
            if (map == null) return@onProcessed done(null)
            val call = CallFunctionOn(
                functionDeclaration = NUMBER,
                objectId = map,
                arguments = handles.map { CallArgument(objectId = it) },
                silent = true,
                returnByValue = true,
            )
            owner.commandProcessor.send(call).onProcessed { result ->
                val text = result?.takeIf { it.exceptionDetails == null }?.result()?.value() as? String
                done(text?.split(',')?.map { it.toLongOrNull() ?: 0L }?.takeIf { it.size == handles.size })
            }
        }
    }

    /**
     * The VM's numbering `WeakMap`: made once, on the first object asked about (any will do — it only
     * lends its context), in our own object group, which the IDE never releases: it lives as long as
     * the debugged program. Null if it couldn't be made.
     */
    private fun numbering(vm: WipVm, anyObject: String): Promise<String?> = synchronized(NUMBERING) {
        vm.getUserData(NUMBERING) ?: vm.commandProcessor
            .send(CallFunctionOn(functionDeclaration = MAKE, objectId = anyObject, objectGroup = GROUP, silent = true))
            .then { it.takeIf { r -> r.exceptionDetails == null }?.result()?.objectId }
            .also { vm.putUserData(NUMBERING, it) }
    }

    /** By the value's own type from the protocol, not its text. */
    override fun kindOf(value: XValue): ValueKind = when ((value as? VariableView)?.getValue()?.type) {
        ValueType.NUMBER, ValueType.BIGINT -> ValueKind.NUMBER
        ValueType.BOOLEAN -> ValueKind.BOOLEAN
        ValueType.STRING -> ValueKind.TEXT
        ValueType.NULL, ValueType.UNDEFINED -> ValueKind.NULL
        ValueType.ARRAY -> ValueKind.ARRAY
        ValueType.OBJECT, ValueType.FUNCTION, ValueType.NODE -> ValueKind.OBJECT
        else -> ValueKind.OTHER
    }

    /**
     * The Global scope, and a library's: told by the name the debugger gives the scope group — from
     * the platform's own bundle, so in any language the IDE speaks. The scope object behind the group
     * is the platform's internal business.
     */
    override fun isCollapsedScope(group: XValueGroup): Boolean = group is ScopeVariablesGroup && group.name in RUNTIME_SCOPES

    /**
     * An object's prototype — every object has one, and its chain ends in the runtime's own
     * (`Object.prototype`, `Function.prototype`: dozens of built-ins). A card to expand, read only then.
     */
    override fun isDeferred(value: XValue): Boolean = (value as? VariableView)?.variableName in PROTOTYPE

    private companion object {
        /** The Global and library scopes' group names, as the debugger names them. */
        val RUNTIME_SCOPES: Set<String> by lazy { setOf(XDebuggerBundle.message("scope.global"), XDebuggerBundle.message("scope.library")) }

        /** How V8's inspector names the slot (`[[Prototype]]`), and the accessor older runtimes list. */
        val PROTOTYPE = setOf("[[Prototype]]", "__proto__")

        /** What can be a WeakMap's key: an object, not a primitive (a symbol among them). */
        val OBJECTS = setOf(ValueType.OBJECT, ValueType.ARRAY, ValueType.FUNCTION, ValueType.NODE)

        /** On a VM: the handle of its numbering map, once made. */
        val NUMBERING = Key.create<Promise<String?>>("vidbg.numbering")

        /** Our object group: the IDE releases its own groups each pause, never this one. */
        const val GROUP = "vidbg"

        const val MAKE = "function(){return new WeakMap()}"

        /**
         * Called on the map, the objects as arguments: each one's number, given on first sight —
         * comma-separated (a string comes back by value as is). Plain loops and operators only: a
         * prototype method the program replaced (Array's `map`, `join`) is never called. 0 for what
         * can't be a key.
         */
        const val NUMBER = "function(){var m=this,s='';for(var i=0;i<arguments.length;i++){var o=arguments[i],n=0;" +
            "try{n=m.get(o);if(n===undefined){n=m.n=(m.n||0)+1;m.set(o,n)}}catch(e){n=0}s+=(i?',':'')+n}return s}"
    }
}

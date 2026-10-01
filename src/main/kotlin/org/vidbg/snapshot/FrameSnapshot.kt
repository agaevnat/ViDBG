package org.vidbg.snapshot

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueContainer
import com.intellij.xdebugger.frame.XValueGroup
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.impl.ui.XDebuggerUIConstants
import org.vidbg.enrich.GlobalDeclaration
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueEnricher
import org.vidbg.enrich.ValueKind
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon

/**
 * A resolved value plus the live [xValue] behind it, kept so it can be expanded further. The
 * XValue belongs to the pause it was read in; after a resume it must not be used again.
 */
class Resolved(val snapshot: VariableSnapshot, val xValue: XValue?)

/**
 * Children of a container (a frame's locals, an object's fields), pulled lazily on demand — same
 * expand model real debuggers use. Also expands any groups the debugger attaches (e.g. Java's
 * "Static" group for the current frame's class), flattened in with [VariableSnapshot.scope] set to
 * the group name. [roots]: these are root variables (a frame's locals) — see [ValueEnricher.locate].
 */
fun XValueContainer.collectVariables(enricher: ValueEnricher?, roots: Boolean = false, onDone: (List<Resolved>) -> Unit) {
    collectScoped(enricher, scope = null, parent = this as? XValue, roots, onDone)
}

/**
 * Evaluates [declarations] through the frame's own evaluator — plain XDebugger API, no
 * per-language code. Constants already read this session ([GlobalDeclaration.isConstant]) come
 * from [constants] instead of being evaluated again; newly read ones are added to it.
 */
fun XStackFrame.collectGlobals(
    declarations: List<GlobalDeclaration>,
    enricher: ValueEnricher?,
    constants: MutableMap<String, VariableSnapshot>,
    onDone: (List<Resolved>) -> Unit,
) {
    val evaluator = evaluator
    val position = sourcePosition
    // A cached constant is always a primitive: nothing to expand, so no XValue is needed for it.
    fun cached(declaration: GlobalDeclaration) = constants[declaration.key]?.let { Resolved(it, null) }

    val pending = declarations.filterNot { it.isConstant && it.key in constants }
    if (pending.isEmpty() || evaluator == null || position == null) {
        onDone(declarations.mapNotNull(::cached))
        return
    }

    val join = Join<Pair<String, XValue>?>(pending.size) { evaluated ->
        resolveValues(evaluated.filterNotNull(), enricher, "Globals", parent = null, roots = true) { fresh ->
            val byName = fresh.associateBy { it.snapshot.name }
            // Where each lives is what its declaration says: an evaluated expression can't tell a static field from a global.
            val freshByName = pending.mapNotNull { declaration ->
                byName[declaration.displayName]?.let { declaration.displayName to Resolved(it.snapshot.copy(storage = declaration.storage), it.xValue) }
            }.toMap()
            for (declaration in pending) {
                if (declaration.isConstant) freshByName[declaration.displayName]?.let { constants[declaration.key] = it.snapshot }
            }
            onDone(declarations.mapNotNull { freshByName[it.displayName] ?: cached(it) })
        }
    }

    pending.forEachIndexed { index, declaration ->
        evaluator.evaluate(declaration.expression, object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(value: XValue) = join.put(index, declaration.displayName to value)
            override fun errorOccurred(errorMessage: String) = join.put(index, null)
        }, position)
    }
}

/**
 * [XCompositeNode.addChildren] can be called several times with partial batches before the
 * final one (`last = true`) — each call's list is only that batch, not the cumulative set, so
 * entries/groups are accumulated across calls. And for a big array or collection the final
 * batch never comes: the platform stops at its child limit with [XCompositeNode.tooManyChildren]
 * and waits for a "load more" click, so that counts as the end too.
 */
private fun XValueContainer.collectScoped(
    enricher: ValueEnricher?,
    scope: String?,
    parent: XValue?,
    roots: Boolean,
    onDone: (List<Resolved>) -> Unit,
) {
    val allEntries = mutableListOf<Pair<String, XValue>>()
    val allGroups = mutableListOf<XValueGroup>()
    val finished = AtomicBoolean()

    fun finish() {
        if (!finished.compareAndSet(false, true)) return
        // Slot 0 is this container's own entries, then one slot per group — fixed order,
        // whatever order the async parts actually finish in.
        val join = Join<List<Resolved>>(1 + allGroups.size) { onDone(it.flatten()) }
        resolveValues(allEntries.toList(), enricher, scope, parent, roots) { join.put(0, it) }
        allGroups.toList().forEachIndexed { index, group ->
            // A group is only a heading: its values are still the parent's.
            group.collectScoped(enricher, group.name, parent, roots) { join.put(index + 1, it) }
        }
    }

    fun fail() {
        if (finished.compareAndSet(false, true)) onDone(emptyList())
    }

    computeChildren(object : XCompositeNode {
        override fun addChildren(children: XValueChildrenList, last: Boolean) {
            if (finished.get()) return
            // A blank name is the platform's placeholder message ("No fields to display"), not a value.
            for (i in 0 until children.size()) {
                val name = children.getName(i)
                if (name.isNotBlank()) allEntries += name to children.getValue(i)
            }
            allGroups += children.topGroups
            allGroups += children.bottomGroups
            if (last) finish()
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun tooManyChildren(remaining: Int) = finish()
        override fun tooManyChildren(remaining: Int, addNextChildren: Runnable) = finish()
        override fun setAlreadySorted(alreadySorted: Boolean) = Unit
        override fun setErrorMessage(errorMessage: String) = fail()
        override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) = fail()
        override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) = Unit
    })
}

/**
 * How long a value may stay at the platform's "Collecting data…" placeholder before the
 * placeholder itself is taken — a renderer that never reports back mustn't hold up the frame.
 */
private const val PLACEHOLDER_WAIT_MS = 2000L

/**
 * [XValue.computePresentation] may report several times: renderers that evaluate code (a
 * collection's size, toString) first report the platform's "Collecting data…" placeholder and
 * the real text later, with no "final" flag either way. So the placeholder is skipped and the
 * next report taken; a later one still overwrites it while other values are pending.
 */
private fun resolveValues(
    entries: List<Pair<String, XValue>>,
    enricher: ValueEnricher?,
    scope: String?,
    parent: XValue?,
    roots: Boolean,
    onDone: (List<Resolved>) -> Unit,
) {
    val join = Join<Resolved>(entries.size) { resolved ->
        if (enricher == null) return@Join onDone(resolved)
        enricher.locate(entries.map { it.second }, parent, roots) { located ->
            onDone(resolved.mapIndexed { i, it ->
                val found = located[i]
                if (found.identity == null && found.address == null && found.storage == Storage.LOCAL && found.self == null) it
                else Resolved(
                    it.snapshot.copy(identity = found.identity, address = found.address, storage = found.storage, self = found.self),
                    it.xValue,
                )
            })
        }
    }
    val placeholder = XDebuggerUIConstants.getCollectingDataMessage()

    entries.forEachIndexed { index, (name, xValue) ->
        val settled = AtomicBoolean()
        var fallbackScheduled = false
        // Asked once, whichever needs it first — the presentation (is it text?) or the snapshot. Its
        // type never changes between a value's reports, and on the JVM each ask is a JDI call.
        val kind by lazy { enricher?.kindOf(xValue) ?: ValueKind.OTHER }

        fun resolved(type: String?, value: String) = Resolved(
            VariableSnapshot(name, type ?: enricher?.typeOf(xValue), value, scope, identity = null, kind = kind),
            xValue,
        )

        // hasChildren isn't taken: the JVM reports it asynchronously too, and the graph scan
        // decides what to expand by identity instead.
        fun put(type: String?, value: String) {
            if (value.contains(placeholder)) {
                if (fallbackScheduled) return
                fallbackScheduled = true
                AppExecutorUtil.getAppScheduledExecutorService().schedule({
                    if (settled.compareAndSet(false, true)) join.put(index, resolved(type, value))
                }, PLACEHOLDER_WAIT_MS, TimeUnit.MILLISECONDS)
                return
            }
            settled.set(true)
            join.put(index, resolved(type, value))
        }

        xValue.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) =
                put(type, value)

            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                val text = StringBuilder()
                // A text value's own string, apart from whatever surrounds it (a C string's pointer: `0x7ff… "world"`).
                val string = StringBuilder()
                presentation.renderValue(object : XValuePresentation.XValueTextRenderer {
                    override fun renderValue(value: String) { text.append(value) }
                    override fun renderStringValue(value: String) { text.append(value); string.append(value) }
                    override fun renderNumericValue(value: String) { text.append(value) }
                    override fun renderKeywordValue(value: String) { text.append(value) }
                    override fun renderValue(value: String, key: TextAttributesKey) { text.append(value) }
                    override fun renderStringValue(value: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) {
                        text.append(value)
                        string.append(value)
                    }
                    override fun renderComment(comment: String) = Unit
                    override fun renderSpecialSymbol(symbol: String) { text.append(symbol) }
                    override fun renderError(error: String) { text.append(error) }
                })
                val isText = string.isNotEmpty() && kind == ValueKind.TEXT
                put(presentation.type, if (isText) string.toString() else text.toString())
            }

            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
        }, XValuePlace.TREE)
    }
}

package org.vidbg.snapshot

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XNamedValue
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
import org.vidbg.enrich.FormattedEntry
import org.vidbg.enrich.GlobalDeclaration
import org.vidbg.enrich.ObjectIdentity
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
 * A value's children the debugger listed only partly come back whole ([ValueEnricher.hiddenChildren]).
 * [path]: where this container is ([pathOf]) — its children's identities when no adapter gives any.
 */
fun XValueContainer.collectVariables(
    enricher: ValueEnricher?,
    roots: Boolean = false,
    path: Long = 0,
    frame: XStackFrame? = this as? XStackFrame,
    onDone: (List<Resolved>) -> Unit,
) {
    val parent = this as? XValue
    collectScoped(enricher, scope = null, parent, roots, path, frame) { found, complete ->
        if (enricher == null || parent == null) return@collectScoped onDone(found)
        enricher.hiddenChildren(parent, found.map { it.snapshot.name }, complete) { hidden ->
            onDone(if (hidden.isEmpty()) found else withHidden(found, hidden))
        }
    }
}

/** [hidden] slotted in among [found] by index when all are numbered elements (`0`, `1`, …), else appended. */
private fun withHidden(found: List<Resolved>, hidden: List<FormattedEntry>): List<Resolved> {
    val all = found + hidden.map {
        Resolved(VariableSnapshot(it.name, it.type, it.value, scope = null, identity = it.identity, kind = it.kind), xValue = null)
    }
    return if (all.all { it.snapshot.name.toIntOrNull() != null }) all.sortedBy { it.snapshot.name.toInt() } else all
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
    // A cached constant is always a primitive: nothing to expand, so no XValue is needed for it.
    fun cached(declaration: GlobalDeclaration) = constants[declaration.key]?.let { Resolved(it, null) }

    val pending = declarations.filterNot { it.isConstant && it.key in constants }
    val expressions = pending.map { XDebuggerUtil.getInstance().createExpression(it.expression, null, null, EvaluationMode.EXPRESSION) }
    val evaluating = pending.isNotEmpty() && evaluateEach(expressions) { evaluated ->
        val values = pending.indices.mapNotNull { i -> evaluated[i].value?.let { pending[i].displayName to it } }
        resolveValues(values, enricher, "Globals", parent = null, roots = true, GLOBALS_PATH, this) { fresh ->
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
    if (!evaluating) onDone(declarations.mapNotNull(::cached))
}

/**
 * The IDE's watch [expressions], evaluated in this frame like the Watches view does — each a root
 * card, named by its text. One the debugger can't evaluate shows its error, as the view does.
 * [path]: the frame's ([pathOf]) — a watch of a local is that local.
 */
fun XStackFrame.collectWatches(expressions: List<XExpression>, enricher: ValueEnricher?, path: Long, onDone: (List<Resolved>) -> Unit) {
    val evaluating = expressions.isNotEmpty() && evaluateEach(expressions) { evaluated ->
        val values = expressions.indices.mapNotNull { i -> evaluated[i].value?.let { expressions[i].expression to it } }
        resolveValues(values, enricher, WATCHES, parent = null, roots = true, path, this) { fresh ->
            var next = 0
            onDone(expressions.indices.map { i ->
                val error = evaluated[i].error
                if (error == null) fresh[next++]
                else Resolved(VariableSnapshot(expressions[i].expression, type = null, value = error, scope = WATCHES, identity = null), xValue = null)
            })
        }
    }
    if (!evaluating) onDone(emptyList())
}

private const val WATCHES = "Watches"

/** An expression's result: its value, or the debugger's error. */
private class Evaluated(val value: XValue?, val error: String?)

/**
 * Each of [expressions] evaluated through the frame's own evaluator — plain XDebugger API, any
 * language. [onDone] once, with the results in order. False, and no [onDone], when the frame can't
 * evaluate at all.
 *
 * In a read action: an evaluator may parse the expression into PSI before sending it (PhpStorm's
 * checks it's safe to run), and that takes one — on the EDT too, where a timer's tick has none.
 * Only the sending is held under it; the results come back on their own.
 */
private fun XStackFrame.evaluateEach(expressions: List<XExpression>, onDone: (List<Evaluated>) -> Unit): Boolean {
    val evaluator = evaluator ?: return false
    val position = sourcePosition ?: return false
    val join = Join(expressions.size, onDone)
    ReadAction.computeBlocking<Unit, RuntimeException> {
        expressions.forEachIndexed { index, expression ->
            evaluator.evaluate(expression, object : XDebuggerEvaluator.XEvaluationCallback {
                override fun evaluated(value: XValue) = join.put(index, Evaluated(value, null))
                override fun errorOccurred(errorMessage: String) = join.put(index, Evaluated(null, errorMessage))
            }, position)
        }
    }
    return true
}

/**
 * [XCompositeNode.addChildren] can be called several times with partial batches before the
 * final one (`last = true`) — each call's list is only that batch, not the cumulative set, so
 * entries/groups are accumulated across calls. And for a big array or collection the final
 * batch never comes: the platform stops at its child limit with [XCompositeNode.tooManyChildren]
 * and waits for a "load more" click, so that counts as the end too — an incomplete one: [onDone]'s
 * `complete` is false then.
 */
private fun XValueContainer.collectScoped(
    enricher: ValueEnricher?,
    scope: String?,
    parent: XValue?,
    roots: Boolean,
    path: Long,
    frame: XStackFrame?,
    onDone: (List<Resolved>, complete: Boolean) -> Unit,
) {
    val allEntries = mutableListOf<Pair<String, XValue>>()
    val allGroups = mutableListOf<XValueGroup>()
    val finished = AtomicBoolean()

    fun finish(complete: Boolean) {
        if (!finished.compareAndSet(false, true)) return
        // Slot 0 is this container's own entries, then one slot per group — fixed order,
        // whatever order the async parts actually finish in.
        val join = Join<List<Resolved>>(1 + allGroups.size) { onDone(it.flatten(), complete) }
        resolveValues(allEntries.toList(), enricher, scope, parent, roots, path, frame) { join.put(0, it) }
        allGroups.toList().forEachIndexed { index, group ->
            // A group is only a heading: its values are still the parent's.
            group.collectScoped(enricher, group.name, parent, roots, childPath(path, group.name), frame) { values, _ -> join.put(index + 1, values) }
        }
    }

    fun fail() {
        if (finished.compareAndSet(false, true)) onDone(emptyList(), true)
    }

    computeChildren(object : XCompositeNode {
        override fun addChildren(children: XValueChildrenList, last: Boolean) {
            if (finished.get()) return
            // A blank name is the platform's placeholder message ("No fields to display"), not a value.
            for (i in 0 until children.size()) {
                val name = children.getName(i)
                if (name.isNotBlank()) allEntries += name to children.getValue(i)
            }
            // A frame's groups ("Static", JS's "Module") are its variables, filed apart: listed with
            // them. A value's ("Special Variables": `__class__`, `__dict__`, methods…) are its
            // internals: one more field, a card of its own, read only on demand — not dozens of fields
            // of every object. So is a group inside a frame's group that the debugger keeps collapsed
            // (JS's "Functions" in "Module": every import), and a frame's group that is the runtime's
            // ([ValueEnricher.isCollapsedScope]): one root card, read once expanded.
            for (group in children.topGroups + children.bottomGroups) {
                val spread = roots && if (scope == null) enricher?.isCollapsedScope(group) != true else group.isAutoExpand
                if (spread) allGroups += group else allEntries += group.name to GroupValue(group)
            }
            if (last) finish(complete = true)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun tooManyChildren(remaining: Int) = finish(complete = false)
        override fun tooManyChildren(remaining: Int, addNextChildren: Runnable) = finish(complete = false)
        override fun setAlreadySorted(alreadySorted: Boolean) = Unit
        override fun setErrorMessage(errorMessage: String) = fail()
        override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) = fail()
        override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) = Unit
    })
}

/**
 * A group of a value's children — Python's "Special Variables" — as one more child of it: a card
 * whose fields are the group's. No adapter knows it, so it's identified by path. Never read on its
 * own: only when its owner's card, or its own, is expanded (see the graph scan).
 */
class GroupValue(private val group: XValueGroup) : XNamedValue(group.name) {
    override fun computePresentation(node: XValueNode, place: XValuePlace) = node.setPresentation(group.icon, null, "", true)
    override fun computeChildren(node: XCompositeNode) = group.computeChildren(node)
}

/**
 * Where a frame's variables are, for identities by path ([pathIdentity]): its thread, its depth
 * from the stack's bottom — the same for a call while others come and go above it — and its
 * function ([key]: the scene key). A `point` of another function, thread or recursive call is
 * another variable.
 */
fun pathOf(thread: String, fromBottom: Int, key: Any?): Long = childPath(childPath(fromBottom.toLong(), thread), key.toString())

/** Globals are the same variables seen from any frame. */
private val GLOBALS_PATH = childPath(0, "Globals")

/** [parent]'s path, then [name]: FNV-1a over the name, seeded with the parent's. */
private fun childPath(parent: Long, name: String): Long {
    var hash = (parent xor FNV_OFFSET) * FNV_PRIME
    for (c in name) hash = (hash xor c.code.toLong()) * FNV_PRIME
    return hash
}

private const val FNV_OFFSET = -0x340d631b7bdddcdbL
private const val FNV_PRIME = 0x100000001b3L

/**
 * A value with children, where no adapter can tell which object it is (Go, Python, PHP, Ruby, JS):
 * the same variable or field — same path, same type — is the same object, pause after pause, so
 * its card is expandable, keeps its place and shows its changes. Two paths to one object are two
 * cards, though: what the debugger doesn't tell, an arrow can't show. No label: no address known.
 */
private fun pathIdentity(path: Long, type: String?) = ObjectIdentity(path, type.orEmpty(), label = "")

/**
 * What a value's presentation says it is, through the platform's typed rendering — numeric,
 * string, keyword: how every debugger colors values in its own Variables view (GoLand's numbers
 * are an `XNumericValuePresentation`, its `nil` a keyword). Only a presentation that is one such
 * literal and nothing else counts: `{x: 1, y: 2}` renders numbers too, but isn't one.
 */
private class LiteralKind {
    private var typed: ValueKind? = null
    private var mixed = false

    val kind: ValueKind? get() = typed.takeUnless { mixed }

    fun typed(kind: ValueKind) {
        if (typed == null) typed = kind else if (typed != kind) mixed = true
    }

    /** Plain text beside a literal (a struct's braces, a type) makes it no literal; blank text is only spacing. */
    fun plain(text: String) {
        if (text.isNotBlank()) mixed = true
    }
}

/** A keyword literal: a boolean, or else what languages name nothing (`nil`, `null`, `None`, `undefined`). */
private fun keywordKind(keyword: String): ValueKind =
    if (keyword.equals("true", ignoreCase = true) || keyword.equals("false", ignoreCase = true)) ValueKind.BOOLEAN else ValueKind.NULL

/**
 * The adapter's kind, from the debugger's own type information. Without one (any language with no
 * adapter: Go, Python, PHP, Ruby, JS): the presentation's literal kind, else an object if it has children.
 */
private fun ValueKind.orShown(literal: ValueKind?, hasChildren: Boolean): ValueKind = when {
    this != ValueKind.OTHER -> this
    literal != null -> literal
    hasChildren -> ValueKind.OBJECT
    else -> ValueKind.OTHER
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
/**
 * This value's text as the debugger renders it — a string's own characters, unquoted — for an
 * adapter reading an evaluation's answer through public API alone. [onDone] once, on any thread.
 */
fun XValue.textOf(onDone: (String) -> Unit) =
    resolveValues(listOf("" to this), enricher = null, scope = null, parent = null, roots = false, path = 0, frame = null) { onDone(it.single().snapshot.value) }

private fun resolveValues(
    entries: List<Pair<String, XValue>>,
    enricher: ValueEnricher?,
    scope: String?,
    parent: XValue?,
    roots: Boolean,
    path: Long,
    frame: XStackFrame?,
    onDone: (List<Resolved>) -> Unit,
) {
    // Which values have children, as their presentations report: without an adapter, those are objects.
    val withChildren = BooleanArray(entries.size)

    /**
     * A value no adapter identifies, identified by where it is ([pathIdentity]): without an adapter,
     * any value with children; with one, only an object or array it couldn't tell (PHP's below the
     * top frame) — not what it means to leave out (a C string's characters).
     */
    fun byPath(i: Int, snapshot: VariableSnapshot): ObjectIdentity? =
        if (withChildren[i] && (enricher == null || snapshot.kind == ValueKind.OBJECT || snapshot.kind == ValueKind.ARRAY)) {
            pathIdentity(childPath(path, entries[i].first), snapshot.type)
        } else null

    val join = Join<Resolved>(entries.size) { resolved ->
        if (enricher == null) return@Join onDone(resolved.mapIndexed { i, it ->
            byPath(i, it.snapshot)?.let { identity -> Resolved(it.snapshot.copy(identity = identity), it.xValue) } ?: it
        })
        enricher.locate(entries.map { it.second }, resolved.map { it.snapshot }, parent, roots, frame) { located ->
            onDone(resolved.mapIndexed { i, it ->
                val found = located[i]
                val identity = found.identity ?: byPath(i, it.snapshot)
                if (identity == null && found.address == null && found.storage == Storage.LOCAL && found.self == null) it
                else Resolved(
                    it.snapshot.copy(identity = identity, address = found.address, storage = found.storage, self = found.self),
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
        val declared by lazy { enricher?.kindOf(xValue) ?: ValueKind.OTHER }

        fun resolved(type: String?, value: String, kind: ValueKind) = Resolved(
            VariableSnapshot(
                name, if (enricher != null) enricher.displayType(xValue, type) else type, value, scope, identity = null, kind = kind,
                // A root group (see collectScoped): read only once its card is expanded.
                deferred = roots && xValue is GroupValue || enricher?.isDeferred(xValue) == true,
            ),
            xValue,
        )

        // hasChildren is only a last resort for the kind ([shownKind]): the JVM reports it
        // asynchronously too, and the graph scan decides what to expand by identity instead.
        fun put(type: String?, value: String, kind: ValueKind) {
            if (value.contains(placeholder)) {
                if (fallbackScheduled) return
                fallbackScheduled = true
                AppExecutorUtil.getAppScheduledExecutorService().schedule({
                    if (settled.compareAndSet(false, true)) join.put(index, resolved(type, value, kind))
                }, PLACEHOLDER_WAIT_MS, TimeUnit.MILLISECONDS)
                return
            }
            settled.set(true)
            join.put(index, resolved(type, value, kind))
        }

        xValue.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
                withChildren[index] = hasChildren
                put(type, value, declared.orShown(literal = null, hasChildren))
            }

            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                withChildren[index] = hasChildren
                val text = StringBuilder()
                // A text value's own string, apart from whatever surrounds it (a C string's pointer: `0x7ff… "world"`).
                val string = StringBuilder()
                val literal = LiteralKind()
                presentation.renderValue(object : XValuePresentation.XValueTextRenderer {
                    override fun renderValue(value: String) { text.append(value); literal.plain(value) }
                    // Escaped as in a literal (`two\nlines`): a card's single line can't draw a newline or a tab,
                    // and the Variables view shows them the same way.
                    override fun renderStringValue(value: String) {
                        val escaped = StringUtil.escapeStringCharacters(value)
                        text.append(escaped)
                        string.append(escaped)
                        literal.typed(ValueKind.TEXT)
                    }
                    override fun renderNumericValue(value: String) { text.append(value); literal.typed(ValueKind.NUMBER) }
                    override fun renderKeywordValue(value: String) { text.append(value); literal.typed(keywordKind(value)) }
                    override fun renderValue(value: String, key: TextAttributesKey) { text.append(value); literal.plain(value) }
                    override fun renderStringValue(value: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) =
                        renderStringValue(value)
                    override fun renderComment(comment: String) = Unit
                    override fun renderSpecialSymbol(symbol: String) { text.append(symbol) }
                    override fun renderError(error: String) { text.append(error); literal.plain(error) }
                })
                val kind = declared.orShown(literal.kind, hasChildren)
                val isText = string.isNotEmpty() && kind == ValueKind.TEXT
                put(presentation.type, if (isText) string.toString() else text.toString(), kind)
            }

            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
        }, XValuePlace.TREE)
    }
}

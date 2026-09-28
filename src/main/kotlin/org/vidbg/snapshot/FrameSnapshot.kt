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
import org.vidbg.enrich.GlobalDeclaration
import org.vidbg.enrich.ValueEnricher
import javax.swing.Icon

/**
 * Locals of a container, pulled lazily on demand — same expand model real debuggers use.
 * Also expands any groups the debugger attaches (e.g. Java's "Static" group for the current
 * frame's class), flattened into the same list with [VariableSnapshot.scope] set to the group name.
 */
fun XValueContainer.collectVariables(enricher: ValueEnricher?, onDone: (List<VariableSnapshot>) -> Unit) {
    collectScoped(enricher, scope = null, onDone)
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
    onDone: (List<VariableSnapshot>) -> Unit,
) {
    val evaluator = evaluator
    val position = sourcePosition
    val pending = declarations.filterNot { it.isConstant && it.key in constants }
    if (pending.isEmpty() || evaluator == null || position == null) {
        onDone(declarations.mapNotNull { constants[it.key] })
        return
    }

    val join = Join<Pair<String, XValue>?>(pending.size) { evaluated ->
        resolveValues(evaluated.filterNotNull(), enricher, "Globals") { fresh ->
            val freshByName = fresh.associateBy { it.name }
            for (declaration in pending) {
                if (declaration.isConstant) freshByName[declaration.displayName]?.let { constants[declaration.key] = it }
            }
            onDone(declarations.mapNotNull { freshByName[it.displayName] ?: constants[it.key] })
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
 * entries/groups must be accumulated across calls rather than read off the last call alone.
 */
private fun XValueContainer.collectScoped(enricher: ValueEnricher?, scope: String?, onDone: (List<VariableSnapshot>) -> Unit) {
    val allEntries = mutableListOf<Pair<String, XValue>>()
    val allGroups = mutableListOf<XValueGroup>()

    computeChildren(object : XCompositeNode {
        override fun addChildren(children: XValueChildrenList, last: Boolean) {
            for (i in 0 until children.size()) allEntries += children.getName(i) to children.getValue(i)
            allGroups += children.topGroups
            allGroups += children.bottomGroups

            if (!last) return

            // Slot 0 is this container's own entries, then one slot per group — fixed order,
            // whatever order the async parts actually finish in.
            val join = Join<List<VariableSnapshot>>(1 + allGroups.size) { onDone(it.flatten()) }
            resolveValues(allEntries, enricher, scope) { join.put(0, it) }
            allGroups.forEachIndexed { index, group ->
                group.collectScoped(enricher, group.name) { join.put(index + 1, it) }
            }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun tooManyChildren(remaining: Int) = Unit
        override fun setAlreadySorted(alreadySorted: Boolean) = Unit
        override fun setErrorMessage(errorMessage: String) = onDone(emptyList())
        override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) = onDone(emptyList())
        override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) = Unit
    })
}

private fun resolveValues(
    entries: List<Pair<String, XValue>>,
    enricher: ValueEnricher?,
    scope: String?,
    onDone: (List<VariableSnapshot>) -> Unit,
) {
    val join = Join<VariableSnapshot>(entries.size, onDone)

    entries.forEachIndexed { index, (name, xValue) ->
        xValue.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
                join.put(index, VariableSnapshot(name, type ?: enricher?.typeOf(xValue), value, hasChildren, scope, enricher?.identityOf(xValue)))
            }

            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                val text = StringBuilder()
                presentation.renderValue(object : XValuePresentation.XValueTextRenderer {
                    override fun renderValue(value: String) { text.append(value) }
                    override fun renderStringValue(value: String) { text.append(value) }
                    override fun renderNumericValue(value: String) { text.append(value) }
                    override fun renderKeywordValue(value: String) { text.append(value) }
                    override fun renderValue(value: String, key: TextAttributesKey) { text.append(value) }
                    override fun renderStringValue(value: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) { text.append(value) }
                    override fun renderComment(comment: String) = Unit
                    override fun renderSpecialSymbol(symbol: String) { text.append(symbol) }
                    override fun renderError(error: String) { text.append(error) }
                })
                join.put(index, VariableSnapshot(name, presentation.type ?: enricher?.typeOf(xValue), text.toString(), hasChildren, scope, enricher?.identityOf(xValue)))
            }

            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
        }, XValuePlace.TREE)
    }
}

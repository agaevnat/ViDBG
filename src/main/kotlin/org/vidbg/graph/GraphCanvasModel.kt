package org.vidbg.graph

import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.ValueKind
import org.vidbg.snapshot.Change

/**
 * What the canvas draws for one scene: root cards by section, then the objects they reach.
 * [sceneKey]: equal for the same thread in the same function across pauses (see
 * [org.vidbg.scene.Scene.key]) — what cards the user moved are remembered under; null when unknown.
 */
class CanvasModel(val sections: List<CanvasSection>, val objects: List<CanvasObject>, val sceneKey: Any?) {
    companion object {
        val EMPTY = CanvasModel(emptyList(), emptyList(), sceneKey = null)
    }
}

class CanvasSection(val title: String, val cards: List<CanvasCard>)

/** A root: a variable. [target] indexes [CanvasModel.objects] — the object it references, drawn as an arrow — or is -1. */
class CanvasCard(
    val name: String,
    val type: String?,
    val value: String,
    val kind: ValueKind,
    val change: Change?,
    val identity: ObjectIdentity?,
    val target: Int,
)

/**
 * An object reached from the roots. [column]: hops from the roots, 1 for a root's own target.
 * [targets]: the objects its fields reference. [value]: the text of the first reference to reach
 * it (a collection's `size = 3`). Reached first from root card [fromCard] (flat index across
 * sections) or else from object [fromObject] — its layout sits next to that one.
 */
class CanvasObject(
    val identity: ObjectIdentity,
    val value: String,
    val kind: ValueKind,
    val column: Int,
    val change: Change?,
    val fromCard: Int,
    val fromObject: Int,
) {
    var targets: IntArray = EMPTY_TARGETS
        internal set
}

private val EMPTY_TARGETS = IntArray(0)

/**
 * The canvas projection of what [scan] read — the counterpart of [rows]. Objects are numbered
 * breadth first from the roots in order, so the same structure gets the same numbering, columns
 * and order pause after pause: the layout doesn't jump between steps.
 */
internal fun SessionGraph.canvas(sections: List<RootSection>, pauseNo: Int, sceneKey: Any?): CanvasModel {
    val indexOf = HashMap<ObjectIdentity, Int>()
    val objects = ArrayList<CanvasObject>()
    val nodesOf = ArrayList<GraphNode>()

    fun reach(identity: ObjectIdentity?, value: String, kind: ValueKind, column: Int, fromCard: Int, fromObject: Int): Int {
        if (identity == null) return -1
        indexOf[identity]?.let { return it }
        val node = nodes[identity]?.takeIf { it.lastReadPause == pauseNo } ?: return -1
        val change = if (node.diff != null) Change.CHANGED else null
        indexOf[identity] = objects.size
        objects += CanvasObject(identity, value, kind, column, change, fromCard, fromObject)
        nodesOf += node
        return objects.size - 1
    }

    var cardIndex = 0
    val canvasSections = sections.map { section ->
        val diff = section.diffKey?.let { key -> scopeDiff(key, section.roots.map { it.snapshot }, pauseNo) }
        val cards = ArrayList<CanvasCard>(section.roots.size)
        section.roots.forEachIndexed { index, root ->
            val s = root.snapshot
            val target = reach(s.identity, s.value, s.kind, column = 1, fromCard = cardIndex++, fromObject = -1)
            cards += CanvasCard(s.name, s.type, s.value, s.kind, diff?.changeAt(index), s.identity, target)
        }
        diff?.removed?.forEach {
            cardIndex++
            cards += CanvasCard(it.name, it.type, it.value, it.kind, Change.REMOVED, it.identity, target = -1)
        }
        CanvasSection(section.title, cards)
    }

    // Breadth first: objects appended while this runs are visited in turn.
    var next = 0
    while (next < objects.size) {
        val index = next++
        val parent = objects[index]
        val targets = LinkedHashSet<Int>()
        for (field in nodesOf[index].fields) {
            val target = reach(field.target, field.value, field.kind, parent.column + 1, fromCard = -1, fromObject = index)
            if (target >= 0) targets += target
        }
        if (targets.isNotEmpty()) parent.targets = targets.toIntArray()
    }
    return CanvasModel(canvasSections, objects, sceneKey)
}

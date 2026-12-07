package org.vidbg.graph

import org.vidbg.enrich.ObjectIdentity
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueKind
import org.vidbg.snapshot.Change
import org.vidbg.snapshot.Resolved

/**
 * What the canvas draws for one scene: the root cards the user put on it ([placed]), by section,
 * then the objects they reach; every other root waits in the [pool]. [sceneKey]: equal for the same
 * thread in the same function across pauses (see [org.vidbg.scene.Scene.key]) — what cards the user
 * moved or put on the canvas are remembered under; null when unknown.
 */
class CanvasModel(val sections: List<CanvasSection>, val objects: List<CanvasObject>, val sceneKey: Any?, val pool: List<PoolEntry>) {
    companion object {
        val EMPTY = CanvasModel(emptyList(), emptyList(), sceneKey = null, pool = emptyList())
    }
}

/**
 * A run of a frame's roots read together, under [title] (the frame's own, Watches, Globals…).
 * [diffKey] identifies the scope across pauses (a scene's locals, a file's globals) so its roots get
 * change markers; null shows them without any. [watches]: the watch expressions — removable from the pool.
 */
internal class RootSection(val title: String, val roots: List<Resolved>, val diffKey: Any?, val watches: Boolean = false)

/** A root variable by its section (its index among the frame's sections) and name — the same one pause after pause. */
data class RootKey(val section: Int, val name: String)

/** A root in the pool: no card, no arrows, nothing read past its own value — till put on the canvas. */
data class PoolEntry(
    val key: RootKey,
    val sectionTitle: String,
    val type: String?,
    val value: String,
    val kind: ValueKind,
    val storage: Storage,
    val change: Change?,
    /** The card's corner, as on the canvas: where the value lives (native `&x`), else its object's id. */
    val address: String?,
    /** A watch expression — removable from the pool. */
    val watch: Boolean = false,
)

class CanvasSection(val title: String, val slots: List<CanvasSlot>)

/**
 * Something holding a value: a variable (a root card) or a field or element of an object (a row of
 * its card). [target] indexes [CanvasModel.objects] — the object it points to, drawn as an arrow —
 * or is -1: a plain value, null, or an object not read (a String, or one past the scan's reach).
 */
class CanvasSlot(
    val name: String,
    val type: String?,
    val value: String,
    val kind: ValueKind,
    val change: Change?,
    val identity: ObjectIdentity?,
    val target: Int,
    /** Where the value itself lives (native: `&x`) — roots only. */
    val address: String? = null,
    /** An element that is a key–value entry, shown in its container's row: the key; the rest of the slot is the value. */
    val key: String? = null,
    /** Like [target], for a [key] that is a pointer: its own arrow. */
    val keyTarget: Int = -1,
    /** Roots only: a static field or a global, which tints the card. */
    val storage: Storage = Storage.LOCAL,
    /** Roots only: the variable's own memory — what a pointer to it has as its target. */
    val self: ObjectIdentity? = null,
    /**
     * Instead of [target]: the root card (flat index across sections) it points at — a pointer to a
     * variable whose own memory is no object card (a number, a pointer). -1 otherwise.
     */
    val targetCard: Int = -1,
)

/**
 * An object reached from the roots. [value]: the text of the first reference to reach it (a
 * collection's `size = 3`). Reached first from root card [fromCard] (flat index across sections)
 * or else from object [fromObject] — its card sits next to that one's.
 *
 * [fields]: what an expanded card lists — its fields, or its elements when [indexed] (an array, or
 * a collection its renderer shows as elements) — then the ones gone since the previous read.
 */
class CanvasObject(
    val identity: ObjectIdentity,
    val value: String,
    val kind: ValueKind,
    val change: Change?,
    val fromCard: Int,
    val fromObject: Int,
    /** Not read yet — read on demand ([GraphField.deferred]): expanding the card is what reads it. */
    val pending: Boolean = false,
) {
    var fields: List<CanvasSlot> = emptyList()
        internal set
    var indexed = false
        internal set
}

/**
 * The canvas projection of what [scan] read. Objects are numbered
 * breadth first from the roots in order, so the same structure gets the same numbering and order
 * pause after pause: the layout doesn't jump between steps.
 *
 * [opened]: the cards expanded. A group of internals ([GraphField.group]) is drawn only while its
 * owner's card is, and what's in the group only while the group's own card is: collapsed, they're
 * gone, though still read.
 */
internal fun SessionGraph.canvas(sections: List<RootSection>, pauseNo: Int, sceneKey: Any?, opened: Set<ObjectIdentity>, placed: Set<RootKey>): CanvasModel {
    val indexOf = HashMap<ObjectIdentity, Int>()
    val objects = ArrayList<CanvasObject>()
    val nodesOf = ArrayList<GraphNode?>()
    // Cards read on demand — a group of internals, an object read only once expanded: what's inside
    // them leads on only while their cards are expanded.
    val onDemand = HashSet<ObjectIdentity>()

    // A global's or static's own memory (Go's `var counter int`), and the object it holds or refers
    // to (C++'s `Node globalNode`, PHP's `global $node`, a Java static field): whatever points there
    // is that variable's, named and tinted like it — the first such variable's, if several lead
    // there. Where the adapter already names what lives in static memory (native), it's left as is.
    val owned = HashMap<ObjectIdentity, ObjectIdentity>()
    for (section in sections) {
        for (root in section.roots) {
            val s = root.snapshot
            if (s.storage == Storage.LOCAL) continue
            for (identity in listOfNotNull(s.self, s.identity)) {
                if (identity.storage != Storage.LOCAL) continue
                owned.putIfAbsent(identity, ObjectIdentity(identity.id, identity.typeName, label = identity.label, name = s.name, storage = s.storage))
            }
        }
    }
    fun shown(identity: ObjectIdentity?): ObjectIdentity? = identity?.let { owned[it] ?: it }

    fun reach(identity: ObjectIdentity?, value: String, kind: ValueKind, fromCard: Int, fromObject: Int, deferred: Boolean = false): Int {
        if (identity == null) return -1
        indexOf[identity]?.let { return it }
        val node = nodes[identity]?.takeIf { it.lastReadPause == pauseNo }
        if (node == null) {
            if (!deferred) return -1
            // Read on demand: a card all the same, to expand — which reads it.
            indexOf[identity] = objects.size
            objects += CanvasObject(shown(identity)!!, value, kind, change = null, fromCard, fromObject, pending = true)
            nodesOf += null
            return objects.size - 1
        }
        val change = if (node.diff != null) Change.CHANGED else null
        indexOf[identity] = objects.size
        // A plain value behind a pointer is the card's value itself, not the address that led there.
        val pointee = node.pointee()
        objects += CanvasObject(shown(identity)!!, pointee?.value ?: value, pointee?.kind ?: kind, change, fromCard, fromObject)
        nodesOf += node
        return objects.size - 1
    }

    // Diffed whole — what's in the pool changes too — but only the roots on the canvas are cards.
    val diffs = sections.map { section -> section.diffKey?.let { key -> scopeDiff(key, section.roots.map { it.snapshot }, pauseNo) } }
    fun onCanvas(section: Int, name: String) = RootKey(section, name) in placed
    // Cards are numbered flat across sections, each section's roots on the canvas then its removed
    // ones — as laid out. A variable whose own memory isn't an object card of its own (a number, a
    // pointer): a pointer to it points at its card — not at a second card for the same memory. In
    // the pool, it has no card: what points there gets its object card, as any memory would.
    val cardOf = HashMap<ObjectIdentity, Int>()
    var flat = 0
    sections.forEachIndexed { i, section ->
        for (root in section.roots) {
            if (!onCanvas(i, root.snapshot.name)) continue
            val self = root.snapshot.self
            if (self != null && self != root.snapshot.identity) cardOf.putIfAbsent(self, flat)
            flat++
        }
        flat += diffs[i]?.removed?.count { onCanvas(i, it.name) } ?: 0
    }

    // Arrays read this pause, by where they start: what a pointer to their first element points at
    // (C's `char* p = buf`, `int* p = arr`) — no object of the element's type is drawn there.
    val arraysAt by lazy(LazyThreadSafetyMode.NONE) {
        val map = HashMap<Long, MutableList<ObjectIdentity>>()
        for (node in nodes.values) {
            if (node.lastReadPause == pauseNo && '[' in node.identity.typeName) map.getOrPut(node.identity.id) { ArrayList(1) } += node.identity
        }
        map
    }

    /** What [identity] leads to on the canvas: itself, else the array it's the first element of; text leading nowhere is just text. */
    fun linked(identity: ObjectIdentity?, kind: ValueKind): ObjectIdentity? {
        if (identity == null || identity in cardOf || nodes[identity]?.lastReadPause == pauseNo) return identity
        val element = compactType(identity.typeName)
        arraysAt[identity.id]?.firstOrNull { elementOf(it.typeName) == element }?.let { return it }
        return identity.takeUnless { kind == ValueKind.TEXT }
    }

    var cardIndex = 0
    val pool = ArrayList<PoolEntry>()
    val canvasSections = sections.mapIndexed { sectionIndex, section ->
        val diff = diffs[sectionIndex]
        val slots = ArrayList<CanvasSlot>()
        section.roots.forEachIndexed { index, root ->
            val s = root.snapshot
            if (!onCanvas(sectionIndex, s.name)) {
                // A C string's target is no object of its own: no id to show for it (see linked).
                val address = s.address ?: s.identity?.label?.takeIf { s.kind != ValueKind.TEXT }
                pool += PoolEntry(RootKey(sectionIndex, s.name), section.title, s.type, s.value, s.kind, s.storage, diff?.changeAt(index), address, section.watches)
                return@forEachIndexed
            }
            val card = cardIndex++
            val identity = linked(s.identity, s.kind)
            val targetCard = identity?.let(cardOf::get) ?: -1
            if (s.deferred) identity?.let(onDemand::add)
            val target = if (targetCard >= 0) -1 else reach(identity, s.value, s.kind, fromCard = card, fromObject = -1, s.deferred)
            slots += CanvasSlot(
                s.name, s.type, s.value, s.kind, diff?.changeAt(index), shown(identity), target, s.address,
                storage = s.storage, self = s.self, targetCard = targetCard,
            )
        }
        diff?.removed?.forEach {
            if (!onCanvas(sectionIndex, it.name)) return@forEach
            cardIndex++
            slots += CanvasSlot(it.name, it.type, it.value, it.kind, Change.REMOVED, it.identity, target = -1, it.address, storage = it.storage)
        }
        CanvasSection(section.title, slots)
    }

    // Breadth first: objects appended while this runs are visited in turn.
    var next = 0
    while (next < objects.size) {
        val index = next++
        val parent = objects[index]
        // Not read (on demand, not yet asked for): nothing inside to list.
        val node = nodesOf[index] ?: continue
        val diff = node.diff
        // Its one child is already the card's value: nothing to list or expand.
        if (node.pointee() != null) continue
        val open = node.identity in opened
        // A group's insides, or a group itself from its owner: listed, but leading nowhere while collapsed.
        val leads = open || node.identity !in onDemand
        val fields = ArrayList<CanvasSlot>(node.fields.size)
        node.fields.forEachIndexed { fieldIndex, field ->
            if (!leads || field.group && !open) {
                fields += CanvasSlot(field.name, field.type, field.value, field.kind, diff?.changeAt(fieldIndex), field.target, target = -1)
                return@forEachIndexed
            }
            if (field.group || field.deferred) field.target?.let(onDemand::add)
            val entry = field.target?.let(nodes::get)?.takeIf { it.lastReadPause == pauseNo && it.isEntry() }
            if (entry != null) {
                // Inline, not a card of its own: `[0]  1 → value`, the value's arrow leaving this row.
                val (key, value) = entry.fields
                val keyTarget = reach(key.target, key.value, key.kind, fromCard = -1, fromObject = index)
                val target = reach(value.target, value.value, value.kind, fromCard = -1, fromObject = index)
                val change = diff?.changeAt(fieldIndex) ?: Change.CHANGED.takeIf { entry.diff != null }
                fields += CanvasSlot(
                    field.name, value.type, value.value, value.kind, change, shown(value.target), target,
                    key = key.value, keyTarget = keyTarget,
                )
                return@forEachIndexed
            }
            val identity = linked(field.target, field.kind)
            val targetCard = identity?.let(cardOf::get) ?: -1
            val target = if (targetCard >= 0) -1 else reach(identity, field.value, field.kind, fromCard = -1, fromObject = index, field.deferred)
            fields += CanvasSlot(field.name, field.type, field.value, field.kind, diff?.changeAt(fieldIndex), shown(identity), target, targetCard = targetCard)
        }
        diff?.removed?.forEach { fields += CanvasSlot(it.name, it.type, it.value, it.kind, Change.REMOVED, it.target, target = -1) }
        parent.fields = fields
        parent.indexed = parent.kind == ValueKind.ARRAY || fields.isNotEmpty() && fields.all { it.name.isIndex() }
    }
    return CanvasModel(canvasSections, objects, sceneKey, pool)
}

/**
 * What a pointer to a plain value (`int*`) points at, as a native debugger lists it: the pointer's
 * one child, its dereference `*p`, holding no further reference. The JVM never names a child so.
 */
private fun GraphNode.pointee(): GraphField? = fields.singleOrNull()?.takeIf { it.name.startsWith('*') && it.target == null }

/**
 * A key–value entry of a map as the debugger lists it: an element that is just `first` and
 * `second` (C++ `std::pair`, what a map's pretty printer yields). Shown inside its map's row.
 */
private fun GraphNode.isEntry(): Boolean = fields.size == 2 && fields[0].name == "first" && fields[1].name == "second"

/** An array type's element type, without its first dimension: `char [6]` → `char`, `int [2][3]` → `int[3]`, `[3]int` → `int`. Compact. */
private fun elementOf(array: String): String? {
    val open = array.indexOf('[')
    val close = array.indexOf(']', open + 1)
    if (open < 0 || close < 0) return null
    return compactType(array.substring(0, open) + array.substring(close + 1))
}

/** A type's text without spaces: `char [6]` and `char[6]` are one type. */
private fun compactType(type: String): String = type.filterNot(Char::isWhitespace)

/** How debuggers name elements: `0`, `1`, … (JVM arrays and collections), or `[0]`. */
private fun String.isIndex(): Boolean = isNotEmpty() && (all(Char::isDigit) || startsWith('['))

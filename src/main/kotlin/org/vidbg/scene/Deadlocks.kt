package org.vidbg.scene

import org.vidbg.enrich.ObjectIdentity

/**
 * Deadlocks among [scenes]: cycles in "blocked on a lock held by". Each thread is blocked on one
 * lock at most, held by one thread at most, so every node has at most one outgoing edge — walking
 * edges from each unvisited node finds every cycle in O(threads), no general graph search needed.
 * Built only from locks already read for the scenes: no extra debugger calls. Those are read for
 * every blocked thread, and nothing else can be in a cycle — each member is blocked on the next —
 * so no deadlock is missed for the others' locks being unread.
 *
 * Returns each deadlocked scene's index mapped to its cycle, rotated to start at that scene. A
 * thread without a scene (filtered or unresolvable) can hide a cycle, never fake one.
 */
internal fun findDeadlocks(scenes: List<Scene>): Map<Int, List<Int>> {
    val holder = HashMap<ObjectIdentity, Int>()
    scenes.forEachIndexed { index, scene ->
        for (lock in scene.locks?.owned.orEmpty()) lock.identity?.let { holder[it] = index }
    }
    val next = IntArray(scenes.size) { index -> scenes[index].locks?.blockedOn?.identity?.let(holder::get) ?: -1 }

    val cycles = HashMap<Int, List<Int>>()
    // Which walk first reached each node (0: none yet). Reaching a node of the current walk
    // closes a cycle; reaching one of an earlier walk means any cycle there is already found.
    val walkOf = IntArray(scenes.size)
    for (start in scenes.indices) {
        if (walkOf[start] != 0) continue
        val walk = start + 1
        var node = start
        while (node != -1 && walkOf[node] == 0) {
            walkOf[node] = walk
            node = next[node]
        }
        if (node == -1 || walkOf[node] != walk) continue
        val cycle = mutableListOf(node)
        var member = next[node]
        while (member != node) {
            cycle += member
            member = next[member]
        }
        cycle.forEachIndexed { offset, member -> cycles[member] = cycle.drop(offset) + cycle.take(offset) }
    }
    return cycles
}

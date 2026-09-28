package org.vidbg

import org.vidbg.graph.SessionGraph
import org.vidbg.snapshot.VariableSnapshot
import java.util.concurrent.ConcurrentHashMap

/**
 * Everything that outlives a pause but not the debug session: a new run may initialize constants
 * differently (`static final long START = System.nanoTime()`) and holds entirely different objects.
 */
class SessionCaches {
    /** Values that can never change during the run — see [org.vidbg.enrich.GlobalDeclaration.isConstant]. */
    val constants = ConcurrentHashMap<String, VariableSnapshot>()
    val graph = SessionGraph()
}

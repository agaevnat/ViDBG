package org.vidbg

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XDebuggerManagerListener
import org.vidbg.enrich.ValueEnricher
import org.vidbg.scene.collectScenes
import org.vidbg.snapshot.VariableSnapshot
import java.util.concurrent.ConcurrentHashMap

class ViDbgSessionManagerListener(private val project: Project) : XDebuggerManagerListener {
    override fun processStarted(debugProcess: XDebugProcess) {
        val session = debugProcess.session
        val enricher = ValueEnricher.forProcess(debugProcess)
        // Per session, not global: a constant can't change within a run, but the next run may
        // initialize it differently (e.g. `static final long START = System.nanoTime()`).
        val constants = ConcurrentHashMap<String, VariableSnapshot>()

        session.addSessionListener(object : XDebugSessionListener {
            // Also fires again after Set Value: the platform answers a REFRESH with a fresh
            // positionReached, so an in-pause edit starts a new pause cache on its own.
            override fun sessionPaused() {
                session.collectScenes(debugProcess, enricher) { scenes ->
                    project.service<ViDbgState>().publishScenes(scenes, enricher, constants)
                }
            }

            // Fired by rebuildViews(): renderer/presentation settings changed, or HotSwap.
            override fun settingsChanged() {
                project.service<ViDbgState>().refresh()
            }
        })
    }
}

package org.vidbg

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XDebuggerManagerListener
import org.vidbg.enrich.ValueEnricher

class ViDbgSessionManagerListener(private val project: Project) : XDebuggerManagerListener {
    override fun processStarted(debugProcess: XDebugProcess) {
        val session = debugProcess.session
        val enricher = ValueEnricher.forProcess(debugProcess)
        val caches = SessionCaches()

        session.addSessionListener(object : XDebugSessionListener {
            // Also fires again after Set Value: the platform answers a REFRESH with a fresh
            // positionReached, so an in-pause edit starts a new pause on its own.
            override fun sessionPaused() {
                project.service<ViDbgState>().onPaused(session, debugProcess, enricher, caches)
            }

            override fun sessionResumed() {
                project.service<ViDbgState>().onResumed()
            }

            override fun sessionStopped() {
                project.service<ViDbgState>().onResumed()
            }

            // Fired by rebuildViews(): renderer/presentation settings changed, or HotSwap.
            override fun settingsChanged() {
                project.service<ViDbgState>().onSettingsChanged()
            }
        })
    }
}

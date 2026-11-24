package org.vidbg

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.DataManager
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.diagnostic.ErrorReportSubmitter
import com.intellij.openapi.diagnostic.IdeaLoggingEvent
import com.intellij.openapi.diagnostic.SubmittedReportInfo
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.Consumer
import com.intellij.xdebugger.XDebuggerManager
import org.vidbg.enrich.ValueEnricher
import java.awt.Component
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * A new issue on the plugin's GitHub, opened in the browser, filled in: a template to describe the
 * problem, the environment (plugin, IDE, debugger and its adapter, OS), and an error's stack trace
 * when there is one. Nothing is sent from here — the user reads it, adds to it and submits it there,
 * as themselves; no token in the plugin to leak. No program state goes in: values are the user's to add.
 */
internal object GitHubIssue {
    private const val NEW_ISSUE = "https://github.com/agaevnat/ViDBG/issues/new"

    /** Past this, GitHub refuses the link (too long a request): a stack trace is cut to fit. */
    private const val MAX_URL = 7000

    fun open(project: Project?, title: String, description: String? = null, error: String? = null) {
        var trace = error
        while (true) {
            val url = "$NEW_ISSUE?title=${encode(title)}&body=${encode(body(project, description, trace))}"
            if (url.length <= MAX_URL || trace.isNullOrEmpty()) return BrowserUtil.browse(url)
            // The top of a stack trace says the most: the bottom goes first.
            trace = trace.take(trace.length * 3 / 4).substringBeforeLast('\n') + "\n\t…"
        }
    }

    private fun body(project: Project?, description: String?, error: String?): String = buildString {
        appendLine("**What happened**")
        appendLine(description?.trim().orEmpty().ifEmpty { "<!-- What you did, what you saw, what you expected. A screenshot helps. -->" })
        appendLine()
        appendLine("**Steps to reproduce**")
        appendLine("1. ")
        appendLine()
        appendLine("**Environment**")
        appendLine("- ViDBG: $pluginVersion")
        val ide = ApplicationInfo.getInstance()
        appendLine("- IDE: ${ide.fullApplicationName} (${ide.build.asString()})")
        appendLine("- Debugger: ${debuggerOf(project)}")
        appendLine("- OS: ${SystemInfo.OS_NAME} ${SystemInfo.OS_VERSION}, Java ${SystemInfo.JAVA_RUNTIME_VERSION}")
        if (!error.isNullOrEmpty()) {
            appendLine()
            appendLine("**Error**")
            appendLine("```")
            appendLine(error.trimEnd())
            appendLine("```")
        }
    }

    /** The debug session's process, and the adapter serving it — which code ran. */
    private fun debuggerOf(project: Project?): String {
        val process = project?.let { XDebuggerManager.getInstance(it).currentSession?.debugProcess } ?: return "no session"
        val adapter = ValueEnricher.forProcess(process)?.javaClass?.simpleName ?: "none"
        return "${process.javaClass.simpleName} (adapter: $adapter)"
    }

    private fun encode(text: String) = URLEncoder.encode(text, StandardCharsets.UTF_8)
}

/** This plugin's version as installed (set in the build: `version`). */
internal val pluginVersion: String by lazy { PluginManagerCore.getPlugin(PluginId.getId("org.vidbg"))?.version ?: "?" }

/** The tool window's own way to report a problem: a new issue on GitHub, filled in. */
internal class ReportIssueAction : DumbAwareAction("Report an Issue on GitHub", null, AllIcons.Vcs.Vendors.Github) {
    override fun actionPerformed(e: AnActionEvent) = GitHubIssue.open(e.project, title = "")
}

/**
 * The IDE's error dialog, for an exception thrown by the plugin: "Report on GitHub" opens a new
 * issue with its stack trace and whatever the user wrote in the dialog.
 */
class ViDbgErrorReportSubmitter : ErrorReportSubmitter() {
    override fun getReportActionText(): String = "Report on GitHub"

    override fun getPrivacyNoticeText(): String =
        "Opens a new GitHub issue in your browser with the error and your IDE's version. Nothing is sent until you submit it there."

    override fun submit(
        events: Array<out IdeaLoggingEvent>,
        additionalInfo: String?,
        parentComponent: Component,
        consumer: Consumer<in SubmittedReportInfo>,
    ): Boolean {
        val event = events.firstOrNull() ?: return false
        val error = event.throwableText
        val title = "Error: " + error.lineSequence().firstOrNull().orEmpty().trim().take(TITLE_LENGTH)
        val project = DataManager.getInstance().getDataContext(parentComponent).getData(CommonDataKeys.PROJECT)
        GitHubIssue.open(project, title, additionalInfo, error)
        consumer.consume(SubmittedReportInfo(SubmittedReportInfo.SubmissionStatus.NEW_ISSUE))
        return true
    }

    private companion object {
        const val TITLE_LENGTH = 100
    }
}

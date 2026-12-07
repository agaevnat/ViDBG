package org.vidbg

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable

/**
 * [block] in a read action, on any thread — the platform's plain, long-standing way, the same in
 * every IDE version the plugin may run in (a newer platform's `ReadAction.computeBlocking` is
 * missing from older ones). Inline: no lambda object, the call is the platform's own.
 */
inline fun <T> inReadAction(crossinline block: () -> T): T =
    ApplicationManager.getApplication().runReadAction(Computable { block() })

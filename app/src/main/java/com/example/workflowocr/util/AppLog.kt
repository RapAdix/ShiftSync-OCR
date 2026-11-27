package com.example.workflowocr.util

import android.util.Log
import com.example.workflowocr.BuildConfig

/**
 * Centralized logging helper that prevents sensitive data (OCR text, employee names,
 * shift times, URLs, file paths, or exception messages carrying raw inputs) from
 * leaking into Logcat in non-debug (release) builds.
 */
object AppLog {
    /** Debug-only log. Lambda is never evaluated in release builds. */
    inline fun d(tag: String, message: () -> String) {
        if (BuildConfig.DEBUG) {
            Log.d(tag, message())
        }
    }

    /** Debug-only warning. Lambda is never evaluated in release builds. */
    inline fun wDebug(tag: String, tr: Throwable? = null, message: () -> String) {
        if (BuildConfig.DEBUG) {
            if (tr != null) Log.w(tag, message(), tr) else Log.w(tag, message())
        }
    }

    /**
     * Production-safe info log for significant non-PII milestones/metrics.
     * In debug builds logs [debugMessage]; in release builds logs [safeMessage].
     */
    inline fun iSafe(
        tag: String,
        safeMessage: String,
        debugMessage: () -> String = { safeMessage }
    ) {
        DiagLog.log("I", tag, safeMessage)
        if (BuildConfig.DEBUG) {
            Log.i(tag, debugMessage())
        } else {
            Log.i(tag, safeMessage)
        }
    }

    /**
     * Production-safe warning: in debug builds logs [debugMessage] and [tr];
     * in release builds logs only the static [safeMessage] + exception class name (no message/stack trace).
     */
    inline fun wSafe(
        tag: String,
        safeMessage: String,
        tr: Throwable? = null,
        debugMessage: () -> String = { safeMessage }
    ) {
        val suffix = tr?.let { " (${it::class.java.simpleName})" }.orEmpty()
        DiagLog.log("W", tag, "$safeMessage$suffix")
        if (BuildConfig.DEBUG) {
            if (tr != null) Log.w(tag, debugMessage(), tr) else Log.w(tag, debugMessage())
        } else {
            Log.w(tag, "$safeMessage$suffix")
        }
    }

    /**
     * Production-safe error: in debug builds logs [debugMessage] and [tr];
     * in release builds logs only the static [safeMessage] + exception class name (no message/stack trace).
     */
    inline fun eSafe(
        tag: String,
        safeMessage: String,
        tr: Throwable? = null,
        debugMessage: () -> String = { safeMessage }
    ) {
        val suffix = tr?.let { " (${it::class.java.simpleName})" }.orEmpty()
        DiagLog.log("E", tag, "$safeMessage$suffix")
        if (BuildConfig.DEBUG) {
            if (tr != null) Log.e(tag, debugMessage(), tr) else Log.e(tag, debugMessage())
        } else {
            Log.e(tag, "$safeMessage$suffix")
        }
    }
}

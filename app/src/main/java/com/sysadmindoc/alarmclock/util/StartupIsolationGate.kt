package com.sysadmindoc.alarmclock.util

import android.os.Bundle
import androidx.annotation.VisibleForTesting
import com.sysadmindoc.alarmclock.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-local, debug-only startup isolation gate for real-OS instrumentation tests (KNO-228 R2-A).
 *
 * Default is strictly OFF (`false`). Enabled synchronously at the top of
 * `StartupIsolationTestRunner.onCreate(Bundle)` before `Application.onCreate()` and
 * manifest `BroadcastReceiver.onReceive()` execute in the same process.
 *
 * Non-debug (`!BuildConfig.DEBUG`) builds always fail closed (`isIsolated() == false`) and
 * reject any attempt to enable isolation.
 */
object StartupIsolationGate {

    const val INSTRUMENTATION_ARG_KEY = "acx_startup_isolation"

    private val isolated = AtomicBoolean(false)
    private val unexpectedWorkerViolation = AtomicReference<String?>(null)

    @VisibleForTesting
    internal var debugBuildOverrideProvider: () -> Boolean = { BuildConfig.DEBUG }

    fun isIsolated(): Boolean = debugBuildOverrideProvider() && isolated.get()

    fun enableFromInstrumentationArgs(arguments: Bundle?): Boolean {
        val raw = arguments?.getString(INSTRUMENTATION_ARG_KEY) ?: return false
        return when (raw) {
            "true" -> {
                check(debugBuildOverrideProvider()) {
                    "StartupIsolationGate cannot be enabled in non-debug build"
                }
                isolated.set(true)
                true
            }
            "false" -> false
            else -> throw IllegalStateException(
                "Invalid $INSTRUMENTATION_ARG_KEY value '$raw' (expected 'true' or 'false')"
            )
        }
    }

    @VisibleForTesting
    fun enableForTestProcess() {
        check(debugBuildOverrideProvider()) {
            "StartupIsolationGate cannot be enabled in non-debug build"
        }
        isolated.set(true)
    }

    fun recordUnexpectedWorkerViolation(workerClassName: String) {
        unexpectedWorkerViolation.updateAndGet { existing ->
            if (existing == null) workerClassName else "$existing,$workerClassName"
        }
    }

    fun hasUnexpectedWorkerViolation(): Boolean = unexpectedWorkerViolation.get() != null

    fun peekUnexpectedWorkerViolation(): String? = unexpectedWorkerViolation.get()

    fun consumeUnexpectedWorkerViolation(): String? = unexpectedWorkerViolation.getAndSet(null)

    @VisibleForTesting
    fun resetForTesting() {
        isolated.set(false)
        unexpectedWorkerViolation.set(null)
        debugBuildOverrideProvider = { BuildConfig.DEBUG }
    }
}

package com.sysadmindoc.alarmclock.test

import android.app.Activity
import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner
import com.sysadmindoc.alarmclock.util.StartupIsolationGate

/**
 * Instrumentation runner for real-OS safety/recovery verification (KNO-228 R2-A).
 *
 * When invoked with `-e acx_startup_isolation true`, enables [StartupIsolationGate]
 * synchronously before `super.onCreate(arguments)` so `AlarmClockApp.onCreate()` and
 * manifest receivers (`BootReceiver`, `DirectBootUnlockReceiver`) observe isolation
 * from process start.
 */
class StartupIsolationTestRunner : AndroidJUnitRunner() {

    override fun onCreate(arguments: Bundle?) {
        StartupIsolationGate.enableFromInstrumentationArgs(arguments)
        super.onCreate(arguments)
    }

    override fun finish(resultCode: Int, results: Bundle?) {
        val violation = StartupIsolationGate.consumeUnexpectedWorkerViolation()
        val finalResultCode = if (violation != null) {
            results?.putString(
                "acx_startup_isolation_violation",
                "Unexpected WorkManager worker invoked during startup isolation: $violation"
            )
            Activity.RESULT_CANCELED
        } else {
            resultCode
        }
        super.finish(finalResultCode, results)
    }
}

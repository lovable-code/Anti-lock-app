package com.example

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.example.service.HeartbeatWorker
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class SentinelApplication : Application(), Application.ActivityLifecycleCallbacks {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val fcmRegistrationInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    companion object {
        lateinit var instance: SentinelApplication
            private set

        const val PREF_FCM_TOKEN = "fcm_token"
        const val PREF_FCM_HARD_FAILURE_CODE = "fcm_hard_failure_code"
        const val PREF_FCM_BACKOFF_UNTIL_MS = "fcm_backoff_until_ms"
        const val FCM_TOO_MANY_REGISTRATIONS = "TOO_MANY_REGISTRATIONS"
        const val FCM_HARD_FAILURE_COOLDOWN_MS = 24L * 60L * 60L * 1000L

        internal fun shouldAttemptFcmRegistration(
            cachedToken: String?,
            backoffUntilMs: Long,
            nowMs: Long,
            forceRefresh: Boolean
        ): Boolean {
            if (forceRefresh) return true
            if (!cachedToken.isNullOrBlank()) return false
            return nowMs >= backoffUntilMs
        }

        internal fun isTooManyRegistrationsError(throwable: Throwable?): Boolean {
            var current = throwable
            while (current != null) {
                if (current.message?.contains(FCM_TOO_MANY_REGISTRATIONS, ignoreCase = true) == true) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        
        // MDM-Grade Resilience: Global Crash Recovery and Auto-Relocking
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e("SentinelApplication", "FATAL CRASH DETECTED in thread: ${thread.name}", throwable)
            
            val isKioskOrLockActive = try {
                MainActivity.isKioskOrLockActive(this)
            } catch (e: Exception) {
                false
            }

            if (isKioskOrLockActive) {
                Log.w("SentinelApplication", "Secure Lock/Kiosk was active during crash! Executing resilient lock restoration...")
                
                // Save crash report in preferences for diagnostic auditing on next launch
                try {
                    val prefs = getSharedPreferences("sentinel_prefs", MODE_PRIVATE)
                    val currentLogs = prefs.getString("stored_diagnostic_crashes", "") ?: ""
                    val newCrashLog = "🔔 SECURE SYSTEM RESTORED: App crashed in thread '${thread.name}' due to: ${throwable.localizedMessage}\n" +
                            Log.getStackTraceString(throwable) + "\n\n$currentLogs"
                    prefs.edit()
                        .putString("stored_diagnostic_crashes", newCrashLog.take(8000))
                        .putBoolean("pending_crash_audit_insert", true)
                        .apply()
                } catch (e: Exception) {
                    Log.e("SentinelApplication", "Failed to save crash diagnostics", e)
                }
                
                // Trigger immediate secure relaunch of MainActivity
                try {
                    MainActivity.relaunchFromApplication(this)
                } catch (e: Exception) {
                    Log.e("SentinelApplication", "Failed to launch crash recovery intent", e)
                }
            }
            
            // Pass to system handler to properly finalize
            if (defaultHandler != null) {
                defaultHandler.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(10)
            }
        }


        // Real Firebase Initialization
        try {
            if (FirebaseApp.getApps(this).isEmpty()) {
                FirebaseApp.initializeApp(this)
                Log.d("SentinelApplication", "FirebaseApp initialized.")
            }
        } catch (e: Exception) {
            Log.e("SentinelApplication", "Root Firebase initialization error", e)
        }

        // Initialize Enterprise Diagnostic Logging & Auth/Enrollment Tracer
        try {
            com.example.util.SentinelDiagnosticsLogger.init(this)
        } catch (e: Exception) {
            Log.e("SentinelApplication", "SentinelDiagnosticsLogger init error", e)
        }

        // Initialize and Sync Real FCM Token
        registerFcmToken()

        registerActivityLifecycleCallbacks(this)
        Log.d("SentinelApplication", "SentinelX security context and LifecycleCallbacks registered.")
        
        schedulePeriodicHeartbeat()
    }

    fun registerFcmToken(forceRefresh: Boolean = false) {
        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val cachedToken = prefs.getString(PREF_FCM_TOKEN, null)
        val backoffUntilMs = prefs.getLong(PREF_FCM_BACKOFF_UNTIL_MS, 0L)
        val nowMs = System.currentTimeMillis()

        if (!forceRefresh && !cachedToken.isNullOrBlank()) {
            appScope.launch {
                com.example.service.SentinelFirebaseMessagingService.syncTokenToFirestore(
                    applicationContext,
                    cachedToken
                )
            }
            return
        }

        if (!shouldAttemptFcmRegistration(cachedToken, backoffUntilMs, nowMs, forceRefresh)) {
            Log.i(
                "SentinelApplication",
                "FCM token registration paused due to previous ${prefs.getString(PREF_FCM_HARD_FAILURE_CODE, "failure")} cooldown; Firestore listener fallback remains active."
            )
            return
        }

        if (!fcmRegistrationInFlight.compareAndSet(false, true)) {
            return
        }

        appScope.launch {
            try {
                val messaging = com.google.firebase.messaging.FirebaseMessaging.getInstance()
                messaging.isAutoInitEnabled = true
                @Suppress("DEPRECATION")
                val tokenTask = messaging.token
                tokenTask
                    .addOnSuccessListener { token ->
                        if (!token.isNullOrBlank()) {
                            prefs.edit()
                                .putString(PREF_FCM_TOKEN, token)
                                .remove(PREF_FCM_HARD_FAILURE_CODE)
                                .remove(PREF_FCM_BACKOFF_UNTIL_MS)
                                .apply()
                            Log.i("SentinelApplication", "FCM token fetched (len=${token.length}, suffix=...${token.takeLast(6)})")
                            appScope.launch {
                                com.example.service.SentinelFirebaseMessagingService.syncTokenToFirestore(
                                    applicationContext,
                                    token
                                )
                            }
                        }
                    }
                    .addOnFailureListener { e ->
                        if (isTooManyRegistrationsError(e)) {
                            try {
                                messaging.isAutoInitEnabled = false
                            } catch (_: Throwable) {
                            }
                            prefs.edit()
                                .putString(PREF_FCM_HARD_FAILURE_CODE, FCM_TOO_MANY_REGISTRATIONS)
                                .putLong(PREF_FCM_BACKOFF_UNTIL_MS, System.currentTimeMillis() + FCM_HARD_FAILURE_COOLDOWN_MS)
                                .apply()
                            Log.w(
                                "SentinelApplication",
                                "FCM hit $FCM_TOO_MANY_REGISTRATIONS (device/emulator Play Services quota reached). Auto-init paused for 24h; Firestore real-time sync remains active."
                            )
                        } else {
                            Log.w("SentinelApplication", "FCM token fetch failed: ${e.message}")
                        }
                    }
                    .addOnCompleteListener {
                        fcmRegistrationInFlight.set(false)
                    }
            } catch (t: Throwable) {
                fcmRegistrationInFlight.set(false)
                if (isTooManyRegistrationsError(t)) {
                    prefs.edit()
                        .putString(PREF_FCM_HARD_FAILURE_CODE, FCM_TOO_MANY_REGISTRATIONS)
                        .putLong(PREF_FCM_BACKOFF_UNTIL_MS, System.currentTimeMillis() + FCM_HARD_FAILURE_COOLDOWN_MS)
                        .apply()
                }
                Log.w("SentinelApplication", "FCM registration skipped: ${t.message}")
            }
        }
    }

    private fun schedulePeriodicHeartbeat() {
        try {
            val heartbeatRequest = PeriodicWorkRequestBuilder<HeartbeatWorker>(
                15, TimeUnit.MINUTES
            ).build()

            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "SentinelHeartbeatWork",
                ExistingPeriodicWorkPolicy.KEEP,
                heartbeatRequest
            )
            Log.i("SentinelApplication", "Periodic WorkManager SentinelHeartbeatWork enqueued successfully.")
        } catch (e: Exception) {
            Log.e("SentinelApplication", "Failed to enqueue periodic heartbeat worker", e)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

    override fun onActivityStarted(activity: Activity) {}

    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) {
            MainActivity.isMainActivityInForeground = true
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity is MainActivity) {
            MainActivity.isMainActivityInForeground = false
        }
    }

    override fun onActivityStopped(activity: Activity) {
        // MainActivity.onStop() owns overlay presentation and relaunching with full unlock state cleanup.
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

    override fun onActivityDestroyed(activity: Activity) {
        if (activity is MainActivity) {
            // Only relaunch if lock is active and it's not a normal finish
            if (MainActivity.isKioskOrLockActive(this) && !activity.isFinishing) {
                Log.w("SentinelApplication", "MainActivity destroyed during active lock! Immediate security relaunch triggered.")
                MainActivity.relaunchFromApplication(this)
            }
        }
    }
}

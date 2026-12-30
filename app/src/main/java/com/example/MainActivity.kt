package com.example

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.appcompat.app.AppCompatActivity
import com.example.ui.SentinelXApp
import com.example.ui.theme.MyApplicationTheme

class MainActivity : AppCompatActivity() {
    private var lastRelaunchTime = 0L
    private var pendingLockTaskRunnable: Runnable? = null
    private var lastConfiguredLockedState: Boolean? = null

    fun cancelPendingLockTasks() {
        pendingLockTaskRunnable?.let {
            window.decorView.removeCallbacks(it)
            pendingLockTaskRunnable = null
        }
    }

    private val kioskReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                "com.example.ACTION_ENFORCE_PINNING" -> {
                    if (isKioskOrLockActive()) {
                        if (isMainActivityInForeground) {
                            updateLockTask(true)
                        } else {
                            relaunchFromApplication(context)
                        }
                    }
                }
                "com.example.ACTION_UPDATE_LOCK_TASK" -> {
                    if (isMainActivityInForeground || !isKioskOrLockActive()) {
                        updateLockTask(isKioskOrLockActive())
                    } else {
                        relaunchFromApplication(context)
                    }
                }
            }
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        try {
            com.example.service.SentinelForegroundService.startService(this)
        } catch (e: Throwable) {
            Log.e("MainActivity", "Error starting SentinelForegroundService: ${e.message}")
        }
        permissions.entries.forEach {
            Log.d("MainActivity", "Permission ${it.key} granted: ${it.value}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentInstance = this
        enableEdgeToEdge()
        configureLockScreenWindowFlags()
        
        val permissionsToRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            permissionsToRequest.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (permissionsToRequest.isNotEmpty()) {
            requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())
        }

        // Permissions and admin policies are requested interactively via EducationalPermissionsDialog or when user enables them in dashboard

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isKioskOrLockActive()) {
                    // Consume back press to block it completely in kiosk/lock mode
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        val filter = IntentFilter().apply {
            addAction("com.example.ACTION_ENFORCE_PINNING")
            addAction("com.example.ACTION_UPDATE_LOCK_TASK")
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            kioskReceiver,
            filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )

        setContent {
            MyApplicationTheme {
                Surface(
                    modifier = Modifier.fillMaxSize()
                ) {
                    com.example.ui.AuthWrapper {
                        SentinelXApp()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelPendingLockTasks()
        if (currentInstance == this) {
            currentInstance = null
        }
        try {
            unregisterReceiver(kioskReceiver)
        } catch (e: Exception) {
            Log.w("MainActivity", "kioskReceiver already unregistered: ${e.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        isMainActivityInForeground = true
        configureLockScreenWindowFlags()
        // We will trigger updateLockTask in onWindowFocusChanged for better reliability
    }

    override fun onPause() {
        super.onPause()
        isMainActivityInForeground = false
    }

    private fun showKioskOverlay() {
        com.example.util.LockOverlayManager.showOverlay(
            this,
            "KIOSK",
            "DEVICE IS MANAGED. PLEASE RETURN TO SENTINEL-X."
        ) { pin ->
            val authorized = com.example.util.PolicyEnforcementManager.authorizeLocalUnlock(this, pin)
            if (authorized) {
                getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("kiosk_mode_enabled", false)
                    .putBoolean("central_lock_enforced", false)
                    .apply()
                com.example.util.PolicyEnforcementManager.setPolicyState(this, com.example.util.SecurityPolicyState.NORMAL, "Unlocked via overlay")
                updateLockTask(false)
            }
            authorized
        }
    }

    override fun onStop() {
        super.onStop()
        if (isKioskOrLockActive()) {
            showKioskOverlay()
            relaunchLockScreen()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isKioskOrLockActive()) {
            showKioskOverlay()
            relaunchLockScreen()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        
        if (System.currentTimeMillis() < unlockGracePeriodUntil) {
            cancelPendingLockTasks()
            updateLockTask(false)
            return
        }

        if (hasFocus) {
            if (isKioskOrLockActive()) {
                com.example.util.LockOverlayManager.hideOverlay()
                val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                val isDeviceOwner = dpm?.isDeviceOwnerApp(packageName) == true
                val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                val allowManualPinning = prefs.getBoolean("enable_screen_pinning_kiosk", false)

                // Schedule lock task pinning if Device Owner (silent auto-pinning)
                // or if user explicitly enabled manual screen pinning kiosk mode.
                if (isDeviceOwner || allowManualPinning) {
                    cancelPendingLockTasks()
                    val runnable = Runnable {
                        if (hasWindowFocus() && isKioskOrLockActive() && System.currentTimeMillis() >= unlockGracePeriodUntil) {
                            updateLockTask(true)
                        }
                    }
                    pendingLockTaskRunnable = runnable
                    window.decorView.postDelayed(runnable, 500)
                }
            } else {
                cancelPendingLockTasks()
                updateLockTask(false)
            }
        }
    }


    fun isKioskOrLockActive(): Boolean {
        return isKioskOrLockActive(this)
    }

    fun updateLockTask(active: Boolean) {
        if (System.currentTimeMillis() < unlockGracePeriodUntil && active) {
            Log.d("MainActivity", "Suppressing updateLockTask(true) during active unlock grace period.")
            return
        }
        val combinedActive = isKioskOrLockActive()
        configureLockScreenWindowFlags()
        val now = System.currentTimeMillis()
        
        try {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val currentLockTaskState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                activityManager?.lockTaskModeState ?: ActivityManager.LOCK_TASK_MODE_NONE
            } else {
                ActivityManager.LOCK_TASK_MODE_NONE
            }
            val isInLockTask = currentLockTaskState != ActivityManager.LOCK_TASK_MODE_NONE

            Log.d("MainActivity", "updateLockTask - active: $active, combinedActive: $combinedActive, isInLockTask: $isInLockTask, currentLockTaskState: $currentLockTaskState")

            if (combinedActive && !isInLockTask) {
                val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                val isDeviceOwner = dpm?.isDeviceOwnerApp(packageName) == true
                val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                val allowManualPinning = prefs.getBoolean("enable_screen_pinning_kiosk", false)

                if (!isDeviceOwner && !allowManualPinning) {
                    Log.i("MainActivity", "Screen pinning disabled in settings. Device is secured via Overlay and Window flags.")
                    return
                }

                if (!isDeviceOwner && now - lastLockTaskRequestTime < 2500L) {
                    Log.d("MainActivity", "Throttling pinning request to avoid excessive dialogs.")
                    return
                }
                lastLockTaskRequestTime = now

                try {
                    if (dpm != null && isDeviceOwner) {
                        val adminName = com.example.util.DeviceAdminHelper.getAdminComponentName(this)
                        dpm.setLockTaskPackages(adminName, arrayOf(packageName))
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            dpm.setLockTaskFeatures(adminName, 0)
                        }
                        Log.i("MainActivity", "Configured Device Owner LockTask packages for silent auto-pinning.")
                    }
                } catch (e: Exception) {
                    Log.e("MainActivity", "Error configuring LockTask packages via DPM", e)
                }

                try {
                    if (isMainActivityInForeground) {
                        startLockTask()
                        Log.i("MainActivity", "startLockTask() invoked successfully.")
                    } else {
                        Log.i("MainActivity", "Not in foreground, relaunching to start lock task.")
                        relaunchFromApplication(this)
                    }
                } catch (e: IllegalArgumentException) {
                    Log.e("MainActivity", "Failed to start lock task pinning (task not in foreground)", e)
                } catch (e: Exception) {
                    Log.e("MainActivity", "Failed to start lock task pinning", e)
                }
            } else if (!combinedActive && isInLockTask) {
                try {
                    stopLockTask()
                    Log.i("MainActivity", "stopLockTask() invoked successfully.")
                } catch (e: Exception) {
                    Log.e("MainActivity", "Failed to stop lock task pinning", e)
                }

                try {
                    val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                    if (dpm != null) {
                        val adminName = com.example.util.DeviceAdminHelper.getAdminComponentName(this)
                        if (dpm.isDeviceOwnerApp(packageName)) {
                            dpm.setLockTaskPackages(adminName, emptyArray())
                        }
                    }
                } catch (e: Exception) {
                    Log.e("MainActivity", "Error clearing LockTask packages via DPM", e)
                }
            } else {
                Log.d("MainActivity", "No lock task state change required. Already in desired state.")
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Fatal error in updateLockTask status evaluation", e)
        }
    }

    private fun configureLockScreenWindowFlags() {
        val locked = isKioskOrLockActive()
        if (locked == lastConfiguredLockedState) return
        lastConfiguredLockedState = locked
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(locked)
            setTurnScreenOn(locked)
        }
        @Suppress("DEPRECATION")
        val flags = WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        if (locked) {
            window.addFlags(flags)
        } else {
            window.clearFlags(flags)
        }
    }

    private fun relaunchLockScreen() {
        val now = System.currentTimeMillis()
        if (now - lastRelaunchTime < 5_000L) {
            return
        }
        lastRelaunchTime = now
        relaunchFromApplication(this)
    }

    companion object {
        @Volatile
        var currentInstance: MainActivity? = null

        @Volatile
        var unlockGracePeriodUntil: Long = 0L

        @Volatile
        var isMainActivityInForeground: Boolean = false

        @Volatile
        var isLockActive: Boolean = false

        @Volatile
        var isBiometricPromptActive: Boolean = false

        @Volatile
        private var lastGlobalRelaunchTime = 0L

        @Volatile
        private var lastLockTaskRequestTime = 0L

        fun notifyUnlockSuccessful(context: Context) {
            unlockGracePeriodUntil = System.currentTimeMillis() + 6000L
            isLockActive = false
            currentInstance?.cancelPendingLockTasks()
            currentInstance?.updateLockTask(false)
            com.example.util.LockOverlayManager.hideOverlay()
            Log.i("MainActivity", "Unlock registered. Grace period active for 6000ms. Lock tasks and pinning canceled.")
        }

        fun isKioskOrLockActive(context: Context): Boolean {
            if (System.currentTimeMillis() < unlockGracePeriodUntil) {
                return false
            }
            val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            val isKioskActive = prefs.getBoolean("kiosk_mode_enabled", false) ||
                prefs.getBoolean("central_lock_enforced", false)
            
            val isPolicyLocked = try {
                com.example.util.PolicyEnforcementManager.isPolicyLocked(context)
            } catch (e: Throwable) {
                false
            }
            
            return isLockActive || isKioskActive || isPolicyLocked
        }

        fun relaunchFromApplication(context: Context) {
            val now = System.currentTimeMillis()
            if (now - lastGlobalRelaunchTime < 5_000L) {
                return
            }
            lastGlobalRelaunchTime = now

            val appContext = context.applicationContext
            val intent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("EXTRA_FORCE_LOCK_SCREEN", true)
            }
            val options = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            }
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                1001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // 1. Primary: PendingIntent with explicit BAL option
            var sentSuccessfully = false
            try {
                pendingIntent.send(appContext, 0, null, null, null, null, options.toBundle())
                sentSuccessfully = true
            } catch (e: Exception) {
                Log.w("MainActivity", "Direct PendingIntent relaunch failed, trying fallback", e)
            }

            // 2. Fallback: direct startActivity if PendingIntent failed
            if (!sentSuccessfully) {
                try {
                    appContext.startActivity(intent)
                    sentSuccessfully = true
                } catch (ex: Exception) {
                    Log.w("MainActivity", "Direct startActivity failed, scheduling alarm fallback", ex)
                }
            }

            // 3. Last-resort AlarmManager fallback only when direct launches failed
            if (!sentSuccessfully) {
                try {
                    val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
                    if (alarmManager != null) {
                        val canScheduleExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            try {
                                alarmManager.canScheduleExactAlarms()
                            } catch (e: SecurityException) {
                                false
                            }
                        } else {
                            true
                        }
                        val triggerAt = System.currentTimeMillis() + 200L
                        when {
                            canScheduleExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                                alarmManager.setExactAndAllowWhileIdle(
                                    android.app.AlarmManager.RTC_WAKEUP,
                                    triggerAt,
                                    pendingIntent
                                )
                            }
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                                alarmManager.setAndAllowWhileIdle(
                                    android.app.AlarmManager.RTC_WAKEUP,
                                    triggerAt,
                                    pendingIntent
                                )
                            }
                            else -> {
                                alarmManager.set(
                                    android.app.AlarmManager.RTC_WAKEUP,
                                    triggerAt,
                                    pendingIntent
                                )
                            }
                        }
                        Log.i("MainActivity", "Scheduled AlarmManager fallback relaunch (exact=$canScheduleExact).")
                    }
                } catch (e: Exception) {
                    Log.e("MainActivity", "AlarmManager relaunch scheduling failed", e)
                }
            }
        }

        fun wakeUpDeviceScreen(context: Context) {
            try {
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                if (!powerManager.isInteractive) {
                    @Suppress("DEPRECATION")
                    val wakeLock = powerManager.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK or
                            PowerManager.ACQUIRE_CAUSES_WAKEUP or
                            PowerManager.ON_AFTER_RELEASE,
                        "SentinelX:LockWakeLock"
                    )
                    wakeLock.acquire(3000L)
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Failed to wake device screen", e)
            }
        }
    }
}



package com.example.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.example.MainActivity
import com.example.data.AuditLogEntity
import com.example.data.SentinelDatabase
import com.example.service.DeviceAgentManager
import com.example.service.KioskService
import com.example.util.DeviceAdminHelper
import com.example.util.LockOverlayManager
import com.example.util.PolicyEnforcementManager
import com.example.util.SecurityPolicyState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class SentinelDeviceAdminReceiver : DeviceAdminReceiver() {

    private fun runAsyncWithResult(block: suspend () -> Unit) {
        val pendingResult = goAsync()
        adminScope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.e(TAG, "Async DeviceAdminReceiver operation failed", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        val appContext = context.applicationContext
        Log.i(TAG, "[ENROLLMENT] Profile provisioning complete. SentinelX is now Device Owner.")
        PolicyEnforcementManager.setPolicyState(
            appContext,
            SecurityPolicyState.ENROLLED,
            "Device Owner provisioning completed successfully"
        )
        DeviceAdminHelper.autoGrantSmsPermissions(appContext)
    }

    override fun onLockTaskModeEntering(context: Context, intent: Intent, pkg: String) {
        super.onLockTaskModeEntering(context, intent, pkg)
        Log.i(TAG, "[KIOSK] LockTask mode entering for package: $pkg")
    }

    override fun onLockTaskModeExiting(context: Context, intent: Intent) {
        super.onLockTaskModeExiting(context, intent)
        val appContext = context.applicationContext
        Log.w(TAG, "[KIOSK] LockTask mode exiting.")
        if (MainActivity.isKioskOrLockActive(appContext)) {
            Log.w(TAG, "[POLICY] LockTask exited while app/device is LOCKED! Re-enforcing immediately...")
            PolicyEnforcementManager.enforceCurrentPolicy(appContext, "Unauthorized LockTask unpinning")
            MainActivity.relaunchFromApplication(appContext)
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        val appContext = context.applicationContext
        Toast.makeText(appContext, "Sentinel-X Device Admin Enabled", Toast.LENGTH_SHORT).show()
        Log.i(TAG, "Device Admin Granted: Remote Screen Lock Active")

        PolicyEnforcementManager.reconcilePolicyOnBoot(appContext)

        runAsyncWithResult {
            val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
            dao.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "SECURITY LEVEL ELEVATED: Device Administrator Privileges have been authorized. Advanced anti-theft monitoring initialized.",
                    level = "INFO",
                    deviceId = DeviceAgentManager.getLocalDeviceId(appContext)
                )
            )
        }
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        Log.w(TAG, "Device Admin Disable Requested")
        return "Disabling SentinelX Device Admin will turn off remote screen lock capabilities. If this device is managed by an organization, contact your administrator."
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        val appContext = context.applicationContext
        Toast.makeText(appContext, "SentinelX Device Admin Disabled", Toast.LENGTH_SHORT).show()
        Log.i(TAG, "Device Admin Revoked")

        val prefs = appContext.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val lockOnDisable = prefs.getBoolean("lock_on_admin_disable", false)

        if (lockOnDisable) {
            KioskService.startService(appContext)
            LockOverlayManager.showOverlay(
                appContext,
                "LOST",
                "CRITICAL BREACH: Device Admin Privileges Revoked!"
            ) { pin ->
                PolicyEnforcementManager.authorizeLocalUnlock(appContext, pin)
            }
            PolicyEnforcementManager.setPolicyState(
                appContext,
                SecurityPolicyState.LOST,
                "Device Admin Privileges Revoked"
            )
        }

        runAsyncWithResult {
            val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
            val localId = DeviceAgentManager.getLocalDeviceId(appContext)
            dao.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = if (lockOnDisable) {
                        "Device Admin revoked while lock-on-disable was armed. Emergency lockout activated."
                    } else {
                        "Device Admin privileges were deactivated by the user."
                    },
                    level = if (lockOnDisable) "CRITICAL" else "WARNING",
                    deviceId = localId
                )
            )

            if (lockOnDisable) {
                val localDevice = dao.getDeviceById(localId)
                if (localDevice != null) {
                    dao.updateDevice(
                        localDevice.copy(
                            isLostMode = true,
                            isLocked = true,
                            customLostMessage = "CRITICAL BREACH: Device Admin Privileges Revoked!",
                            customLostContact = "Enter your Master PIN or recovery token to restore authorization."
                        )
                    )
                }
                MainActivity.relaunchFromApplication(appContext)
            }
        }
    }

    override fun onPasswordChanged(context: Context, intent: Intent) {
        super.onPasswordChanged(context, intent)
        val appContext = context.applicationContext
        Log.i(TAG, "Device Password Changed")
        runAsyncWithResult {
            val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
            dao.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "System lockscreen password has been updated. Verifying policy alignment...",
                    level = "INFO",
                    deviceId = DeviceAgentManager.getLocalDeviceId(appContext)
                )
            )
        }
    }

    override fun onPasswordFailed(context: Context, intent: Intent) {
        super.onPasswordFailed(context, intent)
        val appContext = context.applicationContext
        Log.w(TAG, "Device Password Failed")
        runAsyncWithResult {
            val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
            dao.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = "UNAUTHORIZED ACCESS ATTEMPT: Failed screen unlock passcode entered on the hardware interface.",
                    level = "WARNING",
                    deviceId = DeviceAgentManager.getLocalDeviceId(appContext)
                )
            )
        }
    }

    override fun onPasswordSucceeded(context: Context, intent: Intent) {
        super.onPasswordSucceeded(context, intent)
        val appContext = context.applicationContext
        Log.i(TAG, "Device Password Succeeded on system keyguard.")
        runAsyncWithResult {
            val dao = SentinelDatabase.getDatabase(appContext).sentinelDao()
            val prefs = appContext.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            val localId = DeviceAgentManager.getLocalDeviceId(appContext)
            val localDevice = dao.getDeviceById(localId)
            val isLocked = (localDevice != null && (localDevice.isLocked || localDevice.isLostMode)) ||
                prefs.getBoolean("central_lock_enforced", false) ||
                prefs.getBoolean("kiosk_mode_enabled", false) ||
                PolicyEnforcementManager.isPolicyLocked(appContext)

            dao.insertAuditLog(
                AuditLogEntity(
                    timestamp = System.currentTimeMillis(),
                    message = if (isLocked) {
                        "[POLICY] MDM LOCK OVERRIDE PREVENTED: System device PIN/Password was entered, but MDM Remote Lock is ACTIVE. Re-enforcing Sentinel-X lock task mode."
                    } else {
                        "Device successfully unlocked via hardware passcode screen. Welcome back, agent."
                    },
                    level = if (isLocked) "CRITICAL" else "INFO",
                    deviceId = localId
                )
            )

            if (isLocked) {
                Log.w(TAG, "Hardware keyguard unlocked, but MDM policy is LOCKED. Re-enforcing LockTask mode.")
                MainActivity.wakeUpDeviceScreen(appContext)
                MainActivity.relaunchFromApplication(appContext)
                PolicyEnforcementManager.enforceCurrentPolicy(appContext, "System keyguard unlocked while policy locked")
            }
        }
    }

    override fun onPasswordExpiring(context: Context, intent: Intent) {
        super.onPasswordExpiring(context, intent)
        Log.w(TAG, "Device Password Expiring according to device admin security policy")
    }

    companion object {
        private const val TAG = "SentinelAdminReceiver"
        private val adminScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}


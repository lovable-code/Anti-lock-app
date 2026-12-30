package com.example.util

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.example.receiver.SentinelDeviceAdminReceiver

@Suppress("DEPRECATION")
object DeviceAdminHelper {
    private const val TAG = "DeviceAdminHelper"

    private fun getDpm(context: Context): DevicePolicyManager? {
        return context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
    }

    fun getAdminComponentName(context: Context): ComponentName {
        return ComponentName(context, SentinelDeviceAdminReceiver::class.java)
    }

    fun isDeviceAdminActive(context: Context): Boolean {
        return try {
            getDpm(context)?.isAdminActive(getAdminComponentName(context)) ?: false
        } catch (e: SecurityException) {
            Log.w(TAG, "isDeviceAdminActive SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "isDeviceAdminActive failed", e)
            false
        }
    }

    const val PREF_TURN_SCREEN_OFF_ON_LOCK = "turn_screen_off_on_lock"

    fun shouldTurnScreenOffOnLock(context: Context): Boolean {
        return try {
            context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                .getBoolean(PREF_TURN_SCREEN_OFF_ON_LOCK, false)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read $PREF_TURN_SCREEN_OFF_ON_LOCK preference", e)
            false
        }
    }

    fun lockDeviceScreenNow(context: Context, forceHardwareLock: Boolean = false): Boolean {
        if (!forceHardwareLock && !shouldTurnScreenOffOnLock(context)) {
            Log.i(TAG, "Skipping lockNow(): $PREF_TURN_SCREEN_OFF_ON_LOCK is disabled; keeping display on for SentinelX lock screen")
            return true
        }
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context)) {
                devicePolicyManager.lockNow()
                true
            } else {
                Log.e(TAG, "Cannot lock screen: Device Admin is not active")
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "lockDeviceScreenNow SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "lockDeviceScreenNow failed", e)
            false
        }
    }

    fun deactivateDeviceAdmin(context: Context): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context)) {
                devicePolicyManager.removeActiveAdmin(getAdminComponentName(context))
                true
            } else false
        } catch (e: SecurityException) {
            Log.e(TAG, "deactivateDeviceAdmin SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "deactivateDeviceAdmin failed", e)
            false
        }
    }

    fun wipeDeviceNow(context: Context): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context)) {
                devicePolicyManager.wipeData(0)
                true
            } else {
                Log.e(TAG, "Cannot wipe device: Device Admin is not active")
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "wipeDeviceNow SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "wipeDeviceNow failed", e)
            false
        }
    }

    fun isDeviceOwnerApp(context: Context): Boolean {
        return try {
            getDpm(context)?.isDeviceOwnerApp(context.packageName) ?: false
        } catch (e: SecurityException) {
            Log.w(TAG, "isDeviceOwnerApp SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "isDeviceOwnerApp failed", e)
            false
        }
    }

    fun isProfileOwnerApp(context: Context): Boolean {
        return try {
            getDpm(context)?.isProfileOwnerApp(context.packageName) ?: false
        } catch (e: SecurityException) {
            Log.w(TAG, "isProfileOwnerApp SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "isProfileOwnerApp failed", e)
            false
        }
    }

    fun isLockTaskPermitted(context: Context): Boolean {
        return try {
            getDpm(context)?.isLockTaskPermitted(context.packageName) ?: false
        } catch (e: SecurityException) {
            Log.w(TAG, "isLockTaskPermitted SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "isLockTaskPermitted failed", e)
            false
        }
    }

    fun canControlCameraPolicy(context: Context): Boolean {
        if (!isDeviceAdminActive(context)) return false
        if (isDeviceOwnerApp(context) || isProfileOwnerApp(context)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (context.checkSelfPermission("android.permission.MANAGE_DEVICE_POLICY_CAMERA") == PackageManager.PERMISSION_GRANTED) {
                return true
            }
        }
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    }

    fun getCameraDisabled(context: Context): Boolean {
        return try {
            val dpm = getDpm(context) ?: return false
            if (!isDeviceAdminActive(context)) return false
            dpm.getCameraDisabled(getAdminComponentName(context))
        } catch (e: SecurityException) {
            Log.w(TAG, "getCameraDisabled SecurityException", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "getCameraDisabled failed", e)
            false
        }
    }

    fun setCameraDisabled(context: Context, disabled: Boolean): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (!isDeviceAdminActive(context)) {
                Log.w(TAG, "Cannot set camera disabled: Device Admin is not active")
                return false
            }
            if (!canControlCameraPolicy(context)) {
                Log.w(
                    TAG,
                    "Cannot set camera disabled: requires Device Owner, Profile Owner, or MANAGE_DEVICE_POLICY_CAMERA privilege"
                )
                return false
            }
            devicePolicyManager.setCameraDisabled(getAdminComponentName(context), disabled)
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "setCameraDisabled SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setCameraDisabled failed", e)
            false
        }
    }

    fun canControlKeyguardPolicy(context: Context): Boolean {
        if (!isDeviceAdminActive(context)) return false
        if (isDeviceOwnerApp(context) || isProfileOwnerApp(context)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (context.checkSelfPermission("android.permission.MANAGE_DEVICE_POLICY_KEYGUARD") == PackageManager.PERMISSION_GRANTED) {
                return true
            }
        }
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    }

    fun setKeyguardDisabledFeatures(context: Context, features: Int): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (!isDeviceAdminActive(context)) {
                Log.w(TAG, "setKeyguardDisabledFeatures requires active Device Admin")
                return false
            }
            if (!canControlKeyguardPolicy(context)) {
                Log.w(
                    TAG,
                    "setKeyguardDisabledFeatures requires Device Owner, Profile Owner, or MANAGE_DEVICE_POLICY_KEYGUARD privilege"
                )
                return false
            }
            devicePolicyManager.setKeyguardDisabledFeatures(getAdminComponentName(context), features)
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "setKeyguardDisabledFeatures SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setKeyguardDisabledFeatures failed", e)
            false
        }
    }

    fun setUninstallBlocked(context: Context, packageName: String, blocked: Boolean): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                devicePolicyManager.setUninstallBlocked(getAdminComponentName(context), packageName, blocked)
                true
            } else {
                Log.e(TAG, "Cannot setUninstallBlocked: Requires Device Owner privileges")
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "setUninstallBlocked SecurityException for package $packageName", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setUninstallBlocked failed for package $packageName", e)
            false
        }
    }

    fun getRequestAdminIntent(context: Context): Intent {
        return Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, getAdminComponentName(context))
        }
    }

    fun setLockTaskPackages(context: Context, packages: Array<String>): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                devicePolicyManager.setLockTaskPackages(getAdminComponentName(context), packages)
                true
            } else {
                Log.e(TAG, "setLockTaskPackages requires Device Owner privileges")
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "setLockTaskPackages SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setLockTaskPackages failed", e)
            false
        }
    }

    fun setLockTaskFeatures(context: Context, features: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Log.i(TAG, "setLockTaskFeatures skipped: requires API 28+")
            return true
        }
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                devicePolicyManager.setLockTaskFeatures(getAdminComponentName(context), features)
                true
            } else {
                Log.e(TAG, "setLockTaskFeatures requires Device Owner privileges")
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "setLockTaskFeatures SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setLockTaskFeatures failed", e)
            false
        }
    }

    fun clearUserRestrictions(context: Context): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                val admin = getAdminComponentName(context)
                devicePolicyManager.clearUserRestriction(admin, android.os.UserManager.DISALLOW_FACTORY_RESET)
                devicePolicyManager.clearUserRestriction(admin, android.os.UserManager.DISALLOW_SAFE_BOOT)
                devicePolicyManager.clearUserRestriction(admin, android.os.UserManager.DISALLOW_UNINSTALL_APPS)
                devicePolicyManager.clearUserRestriction(admin, android.os.UserManager.DISALLOW_USB_FILE_TRANSFER)
                devicePolicyManager.clearUserRestriction(admin, android.os.UserManager.DISALLOW_CREATE_WINDOWS)
                setUserControlDisabled(context, emptyList())
                true
            } else false
        } catch (e: SecurityException) {
            Log.e(TAG, "clearUserRestrictions SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "clearUserRestrictions failed", e)
            false
        }
    }

    /**
     * Enforces anti-tamper restrictions so user/thief cannot factory reset, safe boot,
     * or uninstall SentinelX even if completely offline.
     */
    fun applyAntiTamperRestrictions(context: Context): Boolean {
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                val admin = getAdminComponentName(context)
                devicePolicyManager.addUserRestriction(admin, android.os.UserManager.DISALLOW_SAFE_BOOT)
                devicePolicyManager.addUserRestriction(admin, android.os.UserManager.DISALLOW_FACTORY_RESET)
                devicePolicyManager.addUserRestriction(admin, android.os.UserManager.DISALLOW_UNINSTALL_APPS)
                devicePolicyManager.addUserRestriction(admin, android.os.UserManager.DISALLOW_USB_FILE_TRANSFER)
                true
            } else false
        } catch (e: SecurityException) {
            Log.e(TAG, "applyAntiTamperRestrictions SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "applyAntiTamperRestrictions failed", e)
            false
        }
    }

    /**
     * Blocks Settings -> Force Stop and Clear Data for protected DPC packages on Android 11+ (API 30+).
     * Pass an empty list to restore normal user control.
     */
    fun setUserControlDisabled(context: Context, packages: List<String>): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return true
        }
        return try {
            val dpm = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                dpm.setUserControlDisabledPackages(getAdminComponentName(context), packages)
                true
            } else {
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "setUserControlDisabled SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setUserControlDisabled failed", e)
            false
        }
    }

    /**
     * Configures enterprise Factory Reset Protection (FRP) accounts on Android 11+ (API 30+)
     * so unauthorized resets require an authorized IT/owner Google account ID.
     */
    fun applyFactoryResetProtectionPolicy(context: Context, adminAccountIds: List<String>): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return true
        }
        val cleanAccounts = adminAccountIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanAccounts.isEmpty()) return false
        return try {
            val dpm = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                val policy = android.app.admin.FactoryResetProtectionPolicy.Builder()
                    .setFactoryResetProtectionAccounts(cleanAccounts)
                    .setFactoryResetProtectionEnabled(true)
                    .build()
                dpm.setFactoryResetProtectionPolicy(getAdminComponentName(context), policy)
                true
            } else {
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "applyFactoryResetProtectionPolicy SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "applyFactoryResetProtectionPolicy failed", e)
            false
        }
    }

    /**
     * Prevents third-party overlay windows (e.g., SYSTEM_ALERT_WINDOW bypass attempts)
     * while the device is in active Kiosk/Lock state on Device Owner hardware.
     */
    fun setDisallowCreateWindows(context: Context, disallow: Boolean): Boolean {
        return try {
            val dpm = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                val admin = getAdminComponentName(context)
                if (disallow) {
                    dpm.addUserRestriction(admin, android.os.UserManager.DISALLOW_CREATE_WINDOWS)
                } else {
                    dpm.clearUserRestriction(admin, android.os.UserManager.DISALLOW_CREATE_WINDOWS)
                }
                true
            } else {
                false
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "setDisallowCreateWindows SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setDisallowCreateWindows failed", e)
            false
        }
    }

    /**
     * Returns true if at least one Device Owner anti-tamper UserManager restriction is currently active.
     */
    fun isAntiTamperActive(context: Context): Boolean {
        return try {
            val userManager = context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
                ?: return false
            val restrictions = userManager.userRestrictions
            restrictions.getBoolean(android.os.UserManager.DISALLOW_SAFE_BOOT, false) ||
                restrictions.getBoolean(android.os.UserManager.DISALLOW_FACTORY_RESET, false) ||
                restrictions.getBoolean(android.os.UserManager.DISALLOW_UNINSTALL_APPS, false)
        } catch (e: Exception) {
            Log.w(TAG, "isAntiTamperActive check failed: ${e.message}")
            false
        }
    }

    /**
     * Resets device lock screen password (PIN) via DPC privileges on API < 26.
     * On Android 8.0+ (API 26+), resetPassword is deprecated/blocked; use resetPasswordWithToken.
     */
    fun resetDevicePassword(context: Context, newPin: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Log.w(TAG, "resetPassword is unsupported on Android 8.0+; requires resetPasswordWithToken")
            return false
        }
        return try {
            val devicePolicyManager = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                devicePolicyManager.resetPassword(newPin, DevicePolicyManager.RESET_PASSWORD_REQUIRE_ENTRY)
            } else false
        } catch (e: SecurityException) {
            Log.e(TAG, "resetDevicePassword SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "resetDevicePassword failed", e)
            false
        }
    }

    /**
     * Auto-grants runtime permissions when SentinelX is Device Owner.
     */
    fun setPermissionGrantState(context: Context, permission: String, grant: Boolean): Boolean {
        return try {
            val dpm = getDpm(context) ?: return false
            if (isDeviceAdminActive(context) && isDeviceOwnerApp(context)) {
                val state = if (grant) DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                            else DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
                dpm.setPermissionGrantState(
                    getAdminComponentName(context),
                    context.packageName,
                    permission,
                    state
                )
            } else false
        } catch (e: SecurityException) {
            Log.e(TAG, "setPermissionGrantState SecurityException for $permission", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setPermissionGrantState failed for $permission", e)
            false
        }
    }

    fun autoGrantSmsPermissions(context: Context): Boolean {
        val p1 = setPermissionGrantState(context, android.Manifest.permission.RECEIVE_SMS, true)
        val p2 = setPermissionGrantState(context, android.Manifest.permission.SEND_SMS, true)
        val p3 = setPermissionGrantState(context, android.Manifest.permission.READ_PHONE_STATE, true)
        return p1 || p2 || p3
    }

    const val LOCK_LAUNCHER_ALIAS_CLASS = "com.example.LockLauncherAlias"

    /**
     * Device Owner only: temporarily registers [LOCK_LAUNCHER_ALIAS_CLASS] as the persistent
     * HOME launcher while locked so pressing Home or rebooting opens SentinelX instantly
     * without polling loops. When disabled, clears persistent preferred activities and hides
     * the alias so the user's normal launcher is immediately restored.
     */
    fun setTemporaryHomeLauncherEnabled(context: Context, enabled: Boolean): Boolean {
        return try {
            val dpm = getDpm(context) ?: return false
            if (!isDeviceOwnerApp(context)) {
                Log.w(TAG, "setTemporaryHomeLauncherEnabled requires Device Owner")
                return false
            }
            val admin = getAdminComponentName(context)
            val aliasComponent = ComponentName(context, LOCK_LAUNCHER_ALIAS_CLASS)
            val pm = context.packageManager

            if (enabled) {
                pm.setComponentEnabledSetting(
                    aliasComponent,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
                val homeFilter = android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                }
                dpm.addPersistentPreferredActivity(admin, homeFilter, aliasComponent)
                Log.i(TAG, "Temporary Device Owner HOME launcher enabled ($LOCK_LAUNCHER_ALIAS_CLASS)")
            } else {
                dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
                pm.setComponentEnabledSetting(
                    aliasComponent,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
                Log.i(TAG, "Temporary Device Owner HOME launcher cleared and disabled")
            }
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "setTemporaryHomeLauncherEnabled SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setTemporaryHomeLauncherEnabled failed", e)
            false
        }
    }

    /**
     * Device Owner only: disables or re-enables the system status bar (notifications & Quick Settings)
     * while the device is in locked/kiosk policy state.
     */
    fun setStatusBarDisabled(context: Context, disabled: Boolean): Boolean {
        return try {
            val dpm = getDpm(context) ?: return false
            if (!isDeviceOwnerApp(context)) {
                Log.w(TAG, "setStatusBarDisabled requires Device Owner")
                return false
            }
            dpm.setStatusBarDisabled(getAdminComponentName(context), disabled)
        } catch (e: SecurityException) {
            Log.e(TAG, "setStatusBarDisabled SecurityException", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "setStatusBarDisabled failed", e)
            false
        }
    }
}

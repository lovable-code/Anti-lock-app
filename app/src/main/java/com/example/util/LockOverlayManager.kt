package com.example.util

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import android.provider.Settings
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.MainActivity

object LockOverlayManager {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var windowManager: WindowManager? = null
    @Volatile
    private var overlayView: View? = null
    @Volatile
    private var activeType: String? = null // "LOCK" or "KIOSK"

    fun showOverlay(context: Context, type: String, message: String, onUnlock: (String) -> Boolean) {
        val appContext = context.applicationContext ?: context
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { showOverlayInternal(appContext, type, message, onUnlock) }
        } else {
            showOverlayInternal(appContext, type, message, onUnlock)
        }
    }

    private fun showOverlayInternal(appContext: Context, type: String, message: String, onUnlock: (String) -> Boolean) {
        if (!Settings.canDrawOverlays(appContext)) {
            Log.w("LockOverlayManager", "SYSTEM_ALERT_WINDOW permission not granted")
            return
        }

        if (overlayView != null) {
            if (activeType == type) {
                return // Already showing this overlay type
            } else {
                hideOverlayInternal() // Re-create if type changed
            }
        }

        try {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: run {
                Log.w("LockOverlayManager", "WindowManager service unavailable")
                return
            }
            windowManager = wm
            activeType = type

            val windowParams = WindowManager.LayoutParams().apply {
                width = WindowManager.LayoutParams.MATCH_PARENT
                height = WindowManager.LayoutParams.MATCH_PARENT
                this.type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }
                @Suppress("DEPRECATION")
                flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                format = PixelFormat.TRANSLUCENT
                gravity = Gravity.CENTER
            }

            val root = android.widget.LinearLayout(appContext).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.parseColor("#0C0202")) // Solid dark background
                setPadding(60, 60, 60, 60)
            }

            // Warning Title
            val titleView = TextView(appContext).apply {
                text = if (type == "LOCK") "🚨 SENTINEL-X HARDWARE LOCK" else "🛡️ SECURE KIOSK ENFORCED"
                setTextColor(if (type == "LOCK") Color.parseColor("#FF3B30") else Color.parseColor("#00E676"))
                textSize = 22f
                typeface = android.graphics.Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 20)
            }
            root.addView(titleView)

            val hasPinOrRecovery = PolicyEnforcementManager.hasOwnerPasscodeEnrolled(appContext) ||
                PolicyEnforcementManager.hasOfflineRecoveryToken(appContext)

            // Message Body
            val descView = TextView(appContext).apply {
                text = if (hasPinOrRecovery) {
                    message
                } else {
                    "$message\n\nNo Owner PIN is configured yet (default '1234' was removed). Tap 'RELAUNCH SENTINEL-X INSTANTLY' to set your Owner PIN."
                }
                setTextColor(Color.WHITE)
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 40)
            }
            root.addView(descView)

            // Passcode EditText
            val pinInput = EditText(appContext).apply {
                hint = if (hasPinOrRecovery) "Enter Admin PIN (4-8 Digits) or Token" else "No PIN set yet — tap Relaunch below"
                setHintTextColor(Color.GRAY)
                setTextColor(Color.WHITE)
                textSize = 18f
                gravity = Gravity.CENTER
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
                transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                setBackgroundColor(Color.parseColor("#1E1E1E"))
                setPadding(20, 20, 20, 20)
                this.layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 30
                    leftMargin = 40
                    rightMargin = 40
                }
            }
            root.addView(pinInput)

            // Submit Button
            val unlockBtn = Button(appContext).apply {
                text = "VERIFY & UNLOCK TERMINAL"
                setBackgroundColor(Color.parseColor("#00E676")) // Emerald Neon
                setTextColor(Color.BLACK)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setOnClickListener {
                    val pin = pinInput.text.toString().trim()
                    if (pin.isEmpty()) {
                        Toast.makeText(appContext, "Enter Admin PIN or recovery token", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    // Invoke caller validator once to prevent double audit logging / redundant hashing
                    val isAuthorized = onUnlock(pin)

                    if (isAuthorized) {
                        PolicyEnforcementManager.setPolicyState(
                            appContext,
                            SecurityPolicyState.NORMAL,
                            "User unlocked overlay via authenticated PIN"
                        )
                        appContext.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
                            .edit()
                            .putBoolean("kiosk_mode_enabled", false)
                            .putBoolean("central_lock_enforced", false)
                            .apply()

                        hideOverlayInternal()
                        Toast.makeText(appContext, "🔓 TERMINAL UNLOCKED", Toast.LENGTH_SHORT).show()

                        com.example.service.KioskService.stopService(appContext)
                        MainActivity.relaunchFromApplication(appContext)
                    } else {
                        pinInput.setText("")
                        val errMsg = if (!hasPinOrRecovery) {
                            "No Owner PIN set yet (default 1234 was removed). Tap Relaunch to configure PIN."
                        } else {
                            "❌ INCORRECT SECURITY PIN"
                        }
                        Toast.makeText(appContext, errMsg, Toast.LENGTH_LONG).show()
                    }
                }
            }
            root.addView(unlockBtn)

            // Relaunch Button for fallback
            val relaunchBtn = Button(appContext).apply {
                text = "RELAUNCH SENTINEL-X INSTANTLY"
                setBackgroundColor(Color.parseColor("#1E1E1E"))
                setTextColor(Color.WHITE)
                setOnClickListener {
                    hideOverlayInternal()
                    MainActivity.relaunchFromApplication(appContext)
                }
                this.layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 40
                }
            }
            root.addView(relaunchBtn)

            wm.addView(root, windowParams)
            overlayView = root
            Log.i("LockOverlayManager", "Secure System Overlay Window ($type) rendered successfully.")
        } catch (e: Exception) {
            overlayView = null
            activeType = null
            Log.e("LockOverlayManager", "Error displaying system overlay", e)
        }
    }

    fun hideOverlay() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hideOverlayInternal() }
        } else {
            hideOverlayInternal()
        }
    }

    private fun hideOverlayInternal() {
        val view = overlayView ?: return
        val wm = windowManager
        try {
            if (wm != null) {
                wm.removeView(view)
                Log.i("LockOverlayManager", "Secure System Overlay Window removed.")
            }
        } catch (e: Exception) {
            Log.e("LockOverlayManager", "Error removing system overlay", e)
        } finally {
            overlayView = null
            activeType = null
            windowManager = null
        }
    }

    fun isOverlayShowing(): Boolean {
        return overlayView != null
    }

    fun getActiveType(): String? {
        return activeType
    }
}

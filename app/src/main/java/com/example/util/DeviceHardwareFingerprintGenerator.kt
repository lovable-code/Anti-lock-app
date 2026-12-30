package com.example.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Locale

/**
 * High-precision hardware identity and device fingerprint generator.
 * Uniquely identifies emulators, Samsung Galaxy devices (e.g., S24 series),
 * and other physical Android devices using Secure Settings, hardware serials,
 * SoC architectures, and deterministic SHA-256 cryptographic fingerprinting.
 */
object DeviceHardwareFingerprintGenerator {

    private const val TAG = "HardwareFingerprint"
    private const val PREFS_NAME = "sentinel_prefs"
    private const val KEY_PERSISTENT_DEVICE_ID = "persistent_sentinel_device_id"
    private const val KEY_FINGERPRINT_HASH = "persistent_fingerprint_sha256"

    data class DeviceFingerprintResult(
        val deviceId: String,
        val fingerprintHash: String,
        val androidId: String,
        val hardwareSerial: String,
        val isEmulator: Boolean,
        val deviceTypeLabel: String,
        val manufacturer: String,
        val model: String,
        val brand: String,
        val board: String,
        val hardware: String,
        val telemetryMap: Map<String, String>
    )

    /**
     * Generates or retrieves the immutable unique hardware identifier for this device.
     */
    fun generateOrGetDeviceId(context: Context): String {
        return getDeviceFingerprint(context).deviceId
    }

    @Volatile
    private var cachedResult: DeviceFingerprintResult? = null
    @Volatile
    private var cachedContextRef: WeakReference<Context>? = null

    /**
     * Computes the complete hardware fingerprint and returns full telemetry for Firestore and local storage.
     */
    @SuppressLint("HardwareIds")
    fun getDeviceFingerprint(context: Context): DeviceFingerprintResult {
        val appContext = context.applicationContext ?: context
        val existing = cachedResult
        if (existing != null && cachedContextRef?.get() === appContext) {
            return existing
        }
        synchronized(this) {
            val recheck = cachedResult
            if (recheck != null && cachedContextRef?.get() === appContext) {
                return recheck
            }
            val result = computeDeviceFingerprint(appContext)
            cachedResult = result
            cachedContextRef = WeakReference(appContext)
            return result
        }
    }

    @SuppressLint("HardwareIds")
    private fun computeDeviceFingerprint(context: Context): DeviceFingerprintResult {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedId = prefs.getString(KEY_PERSISTENT_DEVICE_ID, null)

        // 1. Probe Settings.Secure.ANDROID_ID
        val androidId = try {
            val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            if (raw.isNullOrBlank() || raw.equals("9774d56d682e549c", ignoreCase = true)) {
                // Known emulator / generic default bug on older Android
                "EMU_ANDROID_ID_${Build.MODEL.hashCode().toUInt()}"
            } else {
                raw.trim()
            }
        } catch (e: Throwable) {
            "UNAVAILABLE_ANDROID_ID"
        }

        // 2. Probe Hardware Serial (Build.getSerial on API 26+, Build.SERIAL on legacy API < 26)
        val hardwareSerial = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    // Requires READ_PRIVILEGED_PHONE_STATE or READ_PHONE_STATE or Device Owner
                    Build.getSerial().takeIf { !it.isNullOrBlank() && !it.equals(Build.UNKNOWN, ignoreCase = true) }
                        ?: "SERIAL_RESTRICTED"
                } catch (_: SecurityException) {
                    "SERIAL_RESTRICTED"
                } catch (_: Throwable) {
                    "SERIAL_RESTRICTED"
                }
            } else {
                @Suppress("DEPRECATION")
                Build.SERIAL
            }
        } catch (_: Throwable) {
            "SERIAL_RESTRICTED"
        } ?: "UNKNOWN_SERIAL"

        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val brand = Build.BRAND.orEmpty().trim()
        val board = Build.BOARD.orEmpty().trim()
        val hardware = Build.HARDWARE.orEmpty().trim()
        val product = Build.PRODUCT.orEmpty().trim()
        val device = Build.DEVICE.orEmpty().trim()
        val fingerprint = Build.FINGERPRINT.orEmpty().trim()

        // 3. Precise Emulator Detection
        val isEmulator = detectEmulator(brand, manufacturer, model, hardware, product, fingerprint)

        // 4. Precise Samsung Galaxy S24 Series Detection
        val isSamsungS24 = detectSamsungS24(manufacturer, model, product)

        // 5. Build raw cryptographic string from immutable hardware parameters
        val rawIdentityString = if (isEmulator) {
            buildString {
                append("TYPE=EMULATOR;")
                append("MAN=").append(manufacturer.lowercase(Locale.ROOT)).append(";")
                append("MOD=").append(model.lowercase(Locale.ROOT)).append(";")
                append("BRD=").append(board.lowercase(Locale.ROOT)).append(";")
                append("HW=").append(hardware.lowercase(Locale.ROOT)).append(";")
                append("DEV=").append(device.lowercase(Locale.ROOT)).append(";")
                append("PRD=").append(product.lowercase(Locale.ROOT)).append(";")
                append("ABI=").append(Build.SUPPORTED_ABIS.firstOrNull()?.lowercase(Locale.ROOT) ?: "x86_64")
            }
        } else {
            buildString {
                append("AID=").append(androidId).append(";")
                append("SER=").append(hardwareSerial).append(";")
                append("MAN=").append(manufacturer.lowercase(Locale.ROOT)).append(";")
                append("MOD=").append(model.lowercase(Locale.ROOT)).append(";")
                append("BRD=").append(brand.lowercase(Locale.ROOT)).append(";")
                append("HW=").append(hardware.lowercase(Locale.ROOT)).append(";")
                append("DEV=").append(device.lowercase(Locale.ROOT)).append(";")
                append("PRD=").append(product.lowercase(Locale.ROOT))
            }
        }

        val sha256Hex = computeSha256(rawIdentityString)

        // 6. Format deterministic unique device identifier
        val canonicalGeneratedId = when {
            isEmulator -> {
                "EMU-${sha256Hex.take(10).uppercase(Locale.ROOT)}"
            }
            isSamsungS24 -> {
                val s24Code = extractS24ModelSuffix(model)
                "S24-$s24Code-${sha256Hex.take(8).uppercase(Locale.ROOT)}"
            }
            else -> {
                val sanitizedModel = model.replace(Regex("[^A-Za-z0-9]"), "").take(8).uppercase(Locale.ROOT)
                val prefix = if (sanitizedModel.isNotEmpty()) sanitizedModel else "DEV"
                "$prefix-${sha256Hex.take(10).uppercase(Locale.ROOT)}"
            }
        }

        // Enforce canonical hardware ID for emulators so successive logins never create duplicate devices
        val resolvedDeviceId = if (isEmulator) {
            if (cachedId != canonicalGeneratedId) {
                prefs.edit()
                    .putString(KEY_PERSISTENT_DEVICE_ID, canonicalGeneratedId)
                    .putString(KEY_FINGERPRINT_HASH, sha256Hex)
                    .apply()
            }
            canonicalGeneratedId
        } else if (!cachedId.isNullOrBlank()) {
            cachedId
        } else {
            prefs.edit()
                .putString(KEY_PERSISTENT_DEVICE_ID, canonicalGeneratedId)
                .putString(KEY_FINGERPRINT_HASH, sha256Hex)
                .apply()

            Log.i(TAG, "Generated and persisted unique hardware Device ID: $canonicalGeneratedId")
            canonicalGeneratedId
        }

        val deviceTypeLabel = when {
            isEmulator -> "Android Virtual Device (Emulator)"
            isSamsungS24 -> "Samsung Galaxy S24 Flagship"
            else -> "Physical Android Device ($manufacturer $model)"
        }

        val telemetryMap = mapOf(
            "deviceId" to resolvedDeviceId,
            "fingerprintSha256" to sha256Hex,
            "androidId" to androidId,
            "hardwareSerial" to hardwareSerial,
            "isEmulator" to isEmulator.toString(),
            "deviceTypeLabel" to deviceTypeLabel,
            "manufacturer" to manufacturer,
            "model" to model,
            "brand" to brand,
            "board" to board,
            "hardware" to hardware,
            "product" to product,
            "rawIdentityDigest" to sha256Hex.take(16)
        )

        return DeviceFingerprintResult(
            deviceId = resolvedDeviceId,
            fingerprintHash = sha256Hex,
            androidId = androidId,
            hardwareSerial = hardwareSerial,
            isEmulator = isEmulator,
            deviceTypeLabel = deviceTypeLabel,
            manufacturer = manufacturer,
            model = model,
            brand = brand,
            board = board,
            hardware = hardware,
            telemetryMap = telemetryMap
        )
    }

    private fun detectEmulator(
        brand: String,
        manufacturer: String,
        model: String,
        hardware: String,
        product: String,
        fingerprint: String
    ): Boolean {
        if (Build.FINGERPRINT.startsWith("generic") ||
            Build.FINGERPRINT.startsWith("unknown") ||
            Build.MODEL.contains("google_sdk", ignoreCase = true) ||
            Build.MODEL.contains("Emulator", ignoreCase = true) ||
            Build.MODEL.contains("Android SDK built for", ignoreCase = true) ||
            Build.BOARD.contains("goldfish", ignoreCase = true) ||
            Build.HARDWARE.contains("goldfish", ignoreCase = true) ||
            Build.HARDWARE.contains("ranchu", ignoreCase = true) ||
            Build.MANUFACTURER.contains("Genymotion", ignoreCase = true) ||
            Build.PRODUCT.contains("sdk_google", ignoreCase = true) ||
            Build.PRODUCT.contains("google_sdk", ignoreCase = true) ||
            Build.PRODUCT.contains("sdk", ignoreCase = true) ||
            Build.PRODUCT.contains("sdk_x86", ignoreCase = true) ||
            Build.PRODUCT.contains("vbox86p", ignoreCase = true) ||
            Build.PRODUCT.contains("emulator", ignoreCase = true) ||
            Build.PRODUCT.contains("simulator", ignoreCase = true) ||
            Build.BRAND.startsWith("generic") && Build.DEVICE.startsWith("generic")
        ) {
            return true
        }

        // Check QEMU pipe files
        try {
            val qemuPipe = File("/dev/socket/qemud")
            val qemuPipe2 = File("/dev/qemu_pipe")
            if (qemuPipe.exists() || qemuPipe2.exists()) return true
        } catch (ignored: Throwable) {}

        return false
    }

    private fun detectSamsungS24(manufacturer: String, model: String, product: String): Boolean {
        val isSamsung = manufacturer.contains("samsung", ignoreCase = true) ||
                Build.BRAND.contains("samsung", ignoreCase = true)
        if (!isSamsung) return false

        val m = model.uppercase(Locale.ROOT)
        val p = product.uppercase(Locale.ROOT)

        // S24 models:
        // SM-S921 (S24 base)
        // SM-S926 (S24+)
        // SM-S928 (S24 Ultra)
        return m.contains("S921") || m.contains("S926") || m.contains("S928") ||
                m.contains("S24") || p.contains("E1S") || p.contains("E2S") || p.contains("E3S")
    }

    private fun extractS24ModelSuffix(model: String): String {
        val m = model.uppercase(Locale.ROOT)
        return when {
            m.contains("S928") || m.contains("ULTRA") -> "ULTRA"
            m.contains("S926") || m.contains("PLUS") || m.contains("+") -> "PLUS"
            m.contains("S921") -> "BASE"
            else -> "S24"
        }
    }

    private fun computeSha256(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

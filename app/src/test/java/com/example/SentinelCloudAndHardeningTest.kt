package com.example

import android.app.admin.DevicePolicyManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.cloud.SentinelCloudFunctionsService
import com.example.security.CommandCanonicalizer
import com.example.security.CommandLifecycleState
import com.example.security.CommandType
import com.example.security.SecureCredentialStore
import com.example.security.SignedCommandEnvelope
import com.example.util.DeviceAdminHelper
import com.example.util.PolicyEnforcementManager
import com.example.util.SecurityPolicyState
import com.google.firebase.FirebaseNetworkException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SentinelCloudAndHardeningTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val testPrefs = context.getSharedPreferences("test_vault_hardening", Context.MODE_PRIVATE)
        testPrefs.edit().clear().commit()
        SecureCredentialStore.installTestPreferences(testPrefs)
        PolicyEnforcementManager.simulateDpmFailure = false
    }

    @After
    fun tearDown() {
        PolicyEnforcementManager.simulateDpmFailure = false
        SecureCredentialStore.installTestPreferences(null)
    }

    private fun generateP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    private fun signEnvelope(
        kp: KeyPair,
        commandType: CommandType,
        commandId: String = "cmd-${commandType.name}",
        nowMs: Long = System.currentTimeMillis()
    ): Pair<SignedCommandEnvelope, String> {
        val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        val unsigned = SignedCommandEnvelope(
            commandId = commandId,
            ownerId = "owner-1",
            deviceId = "dev-1",
            commandType = commandType.name,
            payloadJson = """{"reason":"test"}""",
            issuedAt = nowMs - 1_000L,
            expiresAt = nowMs + 120_000L,
            nonce = "nonce-$commandId",
            protocolVersion = SignedCommandEnvelope.PROTOCOL_VERSION,
            signature = ""
        )
        val canonical = CommandCanonicalizer.buildSigningPayload(unsigned)
            .toByteArray(StandardCharsets.UTF_8)
        val sig = Signature.getInstance(SignedCommandEnvelope.SIGNATURE_ALGORITHM).apply {
            initSign(kp.private)
            update(canonical)
        }.sign()
        return unsigned.copy(signature = Base64.getEncoder().encodeToString(sig)) to pubB64
    }

    @Test
    fun `SentinelCloudFunctionsService parses JSON payloads and maps network failures gracefully`() {
        val parsed = SentinelCloudFunctionsService.jsonObjectToMap("""{"message":"Lost","ttl":300}""")
        assertEquals("Lost", parsed["message"])
        assertEquals(300, parsed["ttl"])
        assertTrue(SentinelCloudFunctionsService.jsonObjectToMap("not-json").isEmpty())

        val offlineFailure = SentinelCloudFunctionsService.mapFunctionsException(
            FirebaseNetworkException("No network")
        )
        assertEquals("UNAVAILABLE", offlineFailure.code)
        assertTrue(offlineFailure.isBackendUnavailable)

        val internalFailure = SentinelCloudFunctionsService.mapFunctionsException(
            IllegalStateException("Bad payload")
        )
        assertEquals("INTERNAL", internalFailure.code)
        assertFalse(internalFailure.isBackendUnavailable)
    }

    @Test
    fun `DeviceOwner hardening APIs fail safely without throwing when not Device Owner`() {
        assertFalse(DeviceAdminHelper.isDeviceOwnerApp(context))
        assertFalse(DeviceAdminHelper.setUserControlDisabled(context, listOf(context.packageName)))
        assertFalse(DeviceAdminHelper.setDisallowCreateWindows(context, true))
        assertFalse(DeviceAdminHelper.applyFactoryResetProtectionPolicy(context, listOf("123456789")))
        assertFalse(DeviceAdminHelper.isAntiTamperActive(context))
    }

    @Test
    fun `DeviceOwner DISALLOW_CREATE_WINDOWS and empty FRP validation behave safely`() {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val shadowDpm = Shadows.shadowOf(dpm)
        val admin = DeviceAdminHelper.getAdminComponentName(context)
        shadowDpm.setActiveAdmin(admin)
        shadowDpm.setDeviceOwner(admin)

        assertTrue(DeviceAdminHelper.isDeviceOwnerApp(context))
        assertTrue(DeviceAdminHelper.setDisallowCreateWindows(context, true))
        assertTrue(DeviceAdminHelper.setDisallowCreateWindows(context, false))
        assertFalse(DeviceAdminHelper.applyFactoryResetProtectionPolicy(context, emptyList()))
    }

    @Test
    fun `executeVerifiedSignedCommand executes STOP_RING, WIPE_DEVICE, and REVOKE_DEVICE safely`() = runTest {
        val kp = generateP256KeyPair()
        val now = System.currentTimeMillis()

        val (stopRingEnv, pub) = signEnvelope(kp, CommandType.STOP_RING, "cmd-stop-ring", now)
        val stopRingResult = PolicyEnforcementManager.executeVerifiedSignedCommand(
            context = context,
            envelope = stopRingEnv,
            expectedDeviceId = "dev-1",
            expectedOwnerId = "owner-1",
            trustedPublicKeySpki = pub,
            nowMs = now
        )
        assertEquals(CommandLifecycleState.SUCCEEDED, stopRingResult.first)

        // Without active admin, WIPE_DEVICE fails closed cleanly
        val (wipeUnprivEnv, _) = signEnvelope(kp, CommandType.WIPE_DEVICE, "cmd-wipe-fail", now)
        val wipeFailResult = PolicyEnforcementManager.executeVerifiedSignedCommand(
            context = context,
            envelope = wipeUnprivEnv,
            expectedDeviceId = "dev-1",
            expectedOwnerId = "owner-1",
            trustedPublicKeySpki = pub,
            nowMs = now
        )
        assertEquals(CommandLifecycleState.FAILED, wipeFailResult.first)

        // With active admin, WIPE_DEVICE succeeds
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        Shadows.shadowOf(dpm).setActiveAdmin(DeviceAdminHelper.getAdminComponentName(context))
        val (wipeOkEnv, _) = signEnvelope(kp, CommandType.WIPE_DEVICE, "cmd-wipe-ok", now)
        val wipeOkResult = PolicyEnforcementManager.executeVerifiedSignedCommand(
            context = context,
            envelope = wipeOkEnv,
            expectedDeviceId = "dev-1",
            expectedOwnerId = "owner-1",
            trustedPublicKeySpki = pub,
            nowMs = now
        )
        assertEquals(CommandLifecycleState.SUCCEEDED, wipeOkResult.first)

        // REVOKE_DEVICE clears enrollment state cleanly
        SecureCredentialStore.setEnrollmentState(context, "ENROLLED")
        val (revokeEnv, _) = signEnvelope(kp, CommandType.REVOKE_DEVICE, "cmd-revoke-ok", now)
        val revokeResult = PolicyEnforcementManager.executeVerifiedSignedCommand(
            context = context,
            envelope = revokeEnv,
            expectedDeviceId = "dev-1",
            expectedOwnerId = "owner-1",
            trustedPublicKeySpki = pub,
            nowMs = now
        )
        assertEquals(CommandLifecycleState.SUCCEEDED, revokeResult.first)
        assertEquals("REVOKED", SecureCredentialStore.getEnrollmentState(context))
        assertEquals(SecurityPolicyState.UNENROLLED, PolicyEnforcementManager.getCurrentPolicyState(context))
    }

    @Test
    fun `unset Owner PIN rejects legacy default 1234 until an Owner PIN is explicitly configured`() {
        assertFalse(PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context))
        assertFalse(PolicyEnforcementManager.hasOfflineRecoveryToken(context))
        assertFalse(PolicyEnforcementManager.authorizeLocalUnlock(context, "1234"))

        PolicyEnforcementManager.updateOwnerPasscode(context, "1234")
        assertTrue(PolicyEnforcementManager.hasOwnerPasscodeEnrolled(context))
        assertTrue(PolicyEnforcementManager.authorizeLocalUnlock(context, "1234"))
    }

    @Test
    fun `corrupted policy state value returns POLICY_ERROR instead of trapping phone in LOCKED`() {
        val prefs = SecureCredentialStore.getEncryptedPrefs(context)
        prefs.edit().putString("authoritative_policy_state", "INVALID_STATE_NAME").commit()
        val state = PolicyEnforcementManager.getCurrentPolicyState(context)
        assertEquals(SecurityPolicyState.POLICY_ERROR, state)
        assertFalse(PolicyEnforcementManager.isPolicyLocked(context))
    }

    @Test
    fun `lockDeviceScreenNow keeps screen on by default and respects turn_screen_off_on_lock toggle`() {
        val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        assertFalse(DeviceAdminHelper.shouldTurnScreenOffOnLock(context))
        assertTrue(DeviceAdminHelper.lockDeviceScreenNow(context))

        prefs.edit().putBoolean(DeviceAdminHelper.PREF_TURN_SCREEN_OFF_ON_LOCK, true).commit()
        assertTrue(DeviceAdminHelper.shouldTurnScreenOffOnLock(context))
        // Device Admin is inactive in this test, so attempting hardware lockNow returns false
        assertFalse(DeviceAdminHelper.lockDeviceScreenNow(context))
    }

    @Test
    fun `FCM registration helper caches valid tokens and backs off on TOO_MANY_REGISTRATIONS`() {
        val now = 1_000_000L
        assertTrue(SentinelApplication.shouldAttemptFcmRegistration(null, 0L, now, false))
        assertFalse(SentinelApplication.shouldAttemptFcmRegistration("cached-tok", 0L, now, false))
        assertFalse(SentinelApplication.shouldAttemptFcmRegistration(null, now + 60_000L, now, false))
        assertTrue(SentinelApplication.shouldAttemptFcmRegistration(null, now - 1L, now, false))
        assertTrue(SentinelApplication.shouldAttemptFcmRegistration(null, now + 60_000L, now, true))

        assertTrue(
            SentinelApplication.isTooManyRegistrationsError(
                RuntimeException("wrapped", IllegalStateException("TOO_MANY_REGISTRATIONS"))
            )
        )
        assertFalse(SentinelApplication.isTooManyRegistrationsError(IllegalStateException("SERVICE_NOT_AVAILABLE")))
    }

    @Test
    fun `DeviceOwner temporary HOME launcher and status bar lockdown toggle safely and restore on unlock`() {
        // Without Device Owner, both fail closed safely
        assertFalse(DeviceAdminHelper.setTemporaryHomeLauncherEnabled(context, true))
        assertFalse(DeviceAdminHelper.setStatusBarDisabled(context, true))

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val shadowDpm = Shadows.shadowOf(dpm)
        val admin = DeviceAdminHelper.getAdminComponentName(context)
        shadowDpm.setActiveAdmin(admin)
        shadowDpm.setDeviceOwner(admin)

        assertTrue(DeviceAdminHelper.setTemporaryHomeLauncherEnabled(context, true))
        val alias = android.content.ComponentName(context, DeviceAdminHelper.LOCK_LAUNCHER_ALIAS_CLASS)
        assertEquals(
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            context.packageManager.getComponentEnabledSetting(alias)
        )
        // Robolectric's ShadowDevicePolicyManager returns false for setStatusBarDisabled by default; verify no exception is thrown.
        DeviceAdminHelper.setStatusBarDisabled(context, true)

        assertTrue(DeviceAdminHelper.setTemporaryHomeLauncherEnabled(context, false))
        assertEquals(
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            context.packageManager.getComponentEnabledSetting(alias)
        )
        DeviceAdminHelper.setStatusBarDisabled(context, false)
    }

    @Test
    fun `SparkDirectFirestoreService gates enterprise roles, validates incoming commands, and strips forbidden secrets`() {
        val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val sparkClaims = com.example.security.VerifiedSessionClaims(
            uid = "spark-uid-1",
            role = com.example.security.SentinelRole.UNAUTHENTICATED
        )
        val enterpriseAdminClaims = com.example.security.VerifiedSessionClaims(
            uid = "admin-uid-1",
            role = com.example.security.SentinelRole.ADMIN,
            ownerId = "admin-uid-1"
        )
        val enterpriseDeviceClaims = com.example.security.VerifiedSessionClaims(
            uid = "dev-uid-1",
            role = com.example.security.SentinelRole.DEVICE,
            deviceId = "dev-1",
            ownerId = "admin-uid-1"
        )

        assertTrue(com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, sparkClaims))
        assertFalse(com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, enterpriseAdminClaims))
        assertFalse(com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, enterpriseDeviceClaims))

        com.example.cloud.SparkDirectFirestoreService.setSparkModeEnabled(context, false)
        assertFalse(com.example.cloud.SparkDirectFirestoreService.isSparkModeActive(context, sparkClaims))
        com.example.cloud.SparkDirectFirestoreService.setSparkModeEnabled(context, true)

        val now = 10_000L
        assertTrue(
            com.example.cloud.SparkDirectFirestoreService.shouldProcessIncomingSparkCommand(
                "ownerA", "dev1", "ownerA", "dev1", "PENDING", now + 5_000L, now, false
            ).first
        )
        assertFalse(
            com.example.cloud.SparkDirectFirestoreService.shouldProcessIncomingSparkCommand(
                "ownerA", "dev1", "ownerA", "dev1", "PENDING", now - 1L, now, false
            ).first
        )
        assertFalse(
            com.example.cloud.SparkDirectFirestoreService.shouldProcessIncomingSparkCommand(
                "ownerA", "dev1", "ownerB", "dev1", "PENDING", now + 5_000L, now, false
            ).first
        )
        assertFalse(
            com.example.cloud.SparkDirectFirestoreService.shouldProcessIncomingSparkCommand(
                "ownerA", "dev1", "ownerA", "dev1", "PENDING", now + 5_000L, now, true
            ).first
        )

        val dev = com.example.data.DeviceEntity(
            id = "dev1",
            name = "Phone",
            model = "Pixel",
            manufacturer = "Google",
            androidVersion = "15",
            securityPatch = "2026-10",
            batteryPercentage = 90,
            isCharging = false,
            networkStatus = "WiFi",
            storageTotalGb = 128.0,
            storageUsedGb = 32.0,
            ramTotalGb = 8.0,
            ramUsedGb = 4.0,
            isOnline = true,
            lastActiveTime = now,
            healthScore = 95,
            latitude = null,
            longitude = null,
            locationAccuracyMeters = -1f,
            isLostMode = false,
            ownerId = "ownerA"
        )
        val map = com.example.cloud.SparkDirectFirestoreService.buildSafeDeviceMap("ownerA", dev)
        assertEquals("ownerA", map["ownerId"])
        assertEquals("dev1", map["id"])
        assertFalse(map.containsKey("smsSecret"))
        assertFalse(map.containsKey("pin"))
        assertFalse(map.containsKey("password"))
        assertFalse(map.containsKey("privateKey"))
        assertFalse(map.containsKey("recoveryToken"))
    }
}

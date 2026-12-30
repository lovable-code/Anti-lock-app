package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.security.SecureCredentialStore
import com.example.util.DeviceAdminHelper
import com.example.util.PolicyEnforcementManager
import com.example.util.SecurityPolicyState
import com.example.util.SmsCommandManager
import com.example.util.SmsProcessResult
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmsCommandTest {

    private lateinit var context: Context
    private val testSecret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val testPrefs = context.getSharedPreferences("test_vault_sms", Context.MODE_PRIVATE)
        testPrefs.edit().clear().commit()
        SecureCredentialStore.installTestPreferences(testPrefs)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        Shadows.shadowOf(dpm).setActiveAdmin(DeviceAdminHelper.getAdminComponentName(context))

        PolicyEnforcementManager.setPolicyState(context, SecurityPolicyState.NORMAL, "Test setup")
        SmsCommandManager.saveDeviceSharedSecret(context, testSecret)
    }

    @After
    fun tearDown() {
        SecureCredentialStore.installTestPreferences(null)
    }

    @Test
    fun `valid v1 LOCK HMAC is accepted and locks device`() {
        val counter = 1L
        val hmac = SmsCommandManager.computeHmacSha256("LOCK:$counter", testSecret)
        val result = SmsCommandManager.processIncomingSms(context, "SX LOCK $counter $hmac")

        assertTrue("Expected Success result, got $result", result is SmsProcessResult.Success)
        assertEquals(SecurityPolicyState.LOCKED, PolicyEnforcementManager.getCurrentPolicyState(context))
    }

    @Test
    fun `valid v2 SMS with future expiry is accepted`() {
        val nowSec = 1_800_000_000L
        val msg = SmsCommandManager.buildSignedSmsV2("LOCK", 1L, nowSec + 300L, testSecret)
        val result = SmsCommandManager.processIncomingSms(context, msg, nowEpochSec = nowSec)

        assertTrue("Expected Success for valid v2 SMS, got $result", result is SmsProcessResult.Success)
        assertEquals(SecurityPolicyState.LOCKED, PolicyEnforcementManager.getCurrentPolicyState(context))
    }

    @Test
    fun `expired v2 SMS is rejected`() {
        val nowSec = 1_800_000_000L
        val msg = SmsCommandManager.buildSignedSmsV2("LOCK", 2L, nowSec - 1L, testSecret)
        val result = SmsCommandManager.processIncomingSms(context, msg, nowEpochSec = nowSec)

        assertTrue("Expected Rejected for expired v2 SMS, got $result", result is SmsProcessResult.Rejected)
        assertEquals("Command expired", (result as SmsProcessResult.Rejected).reason)
        assertEquals(SecurityPolicyState.NORMAL, PolicyEnforcementManager.getCurrentPolicyState(context))
    }

    @Test
    fun `authorized sender allowlist enforces sender phone number`() {
        val nowSec = 1_800_000_000L
        SmsCommandManager.setAuthorizedSenders(context, setOf("+1-555-0100"))
        val msg = SmsCommandManager.buildSignedSmsV2("LOCK", 3L, nowSec + 300L, testSecret)

        val denied = SmsCommandManager.processIncomingSms(
            context, msg, senderNumber = "+15559999", nowEpochSec = nowSec
        )
        assertTrue(denied is SmsProcessResult.Rejected)
        assertEquals("Unauthorized sender", (denied as SmsProcessResult.Rejected).reason)

        val allowed = SmsCommandManager.processIncomingSms(
            context, msg, senderNumber = "+1 (555) 0100", nowEpochSec = nowSec
        )
        assertTrue("Expected authorized sender to pass, got $allowed", allowed is SmsProcessResult.Success)
    }

    @Test
    fun `valid UNLOCK HMAC is accepted and unlocks device`() {
        val lockHmac = SmsCommandManager.computeHmacSha256("LOCK:1", testSecret)
        SmsCommandManager.processIncomingSms(context, "SX LOCK 1 $lockHmac")
        assertEquals(SecurityPolicyState.LOCKED, PolicyEnforcementManager.getCurrentPolicyState(context))

        val unlockHmac = SmsCommandManager.computeHmacSha256("UNLOCK:2", testSecret)
        val result = SmsCommandManager.processIncomingSms(context, "SX UNLOCK 2 $unlockHmac")

        assertTrue("Expected Success result, got $result", result is SmsProcessResult.Success)
        assertEquals(SecurityPolicyState.NORMAL, PolicyEnforcementManager.getCurrentPolicyState(context))
        assertFalse(PolicyEnforcementManager.isPolicyLocked(context))
    }

    @Test
    fun `wrong HMAC is rejected`() {
        val wrongHmac = "deadbeef".repeat(8)
        val result = SmsCommandManager.processIncomingSms(context, "SX LOCK 10 $wrongHmac")
        assertTrue(result is SmsProcessResult.Rejected)
        assertEquals("Invalid HMAC", (result as SmsProcessResult.Rejected).reason)
    }

    @Test
    fun `replayed and lower counters are rejected`() {
        val highHmac = SmsCommandManager.computeHmacSha256("LOCK:10", testSecret)
        assertTrue(SmsCommandManager.processIncomingSms(context, "SX LOCK 10 $highHmac") is SmsProcessResult.Success)
        assertTrue(SmsCommandManager.processIncomingSms(context, "SX LOCK 10 $highHmac") is SmsProcessResult.Rejected)

        val lowHmac = SmsCommandManager.computeHmacSha256("LOCK:9", testSecret)
        assertTrue(SmsCommandManager.processIncomingSms(context, "SX LOCK 9 $lowHmac") is SmsProcessResult.Rejected)
    }

    @Test
    fun `malformed messages are ignored`() {
        val badMessages = listOf(
            "Hello, bank OTP 123456",
            "SX LOCK",
            "SX2 LOCK 1",
            "SX INVALID 1 abcdef",
            "SX LOCK 0 abcdef",
            "NOTSX LOCK 1 abcdef"
        )
        for (msg in badMessages) {
            assertEquals(SmsProcessResult.Ignored, SmsCommandManager.processIncomingSms(context, msg))
        }
    }

    @Test
    fun `multipart SMS reassembly verifies correctly`() {
        val counter = 20L
        val hmac = SmsCommandManager.computeHmacSha256("LOCK:$counter", testSecret)
        val reassembled = "SX LO" + "CK $counter " + hmac
        val result = SmsCommandManager.processIncomingSms(context, reassembled)
        assertTrue(result is SmsProcessResult.Success)
        assertEquals(SecurityPolicyState.LOCKED, PolicyEnforcementManager.getCurrentPolicyState(context))
    }
}

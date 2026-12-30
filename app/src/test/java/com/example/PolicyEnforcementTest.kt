package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.security.CommandLifecycleState
import com.example.security.SecureCredentialStore
import com.example.util.AuthenticatedRemoteCommand
import com.example.util.DeviceAdminHelper
import com.example.util.PolicyEnforcementManager
import com.example.util.SecurityPolicyState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PolicyEnforcementTest {

    private lateinit var context: Context
    private val testScope = TestScope()

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val testPrefs = context.getSharedPreferences("test_vault_policy", Context.MODE_PRIVATE)
        testPrefs.edit().clear().commit()
        SecureCredentialStore.installTestPreferences(testPrefs)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        val shadowDpm = Shadows.shadowOf(dpm)
        shadowDpm.setActiveAdmin(DeviceAdminHelper.getAdminComponentName(context))

        PolicyEnforcementManager.simulateDpmFailure = false
    }

    @After
    fun tearDown() {
        PolicyEnforcementManager.simulateDpmFailure = false
        SecureCredentialStore.installTestPreferences(null)
    }

    @Test
    fun `default policy state is NORMAL`() {
        val state = PolicyEnforcementManager.getCurrentPolicyState(context)
        assertEquals(SecurityPolicyState.NORMAL, state)
        assertFalse(PolicyEnforcementManager.isPolicyLocked(context))
    }

    @Test
    fun `setPolicyState updates state and remote policy locked preference`() {
        PolicyEnforcementManager.setPolicyState(context, SecurityPolicyState.LOCKED, "Unit test lock")
        assertEquals(SecurityPolicyState.LOCKED, PolicyEnforcementManager.getCurrentPolicyState(context))
        assertTrue(PolicyEnforcementManager.isPolicyLocked(context))

        PolicyEnforcementManager.setPolicyState(context, SecurityPolicyState.NORMAL, "Unit test unlock")
        assertEquals(SecurityPolicyState.NORMAL, PolicyEnforcementManager.getCurrentPolicyState(context))
        assertFalse(PolicyEnforcementManager.isPolicyLocked(context))
    }

    @Test
    fun `isLockedState correctly categorizes all policy states`() {
        assertTrue(PolicyEnforcementManager.isLockedState(SecurityPolicyState.LOCKED))
        assertTrue(PolicyEnforcementManager.isLockedState(SecurityPolicyState.OFFLINE_LOCKED))
        assertTrue(PolicyEnforcementManager.isLockedState(SecurityPolicyState.LOST))
        assertTrue(PolicyEnforcementManager.isLockedState(SecurityPolicyState.LOCK_PENDING))

        assertFalse(PolicyEnforcementManager.isLockedState(SecurityPolicyState.NORMAL))
        assertFalse(PolicyEnforcementManager.isLockedState(SecurityPolicyState.UNENROLLED))
        assertFalse(PolicyEnforcementManager.isLockedState(SecurityPolicyState.ENROLLED))
        assertFalse(PolicyEnforcementManager.isLockedState(SecurityPolicyState.UNLOCK_PENDING))
        assertFalse(PolicyEnforcementManager.isLockedState(SecurityPolicyState.POLICY_ERROR))
    }

    @Test
    fun `executeAuthenticatedCommand LOCK transitions state to LOCKED and returns SUCCEEDED`() = runTest {
        val command = AuthenticatedRemoteCommand(
            commandId = "cmd-lock-101",
            deviceId = "sentinel-agent-local",
            commandType = "LOCK_DEVICE"
        )

        val status = PolicyEnforcementManager.executeAuthenticatedCommand(context, command, testScope)
        assertEquals(CommandLifecycleState.SUCCEEDED, status)
        assertEquals(SecurityPolicyState.LOCKED, PolicyEnforcementManager.getCurrentPolicyState(context))
        assertTrue(PolicyEnforcementManager.isPolicyLocked(context))
    }

    @Test
    fun `executeAuthenticatedCommand prevents duplicate command replay`() = runTest {
        val command = AuthenticatedRemoteCommand(
            commandId = "cmd-lock-102",
            deviceId = "sentinel-agent-local",
            commandType = "LOCK_DEVICE"
        )

        val firstStatus = PolicyEnforcementManager.executeAuthenticatedCommand(context, command, testScope)
        assertEquals(CommandLifecycleState.SUCCEEDED, firstStatus)

        val duplicateStatus = PolicyEnforcementManager.executeAuthenticatedCommand(context, command, testScope)
        assertEquals(CommandLifecycleState.REJECTED, duplicateStatus)
    }

    @Test
    fun `executeAuthenticatedCommand rejects expired command`() = runTest {
        val expiredCommand = AuthenticatedRemoteCommand(
            commandId = "cmd-lock-103",
            deviceId = "sentinel-agent-local",
            commandType = "LOCK_DEVICE",
            expiresAt = System.currentTimeMillis() - 10_000L
        )

        val status = PolicyEnforcementManager.executeAuthenticatedCommand(context, expiredCommand, testScope)
        assertEquals(CommandLifecycleState.EXPIRED, status)
        assertEquals(SecurityPolicyState.NORMAL, PolicyEnforcementManager.getCurrentPolicyState(context))
    }

    @Test
    fun `executeAuthenticatedCommand DPM failure gives FAILED and transitions to POLICY_ERROR`() = runTest {
        PolicyEnforcementManager.simulateDpmFailure = true
        val command = AuthenticatedRemoteCommand(
            commandId = "cmd-dpm-fail-999",
            deviceId = "sentinel-agent-local",
            commandType = "LOCK_DEVICE"
        )
        val status = PolicyEnforcementManager.executeAuthenticatedCommand(context, command, testScope)
        assertEquals(CommandLifecycleState.FAILED, status)
        assertEquals(SecurityPolicyState.POLICY_ERROR, PolicyEnforcementManager.getCurrentPolicyState(context))
    }

    @Test
    fun `executeAuthenticatedCommand rejects unknown command type`() = runTest {
        val invalidCommand = AuthenticatedRemoteCommand(
            commandId = "cmd-invalid-104",
            deviceId = "sentinel-agent-local",
            commandType = "EXPLODE_DEVICE"
        )

        val status = PolicyEnforcementManager.executeAuthenticatedCommand(context, invalidCommand, testScope)
        assertEquals(CommandLifecycleState.REJECTED, status)
    }

    @Test
    fun `authorizeLocalUnlock unlocks with valid CSPRNG offline recovery token`() {
        PolicyEnforcementManager.setPolicyState(context, SecurityPolicyState.LOCKED, "Lock before unlock test")
        assertTrue(PolicyEnforcementManager.isPolicyLocked(context))

        val recoveryToken = PolicyEnforcementManager.rotateOfflineRecoveryToken(context)
        assertTrue(PolicyEnforcementManager.hasOfflineRecoveryToken(context))
        val result = PolicyEnforcementManager.authorizeLocalUnlock(context, recoveryToken)
        assertTrue(result)
        assertEquals(SecurityPolicyState.NORMAL, PolicyEnforcementManager.getCurrentPolicyState(context))
        assertFalse(PolicyEnforcementManager.isPolicyLocked(context))
    }

    @Test
    fun `authorizeLocalUnlock fails with invalid PIN`() {
        PolicyEnforcementManager.updateOwnerPasscode(context, "987654")
        PolicyEnforcementManager.setPolicyState(context, SecurityPolicyState.LOCKED, "Lock before invalid unlock test")
        assertTrue(PolicyEnforcementManager.isPolicyLocked(context))

        val result = PolicyEnforcementManager.authorizeLocalUnlock(context, "0000")
        assertFalse(result)
        assertEquals(SecurityPolicyState.LOCKED, PolicyEnforcementManager.getCurrentPolicyState(context))
        assertTrue(PolicyEnforcementManager.isPolicyLocked(context))
    }

    @Test
    fun `getDpcStatusMap returns truthful SentinelX v2 diagnostic keys`() {
        val map = PolicyEnforcementManager.getDpcStatusMap(context)
        assertTrue(map.containsKey("DEVICE OWNER"))
        assertTrue(map.containsKey("DPC ACTIVE"))
        assertTrue(map.containsKey("PROVISIONING LEVEL"))
        assertTrue(map.containsKey("KEYSTORE VAULT"))
        assertTrue(map.containsKey("COMMAND VERIFY KEY"))
        assertTrue(map.containsKey("NETWORK"))
        assertTrue(map.containsKey("OPERATING MODE"))
        assertEquals("DEVICE ADMIN MODE", map["OPERATING MODE"])
        assertEquals("DEVICE ADMIN (LIMITED)", map["PROVISIONING LEVEL"])
    }

    @Test
    fun `setCameraDisabled fails cleanly without throwing when only legacy Device Admin is active`() {
        assertTrue(DeviceAdminHelper.isDeviceAdminActive(context))
        assertFalse(DeviceAdminHelper.isDeviceOwnerApp(context))
        assertFalse(DeviceAdminHelper.canControlCameraPolicy(context))

        val result = DeviceAdminHelper.setCameraDisabled(context, true)
        assertFalse(result)
        assertFalse(DeviceAdminHelper.getCameraDisabled(context))
    }

    @Test
    fun `setCameraDisabled succeeds when Device Owner is active`() {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        val shadowDpm = Shadows.shadowOf(dpm)
        shadowDpm.setDeviceOwner(DeviceAdminHelper.getAdminComponentName(context))

        assertTrue(DeviceAdminHelper.isDeviceOwnerApp(context))
        assertTrue(DeviceAdminHelper.canControlCameraPolicy(context))

        val enabledResult = DeviceAdminHelper.setCameraDisabled(context, true)
        assertTrue(enabledResult)
        assertTrue(DeviceAdminHelper.getCameraDisabled(context))

        val disabledResult = DeviceAdminHelper.setCameraDisabled(context, false)
        assertTrue(disabledResult)
        assertFalse(DeviceAdminHelper.getCameraDisabled(context))
    }
}

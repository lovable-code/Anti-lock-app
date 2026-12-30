package com.example

import com.example.security.RoleSessionManager
import com.example.security.SentinelRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoleSessionManagerTest {

    @Test
    fun `missing uid or missing role fails closed to UNAUTHENTICATED`() {
        assertEquals(SentinelRole.UNAUTHENTICATED, RoleSessionManager.parseClaims(null, mapOf("role" to "ADMIN")).role)
        assertEquals(SentinelRole.UNAUTHENTICATED, RoleSessionManager.parseClaims("uid-1", emptyMap()).role)
        assertEquals(SentinelRole.UNAUTHENTICATED, RoleSessionManager.parseClaims("uid-1", mapOf("role" to "UNKNOWN")).role)
    }

    @Test
    fun `admin role permissions match least-privilege hierarchy`() {
        val superAdmin = RoleSessionManager.parseClaims("u1", mapOf("role" to "SUPER_ADMIN"))
        assertTrue(superAdmin.role.canManageRoles)
        assertTrue(superAdmin.role.canIssueCommands)
        assertEquals("u1", superAdmin.ownerId)

        val admin = RoleSessionManager.parseClaims("u2", mapOf("role" to "ADMIN"))
        assertFalse(admin.role.canManageRoles)
        assertTrue(admin.role.canIssueCommands)

        val viewer = RoleSessionManager.parseClaims("u3", mapOf("role" to "VIEWER"))
        assertTrue(viewer.role.isAdminConsoleRole)
        assertFalse(viewer.role.canIssueCommands)
        assertFalse(viewer.role.canManageEnrollment)
    }

    @Test
    fun `DEVICE token requires explicit deviceId and ownerId bindings`() {
        val missingBindings = RoleSessionManager.parseClaims("dev-uid", mapOf("role" to "DEVICE"))
        assertEquals(SentinelRole.UNAUTHENTICATED, missingBindings.role)

        val missingOwner = RoleSessionManager.parseClaims("dev-uid", mapOf("role" to "DEVICE", "deviceId" to "d1"))
        assertEquals(SentinelRole.UNAUTHENTICATED, missingOwner.role)

        val validDevice = RoleSessionManager.parseClaims(
            "dev-uid",
            mapOf("role" to "DEVICE", "deviceId" to "d1", "ownerId" to "owner-1")
        )
        assertEquals(SentinelRole.DEVICE, validDevice.role)
        assertTrue(validDevice.role.isManagedDevice)
        assertFalse(validDevice.role.canIssueCommands)
        assertEquals("d1", validDevice.deviceId)
        assertEquals("owner-1", validDevice.ownerId)
        assertNull(validDevice.role.takeIf { it.isAdminConsoleRole })
    }
}

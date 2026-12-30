package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.security.SecureCredentialStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecureCredentialStoreTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val testPrefs = context.getSharedPreferences("test_vault_store", Context.MODE_PRIVATE)
        testPrefs.edit().clear().commit()
        SecureCredentialStore.installTestPreferences(testPrefs)
    }

    @After
    fun tearDown() {
        SecureCredentialStore.installTestPreferences(null)
    }

    @Test
    fun `owner PIN is stored as salted PBKDF2 hash and verifies accurately`() {
        assertFalse(SecureCredentialStore.hasOwnerPin(context))
        SecureCredentialStore.setOwnerPin(context, "847291")
        assertTrue(SecureCredentialStore.hasOwnerPin(context))
        assertTrue(SecureCredentialStore.verifyOwnerPin(context, "847291"))
        assertFalse(SecureCredentialStore.verifyOwnerPin(context, "847292"))
    }

    @Test
    fun `CSPRNG recovery tokens are unique and stored only as hashes`() {
        val token1 = SecureCredentialStore.generateAndStoreRecoveryToken(context)
        assertEquals(12, token1.length)
        assertTrue(SecureCredentialStore.verifyRecoveryToken(context, token1))
        assertFalse(SecureCredentialStore.verifyRecoveryToken(context, "INVALIDTOKEN"))

        val token2 = SecureCredentialStore.generateAndStoreRecoveryToken(context)
        assertNotEquals(token1, token2)
        assertFalse(SecureCredentialStore.verifyRecoveryToken(context, token1))
        assertTrue(SecureCredentialStore.verifyRecoveryToken(context, token2))
    }

    @Test
    fun `replay protection tracks command IDs and nonces`() {
        assertFalse(SecureCredentialStore.isCommandIdProcessed(context, "cmd-1"))
        SecureCredentialStore.markCommandIdProcessed(context, "cmd-1")
        assertTrue(SecureCredentialStore.isCommandIdProcessed(context, "cmd-1"))

        assertFalse(SecureCredentialStore.isNonceProcessed(context, "nonce-1"))
        SecureCredentialStore.markNonceProcessed(context, "nonce-1")
        assertTrue(SecureCredentialStore.isNonceProcessed(context, "nonce-1"))
    }

    @Test
    fun `clearOnRevoke removes secrets and marks REVOKED`() {
        SecureCredentialStore.setOwnerId(context, "owner-123")
        SecureCredentialStore.setSmsSharedSecret(context, "a".repeat(64))
        SecureCredentialStore.setAllowedSmsSenders(context, setOf("+1 555-0199"))
        SecureCredentialStore.setEnrollmentState(context, "ENROLLED")

        SecureCredentialStore.clearOnRevoke(context)

        assertEquals("REVOKED", SecureCredentialStore.getEnrollmentState(context))
        assertNull(SecureCredentialStore.getOwnerId(context))
        assertNull(SecureCredentialStore.getSmsSharedSecret(context))
        assertTrue(SecureCredentialStore.getAllowedSmsSenders(context).isEmpty())
    }

    @Test
    fun `normalizePhone strips formatting characters while keeping plus and digits`() {
        assertEquals("+15550100", SecureCredentialStore.normalizePhone("+1 (555) 01-00"))
    }
}

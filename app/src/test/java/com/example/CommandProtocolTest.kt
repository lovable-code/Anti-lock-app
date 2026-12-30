package com.example

import com.example.security.CommandCanonicalizer
import com.example.security.CommandLifecycleState
import com.example.security.CommandSignatureVerifier
import com.example.security.CommandType
import com.example.security.CommandVerificationResult
import com.example.security.SignedCommandEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CommandProtocolTest {

    private fun generateP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    private fun publicKeyToSpkiBase64(keyPair: KeyPair): String {
        return Base64.getEncoder().encodeToString(keyPair.public.encoded)
    }

    private fun signEnvelope(envelope: SignedCommandEnvelope, keyPair: KeyPair): SignedCommandEnvelope {
        val canonical = CommandCanonicalizer.buildSigningPayload(envelope)
            .toByteArray(StandardCharsets.UTF_8)
        val sig = Signature.getInstance(SignedCommandEnvelope.SIGNATURE_ALGORITHM)
        sig.initSign(keyPair.private)
        sig.update(canonical)
        val encodedSig = Base64.getEncoder().encodeToString(sig.sign())
        return envelope.copy(signature = encodedSig)
    }

    private fun baseEnvelope(nowMs: Long = 1_750_000_000_000L): SignedCommandEnvelope {
        return SignedCommandEnvelope(
            commandId = "cmd-ecdsa-001",
            ownerId = "owner-abc",
            deviceId = "dev-xyz",
            commandType = CommandType.LOCK_DEVICE.name,
            payloadJson = """{"reason":"security_check"}""",
            issuedAt = nowMs - 1_000L,
            expiresAt = nowMs + 60_000L,
            nonce = "nonce-unique-1234",
            protocolVersion = SignedCommandEnvelope.PROTOCOL_VERSION,
            signature = ""
        )
    }

    @Test
    fun `valid ECDSA P-256 signed command passes verification`() {
        val kp = generateP256KeyPair()
        val now = 1_750_000_000_000L
        val signed = signEnvelope(baseEnvelope(now), kp)

        val result = CommandSignatureVerifier.verifyEnvelope(
            envelope = signed,
            expectedDeviceId = "dev-xyz",
            expectedOwnerId = "owner-abc",
            trustedPublicKeySpki = publicKeyToSpkiBase64(kp),
            nowMs = now
        )

        assertTrue("Expected Valid result, got $result", result is CommandVerificationResult.Valid)
        val valid = result as CommandVerificationResult.Valid
        assertEquals(CommandType.LOCK_DEVICE, valid.commandType)
        assertEquals("security_check", valid.payloadObject.getString("reason"))
    }

    @Test
    fun `canonical signing string uses exact v2 pipe-delimited base64url format`() {
        val env = baseEnvelope(1_000_000L).copy(
            issuedAt = 1000L,
            expiresAt = 61000L,
            payloadJson = """{"a":1}"""
        )
        val canonical = CommandCanonicalizer.buildSigningPayload(env)
        val parts = canonical.split("|")
        assertEquals(10, parts.size)
        assertEquals("v2", parts[0])
        assertEquals("cmd-ecdsa-001", parts[1])
        assertEquals("owner-abc", parts[2])
        assertEquals("dev-xyz", parts[3])
        assertEquals("LOCK_DEVICE", parts[4])
        assertEquals("1000", parts[5])
        assertEquals("61000", parts[6])
        assertEquals("nonce-unique-1234", parts[7])
        assertEquals("2", parts[8])
        assertEquals("eyJhIjoxfQ", parts[9]) // base64url without padding for {"a":1}
    }

    @Test
    fun `tampered payload or wrong signing key is rejected`() {
        val kp = generateP256KeyPair()
        val otherKp = generateP256KeyPair()
        val now = 1_750_000_000_000L
        val signed = signEnvelope(baseEnvelope(now), kp)

        val tampered = signed.copy(payloadJson = """{"reason":"hacked"}""")
        val resTampered = CommandSignatureVerifier.verifyEnvelope(
            tampered, "dev-xyz", "owner-abc", publicKeyToSpkiBase64(kp), now
        )
        assertTrue(resTampered is CommandVerificationResult.Invalid)
        assertEquals(CommandLifecycleState.REJECTED, (resTampered as CommandVerificationResult.Invalid).terminalState)

        val resWrongKey = CommandSignatureVerifier.verifyEnvelope(
            signed, "dev-xyz", "owner-abc", publicKeyToSpkiBase64(otherKp), now
        )
        assertTrue(resWrongKey is CommandVerificationResult.Invalid)
        assertEquals(CommandLifecycleState.REJECTED, (resWrongKey as CommandVerificationResult.Invalid).terminalState)
    }

    @Test
    fun `wrong deviceId, wrong ownerId, expired, and replay are rejected`() {
        val kp = generateP256KeyPair()
        val pub = publicKeyToSpkiBase64(kp)
        val now = 1_750_000_000_000L
        val signed = signEnvelope(baseEnvelope(now), kp)

        val wrongDev = CommandSignatureVerifier.verifyEnvelope(signed, "dev-other", "owner-abc", pub, now)
        assertEquals(CommandLifecycleState.REJECTED, (wrongDev as CommandVerificationResult.Invalid).terminalState)

        val wrongOwner = CommandSignatureVerifier.verifyEnvelope(signed, "dev-xyz", "owner-other", pub, now)
        assertEquals(CommandLifecycleState.REJECTED, (wrongOwner as CommandVerificationResult.Invalid).terminalState)

        val expired = CommandSignatureVerifier.verifyEnvelope(signed, "dev-xyz", "owner-abc", pub, now + 120_000L)
        assertEquals(CommandLifecycleState.EXPIRED, (expired as CommandVerificationResult.Invalid).terminalState)

        val replayedCmd = CommandSignatureVerifier.verifyEnvelope(
            signed, "dev-xyz", "owner-abc", pub, now, isCommandIdProcessed = { it == "cmd-ecdsa-001" }
        )
        assertEquals(CommandLifecycleState.REJECTED, (replayedCmd as CommandVerificationResult.Invalid).terminalState)

        val replayedNonce = CommandSignatureVerifier.verifyEnvelope(
            signed, "dev-xyz", "owner-abc", pub, now, isNonceProcessed = { it == "nonce-unique-1234" }
        )
        assertEquals(CommandLifecycleState.REJECTED, (replayedNonce as CommandVerificationResult.Invalid).terminalState)
    }

    @Test
    fun `missing public key, delimiter injection, and malformed JSON fail closed`() {
        val kp = generateP256KeyPair()
        val pub = publicKeyToSpkiBase64(kp)
        val now = 1_750_000_000_000L
        val signed = signEnvelope(baseEnvelope(now), kp)

        val missingKey = CommandSignatureVerifier.verifyEnvelope(signed, "dev-xyz", "owner-abc", "", now)
        assertEquals(CommandLifecycleState.REJECTED, (missingKey as CommandVerificationResult.Invalid).terminalState)

        val delimiterInjection = signEnvelope(baseEnvelope(now).copy(nonce = "bad|nonce"), kp)
        val injRes = CommandSignatureVerifier.verifyEnvelope(delimiterInjection, "dev-xyz", "owner-abc", pub, now)
        assertEquals(CommandLifecycleState.REJECTED, (injRes as CommandVerificationResult.Invalid).terminalState)

        val badJson = signEnvelope(baseEnvelope(now).copy(payloadJson = "{not-json"), kp)
        val jsonRes = CommandSignatureVerifier.verifyEnvelope(badJson, "dev-xyz", "owner-abc", pub, now)
        assertEquals(CommandLifecycleState.REJECTED, (jsonRes as CommandVerificationResult.Invalid).terminalState)
    }

    @Test
    fun `lifecycle state transitions enforce valid forward progression only`() {
        assertTrue(CommandLifecycleState.CREATED.canTransitionTo(CommandLifecycleState.AUTHORIZED))
        assertTrue(CommandLifecycleState.AUTHORIZED.canTransitionTo(CommandLifecycleState.DELIVERED))
        assertTrue(CommandLifecycleState.DELIVERED.canTransitionTo(CommandLifecycleState.RECEIVED))
        assertTrue(CommandLifecycleState.RECEIVED.canTransitionTo(CommandLifecycleState.VERIFYING))
        assertTrue(CommandLifecycleState.VERIFYING.canTransitionTo(CommandLifecycleState.EXECUTING))
        assertTrue(CommandLifecycleState.EXECUTING.canTransitionTo(CommandLifecycleState.SUCCEEDED))

        assertFalse(CommandLifecycleState.SUCCEEDED.canTransitionTo(CommandLifecycleState.EXECUTING))
        assertFalse(CommandLifecycleState.REJECTED.canTransitionTo(CommandLifecycleState.SUCCEEDED))
        assertFalse(CommandLifecycleState.EXPIRED.canTransitionTo(CommandLifecycleState.AUTHORIZED))
    }

    @Test
    fun `STOP_RING and WIPE_DEVICE verify properly and UI aliases normalize cleanly`() {
        val kp = generateP256KeyPair()
        val pub = publicKeyToSpkiBase64(kp)
        val now = 1_750_000_000_000L

        for (type in listOf(CommandType.STOP_RING, CommandType.WIPE_DEVICE)) {
            val signed = signEnvelope(baseEnvelope(now).copy(commandType = type.name), kp)
            val res = CommandSignatureVerifier.verifyEnvelope(signed, "dev-xyz", "owner-abc", pub, now)
            assertTrue("Expected $type to verify cleanly", res is CommandVerificationResult.Valid)
            assertEquals(type, (res as CommandVerificationResult.Valid).commandType)
        }

        assertEquals(CommandType.LOST_MODE, CommandType.normalizeUiCommandName("START_LOST_MODE"))
        assertEquals(CommandType.EXIT_LOST_MODE, CommandType.normalizeUiCommandName("STOP_LOST_MODE"))
        assertEquals(CommandType.RING_DEVICE, CommandType.normalizeUiCommandName("PLAY_ALARM"))
        assertEquals(CommandType.STOP_RING, CommandType.normalizeUiCommandName("STOP_ALARM"))
        assertEquals(CommandType.SYNC_DEVICE, CommandType.normalizeUiCommandName("REQUEST_LOCATION"))
        assertEquals(CommandType.WIPE_DEVICE, CommandType.normalizeUiCommandName("WIPE_DEVICE"))
    }
}

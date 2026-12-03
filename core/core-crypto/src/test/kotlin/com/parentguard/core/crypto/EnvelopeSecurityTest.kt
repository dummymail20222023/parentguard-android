package com.parentguard.core.crypto

import com.parentguard.core.protocol.DeviceStatusSnapshot
import com.parentguard.core.protocol.EnvelopeType
import com.parentguard.core.protocol.RemoteParentCommand
import com.parentguard.core.protocol.TelemetryPayload
import java.security.KeyPair
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EnvelopeSecurityTest {

    private fun kp(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    private val parentEnc = kp()
    private val childSign = kp()
    private val parentSign = kp()
    private val payload = TelemetryPayload(
        generatedAtUtcMs = 1L,
        deviceStatus = DeviceStatusSnapshot(batteryPercentage = 77)
    )

    private fun sealed(seq: Long, child: String = "child", parent: String = "parent", signer: KeyPair = childSign) =
        ParentGuardCryptoEngine.sealAndSignEnvelope(
            payload,
            EnvelopePolicy.newHeader(child, parent, seq),
            parentEnc.public,
            signer.private
        )

    private fun open(env: com.parentguard.core.protocol.EncryptedRelayEnvelope, last: Long = 0L) =
        EnvelopePolicy.openFromPairedChild(env, "child", "parent", childSign.public, parentEnc.private, last)

    @Test
    fun `valid envelope from the paired child opens`() {
        assertEquals(77, open(sealed(1)).deviceStatus?.batteryPercentage)
    }

    @Test
    fun `replayed or stale sequence is rejected`() {
        val env = sealed(5)
        assertFailsWith<SecurityException> { open(env, last = 5) }
        assertFailsWith<SecurityException> { open(env, last = 9) }
        open(env, last = 4)
    }

    @Test
    fun `envelope signed by a different key is rejected`() {
        assertFailsWith<SecurityException> { open(sealed(1, signer = kp())) }
    }

    @Test
    fun `envelope from or for the wrong device is rejected`() {
        assertFailsWith<SecurityException> { open(sealed(1, child = "someone-else")) }
        assertFailsWith<SecurityException> { open(sealed(1, parent = "other-parent")) }
    }

    @Test
    fun `tampered header is rejected`() {
        val env = sealed(1)
        val forged = env.copy(aad = env.aad.copy(monotonicSequenceNumber = 99))
        assertFailsWith<SecurityException> { open(forged) }
    }

    @Test
    fun `ciphertext for another parent cannot be opened`() {
        val env = ParentGuardCryptoEngine.sealAndSignEnvelope(
            payload, EnvelopePolicy.newHeader("child", "parent", 1), kp().public, childSign.private
        )
        assertFailsWith<SecurityException> { open(env) }
    }

    @Test
    fun `header and payload envelope types must agree`() {
        val env = ParentGuardCryptoEngine.sealAndSignEnvelope(
            payload.copy(envelopeType = EnvelopeType.CAPABILITY_STATE_CHANGED),
            EnvelopePolicy.newHeader("child", "parent", 1),
            parentEnc.public,
            childSign.private
        )
        assertFailsWith<SecurityException> { open(env) }
    }

    private fun command(now: Long = 1_000_000L, family: String = "fam", child: String = "child") =
        RemoteParentCommand(commandId = "c1", action = "SYNC_ALL", requestedAtUtcMs = now, familyId = family, childDeviceId = child)

    @Test
    fun `signed command verifies and forged or retargeted commands do not`() {
        val signed = ParentCommandSigner.sign(command(), parentSign.private)
        val ok = ParentCommandSigner.verify(signed, parentSign.public, "fam", "child", nowUtcMs = 1_000_500L)
        assertEquals("c1", ok.commandId)

        assertFailsWith<SecurityException> {
            ParentCommandSigner.verify(signed, kp().public, "fam", "child", nowUtcMs = 1_000_500L)
        }
        assertFailsWith<SecurityException> {
            ParentCommandSigner.verify(signed.copy(commandJson = signed.commandJson.replace("SYNC_ALL", "CAPTURE_FRONT")), parentSign.public, "fam", "child", 1_000_500L)
        }
        assertFailsWith<SecurityException> {
            ParentCommandSigner.verify(signed, parentSign.public, "other-family", "child", 1_000_500L)
        }
        assertFailsWith<SecurityException> {
            ParentCommandSigner.verify(signed, parentSign.public, "fam", "child", 1_000_000L + ParentCommandSigner.MAX_COMMAND_AGE_MS + 1)
        }
    }
}

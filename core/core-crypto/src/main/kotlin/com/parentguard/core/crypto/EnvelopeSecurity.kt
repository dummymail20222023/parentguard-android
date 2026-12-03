package com.parentguard.core.crypto

import com.parentguard.core.protocol.EncryptedRelayEnvelope
import com.parentguard.core.protocol.EnvelopeAssociatedData
import com.parentguard.core.protocol.EnvelopeType
import com.parentguard.core.protocol.RemoteParentCommand
import com.parentguard.core.protocol.SignedParentCommand
import com.parentguard.core.protocol.TelemetryPayload
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.UUID

/**
 * Policy layer on top of [ParentGuardCryptoEngine]: who an envelope must be from and for, and replay rejection.
 * Every failure is a [SecurityException]; callers should drop the envelope and never display it.
 */
object EnvelopePolicy {

    const val CURRENT_SCHEMA_VERSION = 2

    /** Child side: builds the header for the next telemetry envelope. [sequence] must come from a persisted counter. */
    fun newHeader(
        childDeviceId: String,
        parentDeviceId: String,
        sequence: Long,
        type: EnvelopeType = EnvelopeType.PERIODIC_TELEMETRY_SUMMARY,
        nowUtcMs: Long = System.currentTimeMillis()
    ) = EnvelopeAssociatedData(
        envelopeId = UUID.randomUUID().toString(),
        childDeviceId = childDeviceId,
        parentDeviceId = parentDeviceId,
        monotonicSequenceNumber = sequence,
        createdAtUtcMs = nowUtcMs,
        envelopeType = type,
        schemaVersion = CURRENT_SCHEMA_VERSION
    )

    /**
     * Parent side: checks the header against the paired identities and the replay counter, verifies the child's
     * signature, decrypts, and confirms the decrypted payload agrees with the authenticated header.
     */
    fun openFromPairedChild(
        envelope: EncryptedRelayEnvelope,
        pairedChildDeviceId: String,
        ownParentDeviceId: String,
        childSigningPublicKey: PublicKey,
        parentEncryptionPrivateKey: PrivateKey,
        lastAcceptedSequence: Long
    ): TelemetryPayload {
        val aad = envelope.aad
        if (aad.childDeviceId != pairedChildDeviceId) throw SecurityException("Envelope is not from the paired child device")
        if (aad.parentDeviceId != ownParentDeviceId) throw SecurityException("Envelope is not addressed to this parent device")
        if (aad.monotonicSequenceNumber <= lastAcceptedSequence) throw SecurityException("Replayed or out-of-order envelope")
        if (aad.schemaVersion != CURRENT_SCHEMA_VERSION) throw SecurityException("Unsupported envelope schema ${aad.schemaVersion}")

        val payload = try {
            ParentGuardCryptoEngine.verifyAndOpenEnvelope(envelope, childSigningPublicKey, parentEncryptionPrivateKey)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            // Bad signature encoding, malformed ciphertext, GCM tag failure, etc.
            throw SecurityException("Envelope failed verification: ${e.javaClass.simpleName}")
        }
        if (payload.envelopeType != aad.envelopeType || payload.schemaVersion != aad.schemaVersion) {
            throw SecurityException("Payload does not match its authenticated header")
        }
        return payload
    }
}

/** Parent-to-child commands: signed by the parent, bound to one family and one child, short-lived. */
object ParentCommandSigner {

    const val MAX_COMMAND_AGE_MS = 10 * 60 * 1000L
    private const val DOMAIN = "PG-CMD-V1\n"

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun sign(command: RemoteParentCommand, parentSigningPrivateKey: PrivateKey): SignedParentCommand {
        val commandJson = json.encodeToString(command)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(parentSigningPrivateKey)
            update((DOMAIN + commandJson).toByteArray(Charsets.UTF_8))
        }.sign()
        return SignedParentCommand(commandJson, PairingProtocol.encodeB64(sig))
    }

    fun verify(
        signed: SignedParentCommand,
        parentSigningPublicKey: PublicKey,
        expectedFamilyId: String,
        expectedChildDeviceId: String,
        nowUtcMs: Long = System.currentTimeMillis()
    ): RemoteParentCommand {
        val ok = try {
            Signature.getInstance("SHA256withECDSA").apply {
                initVerify(parentSigningPublicKey)
                update((DOMAIN + signed.commandJson).toByteArray(Charsets.UTF_8))
            }.verify(PairingProtocol.decodeB64(signed.signatureBase64))
        } catch (e: Exception) {
            false
        }
        if (!ok) throw SecurityException("Command signature is invalid")

        val command = try {
            json.decodeFromString<RemoteParentCommand>(signed.commandJson)
        } catch (e: Exception) {
            throw SecurityException("Command is malformed")
        }
        if (command.familyId != expectedFamilyId || command.childDeviceId != expectedChildDeviceId) {
            throw SecurityException("Command is addressed to a different family or device")
        }
        val age = nowUtcMs - command.requestedAtUtcMs
        if (age > MAX_COMMAND_AGE_MS || age < -MAX_COMMAND_AGE_MS) throw SecurityException("Command is stale")
        return command
    }
}

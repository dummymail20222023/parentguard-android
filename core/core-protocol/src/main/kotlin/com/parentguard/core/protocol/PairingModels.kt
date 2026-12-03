package com.parentguard.core.protocol

import kotlinx.serialization.Serializable

/**
 * Shown by the parent's Monitor app as a QR code and scanned in person by the child's Agent.
 * It travels only over the physical QR channel, never through the relay, so the relay operator never sees
 * [sessionNonce] or [familySaltBase64]. All binary fields are unpadded base64url.
 */
@Serializable
data class PairingOffer(
    val version: Int = 1,
    val sessionNonce: String = "",
    val familyId: String = "",
    val familySaltBase64: String = "",
    val parentDeviceId: String = "",
    val parentEncryptionPubBase64: String = "",
    val parentSigningPubBase64: String = "",
    val createdAtUtcMs: Long = 0L,
    val expiresAtUtcMs: Long = 0L
)

/**
 * Uploaded by the child's Agent to the relay after it scans a [PairingOffer]. The relay is untrusted:
 * a substituted response is caught because both phones must display the same Short Authentication String.
 */
@Serializable
data class PairingResponse(
    val childDeviceId: String = "",
    val childEncryptionPubBase64: String = "",
    val childSigningPubBase64: String = "",
    val createdAtUtcMs: Long = 0L,
    /** The child's anonymous relay account id. The relay rules require it to equal the writer's own account. */
    val childAuthUid: String = ""
)

/** Written to the relay by whichever side ends the pairing so the other side can clear its state. */
@Serializable
data class UnpairNotice(
    val fromDeviceId: String = "",
    val reason: String = "",
    val atUtcMs: Long = 0L
)

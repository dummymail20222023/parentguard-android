package com.parentguard.core.crypto

import android.content.Context
import com.parentguard.core.protocol.PairingOffer
import com.parentguard.core.protocol.PairingResponse
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class PairingState { UNPAIRED, AWAITING_PEER, AWAITING_SAS_CONFIRMATION, PAIRED }

/**
 * Persists pairing progress and, once the humans have confirmed the SAS, the peer's public keys, the family
 * id and the family salt. Secrets (the salt, and the pending offer which contains it) are sealed with a
 * Keystore key before touching disk. The app manifests set allowBackup="false", so none of this is backed up.
 */
class PairingStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("pg_pairing", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    val state: PairingState
        get() = prefs.getString(K_STATE, null)?.let { runCatching { PairingState.valueOf(it) }.getOrNull() }
            ?: PairingState.UNPAIRED

    /** This device's random, stable identifier for the current pairing lifecycle. */
    val ownDeviceId: String
        get() = prefs.getString(K_DEVICE_ID, null) ?: PairingProtocol.newDeviceId().also {
            prefs.edit().putString(K_DEVICE_ID, it).apply()
        }

    val familyId: String? get() = prefs.getString(K_FAMILY_ID, null)
    val peerDeviceId: String? get() = prefs.getString(K_PEER_DEVICE, null)
    val peerEncryptionPublicKey: ByteArray? get() = prefs.getString(K_PEER_ENC, null)?.let(PairingProtocol::decodeB64)
    val peerSigningPublicKey: ByteArray? get() = prefs.getString(K_PEER_SIGN, null)?.let(PairingProtocol::decodeB64)
    val familySalt: ByteArray? get() = prefs.getString(K_SALT_SEALED, null)?.let { runCatching { KeystoreSecretBox.open(it) }.getOrNull() }

    // ---- Replay protection counters (persisted so a restart cannot reopen the window) ----

    /** Child: returns the next envelope sequence number and durably records it before use. */
    fun nextOutgoingSequence(): Long {
        val next = prefs.getLong(K_OUT_SEQ, 0L) + 1
        prefs.edit().putLong(K_OUT_SEQ, next).commit()
        return next
    }

    /** Parent: highest envelope sequence number accepted so far. */
    val lastAcceptedSequence: Long get() = prefs.getLong(K_IN_SEQ, 0L)

    fun recordAcceptedSequence(sequence: Long) {
        if (sequence > lastAcceptedSequence) prefs.edit().putLong(K_IN_SEQ, sequence).commit()
    }

    /** Child: id of the last parent command handled, so a replayed command is ignored after a restart. */
    var lastHandledCommandId: String
        get() = prefs.getString(K_LAST_CMD, "") ?: ""
        set(value) { prefs.edit().putString(K_LAST_CMD, value).commit() }

    // ---- Pending (not yet human-verified) state ----

    fun pendingOffer(): PairingOffer? = prefs.getString(K_PENDING_OFFER, null)?.let {
        runCatching { json.decodeFromString<PairingOffer>(String(KeystoreSecretBox.open(it), Charsets.UTF_8)) }.getOrNull()
    }

    fun pendingResponse(): PairingResponse? = prefs.getString(K_PENDING_RESPONSE, null)?.let {
        runCatching { json.decodeFromString<PairingResponse>(it) }.getOrNull()
    }

    /** Parent: a QR offer is on screen and we are waiting for the child's response. */
    fun beginAsParent(offer: PairingOffer) {
        clearPending()
        prefs.edit()
            .putString(K_PENDING_OFFER, KeystoreSecretBox.seal(json.encodeToString(offer).toByteArray(Charsets.UTF_8)))
            .putString(K_STATE, PairingState.AWAITING_PEER.name)
            .apply()
    }

    /** Child scanned [offer] and produced [response]; both phones now show the SAS. */
    fun beginAsChild(offer: PairingOffer, response: PairingResponse) {
        clearPending()
        prefs.edit()
            .putString(K_PENDING_OFFER, KeystoreSecretBox.seal(json.encodeToString(offer).toByteArray(Charsets.UTF_8)))
            .putString(K_PENDING_RESPONSE, json.encodeToString(response))
            .putString(K_STATE, PairingState.AWAITING_SAS_CONFIRMATION.name)
            .apply()
    }

    /** Parent received a well-formed child response; show the SAS for confirmation. */
    fun attachResponseAsParent(response: PairingResponse) {
        prefs.edit()
            .putString(K_PENDING_RESPONSE, json.encodeToString(response))
            .putString(K_STATE, PairingState.AWAITING_SAS_CONFIRMATION.name)
            .apply()
    }

    /** The human confirmed the codes match on the parent phone: trust the child's keys. */
    fun completeAsParent(): Boolean {
        val offer = pendingOffer() ?: return false
        val response = pendingResponse() ?: return false
        persistPairing(offer, offer.parentDeviceId, response.childDeviceId, response.childEncryptionPubBase64, response.childSigningPubBase64)
        return true
    }

    /** The human confirmed the codes match on the child phone: trust the parent's keys. */
    fun completeAsChild(): Boolean {
        val offer = pendingOffer() ?: return false
        val response = pendingResponse() ?: return false
        persistPairing(offer, response.childDeviceId, offer.parentDeviceId, offer.parentEncryptionPubBase64, offer.parentSigningPubBase64)
        return true
    }

    private fun persistPairing(offer: PairingOffer, ownId: String, peerId: String, peerEnc: String, peerSign: String) {
        prefs.edit()
            .putString(K_DEVICE_ID, ownId)
            .putString(K_FAMILY_ID, offer.familyId)
            .putString(K_SALT_SEALED, KeystoreSecretBox.seal(PairingProtocol.decodeB64(offer.familySaltBase64)))
            .putString(K_PEER_DEVICE, peerId)
            .putString(K_PEER_ENC, peerEnc)
            .putString(K_PEER_SIGN, peerSign)
            .putLong(K_PAIRED_AT, System.currentTimeMillis())
            .remove(K_PENDING_OFFER)
            .remove(K_PENDING_RESPONSE)
            .putString(K_STATE, PairingState.PAIRED.name)
            .apply()
    }

    /** Drops an unfinished pairing attempt without touching a completed pairing. */
    fun cancelPending() {
        if (state != PairingState.PAIRED) {
            prefs.edit().clear().apply()
        }
    }

    /** Forgets the pairing completely (family id, salt, peer keys). */
    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun clearPending() {
        prefs.edit().remove(K_PENDING_OFFER).remove(K_PENDING_RESPONSE).apply()
    }

    private companion object {
        const val K_STATE = "state"
        const val K_DEVICE_ID = "own_device_id"
        const val K_FAMILY_ID = "family_id"
        const val K_SALT_SEALED = "family_salt_sealed"
        const val K_PEER_DEVICE = "peer_device_id"
        const val K_PEER_ENC = "peer_enc_pub"
        const val K_PEER_SIGN = "peer_sign_pub"
        const val K_PAIRED_AT = "paired_at"
        const val K_PENDING_OFFER = "pending_offer_sealed"
        const val K_PENDING_RESPONSE = "pending_response"
        const val K_OUT_SEQ = "out_seq"
        const val K_IN_SEQ = "in_seq"
        const val K_LAST_CMD = "last_cmd_id"
    }
}

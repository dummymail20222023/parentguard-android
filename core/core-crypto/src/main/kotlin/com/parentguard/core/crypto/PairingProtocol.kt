package com.parentguard.core.crypto

import com.parentguard.core.protocol.PairingOffer
import com.parentguard.core.protocol.PairingResponse
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Pure (Android-free) pairing logic: offer creation, QR encoding/validation and SAS derivation.
 *
 * Trust model: the offer reaches the child over the physical QR channel (authentic, confidential).
 * The child's response travels over the untrusted relay, so both humans compare the Short Authentication
 * String before either side persists the peer's keys. The SAS is keyed with the QR-only session nonce, which
 * a relay attacker cannot know, so they cannot grind a substituted key pair to a matching code in advance.
 */
object PairingProtocol {

    const val QR_PREFIX = "pg1:"
    const val OFFER_VALIDITY_MS = 10 * 60 * 1000L
    private const val NONCE_BYTES = 16
    private const val FAMILY_ID_BYTES = 16
    private const val SALT_BYTES = 32
    private const val MAX_QR_CHARS = 4096

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val b64Enc = Base64.getUrlEncoder().withoutPadding()
    private val b64Dec = Base64.getUrlDecoder()

    fun encodeB64(bytes: ByteArray): String = b64Enc.encodeToString(bytes)
    fun decodeB64(text: String): ByteArray = b64Dec.decode(text)

    fun newDeviceId(): String = encodeB64(randomBytes(12))

    fun createOffer(
        parentDeviceId: String,
        parentEncryptionPub: ByteArray,
        parentSigningPub: ByteArray,
        nowUtcMs: Long = System.currentTimeMillis()
    ): PairingOffer = PairingOffer(
        sessionNonce = encodeB64(randomBytes(NONCE_BYTES)),
        familyId = randomBytes(FAMILY_ID_BYTES).joinToString("") { "%02x".format(it) },
        familySaltBase64 = encodeB64(randomBytes(SALT_BYTES)),
        parentDeviceId = parentDeviceId,
        parentEncryptionPubBase64 = encodeB64(parentEncryptionPub),
        parentSigningPubBase64 = encodeB64(parentSigningPub),
        createdAtUtcMs = nowUtcMs,
        expiresAtUtcMs = nowUtcMs + OFFER_VALIDITY_MS
    )

    fun encodeOfferForQr(offer: PairingOffer): String =
        QR_PREFIX + encodeB64(json.encodeToString(offer).toByteArray(Charsets.UTF_8))

    /** Parses and validates scanned QR text. Throws [IllegalArgumentException] with a child-readable reason. */
    fun decodeOffer(qrText: String, nowUtcMs: Long = System.currentTimeMillis()): PairingOffer {
        require(qrText.length <= MAX_QR_CHARS && qrText.startsWith(QR_PREFIX)) { "This is not a ParentGuard pairing code." }
        val offer = try {
            json.decodeFromString<PairingOffer>(String(decodeB64(qrText.removePrefix(QR_PREFIX)), Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("This pairing code is damaged.")
        }
        require(offer.version == 1) { "This pairing code is from an unsupported version." }
        require(nowUtcMs <= offer.expiresAtUtcMs) { "This pairing code has expired. Ask your parent to show a new one." }
        require(offer.expiresAtUtcMs - offer.createdAtUtcMs <= OFFER_VALIDITY_MS) { "This pairing code is invalid." }
        require(offer.familyId.matches(Regex("[0-9a-f]{32}"))) { "This pairing code is invalid." }
        require(safeDecode(offer.sessionNonce)?.size == NONCE_BYTES) { "This pairing code is invalid." }
        require(safeDecode(offer.familySaltBase64)?.size == SALT_BYTES) { "This pairing code is invalid." }
        require(offer.parentDeviceId.isNotBlank()) { "This pairing code is invalid." }
        require(isValidEcPublicKey(offer.parentEncryptionPubBase64)) { "This pairing code is invalid." }
        require(isValidEcPublicKey(offer.parentSigningPubBase64)) { "This pairing code is invalid." }
        return offer
    }

    fun createResponse(
        childDeviceId: String,
        childEncryptionPub: ByteArray,
        childSigningPub: ByteArray,
        nowUtcMs: Long = System.currentTimeMillis()
    ): PairingResponse = PairingResponse(
        childDeviceId = childDeviceId,
        childEncryptionPubBase64 = encodeB64(childEncryptionPub),
        childSigningPubBase64 = encodeB64(childSigningPub),
        createdAtUtcMs = nowUtcMs
    )

    /** Rejects responses fetched from the (untrusted) relay that are not well-formed key material. */
    fun isWellFormedResponse(response: PairingResponse): Boolean =
        response.childDeviceId.isNotBlank() &&
            isValidEcPublicKey(response.childEncryptionPubBase64) &&
            isValidEcPublicKey(response.childSigningPubBase64)

    /** Both phones call this with the same offer and response and must show the same code. */
    fun computeSas(offer: PairingOffer, response: PairingResponse): String =
        ParentGuardCryptoEngine.deriveSixDigitSasCode(
            parentEncryptionPubKey = decodeB64(offer.parentEncryptionPubBase64),
            parentSigningPubKey = decodeB64(offer.parentSigningPubBase64),
            childEncryptionPubKey = decodeB64(response.childEncryptionPubBase64),
            childSigningPubKey = decodeB64(response.childSigningPubBase64),
            sessionNonce = offer.sessionNonce
        )

    private fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    private fun safeDecode(text: String): ByteArray? = try { decodeB64(text) } catch (e: IllegalArgumentException) { null }

    private fun isValidEcPublicKey(base64: String): Boolean = try {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decodeB64(base64)))
        true
    } catch (e: Exception) {
        false
    }
}

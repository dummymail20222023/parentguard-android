package com.parentguard.core.crypto

import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PairingProtocolTest {

    private fun ecPub(): ByteArray =
        KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().public.encoded

    private fun offer(now: Long = 1_000_000L) =
        PairingProtocol.createOffer("parent-1", ecPub(), ecPub(), now)

    @Test
    fun `offer survives QR round trip`() {
        val offer = offer()
        val decoded = PairingProtocol.decodeOffer(PairingProtocol.encodeOfferForQr(offer), nowUtcMs = 1_000_500L)
        assertEquals(offer, decoded)
    }

    @Test
    fun `both phones derive the same SAS and a substituted child key changes it`() {
        val offer = offer()
        val childEnc = ecPub()
        val childSig = ecPub()
        val response = PairingProtocol.createResponse("child-1", childEnc, childSig)
        val parentSas = PairingProtocol.computeSas(offer, response)
        val childSas = PairingProtocol.computeSas(offer, response)
        assertEquals(parentSas, childSas)
        assertEquals(6, parentSas.length)

        val tampered = PairingProtocol.createResponse("child-1", ecPub(), childSig)
        assertNotEquals(parentSas, PairingProtocol.computeSas(offer, tampered))
    }

    @Test
    fun `expired offer is rejected`() {
        val qr = PairingProtocol.encodeOfferForQr(offer(now = 1_000_000L))
        val late = 1_000_000L + PairingProtocol.OFFER_VALIDITY_MS + 1
        assertFailsWith<IllegalArgumentException> { PairingProtocol.decodeOffer(qr, late) }
    }

    @Test
    fun `malformed or foreign QR text is rejected`() {
        assertFailsWith<IllegalArgumentException> { PairingProtocol.decodeOffer("https://example.com") }
        assertFailsWith<IllegalArgumentException> { PairingProtocol.decodeOffer("pg1:%%%not-base64") }
        assertFailsWith<IllegalArgumentException> { PairingProtocol.decodeOffer("pg1:" + PairingProtocol.encodeB64("{}".toByteArray())) }
    }

    @Test
    fun `offer with a bad public key is rejected`() {
        val bad = offer().copy(parentSigningPubBase64 = PairingProtocol.encodeB64(ByteArray(10)))
        val qr = PairingProtocol.encodeOfferForQr(bad)
        assertFailsWith<IllegalArgumentException> { PairingProtocol.decodeOffer(qr, 1_000_100L) }
    }

    @Test
    fun `response validation rejects garbage keys`() {
        assertTrue(PairingProtocol.isWellFormedResponse(PairingProtocol.createResponse("c", ecPub(), ecPub())))
        assertFalse(PairingProtocol.isWellFormedResponse(PairingProtocol.createResponse("c", ByteArray(5), ecPub())))
    }

    @Test
    fun `each offer gets a fresh family id and nonce`() {
        val a = offer()
        val b = offer()
        assertNotEquals(a.familyId, b.familyId)
        assertNotEquals(a.sessionNonce, b.sessionNonce)
    }
}

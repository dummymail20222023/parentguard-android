package com.parentguard.core.network

import com.parentguard.core.protocol.EncryptedRelayEnvelope
import com.parentguard.core.protocol.PairingResponse
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirebaseRealtimeRelayClientTest {

    private class FakeSession(private val token: String = "TOKEN", private val uid: String = "parentUid1234567890") :
        RelaySession("key", { null }, { }) {
        override fun token() = token
        override fun uid() = uid
    }

    private lateinit var server: MockWebServer
    private val session = FakeSession()
    private val family = "0123456789abcdef0123456789abcdef"
    private lateinit var base: String

    @BeforeTest
    fun start() {
        server = MockWebServer().apply { start() }
        base = server.url("/").toString().trimEnd('/')
    }

    @AfterTest
    fun stop() = server.shutdown()

    @Test
    fun `upload sends the envelope to the family node with the auth token`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val result = FirebaseRealtimeRelayClient.uploadEnvelope(
            base, session, family, EncryptedRelayEnvelope(hpkeCiphertextBase64 = "CIPHERTEXT")
        )
        assertTrue(result.isSuccess)
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/families/$family/latest_envelope.json", request.requestUrl?.encodedPath)
        assertEquals("TOKEN", request.requestUrl?.queryParameter("auth"))
        assertTrue(request.body.readUtf8().contains("CIPHERTEXT"))
    }

    @Test
    fun `a rejected write is reported as a failure`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{\"error\":\"Permission denied\"}"))
        val result = FirebaseRealtimeRelayClient.uploadEnvelope(base, session, family, EncryptedRelayEnvelope())
        assertTrue(result.isFailure)
    }

    @Test
    fun `fetching an envelope returns it with the etag and asks the relay for one`() {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("ETag", "etag-1")
                .setBody("{\"hpkeCiphertextBase64\":\"abc\"}")
        )
        val fetched = FirebaseRealtimeRelayClient.fetchEnvelope(base, session, family).getOrThrow()
        assertNotNull(fetched)
        assertEquals("abc", fetched.envelope.hpkeCiphertextBase64)
        assertEquals("etag-1", fetched.etag)
        assertEquals("true", server.takeRequest().getHeader("X-Firebase-ETag"))
    }

    @Test
    fun `an empty node is not an error`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("null"))
        assertNull(FirebaseRealtimeRelayClient.fetchEnvelope(base, session, family).getOrThrow())
    }

    @Test
    fun `clearing with an etag is conditional`() {
        server.enqueue(MockResponse().setResponseCode(200))
        FirebaseRealtimeRelayClient.clearEnvelope(base, session, family, etag = "etag-1")
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("etag-1", request.getHeader("if-match"))
    }

    @Test
    fun `claiming a family writes the caller's account id to the owner node`() {
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(FirebaseRealtimeRelayClient.claimFamily(base, session, family).isSuccess)
        val request = server.takeRequest()
        assertEquals("/families/$family/owner.json", request.requestUrl?.encodedPath)
        assertEquals("\"parentUid1234567890\"", request.body.readUtf8())
    }

    @Test
    fun `admitting a child writes under members and rejects a malformed account id`() {
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(FirebaseRealtimeRelayClient.addChildMember(base, session, family, "childUid1234567890").isSuccess)
        val request = server.takeRequest()
        assertEquals("/families/$family/members/childUid1234567890.json", request.requestUrl?.encodedPath)
        assertEquals("\"child\"", request.body.readUtf8())

        val bad = FirebaseRealtimeRelayClient.addChildMember(base, session, family, "../owner")
        assertTrue(bad.isFailure)
        assertEquals(1, server.requestCount) // nothing was sent for the bad id
    }

    @Test
    fun `family ids are sanitised and a blank one is refused`() {
        server.enqueue(MockResponse().setResponseCode(200))
        FirebaseRealtimeRelayClient.clearPendingCommand(base, session, "a/b?c")
        assertEquals("/families/a_b_c/pending_command.json", server.takeRequest().requestUrl?.encodedPath)

        assertTrue(FirebaseRealtimeRelayClient.clearPendingCommand(base, session, " ").isFailure)
    }

    @Test
    fun `pairing response round trips`() {
        val response = PairingResponse(childDeviceId = "dev", childAuthUid = "childUid1234567890")
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(FirebaseRealtimeRelayClient.sendPairingResponse(base, session, family, response).isSuccess)
        val sent = server.takeRequest().body.readUtf8()

        server.enqueue(MockResponse().setResponseCode(200).setBody(sent))
        val fetched = FirebaseRealtimeRelayClient.fetchPairingResponse(base, session, family).getOrThrow()
        assertEquals(response, fetched)
    }

    @Test
    fun `ending a pairing clears data nodes but not the unpair notice`() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(200)) }
        FirebaseRealtimeRelayClient.clearDataNodes(base, session, family)
        val paths = (1..3).map { server.takeRequest().requestUrl?.encodedPath }
        assertEquals(
            listOf("latest_envelope", "pending_command", "pairing_response").map { "/families/$family/$it.json" },
            paths
        )
    }

    @Test
    fun `deleting the whole family fails loudly when the relay refuses`() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(FirebaseRealtimeRelayClient.deleteFamilyData(base, session, family).isFailure)
    }

    @Test
    fun `a malformed response body is a failure not a crash`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        val result = FirebaseRealtimeRelayClient.fetchUnpairNotice(base, session, family)
        assertTrue(result.isFailure)
        assertFailsWith<Exception> { result.getOrThrow() }
    }

    @Test
    fun `configuration check accepts only https firebase urls`() {
        assertTrue(FirebaseRealtimeRelayClient.isConfigured("https://x-default-rtdb.asia-southeast1.firebasedatabase.app"))
        assertTrue(!FirebaseRealtimeRelayClient.isConfigured(""))
        assertTrue(!FirebaseRealtimeRelayClient.isConfigured("http://example.firebaseio.com"))
        assertTrue(!FirebaseRealtimeRelayClient.isConfigured("https://evil.example.com"))
        assertTrue(!FirebaseRealtimeRelayClient.isConfigured("https://evil.example.com/x.firebaseio.com"))
    }
}

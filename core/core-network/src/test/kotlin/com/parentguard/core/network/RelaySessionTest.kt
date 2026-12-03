package com.parentguard.core.network

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelaySessionTest {

    private lateinit var server: MockWebServer
    private var stored: String? = null

    @BeforeTest
    fun start() {
        server = MockWebServer().apply { start() }
    }

    @AfterTest
    fun stop() = server.shutdown()

    private fun session() = RelaySession(
        apiKey = "API_KEY",
        loadRefreshToken = { stored },
        saveRefreshToken = { stored = it },
        signUpUrl = server.url("/signUp").toString(),
        refreshUrl = server.url("/token").toString()
    )

    private val signUpReply =
        """{"idToken":"ID1","refreshToken":"REFRESH1","expiresIn":"3600","localId":"uidAAAAAAAAAA"}"""
    private val refreshReply =
        """{"id_token":"ID2","refresh_token":"REFRESH2","expires_in":"3600","user_id":"uidAAAAAAAAAA"}"""

    @Test
    fun `first use creates an anonymous account and saves the refresh token`() {
        server.enqueue(MockResponse().setBody(signUpReply))
        val s = session()
        assertEquals("ID1", s.token())
        assertEquals("uidAAAAAAAAAA", s.uid())
        assertEquals("REFRESH1", stored)
        val request = server.takeRequest()
        assertEquals("/signUp", request.requestUrl?.encodedPath)
        assertEquals("API_KEY", request.requestUrl?.queryParameter("key"))
        assertTrue(request.body.readUtf8().contains("returnSecureToken"))
        assertEquals(1, server.requestCount) // uid() reused the cached token
    }

    @Test
    fun `a stored refresh token is used instead of creating a new account`() {
        stored = "REFRESH1"
        server.enqueue(MockResponse().setBody(refreshReply))
        val s = session()
        assertEquals("ID2", s.token())
        assertEquals("REFRESH2", stored)
        val request = server.takeRequest()
        assertEquals("/token", request.requestUrl?.encodedPath)
        val body = request.body.readUtf8()
        assertTrue(body.contains("grant_type=refresh_token") && body.contains("refresh_token=REFRESH1"))
    }

    @Test
    fun `a failed refresh never silently creates a different account`() {
        stored = "REFRESH1"
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"TOKEN_EXPIRED"}}"""))
        val s = session()
        assertFailsWith<IllegalStateException> { s.token() }
        assertEquals(1, server.requestCount)
        assertEquals("REFRESH1", stored)
    }

    @Test
    fun `forget drops the identity so the next use starts a new account`() {
        server.enqueue(MockResponse().setBody(signUpReply))
        val s = session()
        s.token()
        s.forget()
        assertNull(stored)
        server.enqueue(MockResponse().setBody(signUpReply))
        s.token()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a reply without a token is an error`() {
        server.enqueue(MockResponse().setBody("""{"refreshToken":"R","localId":"u"}"""))
        assertFailsWith<IllegalStateException> { session().token() }
    }
}

package com.parentguard.core.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * This device's identity on the relay: a Firebase anonymous-auth account.
 *
 * The relay's database rules decide who may read or write a family's data from the account id in the
 * ID token, so the id must stay stable for as long as a pairing lasts. The refresh token is therefore
 * persisted (by the caller, sealed in the Keystore) and a fresh account is created only when none is stored.
 * If refreshing a stored token fails we throw instead of silently creating a new account, because a new
 * account would no longer be a member of the family.
 *
 * Create exactly one instance per process. Calls block, so use them from a background dispatcher.
 */
open class RelaySession(
    private val apiKey: String,
    private val loadRefreshToken: () -> String?,
    private val saveRefreshToken: (String?) -> Unit,
    private val signUpUrl: String = "https://identitytoolkit.googleapis.com/v1/accounts:signUp",
    private val refreshUrl: String = "https://securetoken.googleapis.com/v1/token"
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private var idToken: String? = null
    private var expiresAtMs = 0L
    private var accountId: String? = null

    /** A currently valid Firebase ID token. */
    @Synchronized
    open fun token(): String {
        val cached = idToken
        if (cached != null && System.currentTimeMillis() < expiresAtMs - 60_000L) return cached
        val stored = loadRefreshToken()
        if (stored.isNullOrBlank()) signUp() else refresh(stored)
        return idToken ?: throw IllegalStateException("Relay sign-in failed")
    }

    /** The relay account id (what the database rules call auth.uid). */
    @Synchronized
    open fun uid(): String {
        token()
        return accountId ?: throw IllegalStateException("Relay sign-in failed")
    }

    /** Forgets this identity. The next call creates a new anonymous account. */
    @Synchronized
    open fun forget() {
        idToken = null
        accountId = null
        expiresAtMs = 0L
        saveRefreshToken(null)
    }

    private fun signUp() {
        val body = """{"returnSecureToken":true}""".toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url("$signUpUrl?key=$apiKey")
            .post(body)
            .build()
        val obj = execute(req)
        store(obj, "idToken", "refreshToken", "expiresIn", "localId")
    }

    private fun refresh(refreshToken: String) {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()
        val req = Request.Builder()
            .url("$refreshUrl?key=$apiKey")
            .post(form)
            .build()
        val obj = execute(req)
        store(obj, "id_token", "refresh_token", "expires_in", "user_id")
    }

    private fun execute(req: Request): JsonObject =
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Relay sign-in HTTP ${resp.code}")
            Json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
        }

    private fun store(obj: JsonObject, tokenKey: String, refreshKey: String, expiresKey: String, uidKey: String) {
        val token = obj[tokenKey]?.jsonPrimitive?.content ?: throw IllegalStateException("Relay sign-in returned no token")
        val refresh = obj[refreshKey]?.jsonPrimitive?.content ?: throw IllegalStateException("Relay sign-in returned no refresh token")
        val uid = obj[uidKey]?.jsonPrimitive?.content ?: throw IllegalStateException("Relay sign-in returned no account id")
        val expiresInSec = obj[expiresKey]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600L
        idToken = token
        accountId = uid
        expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L
        saveRefreshToken(refresh)
    }
}

package com.parentguard.core.network

import com.parentguard.core.protocol.EncryptedRelayEnvelope
import com.parentguard.core.protocol.PairingResponse
import com.parentguard.core.protocol.SignedParentCommand
import com.parentguard.core.protocol.UnpairNotice
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Relay endpoints are supplied by the build (see the apps' BuildConfig), never hard-coded here. Every request
 * carries a Firebase ID token for this device's anonymous account; the database rules in database.rules.json
 * decide what that account may read or write.
 */
@OptIn(ExperimentalSerializationApi::class)
object FirebaseRealtimeRelayClient {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
        isLenient = true
        coerceInputValues = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun buildNodeUrl(baseUrl: String, familyId: String, nodePath: String, session: RelaySession): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        require(familyId.isNotBlank()) { "Not paired: no family id" }
        val cleanFamily = familyId.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val baseEndpoint = "$cleanBase/families/$cleanFamily/$nodePath.json"
        return "$baseEndpoint?auth=${session.token()}"
    }

    private fun cleanFamilyId(familyId: String): String {
        require(familyId.isNotBlank()) { "Not paired: no family id" }
        return familyId.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_")
    }

    private fun checkOk(resp: okhttp3.Response) {
        if (!resp.isSuccessful) throw IllegalStateException("Relay HTTP ${resp.code}")
    }

    fun isConfigured(baseUrl: String): Boolean {
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
        return url.isHttps && (url.host.endsWith(".firebaseio.com") || url.host.endsWith(".firebasedatabase.app"))
    }


    private fun putRaw(baseUrl: String, session: RelaySession, familyId: String, node: String, body: String): Result<Unit> = runCatching {
        val req = Request.Builder()
            .url(buildNodeUrl(baseUrl, familyId, node, session))
            .put(body.toRequestBody(jsonMediaType))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Relay HTTP ${resp.code}")
        }
    }

    private fun getRaw(baseUrl: String, session: RelaySession, familyId: String, node: String): Result<String?> = runCatching {
        val req = Request.Builder().url(buildNodeUrl(baseUrl, familyId, node, session)).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Relay HTTP ${resp.code}")
            resp.body?.string()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        }
    }

    private fun deleteRaw(baseUrl: String, session: RelaySession, familyId: String, node: String): Result<Unit> = runCatching {
        val req = Request.Builder().url(buildNodeUrl(baseUrl, familyId, node, session)).delete().build()
        httpClient.newCall(req).execute().use { checkOk(it) }
    }

    // ---- Family membership (enforced by the relay's database rules) ----

    /** Parent: claims a brand-new family id. Succeeds only if nobody has claimed it before. */
    fun claimFamily(baseUrl: String, session: RelaySession, familyId: String): Result<Unit> = runCatching {
        putRaw(baseUrl, session, familyId, "owner", json.encodeToString(session.uid())).getOrThrow()
    }

    /** Parent: lets the child's relay account read commands and write telemetry for this family. */
    fun addChildMember(baseUrl: String, session: RelaySession, familyId: String, childUid: String): Result<Unit> = runCatching {
        require(childUid.matches(Regex("[A-Za-z0-9]{10,128}"))) { "Invalid relay account id" }
        putRaw(baseUrl, session, familyId, "members/$childUid", json.encodeToString("child")).getOrThrow()
    }

    /** Parent, when ending a pairing: removes everything except the unpair notice for the child to find. */
    fun clearDataNodes(baseUrl: String, session: RelaySession, familyId: String) {
        listOf("latest_envelope", "pending_command", "pairing_response").forEach {
            deleteRaw(baseUrl, session, familyId, it)
        }
    }

    fun sendPairingResponse(baseUrl: String, session: RelaySession, familyId: String, response: PairingResponse) =
        putRaw(baseUrl, session, familyId, "pairing_response", json.encodeToString(response))

    fun fetchPairingResponse(baseUrl: String, session: RelaySession, familyId: String): Result<PairingResponse?> =
        getRaw(baseUrl, session, familyId, "pairing_response").mapCatching { raw ->
            raw?.let { json.decodeFromString<PairingResponse>(it) }
        }

    fun clearPairingResponse(baseUrl: String, session: RelaySession, familyId: String) =
        deleteRaw(baseUrl, session, familyId, "pairing_response")

    fun sendUnpairNotice(baseUrl: String, session: RelaySession, familyId: String, notice: UnpairNotice) =
        putRaw(baseUrl, session, familyId, "unpair_notice", json.encodeToString(notice))

    fun fetchUnpairNotice(baseUrl: String, session: RelaySession, familyId: String): Result<UnpairNotice?> =
        getRaw(baseUrl, session, familyId, "unpair_notice").mapCatching { raw ->
            raw?.let { json.decodeFromString<UnpairNotice>(it) }
        }

    /** Removes everything stored for this family on the relay (telemetry, commands, pairing nodes). */
    fun deleteFamilyData(baseUrl: String, session: RelaySession, familyId: String): Result<Unit> = runCatching {
        val cleanFamily = cleanFamilyId(familyId)
        val req = Request.Builder()
            .url("${baseUrl.trim().trimEnd('/')}/families/$cleanFamily.json?auth=${session.token()}")
            .delete()
            .build()
        httpClient.newCall(req).execute().use { checkOk(it) }
    }

    // ---- Telemetry (end-to-end encrypted envelopes only) and signed parent commands ----

    /** Child -> relay. The relay only ever sees ciphertext plus the authenticated header. */
    fun uploadEnvelope(baseUrl: String, session: RelaySession, familyId: String, envelope: EncryptedRelayEnvelope) =
        putRaw(baseUrl, session, familyId, "latest_envelope", json.encodeToString(envelope))

    /** An envelope plus the relay's ETag for exactly this version, used to delete it only if still unchanged. */
    class FetchedEnvelope(val envelope: EncryptedRelayEnvelope, val etag: String?)

    fun fetchEnvelope(baseUrl: String, session: RelaySession, familyId: String): Result<FetchedEnvelope?> = runCatching {
        val req = Request.Builder()
            .url(buildNodeUrl(baseUrl, familyId, "latest_envelope", session))
            .header("X-Firebase-ETag", "true")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Relay HTTP ${resp.code}")
            val raw = resp.body?.string()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
            raw?.let { FetchedEnvelope(json.decodeFromString<EncryptedRelayEnvelope>(it), resp.header("ETag")) }
        }
    }

    /**
     * Parent removes the relay copy once it has been verified and stored locally. When [etag] is supplied the
     * delete is conditional (HTTP 412 if the child has since uploaded a newer envelope), so nothing unread is lost.
     */
    fun clearEnvelope(baseUrl: String, session: RelaySession, familyId: String, etag: String? = null): Result<Unit> = runCatching {
        val builder = Request.Builder().url(buildNodeUrl(baseUrl, familyId, "latest_envelope", session)).delete()
        if (etag != null) builder.header("if-match", etag)
        httpClient.newCall(builder.build()).execute().close()
    }

    fun sendSignedCommand(baseUrl: String, session: RelaySession, familyId: String, command: SignedParentCommand) =
        putRaw(baseUrl, session, familyId, "pending_command", json.encodeToString(command))

    fun fetchSignedCommand(baseUrl: String, session: RelaySession, familyId: String): Result<SignedParentCommand?> =
        getRaw(baseUrl, session, familyId, "pending_command").mapCatching { raw ->
            raw?.let { json.decodeFromString<SignedParentCommand>(it) }
        }

    fun clearPendingCommand(baseUrl: String, session: RelaySession, familyId: String) =
        deleteRaw(baseUrl, session, familyId, "pending_command")
}

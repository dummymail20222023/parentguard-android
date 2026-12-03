package com.parentguard.monitor.ui

import android.content.Context
import com.parentguard.core.crypto.LocalVault
import com.parentguard.core.protocol.TelemetryPayload
import com.parentguard.monitor.domain.Sealer
import com.parentguard.monitor.domain.SnapshotHistory
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Keeps the parent's decrypted data on this phone only, sealed with a Keystore key:
 *  - the most recent snapshot (so a restart does not blank the screen), and
 *  - a rolling 30-day history (one entry per 15 minutes).
 * The relay copy is deleted as soon as a snapshot is verified, so this is the only place the data lives.
 */
internal object MonitorVault {
    private const val PREFS = "pg_monitor_vault"
    private const val KEY = "latest_payload_sealed"
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private object KeystoreSealer : Sealer {
        override fun seal(plain: ByteArray): String = LocalVault.seal(plain)
        override fun open(sealed: String): ByteArray = LocalVault.open(sealed)
    }

    fun history(context: Context): SnapshotHistory =
        SnapshotHistory(File(context.applicationContext.filesDir, "monitor_history"), KeystoreSealer)

    fun save(context: Context, payload: TelemetryPayload) {
        val sealed = LocalVault.seal(json.encodeToString(payload).toByteArray(Charsets.UTF_8))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, sealed).apply()
        history(context).add(payload)
    }

    fun load(context: Context): TelemetryPayload? {
        val sealed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        return runCatching { json.decodeFromString<TelemetryPayload>(String(LocalVault.open(sealed), Charsets.UTF_8)) }.getOrNull()
    }

    /** Removes everything this phone stored about the child (used when unpairing or on request). */
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        history(context).clear()
    }
}

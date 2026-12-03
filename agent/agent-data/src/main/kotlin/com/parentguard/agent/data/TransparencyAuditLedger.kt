package com.parentguard.agent.data

import com.parentguard.core.protocol.TelemetryPayload
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** Durable home for the ledger (the app seals it with a Keystore key). */
interface LedgerStorage {
    fun load(): String?
    fun save(json: String)
}

/**
 * One line of the child's transparency log. For an upload, [cleartextPayloadJson] is exactly what was
 * encrypted and sent (kept for the most recent entries; older entries keep only the headline).
 * [delivered] is null until the upload finishes, and for events that are not uploads.
 */
@Serializable
data class ChildTransparencyAuditRecord(
    val envelopeId: String,
    val sentAtUtcMs: Long,
    val summaryHeadline: String,
    val cleartextPayloadJson: String = "",
    val delivered: Boolean? = null
)

/**
 * The ParentGuard Transparency Invariant: nothing is encrypted and uploaded unless the same content has first
 * been written to the child's 7-day ledger. Callers must call [recordUpload] BEFORE uploading, then
 * [markUploadResult]. Consent decisions that affect the parent (for example a declined camera request) are
 * recorded with [recordEvent].
 */
class TransparencyAuditLedger(private val storage: LedgerStorage? = null) {

    companion object {
        const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L
        /** Full cleartext is kept for this many recent uploads; older rows keep their headline only. */
        const val FULL_PAYLOADS_KEPT = 10

        /** Plain-language summary of what an upload contains. */
        fun describe(payload: TelemetryPayload): String {
            val parts = mutableListOf<String>()
            if (payload.deviceStatus != null) parts.add("device status")
            if (payload.appUsageSummary != null) parts.add("app usage totals")
            val notifications = payload.notificationSummaries.sumOf { it.appNotificationCounts.sumOf { e -> e.receivedCount } }
            if (payload.notificationSummaries.isNotEmpty()) parts.add("$notifications notification counts")
            if (payload.whatsAppActivityLog.isNotEmpty()) parts.add("${payload.whatsAppActivityLog.size} app activity entries")
            payload.telecomSummary?.let { if (it.events.isNotEmpty()) parts.add("${it.events.size} call/SMS entries") }
            payload.storageSummary?.let { if (it.lastFiveCameraPictures.isNotEmpty()) parts.add("${it.lastFiveCameraPictures.size} photo entries") }
            if (payload.cameraCheckInSnapshots.isNotEmpty()) parts.add("${payload.cameraCheckInSnapshots.size} camera photo(s)")
            return if (parts.isEmpty()) "Nothing shared (no module is switched on)" else parts.joinToString(", ")
        }
    }

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val records = mutableListOf<ChildTransparencyAuditRecord>() // newest first

    init {
        val saved = storage?.load()
        if (!saved.isNullOrBlank()) {
            runCatching { json.decodeFromString<List<ChildTransparencyAuditRecord>>(saved) }
                .getOrNull()?.let { records.addAll(it) }
        }
    }

    @Synchronized
    fun recordUpload(envelopeId: String, sentAtUtcMs: Long, headline: String, cleartextPayload: TelemetryPayload) {
        add(
            ChildTransparencyAuditRecord(
                envelopeId = envelopeId,
                sentAtUtcMs = sentAtUtcMs,
                summaryHeadline = headline,
                cleartextPayloadJson = json.encodeToString(cleartextPayload)
            )
        )
    }

    @Synchronized
    fun recordEvent(nowUtcMs: Long, headline: String) {
        add(ChildTransparencyAuditRecord(envelopeId = "event-" + UUID.randomUUID(), sentAtUtcMs = nowUtcMs, summaryHeadline = headline))
    }

    @Synchronized
    fun markUploadResult(envelopeId: String, delivered: Boolean) {
        val index = records.indexOfFirst { it.envelopeId == envelopeId }
        if (index >= 0) {
            records[index] = records[index].copy(delivered = delivered)
            persist()
        }
    }

    @Synchronized
    fun getChildTransparencyAuditHistory(): List<ChildTransparencyAuditRecord> = records.toList()

    /** Enforces the rolling 7-day retention window. */
    @Synchronized
    fun purgeExpiredRecords(nowUtcMs: Long) {
        if (records.removeIf { it.sentAtUtcMs < nowUtcMs - SEVEN_DAYS_MS }) persist()
    }

    private fun add(record: ChildTransparencyAuditRecord) {
        records.add(0, record)
        records.removeIf { it.sentAtUtcMs < record.sentAtUtcMs - SEVEN_DAYS_MS }
        for (i in FULL_PAYLOADS_KEPT until records.size) {
            if (records[i].cleartextPayloadJson.isNotEmpty()) records[i] = records[i].copy(cleartextPayloadJson = "")
        }
        persist()
    }

    private fun persist() {
        storage?.save(json.encodeToString(records.toList()))
    }
}

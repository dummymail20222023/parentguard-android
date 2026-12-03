package com.parentguard.agent.data

import com.parentguard.core.protocol.TelemetryPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransparencyAuditLedgerTest {

    private class MemoryStorage : LedgerStorage {
        var saved: String? = null
        override fun load() = saved
        override fun save(json: String) { saved = json }
    }

    private val day = 24L * 60L * 60L * 1000L

    @Test
    fun `an upload is written to the ledger with its exact cleartext`() {
        val ledger = TransparencyAuditLedger()
        val payload = TelemetryPayload(generatedAtUtcMs = 1_000L)
        ledger.recordUpload("env-1", 1_000L, "device status", payload)

        val record = ledger.getChildTransparencyAuditHistory().single()
        assertEquals("env-1", record.envelopeId)
        assertTrue(record.cleartextPayloadJson.contains("\"generatedAtUtcMs\""))
        assertNull(record.delivered)
        ledger.markUploadResult("env-1", true)
        assertEquals(true, ledger.getChildTransparencyAuditHistory().single().delivered)
    }

    @Test
    fun `ledger survives a restart`() {
        val storage = MemoryStorage()
        TransparencyAuditLedger(storage).apply {
            recordUpload("env-1", 5_000L, "device status", TelemetryPayload(generatedAtUtcMs = 5_000L))
            recordEvent(6_000L, "Declined a camera request")
        }
        val reloaded = TransparencyAuditLedger(storage).getChildTransparencyAuditHistory()
        assertEquals(listOf("Declined a camera request", "device status"), reloaded.map { it.summaryHeadline })
    }

    @Test
    fun `records older than seven days are purged`() {
        val ledger = TransparencyAuditLedger()
        ledger.recordEvent(0L, "old")
        ledger.recordEvent(6 * day, "recent")
        ledger.purgeExpiredRecords(8 * day)
        assertEquals(listOf("recent"), ledger.getChildTransparencyAuditHistory().map { it.summaryHeadline })
    }

    @Test
    fun `only recent uploads keep their full cleartext`() {
        val ledger = TransparencyAuditLedger()
        repeat(TransparencyAuditLedger.FULL_PAYLOADS_KEPT + 3) { i ->
            ledger.recordUpload("env-$i", 1_000L + i, "upload $i", TelemetryPayload(generatedAtUtcMs = 1_000L + i))
        }
        val history = ledger.getChildTransparencyAuditHistory()
        assertEquals(TransparencyAuditLedger.FULL_PAYLOADS_KEPT + 3, history.size)
        assertTrue(history.first().cleartextPayloadJson.isNotEmpty())
        assertTrue(history.last().cleartextPayloadJson.isEmpty())
        assertEquals("upload 0", history.last().summaryHeadline)
    }

    @Test
    fun `a corrupt saved ledger starts empty instead of crashing`() {
        val storage = MemoryStorage().apply { saved = "not json" }
        assertTrue(TransparencyAuditLedger(storage).getChildTransparencyAuditHistory().isEmpty())
    }
}

package com.parentguard.monitor.domain

import com.parentguard.core.protocol.TelemetryPayload
import java.io.File
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SnapshotHistoryTest {

    /** Stand-in for the Keystore: reversible but unreadable on disk. */
    private object Base64Sealer : Sealer {
        override fun seal(plain: ByteArray): String = Base64.getEncoder().encodeToString(plain)
        override fun open(sealed: String): ByteArray = Base64.getDecoder().decode(sealed)
    }

    private val day = 24L * 60L * 60L * 1000L
    private var now = 100L * day
    private lateinit var dir: File
    private lateinit var history: SnapshotHistory

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("history").toFile()
        history = SnapshotHistory(dir, Base64Sealer) { now }
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun snapshot(note: String) = TelemetryPayload(generatedAtUtcMs = now, revocationReasonNote = note)

    @Test
    fun `snapshots are listed newest first`() {
        history.add(snapshot("first"))
        now += SnapshotHistory.SLOT_MS
        history.add(snapshot("second"))
        assertEquals(listOf("second", "first"), history.list().map { it.revocationReasonNote })
    }

    @Test
    fun `snapshots in the same 15 minute slot replace each other`() {
        history.add(snapshot("one"))
        now += 60_000L
        history.add(snapshot("two"))
        assertEquals(listOf("two"), history.list().map { it.revocationReasonNote })
        assertEquals(1, history.count())
    }

    @Test
    fun `entries older than 30 days are deleted`() {
        history.add(snapshot("old"))
        now += 31 * day
        history.add(snapshot("new"))
        assertEquals(listOf("new"), history.list().map { it.revocationReasonNote })
    }

    @Test
    fun `entries inside the window are kept`() {
        history.add(snapshot("recent"))
        now += 29 * day
        history.purgeExpired()
        assertEquals(1, history.count())
    }

    @Test
    fun `a child's claimed timestamp does not change how long an entry lives`() {
        history.add(TelemetryPayload(generatedAtUtcMs = now + 365 * day, revocationReasonNote = "future"))
        now += 31 * day
        history.purgeExpired()
        assertEquals(0, history.count())
    }

    @Test
    fun `files on disk do not contain the readable content`() {
        history.add(snapshot("SECRET-NOTE"))
        val raw = dir.listFiles()!!.joinToString { it.readText() }
        assertFalse(raw.contains("SECRET-NOTE"))
        assertTrue(raw.isNotEmpty())
    }

    @Test
    fun `a damaged entry is skipped and the rest still load`() {
        history.add(snapshot("good"))
        File(dir, "1.snap").writeText("%%% not sealed data %%%")
        assertEquals(listOf("good"), history.list().map { it.revocationReasonNote })
    }

    @Test
    fun `clear removes everything`() {
        history.add(snapshot("x"))
        history.clear()
        assertEquals(0, history.count())
    }
}

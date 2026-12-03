package com.parentguard.monitor.domain

import com.parentguard.core.protocol.TelemetryPayload
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Encrypts data for local storage (the app uses a key that never leaves the Android Keystore). */
interface Sealer {
    fun seal(plain: ByteArray): String
    fun open(sealed: String): ByteArray
}

/**
 * The parent's rolling history of decrypted snapshots, kept only on this phone: one sealed file per 15-minute
 * slot, deleted after 30 days. Slots are based on when this phone received the snapshot, never on the timestamp
 * inside it, so a wrong or forged clock on the child cannot make an entry live longer.
 */
class SnapshotHistory(
    private val dir: File,
    private val sealer: Sealer,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val RETENTION_MS = 30L * 24L * 60L * 60L * 1000L
        const val SLOT_MS = 15L * 60L * 1000L
        private const val SUFFIX = ".snap"
    }

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Synchronized
    fun add(payload: TelemetryPayload) {
        dir.mkdirs()
        val slot = clock() / SLOT_MS
        val target = File(dir, "$slot$SUFFIX")
        val temp = File(dir, "$slot$SUFFIX.tmp")
        temp.writeText(sealer.seal(json.encodeToString(payload).toByteArray(Charsets.UTF_8)))
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        purgeExpired()
    }

    /** Newest first. Entries that cannot be opened (damaged or from a wiped key) are skipped. */
    @Synchronized
    fun list(): List<TelemetryPayload> =
        slotFiles().sortedByDescending { it.first }.mapNotNull { (_, file) ->
            runCatching { json.decodeFromString<TelemetryPayload>(String(sealer.open(file.readText()), Charsets.UTF_8)) }.getOrNull()
        }

    @Synchronized
    fun count(): Int = slotFiles().size

    @Synchronized
    fun purgeExpired() {
        val oldestSlotKept = (clock() - RETENTION_MS) / SLOT_MS
        slotFiles().filter { it.first < oldestSlotKept }.forEach { it.second.delete() }
        dir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    @Synchronized
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun slotFiles(): List<Pair<Long, File>> =
        dir.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty().mapNotNull { f ->
            f.name.removeSuffix(SUFFIX).toLongOrNull()?.let { it to f }
        }
}

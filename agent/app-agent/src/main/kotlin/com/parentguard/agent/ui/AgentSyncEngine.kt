package com.parentguard.agent.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.parentguard.agent.collectors.AppUsageCollector
import com.parentguard.agent.collectors.DeviceStatusCollector
import com.parentguard.agent.collectors.OptInNotificationListenerService
import com.parentguard.agent.collectors.PreAuthorizedCameraService
import com.parentguard.agent.collectors.SharedPrefsConsentStore
import com.parentguard.agent.data.TransparencyAuditLedger
import com.parentguard.agent.domain.ConsentStateMachine
import com.parentguard.agent.telecom.OptInTelecomCollector
import com.parentguard.core.crypto.DeviceKeyManager
import com.parentguard.core.crypto.EnvelopePolicy
import com.parentguard.core.crypto.PairingStore
import com.parentguard.core.crypto.ParentCommandSigner
import com.parentguard.core.crypto.ParentGuardCryptoEngine
import com.parentguard.core.network.FirebaseRealtimeRelayClient
import com.parentguard.core.protocol.CameraCheckInSnapshot
import com.parentguard.core.protocol.CameraLensFacing
import com.parentguard.core.protocol.CapabilityModule
import com.parentguard.core.protocol.EnvelopeType
import com.parentguard.core.protocol.TelemetryPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class PollResult { NOTHING, PEER_UNPAIRED }

/**
 * Everything the Agent does that is not drawing a screen: collecting what the child has switched on, writing the
 * transparency log, encrypting, uploading, and answering the parent's requests. The foreground sync service and the
 * dashboard both call this, so syncing continues with the screen off and the two never disagree.
 */
object AgentSyncEngine {

    const val SYNC_INTERVAL_MS = 5L * 60L * 1000L

    val status = MutableStateFlow("Ready. Updates are shared every 5 minutes while something is switched on.")
    val latestPayload = MutableStateFlow<TelemetryPayload?>(null)
    val cameraSnapshots = MutableStateFlow<List<CameraCheckInSnapshot>>(emptyList())

    /**
     * A photo the parent asked for that still needs to be taken, because Android would not let the app use the
     * camera in the background at the time the request arrived. It is taken automatically the next time the app
     * is open. This is NOT an approval gate: the child has already switched the camera module on, and every photo
     * shows a notification and is written to the transparency log.
     */
    val pendingCamera = MutableStateFlow<CameraLensFacing?>(null)
    val ledgerVersion = MutableStateFlow(0)

    @Volatile
    var lastSyncMs = 0L

    private val mutex = Mutex()
    private var ledgerInstance: TransparencyAuditLedger? = null

    private const val REQUEST_CHANNEL = "pg_parent_requests"
    private const val REQUEST_NOTIFICATION_ID = 4103

    /** One ledger per process, so the service and the screen never overwrite each other's entries. */
    @Synchronized
    fun ledger(context: Context): TransparencyAuditLedger =
        ledgerInstance ?: TransparencyAuditLedger(SealedFileLedgerStorage(context.applicationContext)).also { ledgerInstance = it }

    fun logEvent(context: Context, headline: String) {
        ledger(context).recordEvent(System.currentTimeMillis(), headline)
        ledgerVersion.update { it + 1 }
    }

    private fun consent(context: Context) = ConsentStateMachine(SharedPrefsConsentStore(context.applicationContext))

    /** True when the child's choice and Android's permission both allow this module right now. */
    private fun allowed(context: Context, machine: ConsentStateMachine, module: CapabilityModule) =
        machine.isCollectionAllowed(module, hasOsAccess(context, module))

    fun anyModuleAllowed(context: Context): Boolean {
        val machine = consent(context)
        return CapabilityModule.entries.any { allowed(context, machine, it) }
    }

    /** Collects what is switched on, records it in the child's log, then encrypts and uploads it. */
    suspend fun syncOnce(context: Context, reasonNote: String, lens: CameraLensFacing? = null) {
        val app = context.applicationContext
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val machine = consent(app)
                fun ok(module: CapabilityModule) = allowed(app, machine, module)

                val nowMs = System.currentTimeMillis()
                val startOfDayMs = nowMs - (24L * 60L * 60L * 1000L)

                if (CapabilityModule.entries.none { ok(it) }) {
                    status.value = "Nothing is switched on, so nothing is collected or shared."
                    return@withContext
                }

                if (lens != null && ok(CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN)) {
                    // Camera access is only available while the app is on screen, which is when the child approves.
                    PreAuthorizedCameraService.captureOffscreenJpeg(app, lens)?.let { snap ->
                        cameraSnapshots.update { (listOf(snap) + it).take(6) }
                    }
                }
                if (!ok(CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN)) cameraSnapshots.value = emptyList()

                val deviceStatus = if (!ok(CapabilityModule.DEVICE_STATUS_BATTERY)) null else runCatching {
                    DeviceStatusCollector(app).collectSnapshot(true)
                }.getOrNull()
                val usageSummary = if (!ok(CapabilityModule.APP_USAGE_SUMMARIES)) null else runCatching {
                    AppUsageCollector(app).collectDailySummary(startOfDayMs, nowMs)
                }.getOrNull()
                val telecom = OptInTelecomCollector(app)
                val telecomSummary = if (!ok(CapabilityModule.TELECOM_SMS_CALL_METADATA)) null else runCatching {
                    telecom.collectFullDailyTelecom(startOfDayMs, nowMs)
                }.getOrNull()
                val storageSummary = if (!ok(CapabilityModule.STORAGE_MEDIA_ACCESS)) null else runCatching {
                    telecom.collectLastFiveCameraPictures(5)
                }.getOrNull()
                val notificationsAllowed = ok(CapabilityModule.NOTIFICATION_METADATA)

                val pairing = PairingStore(app)
                // Raw phone numbers never leave the device; without the family salt no telecom data is sent at all.
                val salt = pairing.familySalt
                val scrubbedTelecom = if (salt == null) null else telecomSummary?.let { summary ->
                    summary.copy(events = summary.events.map {
                        it.copy(phoneNumber = ParentGuardCryptoEngine.pseudonymizePhoneNumber(salt, it.phoneNumber))
                    })
                }

                val payload = TelemetryPayload(
                    generatedAtUtcMs = nowMs,
                    envelopeType = EnvelopeType.PERIODIC_TELEMETRY_SUMMARY,
                    moduleStates = machine.moduleStates.value,
                    deviceStatus = deviceStatus,
                    appUsageSummary = usageSummary,
                    notificationSummaries = if (notificationsAllowed) OptInNotificationListenerService.drainHourlySummaries() else emptyList(),
                    whatsAppActivityLog = if (notificationsAllowed) OptInNotificationListenerService.getRecentActivityLog() else emptyList(),
                    telecomSummary = scrubbedTelecom,
                    storageSummary = storageSummary,
                    cameraCheckInSnapshots = cameraSnapshots.value,
                    revocationReasonNote = reasonNote
                )
                latestPayload.value = payload
                lastSyncMs = nowMs

                val timeLabel = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(nowMs))
                val relayUrl = if (agentRelayReady()) agentRelayUrl(app) else ""
                if (!FirebaseRealtimeRelayClient.isConfigured(relayUrl)) {
                    status.value = "Collected on this phone only ($timeLabel). This build has no relay set up."
                    return@withContext
                }

                val result = runCatching {
                    val peerEncKey = pairing.peerEncryptionPublicKey ?: throw IllegalStateException("No paired parent key")
                    val peerDeviceId = pairing.peerDeviceId ?: throw IllegalStateException("No paired parent device")
                    val familyId = pairing.familyId ?: throw IllegalStateException("Not paired")
                    val envelope = ParentGuardCryptoEngine.sealAndSignEnvelope(
                        payload = payload,
                        aad = EnvelopePolicy.newHeader(
                            childDeviceId = pairing.ownDeviceId,
                            parentDeviceId = peerDeviceId,
                            sequence = pairing.nextOutgoingSequence()
                        ),
                        parentPublicEncryptionKey = DeviceKeyManager.parseEcPublicKey(peerEncKey),
                        childPrivateSigningKey = DeviceKeyManager(app).signingPrivateKey()
                    )
                    // Transparency first: the child's log gets exactly what is being sent before it leaves the phone.
                    val envelopeId = envelope.aad.envelopeId
                    val log = ledger(app)
                    log.recordUpload(envelopeId, nowMs, TransparencyAuditLedger.describe(payload), payload)
                    ledgerVersion.update { it + 1 }
                    val upload = FirebaseRealtimeRelayClient.uploadEnvelope(relayUrl, agentRelaySession(app), familyId, envelope)
                    log.markUploadResult(envelopeId, upload.isSuccess)
                    ledgerVersion.update { it + 1 }
                    upload.getOrThrow()
                }
                status.value = if (result.isSuccess) {
                    "Shared at $timeLabel ($reasonNote). Next update in about 5 minutes."
                } else {
                    "Could not reach the relay: ${result.exceptionOrNull()?.message}"
                }
            }
        }
    }

    /**
     * Checks the relay once: has the parent ended the pairing, and is there a signed request waiting?
     * A camera request is only ever turned into a question for the child; anything unsigned, forged, stale,
     * misaddressed or repeated is dropped silently.
     */
    suspend fun pollOnce(context: Context): PollResult {
        val app = context.applicationContext
        if (!agentRelayReady()) return PollResult.NOTHING
        val pairing = PairingStore(app)
        val familyId = pairing.familyId ?: return PollResult.NOTHING
        val relayUrl = agentRelayUrl(app)
        val session = agentRelaySession(app)

        val notice = withContext(Dispatchers.IO) {
            FirebaseRealtimeRelayClient.fetchUnpairNotice(relayUrl, session, familyId)
        }.getOrNull()
        if (notice != null && notice.fromDeviceId == pairing.peerDeviceId) return PollResult.PEER_UNPAIRED

        val signed = withContext(Dispatchers.IO) {
            FirebaseRealtimeRelayClient.fetchSignedCommand(relayUrl, session, familyId)
        }.getOrNull() ?: return PollResult.NOTHING

        // Whatever the outcome, consume it so a bad command is not re-processed on every poll.
        withContext(Dispatchers.IO) { FirebaseRealtimeRelayClient.clearPendingCommand(relayUrl, session, familyId) }
        val command = runCatching {
            val parentKey = pairing.peerSigningPublicKey ?: throw SecurityException("No paired parent key")
            ParentCommandSigner.verify(
                signed = signed,
                parentSigningPublicKey = DeviceKeyManager.parseEcPublicKey(parentKey),
                expectedFamilyId = familyId,
                expectedChildDeviceId = pairing.ownDeviceId
            )
        }.getOrNull() ?: return PollResult.NOTHING
        if (command.commandId.isEmpty() || command.commandId == pairing.lastHandledCommandId) return PollResult.NOTHING
        pairing.lastHandledCommandId = command.commandId

        when (command.action) {
            "CAPTURE_FRONT" -> captureForParent(app, CameraLensFacing.FRONT)
            "CAPTURE_BACK" -> captureForParent(app, CameraLensFacing.BACK)
            "SET_GEOFENCE" -> Unit // location is no longer supported
            else -> syncOnce(app, "Parent asked for an update")
        }
        return PollResult.NOTHING
    }

    /**
     * The parent asked for a photo. The child has already switched the camera module on, so the photo is taken
     * right away and shared — no per-photo tap. Either way the child sees a notification and a transparency-log
     * entry. If Android will not let the app reach the camera in the background just now, the photo is left pending
     * and taken automatically the next time the app is open ([fulfillPendingCapture]). Nothing is taken while the
     * camera module is switched off.
     */
    private suspend fun captureForParent(context: Context, lens: CameraLensFacing) {
        val side = if (lens == CameraLensFacing.FRONT) "front" else "back"
        if (!allowed(context, consent(context), CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN)) {
            pendingCamera.value = null
            logEvent(context, "Parent asked for a $side camera photo; not taken because your camera sharing is switched off")
            postCameraNotification(context, "Parent asked for a $side photo", "Not taken — your camera sharing is switched off.")
            return
        }
        val before = cameraSnapshots.value.firstOrNull()?.captureId
        syncOnce(context, "Parent requested a $side photo", lens)
        val after = cameraSnapshots.value.firstOrNull()?.captureId
        if (after != null && after != before) {
            pendingCamera.value = null
            logEvent(context, "Parent requested a $side camera photo; it was taken and shared")
            postCameraNotification(context, "A $side photo was shared with your parent", "Your parent requested it. Tap to see your log.")
        } else {
            // Background camera access was refused; finish it when the app is next open.
            pendingCamera.value = lens
            logEvent(context, "Parent requested a $side camera photo; it will be taken when you next open the app")
            postCameraNotification(context, "Your parent asked for a $side photo", "Tap to open ParentGuard and it will be taken.")
        }
    }

    /** Takes a photo the parent asked for that could not be taken in the background. Called when the app is open. */
    suspend fun fulfillPendingCapture(context: Context) {
        val lens = pendingCamera.value ?: return
        val side = if (lens == CameraLensFacing.FRONT) "front" else "back"
        if (!allowed(context, consent(context), CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN)) {
            pendingCamera.value = null
            return
        }
        val before = cameraSnapshots.value.firstOrNull()?.captureId
        syncOnce(context, "Parent requested a $side photo", lens)
        val after = cameraSnapshots.value.firstOrNull()?.captureId
        if (after != null && after != before) {
            pendingCamera.value = null
            logEvent(context, "Parent requested a $side camera photo; it was taken and shared")
            postCameraNotification(context, "A $side photo was shared with your parent", "Your parent requested it. Tap to see your log.")
        }
    }

    /** A plain, visible notification so the child always knows a photo was requested or taken. Just opens the app. */
    private fun postCameraNotification(context: Context, title: String, text: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(REQUEST_CHANNEL, "Requests from your parent", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, AgentMainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(
            REQUEST_NOTIFICATION_ID,
            NotificationCompat.Builder(context, REQUEST_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }
}

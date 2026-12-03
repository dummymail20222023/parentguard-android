package com.parentguard.agent.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
import com.parentguard.core.protocol.ConsentGrantState
import com.parentguard.core.protocol.EnvelopeType
import com.parentguard.core.protocol.GeofenceConfig
import com.parentguard.core.protocol.TelemetryPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

class AgentMainActivity : ComponentActivity() {
    private val consentStateMachine by lazy { ConsentStateMachine(SharedPrefsConsentStore(applicationContext)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                AgentRoot(consentStateMachine)
            }
        }
    }
}

@Composable
fun AgentTransparencyDashboardScreen(
    stateMachine: ConsentStateMachine,
    onUnpairClicked: () -> Unit,
    onPeerUnpaired: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val firebaseDbUrl = remember { if (agentRelayReady()) agentRelayUrl(context) else "" }
    val pairingStore = remember { PairingStore(context) }
    val familyId = remember { pairingStore.familyId.orEmpty() }
    val authSecret = remember { agentRelaySession(context) }

    val moduleStates by stateMachine.moduleStates.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    var syncStatusText by remember { mutableStateOf("5-Min Auto-Sync Active • Ready.") }

    val recentCameraSnapshots = remember { mutableStateListOf<CameraCheckInSnapshot>() }
    var pendingCameraRequest by remember { mutableStateOf<CameraLensFacing?>(null) }
    var latestCollectedPayload by remember { mutableStateOf<TelemetryPayload?>(null) }
    var lastAutoSyncEpochMs by remember { mutableLongStateOf(0L) }

    val ledger = remember { TransparencyAuditLedger(SealedFileLedgerStorage(context)) }
    var ledgerVersion by remember { mutableIntStateOf(0) }

    // Collection needs both the child's in-app choice and Android's own permission.
    fun allowed(module: CapabilityModule) =
        stateMachine.isCollectionAllowed(module, hasOsAccess(context, module))

    fun logEvent(headline: String) {
        ledger.recordEvent(System.currentTimeMillis(), headline)
        ledgerVersion++
    }

    // A parent's camera request is only ever shown to the child to approve; if the camera is switched off it is declined.
    fun requestCamera(lens: CameraLensFacing) {
        val side = if (lens == CameraLensFacing.FRONT) "front" else "back"
        if (allowed(CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN)) {
            logEvent("Parent asked for a $side camera photo; waiting for your answer")
            pendingCameraRequest = lens
        } else {
            logEvent("Parent asked for a $side camera photo; declined automatically because the camera is switched off")
        }
    }

    suspend fun collectAndUploadToFirebase(
        requestedCameraLens: CameraLensFacing? = null,
        reasonNote: String = "5-Min Auto-Sync"
    ) {
        withContext(Dispatchers.IO) {
            val nowMs = System.currentTimeMillis()
            val startOfDayMs = nowMs - (24L * 60L * 60L * 1000L)

            if (CapabilityModule.entries.none { allowed(it) }) {
                syncStatusText = "Nothing is switched on, so nothing is collected or shared."
                return@withContext
            }

            if (requestedCameraLens != null && allowed(CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN)) {
                val snap = PreAuthorizedCameraService.captureOffscreenJpeg(context, requestedCameraLens)
                if (snap != null) {
                    recentCameraSnapshots.add(0, snap)
                    while (recentCameraSnapshots.size > 6) {
                        recentCameraSnapshots.removeAt(recentCameraSnapshots.lastIndex)
                    }
                }
            }

            val deviceStatus = if (!allowed(CapabilityModule.DEVICE_STATUS_BATTERY)) null else runCatching {
                DeviceStatusCollector(context).collectSnapshot(true)
            }.getOrNull()

            val usageSummary = if (!allowed(CapabilityModule.APP_USAGE_SUMMARIES)) null else runCatching {
                AppUsageCollector(context).collectDailySummary(startOfDayMs, nowMs)
            }.getOrNull()

            val telecomCollector = OptInTelecomCollector(context)
            val telecomSummary = if (!allowed(CapabilityModule.TELECOM_SMS_CALL_METADATA)) null else runCatching {
                telecomCollector.collectFullDailyTelecom(startOfDayMs, nowMs)
            }.getOrNull()

            val storageSummary = if (!allowed(CapabilityModule.STORAGE_MEDIA_ACCESS)) null else runCatching {
                telecomCollector.collectLastFiveCameraPictures(5)
            }.getOrNull()

            val notificationsAllowed = allowed(CapabilityModule.NOTIFICATION_METADATA)
            val cameraAllowed = allowed(CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN)
            if (!cameraAllowed) recentCameraSnapshots.clear()

            // Edge privacy: raw phone numbers never leave the device, only family-salted pseudonyms.
            // Without the salt we send no telecom data rather than risk leaking raw numbers.
            val familySalt = pairingStore.familySalt
            val scrubbedTelecom = if (familySalt == null) null else telecomSummary?.let { summary ->
                summary.copy(events = summary.events.map {
                    it.copy(phoneNumber = ParentGuardCryptoEngine.pseudonymizePhoneNumber(familySalt, it.phoneNumber))
                })
            }

            val payload = TelemetryPayload(
                generatedAtUtcMs = nowMs,
                envelopeType = EnvelopeType.PERIODIC_TELEMETRY_SUMMARY,
                moduleStates = stateMachine.moduleStates.value,
                deviceStatus = deviceStatus,
                appUsageSummary = usageSummary,
                notificationSummaries = if (notificationsAllowed) OptInNotificationListenerService.drainHourlySummaries() else emptyList(),
                whatsAppActivityLog = if (notificationsAllowed) OptInNotificationListenerService.getRecentActivityLog() else emptyList(),
                telecomSummary = scrubbedTelecom,
                storageSummary = storageSummary,
                cameraCheckInSnapshots = recentCameraSnapshots.toList(),
                revocationReasonNote = reasonNote
            )

            latestCollectedPayload = payload
            lastAutoSyncEpochMs = nowMs

            val timeLabel = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(nowMs))
            if (FirebaseRealtimeRelayClient.isConfigured(firebaseDbUrl)) {
                // End-to-end encrypt to the paired parent and sign with this device's Keystore key.
                val res = runCatching {
                    val peerEncKey = pairingStore.peerEncryptionPublicKey
                        ?: throw IllegalStateException("No paired parent key")
                    val peerDeviceId = pairingStore.peerDeviceId
                        ?: throw IllegalStateException("No paired parent device")
                    val envelope = ParentGuardCryptoEngine.sealAndSignEnvelope(
                        payload = payload,
                        aad = EnvelopePolicy.newHeader(
                            childDeviceId = pairingStore.ownDeviceId,
                            parentDeviceId = peerDeviceId,
                            sequence = pairingStore.nextOutgoingSequence()
                        ),
                        parentPublicEncryptionKey = DeviceKeyManager.parseEcPublicKey(peerEncKey),
                        childPrivateSigningKey = DeviceKeyManager(context).signingPrivateKey()
                    )
                    // Transparency first: the child's log gets exactly what is being sent before it leaves the phone.
                    val envelopeId = envelope.aad.envelopeId
                    ledger.recordUpload(envelopeId, nowMs, TransparencyAuditLedger.describe(payload), payload)
                    ledgerVersion++
                    val upload = FirebaseRealtimeRelayClient.uploadEnvelope(firebaseDbUrl, authSecret, familyId, envelope)
                    ledger.markUploadResult(envelopeId, upload.isSuccess)
                    ledgerVersion++
                    upload.getOrThrow()
                }
                syncStatusText = if (res.isSuccess) {
                    "Synced ($timeLabel) • $reasonNote (Next auto-sync in 5m)"
                } else {
                    "Firebase Error: ${res.exceptionOrNull()?.message}"
                }
            } else {
                syncStatusText = "Collected locally ($timeLabel)."
            }
        }
    }

    // Automatic 5-Minute Background Sync + 4-Second Remote Command Listener
    LaunchedEffect(firebaseDbUrl, familyId) {
        ledger.purgeExpiredRecords(System.currentTimeMillis())
        collectAndUploadToFirebase(null, "Initial Launch Auto-Sync")
        while (isActive) {
            val now = System.currentTimeMillis()
            // 1. Trigger automatic 5-minute sync cycle (300,000 ms)
            if (now - lastAutoSyncEpochMs >= 5L * 60L * 1000L) {
                collectAndUploadToFirebase(null, "Scheduled 5-Minute Auto-Sync")
            }

            // 2. Poll Firebase for instant Admin commands (Front/Back Camera, Sync, Geofence)
            if (FirebaseRealtimeRelayClient.isConfigured(firebaseDbUrl) && familyId.isNotBlank()) {
                // If the parent ended the pairing, clear local state and return to the pairing screen.
                val notice = withContext(Dispatchers.IO) {
                    FirebaseRealtimeRelayClient.fetchUnpairNotice(firebaseDbUrl, authSecret, familyId)
                }.getOrNull()
                if (notice != null && notice.fromDeviceId == pairingStore.peerDeviceId) {
                    onPeerUnpaired()
                    return@LaunchedEffect
                }
                val signedCmd = withContext(Dispatchers.IO) {
                    FirebaseRealtimeRelayClient.fetchSignedCommand(firebaseDbUrl, authSecret, familyId)
                }.getOrNull()
                if (signedCmd != null) {
                    // Whatever the outcome, consume it so a bad command is not re-processed every 4 seconds.
                    withContext(Dispatchers.IO) {
                        FirebaseRealtimeRelayClient.clearPendingCommand(firebaseDbUrl, authSecret, familyId)
                    }
                    val cmd = runCatching {
                        val parentKey = pairingStore.peerSigningPublicKey
                            ?: throw SecurityException("No paired parent key")
                        ParentCommandSigner.verify(
                            signed = signedCmd,
                            parentSigningPublicKey = DeviceKeyManager.parseEcPublicKey(parentKey),
                            expectedFamilyId = familyId,
                            expectedChildDeviceId = pairingStore.ownDeviceId
                        )
                    }.getOrNull() // unsigned, forged, stale or misaddressed commands are silently dropped
                    if (cmd != null && cmd.commandId.isNotEmpty() && cmd.commandId != pairingStore.lastHandledCommandId) {
                        pairingStore.lastHandledCommandId = cmd.commandId
                        when (cmd.action) {
                            // Camera requests never run silently: the child must approve each one.
                            "CAPTURE_FRONT" -> requestCamera(CameraLensFacing.FRONT)
                            "CAPTURE_BACK" -> requestCamera(CameraLensFacing.BACK)
                            // Location/geofence is no longer supported; ignore legacy commands.
                            "SET_GEOFENCE" -> Unit
                            else -> collectAndUploadToFirebase(null, "Parent requested sync")
                        }
                    }
                }
            }
            delay(4000L)
        }
    }

    val runtimePermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { resultMap ->
        // Android's answer only says what the app is able to do. What is shared is still decided by the switches.
        val grantedCount = resultMap.values.count { it }
        syncStatusText = "Android allowed $grantedCount/${resultMap.size} permissions."
        scope.launch {
            collectAndUploadToFirebase(null, "Permission change")
        }
    }

    /** The child switches a module on: record the choice, then ask Android for whatever access it needs. */
    fun switchModuleOn(module: CapabilityModule) {
        stateMachine.onChildGrantedModule(module, true)
        logEvent("You switched on: ${module.displayName}")
        if (!hasOsAccess(context, module)) {
            when (module) {
                CapabilityModule.NOTIFICATION_METADATA ->
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                CapabilityModule.APP_USAGE_SUMMARIES ->
                    context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                else -> runtimePermissionsFor(module).takeIf { it.isNotEmpty() }?.let { runtimePermissionsLauncher.launch(it) }
            }
        }
    }

    fun switchModuleOff(module: CapabilityModule) {
        stateMachine.onChildPausedModuleInApp(module)
        logEvent("You switched off: ${module.displayName}")
        if (module == CapabilityModule.NOTIFICATION_METADATA) OptInNotificationListenerService.clearCollected()
    }

    pendingCameraRequest?.let { lens ->
        AlertDialog(
            onDismissRequest = {
                pendingCameraRequest = null
                logEvent("You declined a ${lens.name.lowercase()} camera photo request")
            },
            title = { Text("Camera request from your parent") },
            text = {
                Text(
                    "Your parent is asking for one photo from the " +
                        "${if (lens == CameraLensFacing.FRONT) "front" else "back"} camera. " +
                        "Allow it? This will be recorded in your transparency log."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingCameraRequest = null
                    logEvent("You allowed one ${lens.name.lowercase()} camera photo")
                    scope.launch {
                        collectAndUploadToFirebase(lens, "Child approved ${lens.name.lowercase()} camera photo")
                    }
                }) { Text("Allow once") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingCameraRequest = null
                    logEvent("You declined a ${lens.name.lowercase()} camera photo request")
                }) { Text("Decline") }
            }
        )
    }

    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text(
                    text = "ParentGuard • Agent (5m Auto-Sync)",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = syncStatusText,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // Nothing is shared until the child switches a module on (see "Modules" tab).
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("You are in control", fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Nothing is collected or shared until you switch a module on in the Modules tab. " +
                                "Switch any of them off again at any time. The Transparency log tab lists every upload.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // Quick Action Buttons
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                syncStatusText = "Capturing FRONT camera..."
                                collectAndUploadToFirebase(CameraLensFacing.FRONT, "Captured Front Camera")
                            }
                        },
                        enabled = moduleStates[CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN] == ConsentGrantState.ACTIVE_GRANTED,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Snap Front")
                    }
                    Button(
                        onClick = {
                            scope.launch {
                                syncStatusText = "Capturing BACK camera..."
                                collectAndUploadToFirebase(CameraLensFacing.BACK, "Captured Back Camera")
                            }
                        },
                        enabled = moduleStates[CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN] == ConsentGrantState.ACTIVE_GRANTED,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Snap Back")
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                syncStatusText = "Syncing all data to Firebase..."
                                collectAndUploadToFirebase(null, "Manual Full Sync")
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Sync Now")
                    }
                }
            }

            item {
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("Live Data & Media") }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("Modules") }
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = { Text("Transparency log") }
                    )
                }
            }

            if (selectedTab == 0) {
                val p = latestCollectedPayload

                // Captured Front / Back Camera Snapshots
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Captured Front / Back Camera Photos (${recentCameraSnapshots.size})",
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            if (recentCameraSnapshots.isEmpty()) {
                                Text(
                                    text = "Tap 'Snap Front' or 'Snap Back' above (or trigger remotely from Admin app).",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            } else {
                                recentCameraSnapshots.forEach { snap ->
                                    val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(snap.capturedAtUtcMs))
                                    val bmp = remember(snap.captureId) {
                                        runCatching {
                                            val bytes = Base64.getDecoder().decode(snap.jpegBase64)
                                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                        }.getOrNull()
                                    }
                                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                        Text(
                                            text = "${snap.lensFacing.name} Camera • $timeStr (${snap.resolution})",
                                            fontWeight = FontWeight.SemiBold,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        if (bmp != null) {
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Image(
                                                bitmap = bmp,
                                                contentDescription = snap.lensFacing.name,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(180.dp),
                                                contentScale = ContentScale.Fit
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Last 5 Camera Pictures from Storage
                item {
                    val photos = p?.storageSummary?.lastFiveCameraPictures.orEmpty()
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Last 5 Camera Pictures from Storage (${photos.size})",
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            photos.forEachIndexed { idx, photo ->
                                val bmp = remember(photo.fileName, photo.dateTakenUtcMs) {
                                    runCatching {
                                        val b64 = photo.thumbnailJpegBase64 ?: return@runCatching null
                                        val bytes = Base64.getDecoder().decode(b64)
                                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                    }.getOrNull()
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp,
                                            contentDescription = photo.fileName,
                                            modifier = Modifier.size(88.dp),
                                            contentScale = ContentScale.Crop
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = "#${idx + 1} ${photo.fileName}",
                                            fontWeight = FontWeight.SemiBold,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Text(
                                            text = "${photo.relativePath} • ${photo.sizeBytes / 1024} KB",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Social Media & Notifications
                item {
                    val waLogs = p?.whatsAppActivityLog.orEmpty()
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Social Media & Notifications (${waLogs.size})",
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            waLogs.take(20).forEach { w ->
                                val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(w.timestampUtcMs))
                                Text(
                                    text = "• [$t] ${w.appName}: ${w.eventType.name.lowercase().replace('_', ' ')}",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(vertical = 2.dp)
                                )
                            }
                        }
                    }
                }

                // SMS & Call History
                item {
                    val events = p?.telecomSummary?.events.orEmpty()
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Call & SMS details: who and when (${events.size})",
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            events.take(25).forEach { e ->
                                val t = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(e.timestampUtcMs))
                                val namePart = e.contactName?.let { " ($it)" } ?: ""
                                val detailPart = " • ${e.durationSeconds}s"
                                Text(
                                    text = "• [$t] ${e.eventType.name}: ${e.phoneNumber}$namePart$detailPart",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
            } else if (selectedTab == 2) {
                val ledgerStamp = ledgerVersion // re-read the ledger whenever it changes
                val history = ledger.getChildTransparencyAuditHistory()
                item {
                    Text(
                        text = "Everything your parent receives is listed here for 7 days, newest first. " +
                            "Tap an upload to see exactly what was sent.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (history.isEmpty()) {
                    item { Text("Nothing has been shared yet.") }
                }
                items(history, key = { it.envelopeId }) { record ->
                    var expanded by remember { mutableStateOf(false) }
                    val whenText = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(record.sentAtUtcMs))
                    val status = when (record.delivered) {
                        true -> "delivered"
                        false -> "not delivered"
                        null -> if (record.envelopeId.startsWith("event-")) "" else "sending"
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = record.cleartextPayloadJson.isNotEmpty()) { expanded = !expanded }
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("[$whenText] ${record.summaryHeadline}", fontWeight = FontWeight.SemiBold)
                            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
                            if (expanded) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = record.cleartextPayloadJson.take(4000) +
                                        if (record.cleartextPayloadJson.length > 4000) "\n… (photos and long lists shortened here)" else "",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            } else {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Firebase Realtime Database Relay",
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Paired family: ${familyId.take(8)}…",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = onUnpairClicked,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Unpair from parent") }
                        }
                    }
                }

                items(CapabilityModule.entries) { module ->
                    val state = moduleStates[module] ?: ConsentGrantState.NOT_CONFIGURED
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = module.displayName, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = "Status: ${state.name}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Switch(
                                checked = state == ConsentGrantState.ACTIVE_GRANTED,
                                onCheckedChange = { enabled ->
                                    if (enabled) switchModuleOn(module) else switchModuleOff(module)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

package com.parentguard.agent.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.core.content.ContextCompat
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
            ParentGuardAgentTheme {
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

    val pairingStore = remember { PairingStore(context) }
    val familyId = remember { pairingStore.familyId.orEmpty() }

    val moduleStates by stateMachine.moduleStates.collectAsState()
    var selectedTab by remember { mutableIntStateOf(1) }

    // The engine does the work (also while the screen is off, via the sync service); this screen only shows it.
    val syncStatusText by AgentSyncEngine.status.collectAsState()
    val recentCameraSnapshots by AgentSyncEngine.cameraSnapshots.collectAsState()
    val pendingCameraRequest by AgentSyncEngine.pendingCamera.collectAsState()
    val latestCollectedPayload by AgentSyncEngine.latestPayload.collectAsState()
    val ledgerVersion by AgentSyncEngine.ledgerVersion.collectAsState()
    val ledger = remember { AgentSyncEngine.ledger(context) }

    fun logEvent(headline: String) = AgentSyncEngine.logEvent(context, headline)

    suspend fun collectAndUploadToFirebase(
        requestedCameraLens: CameraLensFacing? = null,
        reasonNote: String = "Update"
    ) = AgentSyncEngine.syncOnce(context, reasonNote, requestedCameraLens)

    // Keep the background service running while it should be, and notice if the parent ended the pairing
    // while nothing was switched on (the service is not running then, so the screen checks instead).
    LaunchedEffect(Unit) {
        ledger.purgeExpiredRecords(System.currentTimeMillis())
        while (isActive) {
            AgentSyncService.ensureRunning(context)
            if (!AgentSyncService.running && AgentSyncEngine.pollOnce(context) == PollResult.PEER_UNPAIRED) {
                onPeerUnpaired()
                return@LaunchedEffect
            }
            delay(5000L)
        }
    }

    val runtimePermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { resultMap ->
        // Android's answer only says what the app is able to do. What is shared is still decided by the switches.
        val grantedCount = resultMap.values.count { it }
        AgentSyncEngine.status.value = "Android allowed $grantedCount/${resultMap.size} permissions."
        AgentSyncService.ensureRunning(context)
        scope.launch {
            collectAndUploadToFirebase(null, "Permission change")
        }
    }

    /** The child switches a module on: record the choice, then ask Android for whatever access it needs. */
    fun switchModuleOn(module: CapabilityModule) {
        stateMachine.onChildGrantedModule(module, true)
        logEvent("You switched on: ${module.displayName}")
        // The always-visible "what is being shared" notification needs this on Android 13+.
        val notificationPermission =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        if (!hasOsAccess(context, module)) {
            when (module) {
                CapabilityModule.NOTIFICATION_METADATA ->
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                CapabilityModule.APP_USAGE_SUMMARIES ->
                    context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                else -> (runtimePermissionsFor(module) + notificationPermission).takeIf { it.isNotEmpty() }
                    ?.let { runtimePermissionsLauncher.launch(it) }
            }
        } else if (notificationPermission.isNotEmpty()) {
            runtimePermissionsLauncher.launch(notificationPermission)
        }
        AgentSyncService.ensureRunning(context)
    }

    fun switchModuleOff(module: CapabilityModule) {
        stateMachine.onChildPausedModuleInApp(module)
        logEvent("You switched off: ${module.displayName}")
        if (module == CapabilityModule.NOTIFICATION_METADATA) OptInNotificationListenerService.clearCollected()
    }

    pendingCameraRequest?.let { lens ->
        AlertDialog(
            onDismissRequest = { AgentSyncEngine.answerCameraRequest(context, allow = false) },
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
                    val approved = AgentSyncEngine.answerCameraRequest(context, allow = true)
                    if (approved != null) {
                        scope.launch {
                            collectAndUploadToFirebase(approved, "You approved a ${approved.name.lowercase()} camera photo")
                        }
                    }
                }) { Text("Allow once") }
            },
            dismissButton = {
                TextButton(onClick = { AgentSyncEngine.answerCameraRequest(context, allow = false) }) { Text("Decline") }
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
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(28.dp))
                        .padding(20.dp)
                ) {
                    Text(
                        text = "You're in control",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Nothing is shared unless you switch it on, and you can switch it off any time.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = syncStatusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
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
                                AgentSyncEngine.status.value = "Taking a front photo…"
                                collectAndUploadToFirebase(CameraLensFacing.FRONT, "Captured Front Camera")
                            }
                        },
                        enabled = moduleStates[CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN] == ConsentGrantState.ACTIVE_GRANTED,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Front photo")
                    }
                    Button(
                        onClick = {
                            scope.launch {
                                AgentSyncEngine.status.value = "Taking a back photo…"
                                collectAndUploadToFirebase(CameraLensFacing.BACK, "Captured Back Camera")
                            }
                        },
                        enabled = moduleStates[CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN] == ConsentGrantState.ACTIVE_GRANTED,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Back photo")
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                AgentSyncEngine.status.value = "Sharing an update…"
                                collectAndUploadToFirebase(null, "Manual Full Sync")
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Share update")
                    }
                }
            }

            item {
                // Sharing controls come first; what the parent sees is last.
                val order = listOf(1 to "Sharing", 2 to "Your log", 0 to "Preview")
                TabRow(
                    selectedTabIndex = order.indexOfFirst { it.first == selectedTab }.coerceAtLeast(0),
                    containerColor = androidx.compose.ui.graphics.Color.Transparent
                ) {
                    order.forEach { (index, title) ->
                        Tab(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            text = { Text(title) }
                        )
                    }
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
                                text = "Connection",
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
                                    text = when (state) {
                                        ConsentGrantState.ACTIVE_GRANTED -> if (hasOsAccess(context, module)) "On" else "On, but Android access is still needed"
                                        ConsentGrantState.PAUSED_BY_CHILD -> "Off"
                                        ConsentGrantState.DENIED_OR_REVOKED_IN_OS_SETTINGS -> "Blocked in Android settings"
                                        ConsentGrantState.DISABLED_BY_PARENT -> "Turned off by your parent"
                                        ConsentGrantState.NOT_CONFIGURED -> "Not switched on yet"
                                    },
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

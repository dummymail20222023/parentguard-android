package com.parentguard.monitor.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.parentguard.core.crypto.DeviceKeyManager
import com.parentguard.core.crypto.EnvelopePolicy
import com.parentguard.core.crypto.PairingStore
import com.parentguard.core.crypto.ParentCommandSigner
import com.parentguard.core.network.FirebaseRealtimeRelayClient
import com.parentguard.core.protocol.FullTelecomRecord
import com.parentguard.core.protocol.RemoteParentCommand
import com.parentguard.core.protocol.TelecomEventType
import com.parentguard.core.protocol.TelemetryPayload
import com.parentguard.core.protocol.WhatsAppActivityRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MonitorMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ParentGuardMonitorTheme {
                MonitorRoot()
            }
        }
    }
}

/**
 * Saves individual photos, or a full report ZIP, into this phone's own Downloads/ParentGuard folder
 * using MediaStore (Android 10+ scoped-storage safe). Nothing here reaches outside this phone.
 */
object AdminMediaDownloadHelper {

    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

    fun saveFileToDownloads(
        context: Context,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ParentGuard")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Failed to create MediaStore entry")
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                }
                "Downloads/ParentGuard/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ParentGuard")
                dir.mkdirs()
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { it.write(bytes) }
                outFile.absolutePath
            }
        }.getOrElse { e ->
            val fallbackDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ParentGuard")
            fallbackDir.mkdirs()
            val outFile = File(fallbackDir, fileName)
            FileOutputStream(outFile).use { it.write(bytes) }
            outFile.absolutePath + " (${e.message})"
        }
    }

    fun savePhotoBase64ToDownloads(context: Context, fileName: String, base64Jpeg: String): String {
        val cleanName = if (fileName.endsWith(".jpg", true)) fileName else "$fileName.jpg"
        val bytes = Base64.getDecoder().decode(base64Jpeg)
        return saveFileToDownloads(context, cleanName, "image/jpeg", bytes)
    }

    fun exportFullDayActivityZip(context: Context, payload: TelemetryPayload): String {
        val dateStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val zipFileName = "ParentGuard_Activity_$dateStamp.zip"
        val baos = ByteArrayOutputStream()

        ZipOutputStream(baos).use { zos ->
            val reportText = buildHumanReadableReport(payload)
            zos.putNextEntry(ZipEntry("Activity_Report.txt"))
            zos.write(reportText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            val rawJson = prettyJson.encodeToString(payload)
            zos.putNextEntry(ZipEntry("telemetry_raw.json"))
            zos.write(rawJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            payload.cameraCheckInSnapshots.forEachIndexed { idx, snap ->
                runCatching {
                    val bytes = Base64.getDecoder().decode(snap.jpegBase64)
                    val entryName = "camera_photos/${idx + 1}_${snap.lensFacing.name}_${snap.captureId}.jpg"
                    zos.putNextEntry(ZipEntry(entryName))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }

            payload.storageSummary?.lastFiveCameraPictures?.forEachIndexed { idx, photo ->
                val b64 = photo.thumbnailJpegBase64
                if (!b64.isNullOrEmpty()) {
                    runCatching {
                        val bytes = Base64.getDecoder().decode(b64)
                        val entryName = "gallery_photos/${idx + 1}_${photo.fileName}"
                        zos.putNextEntry(ZipEntry(entryName))
                        zos.write(bytes)
                        zos.closeEntry()
                    }
                }
            }
        }

        return saveFileToDownloads(context, zipFileName, "application/zip", baos.toByteArray())
    }

    private fun buildHumanReadableReport(p: TelemetryPayload): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        appendLine("================================================================")
        appendLine(" PARENTGUARD — ACTIVITY REPORT")
        appendLine(" Generated: ${fmt.format(Date(p.generatedAtUtcMs))}")
        appendLine("================================================================")
        appendLine()

        p.deviceStatus?.let { ds ->
            appendLine("[DEVICE STATUS]")
            appendLine("  Battery: ${ds.batteryPercentage}% (Charging: ${ds.isCharging}, Plug: ${ds.chargePlugType})")
            appendLine("  Network: ${ds.networkTransport}")
            appendLine()
        }

        appendLine("[APP USAGE]")
        p.appUsageSummary?.aggregatedApps?.forEach { app ->
            appendLine("  - ${app.appLabel} (${app.categoryName}): ${app.totalForegroundSeconds / 60} mins")
        }
        appendLine()

        appendLine("[NOTIFICATIONS — app, sender and event type, never message text (${p.whatsAppActivityLog.size})]")
        p.whatsAppActivityLog.forEach { w ->
            val who = w.senderOrContactTitle.takeIf { it.isNotBlank() && it != w.appName }?.let { " ($it)" } ?: ""
            appendLine("  - [${fmt.format(Date(w.timestampUtcMs))}] ${w.appName}$who: ${w.eventType.name.lowercase().replace('_', ' ')}")
        }
        appendLine()

        val events = p.telecomSummary?.events.orEmpty()
        appendLine("[CALLS & SMS — who and when only, never message text (${events.size} records)]")
        events.forEach { e ->
            val name = e.contactName?.let { " ($it)" } ?: ""
            if (e.eventType == TelecomEventType.SMS_INCOMING || e.eventType == TelecomEventType.SMS_OUTGOING) {
                appendLine("  - [${fmt.format(Date(e.timestampUtcMs))}] ${e.eventType}: ${e.phoneNumber}$name")
            } else {
                appendLine("  - [${fmt.format(Date(e.timestampUtcMs))}] ${e.eventType}: ${e.phoneNumber}$name (Duration: ${e.durationSeconds}s)")
            }
        }
    }
}

@Composable
fun ParentMonitorDashboardScreen(
    pairingStore: PairingStore,
    onUnpairClicked: () -> Unit,
    onPeerUnpaired: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val firebaseDbUrl = remember { if (monitorRelayReady()) monitorRelayUrl(context) else "" }
    val familyId = remember { pairingStore.familyId.orEmpty() }
    val authSecret = remember { monitorRelaySession(context) }

    var selectedTab by remember { mutableIntStateOf(0) }
    var statusBanner by remember { mutableStateOf("Connecting…") }
    var downloadStatusNote by remember { mutableStateOf("") }
    var latestPayload by remember { mutableStateOf<TelemetryPayload?>(MonitorVault.load(context)) }

    suspend fun refreshFromFirebase() {
        if (!FirebaseRealtimeRelayClient.isConfigured(firebaseDbUrl)) {
            statusBanner = RELAY_NOT_CONFIGURED
            return
        }
        val res = withContext(Dispatchers.IO) {
            FirebaseRealtimeRelayClient.fetchEnvelope(firebaseDbUrl, authSecret, familyId)
        }
        if (res.isFailure) {
            statusBanner = "Could not reach the relay: ${res.exceptionOrNull()?.message}"
            return
        }
        val fetched = res.getOrNull()
        if (fetched == null) {
            if (latestPayload == null) statusBanner = "Connected. Waiting for your child's next update…"
            return
        }

        val opened = withContext(Dispatchers.IO) {
            runCatching {
                val childSigning = pairingStore.peerSigningPublicKey ?: throw SecurityException("No paired child key")
                EnvelopePolicy.openFromPairedChild(
                    envelope = fetched.envelope,
                    pairedChildDeviceId = pairingStore.peerDeviceId ?: throw SecurityException("No paired child"),
                    ownParentDeviceId = pairingStore.ownDeviceId,
                    childSigningPublicKey = DeviceKeyManager.parseEcPublicKey(childSigning),
                    parentEncryptionPrivateKey = DeviceKeyManager(context).encryptionPrivateKey(),
                    lastAcceptedSequence = pairingStore.lastAcceptedSequence
                )
            }
        }
        val payload = opened.getOrNull()
        if (payload != null) {
            pairingStore.recordAcceptedSequence(fetched.envelope.aad.monotonicSequenceNumber)
            MonitorVault.save(context, payload)
            latestPayload = payload
            withContext(Dispatchers.IO) {
                FirebaseRealtimeRelayClient.clearEnvelope(firebaseDbUrl, authSecret, familyId, fetched.etag)
            }
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(payload.generatedAtUtcMs))
            statusBanner = "Updated $timeStr · private, end-to-end encrypted"
        } else {
            withContext(Dispatchers.IO) {
                FirebaseRealtimeRelayClient.clearEnvelope(firebaseDbUrl, authSecret, familyId, fetched.etag)
            }
            statusBanner = "Ignored an update that could not be verified"
        }
    }

    fun sendParentCommand(action: String) {
        scope.launch {
            statusBanner = "Sending your request…"
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val cmd = RemoteParentCommand(
                        commandId = "cmd_" + UUID.randomUUID().toString().take(8),
                        action = action,
                        requestedAtUtcMs = System.currentTimeMillis(),
                        familyId = familyId,
                        childDeviceId = pairingStore.peerDeviceId.orEmpty()
                    )
                    val signed = ParentCommandSigner.sign(cmd, DeviceKeyManager(context).signingPrivateKey())
                    FirebaseRealtimeRelayClient.sendSignedCommand(firebaseDbUrl, authSecret, familyId, signed).getOrThrow()
                }
            }
            statusBanner = if (res.isSuccess) {
                "Request sent. Your child will see a notification, and it appears in their log."
            } else {
                "Could not send: ${res.exceptionOrNull()?.message}"
            }
        }
    }

    LaunchedEffect(firebaseDbUrl, familyId) {
        while (isActive) {
            if (FirebaseRealtimeRelayClient.isConfigured(firebaseDbUrl) && familyId.isNotBlank()) {
                val notice = withContext(Dispatchers.IO) {
                    FirebaseRealtimeRelayClient.fetchUnpairNotice(firebaseDbUrl, authSecret, familyId)
                }.getOrNull()
                if (notice != null && notice.fromDeviceId == pairingStore.peerDeviceId) {
                    onPeerUnpaired()
                    return@LaunchedEffect
                }
                refreshFromFirebase()
            }
            delay(3500L)
        }
    }

    val p = latestPayload
    val snaps = p?.cameraCheckInSnapshots.orEmpty()
    val galleryPhotos = p?.storageSummary?.lastFiveCameraPictures.orEmpty()
    val appUsage = p?.appUsageSummary?.aggregatedApps.orEmpty()
    val notifications = p?.whatsAppActivityLog.orEmpty()
    val allTelecom = p?.telecomSummary?.events.orEmpty()
    val smsList = allTelecom.filter { it.eventType == TelecomEventType.SMS_INCOMING || it.eventType == TelecomEventType.SMS_OUTGOING }
    val callList = allTelecom.filter { it.eventType != TelecomEventType.SMS_INCOMING && it.eventType != TelecomEventType.SMS_OUTGOING }

    Scaffold { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.primaryContainer,
                        RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)
                    )
                    .padding(horizontal = 20.dp, vertical = 16.dp)
            ) {
                Text(
                    text = "Your family dashboard",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Text(
                    text = statusBanner,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                if (downloadStatusNote.isNotEmpty()) {
                    Text(
                        text = "Saved: $downloadStatusNote",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = { sendParentCommand("CAPTURE_FRONT") }, modifier = Modifier.weight(1f)) {
                        Text("Ask for front photo")
                    }
                    Button(onClick = { sendParentCommand("CAPTURE_BACK") }, modifier = Modifier.weight(1f)) {
                        Text("Ask for back photo")
                    }
                    OutlinedButton(onClick = { sendParentCommand("SYNC_ALL") }, modifier = Modifier.weight(1f)) {
                        Text("Refresh")
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Your child turns the camera on themselves, sees a notification for every photo, and can see everything shared in their own log.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }

            val tabs = listOf(
                "Overview",
                "App usage (${appUsage.size})",
                "Notifications (${notifications.size})",
                "Calls (${callList.size})",
                "SMS (${smsList.size})",
                "Photos (${snaps.size + galleryPhotos.size})"
            )
            ScrollableTabRow(
                selectedTabIndex = selectedTab,
                edgePadding = 12.dp,
                containerColor = androidx.compose.ui.graphics.Color.Transparent
            ) {
                tabs.forEachIndexed { index, title ->
                    Tab(selected = selectedTab == index, onClick = { selectedTab = index }, text = { Text(title) })
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (selectedTab) {
                    0 -> overviewTab(
                        context, scope, p, snaps.size + galleryPhotos.size, appUsage.size, notifications.size,
                        smsList.size, callList.size, familyId,
                        onSaveZip = { cur ->
                            scope.launch {
                                val path = withContext(Dispatchers.IO) { AdminMediaDownloadHelper.exportFullDayActivityZip(context, cur) }
                                downloadStatusNote = path
                                Toast.makeText(context, "Saved ZIP to $path", Toast.LENGTH_LONG).show()
                            }
                        },
                        onDownloadPhotos = { cur ->
                            scope.launch {
                                var savedCount = 0
                                withContext(Dispatchers.IO) {
                                    cur.cameraCheckInSnapshots.forEach { s ->
                                        if (s.jpegBase64.isNotEmpty()) {
                                            AdminMediaDownloadHelper.savePhotoBase64ToDownloads(context, "Cam_${s.lensFacing.name}_${s.captureId}.jpg", s.jpegBase64)
                                            savedCount++
                                        }
                                    }
                                    cur.storageSummary?.lastFiveCameraPictures?.forEach { g ->
                                        val b64 = g.thumbnailJpegBase64
                                        if (!b64.isNullOrEmpty()) {
                                            AdminMediaDownloadHelper.savePhotoBase64ToDownloads(context, "Gallery_${g.fileName}", b64)
                                            savedCount++
                                        }
                                    }
                                }
                                downloadStatusNote = "Downloaded $savedCount photos to Downloads/ParentGuard/"
                                Toast.makeText(context, downloadStatusNote, Toast.LENGTH_LONG).show()
                            }
                        },
                        onDeleteHistory = { latestPayload = null },
                        onUnpairClicked = onUnpairClicked
                    )
                    1 -> appUsageTab(appUsage)
                    2 -> notificationsTab(notifications)
                    3 -> callsTab(callList)
                    4 -> smsTab(smsList)
                    5 -> photosTab(context, scope, snaps, galleryPhotos) { downloadStatusNote = it }
                }
            }
        }
    }
}

private fun LazyListScope.overviewTab(
    context: Context,
    scope: kotlinx.coroutines.CoroutineScope,
    p: TelemetryPayload?,
    photoCount: Int,
    appCount: Int,
    notificationCount: Int,
    smsCount: Int,
    callCount: Int,
    familyId: String,
    onSaveZip: (TelemetryPayload) -> Unit,
    onDownloadPhotos: (TelemetryPayload) -> Unit,
    onDeleteHistory: () -> Unit,
    onUnpairClicked: () -> Unit
) {
    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "Save a copy", fontWeight = FontWeight.Bold)
                Text(
                    text = "Save the latest report (app usage, notifications, calls, SMS metadata) and photos as one file on this phone.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        val cur = p
                        if (cur == null) {
                            Toast.makeText(context, "Wait for your child's phone to sync first.", Toast.LENGTH_SHORT).show()
                        } else {
                            onSaveZip(cur)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Save report and photos (.zip)") }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        val cur = p
                        if (cur == null) Toast.makeText(context, "No photos synced yet.", Toast.LENGTH_SHORT).show()
                        else onDownloadPhotos(cur)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Download all photos ($photoCount)") }
            }
        }
    }

    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "Device status", fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(6.dp))
                val ds = p?.deviceStatus
                Text(
                    text = "Battery: ${ds?.batteryPercentage ?: "--"}% (${if (ds?.isCharging == true) ds.chargePlugType.name else "Unplugged"})\n" +
                        "Network: ${ds?.networkTransport?.name ?: "--"}\n" +
                        "Photos: $photoCount · Notifications: $notificationCount · SMS: $smsCount · Calls: $callCount · Apps tracked: $appCount",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }

    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(text = "Connection and stored data", fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(6.dp))
                Text(text = "Paired family: ${familyId.take(8)}…", style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(6.dp))
                var storedCount by remember { mutableIntStateOf(MonitorVault.history(context).count()) }
                Text(
                    text = "Stored on this phone only: $storedCount snapshots (kept 30 days, encrypted).",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(
                    onClick = {
                        MonitorVault.clear(context)
                        onDeleteHistory()
                        storedCount = 0
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Delete stored history") }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(onClick = onUnpairClicked, modifier = Modifier.fillMaxWidth()) { Text("Unpair this child") }
            }
        }
    }
}

private fun LazyListScope.appUsageTab(apps: List<com.parentguard.core.protocol.AppUsageEntry>) {
    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "App & browser usage (${apps.size} apps)", fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(6.dp))
                if (apps.isEmpty()) {
                    Text(
                        text = "Nothing yet. Ask your child to switch on \"App usage\" on their phone.",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    apps.sortedByDescending { it.totalForegroundSeconds }.forEach { app ->
                        Text(
                            text = "${app.appLabel} (${app.categoryName}) — ${app.totalForegroundSeconds / 60} min",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 3.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.notificationsTab(notifications: List<WhatsAppActivityRecord>) {
    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "Notifications (${notifications.size})", fontWeight = FontWeight.Bold)
                Text(
                    text = "App, who it was from, event type and time — never the message text.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (notifications.isEmpty()) {
                    Text(
                        text = "Nothing yet. Ask your child to switch on \"Notifications\" on their phone.",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    notifications.forEach { w ->
                        val t = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(w.timestampUtcMs))
                        val who = w.senderOrContactTitle.takeIf { it.isNotBlank() && it != w.appName }?.let { " · $it" } ?: ""
                        Text(
                            text = "[$t] ${w.appName}$who: ${w.eventType.name.lowercase().replace('_', ' ')}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.callsTab(calls: List<FullTelecomRecord>) {
    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "Calls (${calls.size})", fontWeight = FontWeight.Bold)
                Text(text = "Who and when only. No call recordings.", style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(8.dp))
                if (calls.isEmpty()) {
                    Text(
                        text = "Nothing yet. Ask your child to switch on \"Calls & SMS\" on their phone.",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    calls.forEach { e ->
                        val t = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(e.timestampUtcMs))
                        val namePart = e.contactName?.let { " ($it)" } ?: ""
                        Text(
                            text = "[$t] ${e.eventType.name}: ${e.phoneNumber}$namePart — ${e.durationSeconds}s",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.smsTab(sms: List<FullTelecomRecord>) {
    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "SMS (${sms.size})", fontWeight = FontWeight.Bold)
                Text(text = "Who and when only. Message text is never collected.", style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(8.dp))
                if (sms.isEmpty()) {
                    Text(
                        text = "Nothing yet. Ask your child to switch on \"Calls & SMS\" on their phone.",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    sms.forEach { e ->
                        val t = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(e.timestampUtcMs))
                        val namePart = e.contactName?.let { " ($it)" } ?: ""
                        Text(
                            text = "[$t] ${e.eventType.name}: ${e.phoneNumber}$namePart",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.photosTab(
    context: Context,
    scope: kotlinx.coroutines.CoroutineScope,
    snaps: List<com.parentguard.core.protocol.CameraCheckInSnapshot>,
    galleryPhotos: List<com.parentguard.core.protocol.CameraPhotoEntry>,
    onSaved: (String) -> Unit
) {
    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "Camera photos (${snaps.size})", fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(6.dp))
                if (snaps.isEmpty()) {
                    Text(
                        text = "No photos yet. Use \"Ask for front photo\" or \"Ask for back photo\" above.",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    snaps.forEach { snap ->
                        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(snap.capturedAtUtcMs))
                        val bmp = remember(snap.captureId) {
                            runCatching {
                                val bytes = Base64.getDecoder().decode(snap.jpegBase64)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            }.getOrNull()
                        }
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${snap.lensFacing.name} · $timeStr",
                                    fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        val savedPath = withContext(Dispatchers.IO) {
                                            AdminMediaDownloadHelper.savePhotoBase64ToDownloads(
                                                context, "ParentGuard_${snap.lensFacing.name}_${snap.captureId}.jpg", snap.jpegBase64
                                            )
                                        }
                                        onSaved(savedPath)
                                        Toast.makeText(context, "Saved to $savedPath", Toast.LENGTH_SHORT).show()
                                    }
                                }) { Text("Download") }
                            }
                            if (bmp != null) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Image(
                                    bitmap = bmp,
                                    contentDescription = snap.lensFacing.name,
                                    modifier = Modifier.fillMaxWidth().height(220.dp),
                                    contentScale = ContentScale.Fit
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    item {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(text = "Recent photo library pictures (${galleryPhotos.size})", fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(6.dp))
                if (galleryPhotos.isEmpty()) {
                    Text(text = "No photos synced yet.", style = MaterialTheme.typography.bodySmall)
                } else {
                    galleryPhotos.forEachIndexed { idx, photo ->
                        val bmp = remember(photo.fileName, photo.dateTakenUtcMs) {
                            runCatching {
                                val b64 = photo.thumbnailJpegBase64 ?: return@runCatching null
                                val bytes = Base64.getDecoder().decode(b64)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            }.getOrNull()
                        }
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(text = "#${idx + 1} ${photo.fileName}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        text = "${photo.relativePath} • ${photo.sizeBytes / 1024} KB (${photo.widthPx}x${photo.heightPx})",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                val photoThumbB64 = photo.thumbnailJpegBase64
                                if (!photoThumbB64.isNullOrEmpty()) {
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            val savedPath = withContext(Dispatchers.IO) {
                                                AdminMediaDownloadHelper.savePhotoBase64ToDownloads(context, "ParentGuard_${photo.fileName}", photoThumbB64)
                                            }
                                            onSaved(savedPath)
                                            Toast.makeText(context, "Saved to $savedPath", Toast.LENGTH_SHORT).show()
                                        }
                                    }) { Text("Download") }
                                }
                            }
                            if (bmp != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Image(
                                    bitmap = bmp,
                                    contentDescription = photo.fileName,
                                    modifier = Modifier.fillMaxWidth().height(180.dp),
                                    contentScale = ContentScale.Fit
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

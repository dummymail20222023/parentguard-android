package com.parentguard.agent.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.parentguard.agent.domain.ConsentStateMachine
import com.parentguard.core.crypto.DeviceKeyManager
import com.parentguard.core.crypto.PairingProtocol
import com.parentguard.core.crypto.PairingState
import com.parentguard.core.crypto.PairingStore
import com.parentguard.core.network.FirebaseRealtimeRelayClient
import com.parentguard.agent.BuildConfig
import com.parentguard.core.crypto.LocalVault
import com.parentguard.core.network.RelaySession
import com.parentguard.core.protocol.UnpairNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Relay location comes from the build (BuildConfig), not from user-editable settings or source code. */
internal fun agentRelayUrl(@Suppress("UNUSED_PARAMETER") context: Context): String = BuildConfig.RELAY_DB_URL

internal fun agentRelayReady(): Boolean =
    FirebaseRealtimeRelayClient.isConfigured(BuildConfig.RELAY_DB_URL) && BuildConfig.RELAY_API_KEY.isNotBlank()

internal const val RELAY_NOT_CONFIGURED =
    "This build has no relay configured, so it cannot pair. Rebuild with the Firebase settings described in the README."

private object AgentRelaySessions {
    private var session: RelaySession? = null

    @Synchronized
    fun get(context: Context): RelaySession {
        session?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences("pg_relay_auth", Context.MODE_PRIVATE)
        return RelaySession(
            apiKey = BuildConfig.RELAY_API_KEY,
            loadRefreshToken = {
                prefs.getString("rt", null)?.let { runCatching { String(LocalVault.open(it), Charsets.UTF_8) }.getOrNull() }
            },
            saveRefreshToken = { value ->
                prefs.edit().apply {
                    if (value == null) remove("rt") else putString("rt", LocalVault.seal(value.toByteArray(Charsets.UTF_8)))
                }.apply()
            }
        ).also { session = it }
    }
}

/** One relay identity (anonymous account) per process; it stays the same until the pairing ends. */
internal fun agentRelaySession(context: Context): RelaySession = AgentRelaySessions.get(context)

/** Ends the pairing on this phone. The child can always do this, and it does not need the parent's consent. */
internal suspend fun agentUnpair(context: Context, store: PairingStore, notifyPeer: Boolean, reason: String) {
    val familyId = store.familyId
    val relayUrl = agentRelayUrl(context)
    val secret = agentRelaySession(context)
    if (familyId != null) {
        withContext(Dispatchers.IO) {
            if (notifyPeer) {
                FirebaseRealtimeRelayClient.sendUnpairNotice(
                    relayUrl, secret, familyId,
                    UnpairNotice(store.ownDeviceId, reason, System.currentTimeMillis())
                )
            }
            // When the parent left first, the parent owns the family record and removes it; the child only leaves.
        }
    }
    store.clear()
    DeviceKeyManager(context).reset()
    // A new pairing gets a new relay identity, so nothing links this pairing to the next one.
    secret.forget()
    AgentSyncEngine.latestPayload.value = null
    AgentSyncEngine.cameraSnapshots.value = emptyList()
    AgentSyncEngine.pendingCamera.value = null
    AgentSyncEngine.lastSyncMs = 0L
    context.stopService(android.content.Intent(context, AgentSyncService::class.java))
}

@Composable
fun AgentRoot(stateMachine: ConsentStateMachine) {
    val context = LocalContext.current
    val store = remember { PairingStore(context) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(store.state) }

    // The sync service can end a pairing in the background (for example when the parent unpairs).
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(2000L)
            if (store.state != state) state = store.state
        }
    }

    if (state == PairingState.PAIRED) {
        AgentTransparencyDashboardScreen(
            stateMachine = stateMachine,
            onUnpairClicked = {
                scope.launch {
                    agentUnpair(context, store, notifyPeer = true, reason = "Child ended pairing")
                    state = store.state
                }
            },
            onPeerUnpaired = {
                scope.launch {
                    agentUnpair(context, store, notifyPeer = false, reason = "Parent ended pairing")
                    state = store.state
                }
            }
        )
    } else {
        AgentPairingScreen(store = store, relayUrl = agentRelayUrl(context), onPaired = { state = store.state })
    }
}

@Composable
fun AgentPairingScreen(store: PairingStore, relayUrl: String, onPaired: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val secret = agentRelaySession(context)

    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val offer = remember(refresh) { store.pendingOffer() }
    val response = remember(refresh) { store.pendingResponse() }
    val sas = remember(refresh) { if (offer != null && response != null) PairingProtocol.computeSas(offer, response) else null }

    var pastedCode by remember { mutableStateOf("") }

    // Used for both the scanned QR code and a pasted code: they carry the same text.
    fun pairWith(text: String) {
        scope.launch {
            busy = true
            message = null
            try {
                val scanned = PairingProtocol.decodeOffer(text)
                val resp = withContext(Dispatchers.IO) {
                    val keys = DeviceKeyManager(context)
                    PairingProtocol.createResponse(store.ownDeviceId, keys.encryptionPublicKeyBytes(), keys.signingPublicKeyBytes())
                        .copy(childAuthUid = secret.uid())
                }
                val upload = withContext(Dispatchers.IO) {
                    FirebaseRealtimeRelayClient.sendPairingResponse(relayUrl, secret, scanned.familyId, resp)
                }
                if (upload.isSuccess) {
                    store.beginAsChild(scanned, resp)
                    refresh++
                } else {
                    message = "Could not reach the relay (${upload.exceptionOrNull()?.message}). Check your internet connection and try again."
                }
            } catch (e: IllegalArgumentException) {
                message = e.message
            } catch (e: Exception) {
                message = "Pairing failed: ${e.message}"
            }
            busy = false
        }
    }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { pairWith(it) }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Connect with your parent", style = MaterialTheme.typography.headlineSmall)

            if (sas == null) {
                Text(
                    "Pairing connects this phone to your parent's phone. You choose it, you see it, and you can end it " +
                        "at any time from this app.\n\n" +
                        "Ask your parent to open ParentGuard Monitor, tap \"Start pairing\", then scan the QR code on their screen."
                )
                Text(
                    "Once paired, your parent can see: battery and device status, app usage totals, notification counts, " +
                        "call and SMS details (who and when, never message text), and recent photo entries. " +
                        "Every upload is listed in your transparency log, and a persistent notification stays visible.",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(
                    onClick = {
                        scanLauncher.launch(
                            ScanOptions()
                                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt("Scan the QR code on your parent's phone")
                                .setBeepEnabled(false)
                                .setOrientationLocked(false)
                        )
                    },
                    enabled = !busy && agentRelayReady(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Pairing..." else "Scan parent's QR code") }
                if (!agentRelayReady()) Text(RELAY_NOT_CONFIGURED, color = MaterialTheme.colorScheme.error)

                Text("Cannot scan? Paste the code instead", style = MaterialTheme.typography.titleSmall)
                Text(
                    "On your parent's phone choose \"Copy pairing code instead\", then paste it here. " +
                        "You will still compare the matching number before anything is shared.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = pastedCode,
                    onValueChange = { pastedCode = it },
                    label = { Text("Pairing code") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = { pairWith(pastedCode.trim()) },
                    enabled = !busy && agentRelayReady() && pastedCode.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Pair with this code") }
            } else {
                Text("Check that both phones show the same number.", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = sas.chunked(3).joinToString(" "),
                    fontSize = 44.sp,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Compare it with the number on your parent's phone. If it is different, tap \"The numbers are different\": " +
                        "someone may be interfering with the connection.",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(
                    onClick = { if (store.completeAsChild()) onPaired() else message = "Pairing expired. Please start again." },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("The numbers match") }
                OutlinedButton(
                    onClick = {
                        val familyId = offer?.familyId
                        scope.launch {
                            if (familyId != null) {
                                withContext(Dispatchers.IO) {
                                    FirebaseRealtimeRelayClient.clearPairingResponse(relayUrl, secret, familyId)
                                }
                            }
                            store.cancelPending()
                            message = "Pairing cancelled because the numbers were different."
                            refresh++
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("The numbers are different") }
            }

            message?.let {
                Spacer(modifier = Modifier.height(4.dp))
                Text(it, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

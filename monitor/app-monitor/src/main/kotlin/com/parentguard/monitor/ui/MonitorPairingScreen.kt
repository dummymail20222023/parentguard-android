package com.parentguard.monitor.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.parentguard.core.crypto.DeviceKeyManager
import com.parentguard.core.crypto.PairingProtocol
import com.parentguard.core.crypto.PairingState
import com.parentguard.core.crypto.PairingStore
import com.parentguard.core.network.FirebaseRealtimeRelayClient
import com.parentguard.core.crypto.LocalVault
import com.parentguard.core.network.RelaySession
import com.parentguard.monitor.BuildConfig
import com.parentguard.core.protocol.UnpairNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Relay location comes from the build (BuildConfig), not from user-editable settings or source code. */
internal fun monitorRelayUrl(@Suppress("UNUSED_PARAMETER") context: Context): String = BuildConfig.RELAY_DB_URL

internal fun monitorRelayReady(): Boolean =
    FirebaseRealtimeRelayClient.isConfigured(BuildConfig.RELAY_DB_URL) && BuildConfig.RELAY_API_KEY.isNotBlank()

internal const val RELAY_NOT_CONFIGURED =
    "This build has no relay configured, so it cannot pair. Rebuild with the Firebase settings described in the README."

private object MonitorRelaySessions {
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
internal fun monitorRelaySession(context: Context): RelaySession = MonitorRelaySessions.get(context)

internal suspend fun monitorUnpair(context: Context, store: PairingStore, notifyPeer: Boolean, reason: String) {
    val familyId = store.familyId
    val relayUrl = monitorRelayUrl(context)
    val secret = monitorRelaySession(context)
    if (familyId != null) {
        withContext(Dispatchers.IO) {
            if (notifyPeer) {
                // Remove telemetry and commands now; only the notice stays so the child's phone can see it.
                FirebaseRealtimeRelayClient.clearDataNodes(relayUrl, secret, familyId)
                FirebaseRealtimeRelayClient.sendUnpairNotice(
                    relayUrl, secret, familyId,
                    UnpairNotice(store.ownDeviceId, reason, System.currentTimeMillis())
                )
            } else {
                FirebaseRealtimeRelayClient.deleteFamilyData(relayUrl, secret, familyId)
            }
        }
    }
    store.clear()
    DeviceKeyManager(context).reset()
    MonitorVault.clear(context)
    // A new pairing gets a new relay identity, so nothing links this pairing to the next one.
    secret.forget()
}

@Composable
fun MonitorRoot() {
    val context = LocalContext.current
    val store = remember { PairingStore(context) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(store.state) }

    if (state == PairingState.PAIRED) {
        ParentMonitorDashboardScreen(
            pairingStore = store,
            onUnpairClicked = {
                scope.launch {
                    monitorUnpair(context, store, notifyPeer = true, reason = "Parent ended pairing")
                    state = store.state
                }
            },
            onPeerUnpaired = {
                scope.launch {
                    monitorUnpair(context, store, notifyPeer = false, reason = "Child ended pairing")
                    state = store.state
                }
            }
        )
    } else {
        MonitorPairingScreen(store = store, relayUrl = monitorRelayUrl(context), onPaired = { state = store.state })
    }
}

private fun qrBitmap(text: String, sizePx: Int = 800): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, mapOf(EncodeHintType.MARGIN to 2))
    val pixels = IntArray(sizePx * sizePx) { i ->
        if (matrix.get(i % sizePx, i / sizePx)) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
}

@Composable
fun MonitorPairingScreen(store: PairingStore, relayUrl: String, onPaired: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val secret = monitorRelaySession(context)

    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }

    val state = remember(refresh) { store.state }
    val offer = remember(refresh) { store.pendingOffer() }
    val response = remember(refresh) { store.pendingResponse() }
    val sas = remember(refresh) { if (offer != null && response != null) PairingProtocol.computeSas(offer, response) else null }
    val qr = remember(offer?.sessionNonce) { offer?.let { qrBitmap(PairingProtocol.encodeOfferForQr(it)) } }

    // While the QR is on screen, wait for the child's response (and expire the offer after ten minutes).
    LaunchedEffect(state, offer?.sessionNonce) {
        val current = offer
        if (state != PairingState.AWAITING_PEER || current == null) return@LaunchedEffect
        while (isActive) {
            if (System.currentTimeMillis() > current.expiresAtUtcMs) {
                withContext(Dispatchers.IO) { FirebaseRealtimeRelayClient.deleteFamilyData(relayUrl, secret, current.familyId) }
                store.cancelPending()
                message = "The pairing code expired. Start again when the child is ready."
                refresh++
                return@LaunchedEffect
            }
            val fetched = withContext(Dispatchers.IO) {
                FirebaseRealtimeRelayClient.fetchPairingResponse(relayUrl, secret, current.familyId)
            }.getOrNull()
            // Anything the relay hands back must be well-formed key material before we even show a code.
            if (fetched != null && PairingProtocol.isWellFormedResponse(fetched)) {
                store.attachResponseAsParent(fetched)
                refresh++
                return@LaunchedEffect
            }
            delay(2000L)
        }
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
            Text("Connect with your child", style = MaterialTheme.typography.headlineSmall)

            when {
                sas != null -> {
                    Text("Check that both phones show the same number.", style = MaterialTheme.typography.titleMedium)
                    Text(
                        sas.chunked(3).joinToString(" "),
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "Look at your child's screen. Only continue if the number is identical. If it is not, " +
                            "stop: the connection may be being tampered with.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(
                        onClick = {
                            val familyId = offer?.familyId
                            val childUid = response?.childAuthUid
                            scope.launch {
                                if (familyId == null || childUid == null || !childUid.matches(Regex("[A-Za-z0-9]{10,128}"))) {
                                    message = "The child's phone did not identify itself correctly. Start again."
                                    return@launch
                                }
                                // Let the relay admit the child's account before the pairing is finalized.
                                val admitted = withContext(Dispatchers.IO) {
                                    FirebaseRealtimeRelayClient.addChildMember(relayUrl, secret, familyId, childUid)
                                }
                                if (admitted.isFailure) {
                                    message = "Could not reach the relay (${admitted.exceptionOrNull()?.message}). Check your connection and try again."
                                    return@launch
                                }
                                if (store.completeAsParent()) {
                                    withContext(Dispatchers.IO) {
                                        FirebaseRealtimeRelayClient.clearPairingResponse(relayUrl, secret, familyId)
                                    }
                                    onPaired()
                                } else {
                                    message = "Pairing expired. Please start again."
                                    refresh++
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("The numbers match") }
                    OutlinedButton(
                        onClick = {
                            val familyId = offer?.familyId
                            scope.launch {
                                if (familyId != null) {
                                    withContext(Dispatchers.IO) {
                                        FirebaseRealtimeRelayClient.deleteFamilyData(relayUrl, secret, familyId)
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

                state == PairingState.AWAITING_PEER && qr != null -> {
                    Text("Ask your child to open ParentGuard Agent and scan this code. It works for 10 minutes.")
                    Image(
                        bitmap = qr.asImageBitmap(),
                        contentDescription = "Pairing QR code",
                        modifier = Modifier
                            .size(280.dp)
                            .align(androidx.compose.ui.Alignment.CenterHorizontally)
                    )
                    OutlinedButton(
                        onClick = {
                            val code = offer?.let { PairingProtocol.encodeOfferForQr(it) } ?: return@OutlinedButton
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("ParentGuard pairing code", code))
                            message = "Pairing code copied. Paste it into ParentGuard Agent. It works for 10 minutes."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Copy pairing code instead") }
                    Text(
                        "Use the copy option only when you cannot scan, for example when both apps are on one phone. " +
                            "Anyone who gets this code in the next 10 minutes could start pairing, so do not share it.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("Waiting for your child's phone…", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = {
                            val familyId = offer?.familyId
                            scope.launch {
                                if (familyId != null) {
                                    withContext(Dispatchers.IO) {
                                        FirebaseRealtimeRelayClient.deleteFamilyData(relayUrl, secret, familyId)
                                    }
                                }
                                store.cancelPending()
                                refresh++
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Cancel") }
                }

                else -> {
                    Text(
                        "Pairing links this phone to your child's phone. Your child scans a QR code in person and you both " +
                            "confirm a matching number. Your child will see what is shared and can end the pairing at any time."
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                val newOffer = withContext(Dispatchers.IO) {
                                    val keys = DeviceKeyManager(context)
                                    PairingProtocol.createOffer(store.ownDeviceId, keys.encryptionPublicKeyBytes(), keys.signingPublicKeyBytes())
                                }
                                // Claim the new family on the relay first; only its owner may later read or delete it.
                                val claimed = withContext(Dispatchers.IO) {
                                    FirebaseRealtimeRelayClient.claimFamily(relayUrl, secret, newOffer.familyId)
                                }
                                if (claimed.isFailure) {
                                    message = "Could not reach the relay (${claimed.exceptionOrNull()?.message}). Check your connection and try again."
                                    return@launch
                                }
                                store.beginAsParent(newOffer)
                                message = null
                                refresh++
                            }
                        },
                        enabled = monitorRelayReady(),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Start pairing") }
                    if (!monitorRelayReady()) Text(RELAY_NOT_CONFIGURED, color = MaterialTheme.colorScheme.error)
                }
            }

            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

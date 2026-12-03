package com.parentguard.agent.ui

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.parentguard.agent.collectors.SharedPrefsConsentStore
import com.parentguard.agent.domain.ConsentStateMachine
import com.parentguard.agent.sync.TransparencyNotificationManager
import com.parentguard.core.crypto.PairingState
import com.parentguard.core.crypto.PairingStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps sharing going with the screen off, but only while the phone is paired and the child has something
 * switched on. It always shows the persistent "what is being shared" notification, and it stops by itself as soon
 * as the child turns everything off or the pairing ends.
 */
class AgentSyncService : Service() {

    companion object {
        @Volatile
        var running = false
            private set

        private const val POLL_MS = 10_000L

        /** Starts the service if it should be running. Safe to call often; does nothing otherwise. */
        fun ensureRunning(context: Context) {
            val app = context.applicationContext
            if (running) return
            if (PairingStore(app).state != PairingState.PAIRED || !AgentSyncEngine.anyModuleAllowed(app)) return
            // Android refuses a foreground start from the background; the next time the app opens it retries.
            runCatching { ContextCompat.startForegroundService(app, Intent(app, AgentSyncService::class.java)) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        showBanner()
        if (loop?.isActive != true) loop = scope.launch { runLoop() }
        return START_STICKY
    }

    private fun showBanner() {
        val states = ConsentStateMachine(SharedPrefsConsentStore(this)).moduleStates.value
        val notification = TransparencyNotificationManager(this).buildBanner("your parent", states)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(TransparencyNotificationManager.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(TransparencyNotificationManager.NOTIFICATION_ID, notification)
        }
    }

    private suspend fun runLoop() {
        val store = PairingStore(applicationContext)
        AgentSyncEngine.ledger(this).purgeExpiredRecords(System.currentTimeMillis())
        while (scope.isActive) {
            if (store.state != PairingState.PAIRED || !AgentSyncEngine.anyModuleAllowed(this)) break
            showBanner() // keeps the list of what is on and off current
            if (System.currentTimeMillis() - AgentSyncEngine.lastSyncMs >= AgentSyncEngine.SYNC_INTERVAL_MS) {
                AgentSyncEngine.syncOnce(this, "Scheduled update")
            }
            if (AgentSyncEngine.pollOnce(this) == PollResult.PEER_UNPAIRED) {
                agentUnpair(this, store, notifyPeer = false, reason = "Parent ended pairing")
                break
            }
            delay(POLL_MS)
        }
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        super.onDestroy()
    }
}

/** Restarts sharing after the phone reboots or the app is updated, if the child had it on. */
class AgentBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> AgentSyncService.ensureRunning(context)
        }
    }
}

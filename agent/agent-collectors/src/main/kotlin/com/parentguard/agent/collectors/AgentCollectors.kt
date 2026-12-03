package com.parentguard.agent.collectors

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.Notification
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import com.parentguard.agent.domain.ConsentStateMachine
import com.parentguard.agent.domain.RawUsageTransitionEvent
import com.parentguard.agent.domain.UsageEventsBucketCalculator
import com.parentguard.core.protocol.CapabilityModule
import com.parentguard.core.protocol.ChargePlugType
import com.parentguard.core.protocol.DailyAppUsageSummary
import com.parentguard.core.protocol.DeviceStatusSnapshot
import com.parentguard.core.protocol.HourlyNotificationSummary
import com.parentguard.core.protocol.NetworkTransportType
import com.parentguard.core.protocol.NotificationCountEntry
import com.parentguard.core.protocol.WhatsAppActivityRecord
import com.parentguard.core.protocol.WhatsAppEventType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class DeviceStatusCollector(private val context: Context) {

    fun collectSnapshot(isStatusBannerCurrentlyVisible: Boolean): DeviceStatusSnapshot {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else 0

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val plugType = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> ChargePlugType.AC
            BatteryManager.BATTERY_PLUGGED_USB -> ChargePlugType.USB
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> ChargePlugType.WIRELESS
            else -> ChargePlugType.NONE
        }

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = cm.getNetworkCapabilities(cm.activeNetwork)
        val transport = when {
            capabilities == null -> NetworkTransportType.OFFLINE
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransportType.WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransportType.CELLULAR
            else -> NetworkTransportType.OFFLINE
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

        return DeviceStatusSnapshot(
            timestampUtcMs = System.currentTimeMillis(),
            batteryPercentage = batteryPct.coerceIn(0, 100),
            isCharging = isCharging,
            chargePlugType = plugType,
            networkTransport = transport,
            isPowerSaveMode = pm.isPowerSaveMode,
            isBackgroundRestricted = am.isBackgroundRestricted,
            isStatusBannerVisible = isStatusBannerCurrentlyVisible,
            autoSyncIntervalMinutes = 5
        )
    }
}

class AppUsageCollector(private val context: Context) {

    fun isUsageAccessGranted(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun collectDailySummary(windowStartUtcMs: Long, windowEndUtcMs: Long): DailyAppUsageSummary? {
        if (!isUsageAccessGranted()) return null

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val usageEvents = usm.queryEvents(windowStartUtcMs, windowEndUtcMs)
        val pm = context.packageManager
        val transitions = mutableListOf<RawUsageTransitionEvent>()
        val event = UsageEvents.Event()

        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            val isResume = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            val isPause = event.eventType == UsageEvents.Event.ACTIVITY_PAUSED ||
                event.eventType == UsageEvents.Event.ACTIVITY_STOPPED
            if (isResume || isPause) {
                val appInfo = runCatching { pm.getApplicationInfo(event.packageName, 0) }.getOrNull()
                val label = appInfo?.let { pm.getApplicationLabel(it).toString() } ?: event.packageName
                val category = appInfo?.let {
                    ApplicationInfo.getCategoryTitle(context, it.category)?.toString()
                } ?: "Other"
                transitions.add(
                    RawUsageTransitionEvent(
                        packageName = event.packageName,
                        appLabel = label,
                        categoryName = category,
                        timestampUtcMs = event.timeStamp,
                        isMoveToForeground = isResume
                    )
                )
            }
        }

        val zoneId = ZoneId.systemDefault()
        val localDateIso = Instant.ofEpochMilli(windowEndUtcMs).atZone(zoneId).toLocalDate().toString()
        return UsageEventsBucketCalculator.aggregateDailyForegroundTime(
            localDateIso = localDateIso,
            timezoneId = zoneId.id,
            windowStartUtcMs = windowStartUtcMs,
            windowEndUtcMs = windowEndUtcMs,
            events = transitions
        )
    }
}

/**
 * Capability 3 & 5: Social Media (WhatsApp, Facebook, Messenger, Instagram, Snapchat, LINE, Telegram)
 * & Browser / App Notification Listener.
 */
class OptInNotificationListenerService : NotificationListenerService() {

    companion object {
        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
        private val SOCIAL_PACKAGES = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "com.instagram.android" to "Instagram",
            "com.facebook.katana" to "Facebook",
            "com.facebook.orca" to "Messenger",
            "com.snapchat.android" to "Snapchat",
            "jp.naver.line.android" to "LINE",
            "org.telegram.messenger" to "Telegram",
            "com.twitter.android" to "X / Twitter"
        )
        private val BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "org.mozilla.firefox",
            "com.microsoft.emmx",
            "com.sec.android.app.sbrowser",
            "com.brave.browser"
        )

        private val hourlyCounts = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()
        private val packageLabels = ConcurrentHashMap<String, Pair<String, String>>()
        private val recentNotificationLog = CopyOnWriteArrayList<WhatsAppActivityRecord>()

        fun getRecentActivityLog(): List<WhatsAppActivityRecord> {
            return recentNotificationLog.toList()
        }

        fun drainWhatsAppActivityLog(): List<WhatsAppActivityRecord> {
            return recentNotificationLog.toList()
        }

        fun drainHourlySummaries(): List<HourlyNotificationSummary> {
            val snapshot = mutableListOf<HourlyNotificationSummary>()
            for ((hourIso, pkgMap) in hourlyCounts.entries) {
                val entries = pkgMap.entries.map { (pkg, count) ->
                    val (label, category) = packageLabels[pkg] ?: (pkg to "Notification")
                    NotificationCountEntry(
                        packageName = pkg,
                        appLabel = label,
                        category = category,
                        receivedCount = count
                    )
                }
                if (entries.isNotEmpty()) {
                    snapshot.add(HourlyNotificationSummary(hourIso, entries))
                }
            }
            return snapshot
        }

        /** Forgets everything collected so far (used when the child pauses or revokes this module). */
        fun clearCollected() {
            hourlyCounts.clear()
            packageLabels.clear()
            recentNotificationLog.clear()
        }

        internal fun recordStatusBarNotification(context: Context, sbn: StatusBarNotification) {
            if (sbn.packageName == context.packageName || sbn.packageName == "android" || sbn.packageName == "com.android.systemui") return

            // Android lets the listener see every notification once access is on; the child's in-app choice decides
            // whether anything is kept at all.
            if (!ConsentStateMachine.isConsentActive(SharedPrefsConsentStore(context), CapabilityModule.NOTIFICATION_METADATA)) {
                clearCollected()
                return
            }
            // Keep only the last 48 hours of per-hour counts.
            val oldestKept = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH':00Z'")
                .withZone(ZoneId.of("UTC"))
                .format(Instant.ofEpochMilli(System.currentTimeMillis() - 48L * 3600L * 1000L))
            hourlyCounts.keys.removeIf { it < oldestKept }

            val category = sbn.notification.category ?: Notification.CATEGORY_STATUS
            val pm = context.packageManager
            val appLabel = SOCIAL_PACKAGES[sbn.packageName] ?: runCatching {
                val info = pm.getApplicationInfo(sbn.packageName, 0)
                pm.getApplicationLabel(info).toString()
            }.getOrDefault(sbn.packageName)

            val hourBucketIso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH':00Z'")
                .withZone(ZoneId.of("UTC"))
                .format(Instant.ofEpochMilli(sbn.postTime))

            packageLabels[sbn.packageName] = appLabel to category
            val bucketMap = hourlyCounts.getOrPut(hourBucketIso) { ConcurrentHashMap() }
            bucketMap.merge(sbn.packageName, 1) { old, one -> old + one }

            val extras = sbn.notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
                ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

            if (title.isEmpty() && text.isEmpty()) return

            val isWhatsApp = sbn.packageName in WHATSAPP_PACKAGES
            val isSocial = sbn.packageName in SOCIAL_PACKAGES.keys
            val isBrowser = sbn.packageName in BROWSER_PACKAGES
            val isCall = category == Notification.CATEGORY_CALL ||
                text.contains("voice call", ignoreCase = true) ||
                text.contains("video call", ignoreCase = true) ||
                title.contains("missed call", ignoreCase = true)

            val eventType = when {
                isWhatsApp && isCall && text.contains("missed", ignoreCase = true) ->
                    WhatsAppEventType.WA_VOICE_CALL_MISSED
                isWhatsApp && isCall && text.contains("video", ignoreCase = true) ->
                    WhatsAppEventType.WA_VIDEO_CALL_INCOMING
                isWhatsApp && isCall ->
                    WhatsAppEventType.WA_VOICE_CALL_INCOMING
                isWhatsApp ->
                    WhatsAppEventType.WA_MESSAGE_INCOMING
                isSocial ->
                    WhatsAppEventType.SOCIAL_CHAT_MESSAGE
                isBrowser ->
                    WhatsAppEventType.BROWSER_SEARCH_NOTIFICATION
                else ->
                    WhatsAppEventType.APP_NOTIFICATION
            }

            // For messaging apps the notification title is the sender/contact (or group) name — the "who" the
            // parent sees, kept alongside the app, event type and time. The message BODY (the notification text) is
            // only read to classify the event (for example "missed call") and is never kept or sent.
            val contactTitle = if ((isWhatsApp || isSocial) && title.isNotEmpty()) title else appLabel
            val duplicate = recentNotificationLog.any {
                it.packageName == sbn.packageName && it.eventType == eventType &&
                    kotlin.math.abs(it.timestampUtcMs - sbn.postTime) < 2000L
            }
            if (!duplicate) {
                recentNotificationLog.add(
                    0,
                    WhatsAppActivityRecord(
                        eventType = eventType,
                        timestampUtcMs = sbn.postTime,
                        senderOrContactTitle = contactTitle,
                        messageOrCallDetail = "",
                        isGroupConversation = false,
                        appName = appLabel,
                        packageName = sbn.packageName
                    )
                )
                while (recentNotificationLog.size > 60) {
                    recentNotificationLog.removeAt(recentNotificationLog.lastIndex)
                }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching {
            activeNotifications?.forEach { sbn ->
                recordStatusBarNotification(applicationContext, sbn)
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        recordStatusBarNotification(applicationContext, sbn)
    }
}

package com.parentguard.agent.ui

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.parentguard.agent.data.LedgerStorage
import com.parentguard.core.crypto.LocalVault
import com.parentguard.core.protocol.CapabilityModule
import java.io.File

/** The transparency ledger, kept on this phone and sealed with a Keystore key. */
internal class SealedFileLedgerStorage(context: Context) : LedgerStorage {
    private val file = File(context.applicationContext.filesDir, "transparency_ledger.sealed")

    override fun load(): String? = runCatching {
        if (!file.exists()) null else String(LocalVault.open(file.readText()), Charsets.UTF_8)
    }.getOrNull()

    override fun save(json: String) {
        file.writeText(LocalVault.seal(json.toByteArray(Charsets.UTF_8)))
    }
}

/** True when Android itself currently lets this app use what the module needs. Consent is checked separately. */
internal fun hasOsAccess(context: Context, module: CapabilityModule): Boolean {
    fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    return when (module) {
        CapabilityModule.DEVICE_STATUS_BATTERY -> true
        CapabilityModule.APP_USAGE_SUMMARIES -> {
            val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
                AppOpsManager.MODE_ALLOWED
        }
        CapabilityModule.NOTIFICATION_METADATA ->
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        CapabilityModule.TELECOM_SMS_CALL_METADATA -> granted(Manifest.permission.READ_CALL_LOG) || granted(Manifest.permission.READ_SMS)
        CapabilityModule.STORAGE_MEDIA_ACCESS ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) granted(Manifest.permission.READ_MEDIA_IMAGES)
            else granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN -> granted(Manifest.permission.CAMERA)
    }
}

/** Runtime permissions to ask for when the child switches a module on (special-access modules return none). */
internal fun runtimePermissionsFor(module: CapabilityModule): Array<String> = when (module) {
    CapabilityModule.TELECOM_SMS_CALL_METADATA ->
        arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS)
    CapabilityModule.STORAGE_MEDIA_ACCESS ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    CapabilityModule.PRE_AUTHORIZED_CAMERA_CHECKIN -> arrayOf(Manifest.permission.CAMERA)
    else -> emptyArray()
}

package com.parentguard.agent.collectors

import android.content.Context
import com.parentguard.agent.domain.ConsentStore

/** Keeps the child's consent choices on this phone. The notification service reads the same file. */
class SharedPrefsConsentStore(context: Context) : ConsentStore {
    private val prefs = context.applicationContext.getSharedPreferences("pg_consent", Context.MODE_PRIVATE)

    override fun load(): Map<String, String> =
        prefs.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()

    override fun save(states: Map<String, String>) {
        prefs.edit().apply {
            clear()
            states.forEach { (module, state) -> putString(module, state) }
        }.apply()
    }
}

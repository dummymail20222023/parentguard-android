package com.parentguard.agent.domain

import com.parentguard.core.protocol.CapabilityModule
import com.parentguard.core.protocol.ConsentGrantState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Where the child's choices survive app restarts. Values are [ConsentGrantState] names keyed by module name. */
interface ConsentStore {
    fun load(): Map<String, String>
    fun save(states: Map<String, String>)
}

/**
 * The child's per-module consent. Nothing is collected until the child switches a module on:
 * every module starts as NOT_CONFIGURED, and the child's choices are saved so a restart never
 * silently re-enables (or forgets) anything.
 */
class ConsentStateMachine(private val store: ConsentStore? = null) {

    private val _moduleStates = MutableStateFlow(initialStates())
    val moduleStates: StateFlow<Map<CapabilityModule, ConsentGrantState>> = _moduleStates.asStateFlow()

    private fun initialStates(): Map<CapabilityModule, ConsentGrantState> {
        val saved = store?.load().orEmpty()
        return CapabilityModule.entries.associateWith { module ->
            saved[module.name]
                ?.let { name -> ConsentGrantState.entries.firstOrNull { it.name == name } }
                ?: ConsentGrantState.NOT_CONFIGURED
        }
    }

    private fun change(module: CapabilityModule, state: ConsentGrantState) {
        _moduleStates.update { it + (module to state) }
        store?.save(_moduleStates.value.entries.associate { it.key.name to it.value.name })
    }

    fun onChildGrantedModule(module: CapabilityModule, androidOsPermissionGranted: Boolean) {
        change(
            module,
            if (androidOsPermissionGranted) ConsentGrantState.ACTIVE_GRANTED
            else ConsentGrantState.DENIED_OR_REVOKED_IN_OS_SETTINGS
        )
    }

    fun onChildPausedModuleInApp(module: CapabilityModule) = change(module, ConsentGrantState.PAUSED_BY_CHILD)

    fun onAndroidOsPermissionRevoked(module: CapabilityModule) =
        change(module, ConsentGrantState.DENIED_OR_REVOKED_IN_OS_SETTINGS)

    fun onParentDisabledModule(module: CapabilityModule) = change(module, ConsentGrantState.DISABLED_BY_PARENT)

    fun isCollectionAllowed(module: CapabilityModule, currentlyHasOsPermission: Boolean): Boolean {
        val state = _moduleStates.value[module] ?: ConsentGrantState.NOT_CONFIGURED
        return state == ConsentGrantState.ACTIVE_GRANTED && currentlyHasOsPermission
    }

    companion object {
        /** Reads a saved choice without building a state machine (used by background services). */
        fun isConsentActive(store: ConsentStore, module: CapabilityModule): Boolean =
            store.load()[module.name] == ConsentGrantState.ACTIVE_GRANTED.name
    }
}

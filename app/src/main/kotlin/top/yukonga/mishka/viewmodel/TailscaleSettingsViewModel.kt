package top.yukonga.mishka.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.platform.TailscaleDevice
import top.yukonga.mishka.platform.TailscaleRuntime
import top.yukonga.mishka.service.EmbeddedVpnNative
import top.yukonga.mishka.service.RuntimeOverrideBuilder

internal enum class TailscaleSetting(val key: String, val default: String = "") {
    Enabled(StorageKeys.TAILSCALE_ENABLED, "false"),
    Only(StorageKeys.TAILSCALE_ONLY, "false"),
    AuthKey(StorageKeys.TAILSCALE_AUTH_KEY),
    Hostname(StorageKeys.TAILSCALE_HOSTNAME),
    ControlUrl(StorageKeys.TAILSCALE_CONTROL_URL),
    AcceptRoutes(StorageKeys.TAILSCALE_ACCEPT_ROUTES, "true"),
    ExitNode(StorageKeys.TAILSCALE_EXIT_NODE),
    ExitNodeAllowLan(StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN, "false"),
    Udp(StorageKeys.TAILSCALE_UDP, "true"),
    Routes(StorageKeys.TAILSCALE_ROUTES),
    MagicDnsSuffix(StorageKeys.TAILSCALE_MAGIC_DNS_SUFFIX, "ts.net"),
}

class TailscaleSettingsViewModel(
    private val storage: PlatformStorage,
    private val serviceController: ProxyServiceController,
) : ViewModel() {
    private val _state = MutableStateFlow(readSettings())
    internal val state = _state.asStateFlow()
    private val _featureEnabled = MutableStateFlow(serviceController.isTailscaleFeatureEnabled())
    internal val featureEnabled = _featureEnabled.asStateFlow()
    private val _signingOut = MutableStateFlow(false)
    internal val signingOut = _signingOut.asStateFlow()
    private val _hasSavedIdentity = MutableStateFlow<Boolean?>(null)
    internal val hasSavedIdentity = _hasSavedIdentity.asStateFlow()
    internal val session = TailscaleRuntime.state
    internal val exitState = TailscaleRuntime.exitState
    internal val vpnStatus = serviceController.status

    internal suspend fun probeDevice(device: TailscaleDevice, isCurrent: () -> Boolean): Long? =
        EmbeddedVpnNative.probeTailscaleDevice(device.id, device.address, isCurrent)

    internal fun reload() {
        _state.value = readSettings()
        _featureEnabled.value = serviceController.isTailscaleFeatureEnabled()
    }

    internal suspend fun refreshSavedIdentity() {
        if (_signingOut.value) return
        val saved = withContext(Dispatchers.IO) { serviceController.hasSavedTailscaleIdentity() }
        if (!_signingOut.value) _hasSavedIdentity.value = saved
    }

    internal fun update(setting: TailscaleSetting, value: String): Int? {
        if (_signingOut.value) return R.string.tailscale_signing_out
        val updated = value.trim()
        when {
            setting == TailscaleSetting.Routes && RuntimeOverrideBuilder.parseTailscaleRoutes(updated) == null ->
                return R.string.tailscale_routes_invalid
            setting == TailscaleSetting.MagicDnsSuffix && !validDnsSuffix(updated) -> return R.string.tailscale_magic_dns_invalid
        }
        if (save(setting, updated) && state.value[TailscaleSetting.Enabled] == "true") {
            serviceController.restartWhenReady()
        }
        return null
    }

    internal fun connect() {
        if (_signingOut.value || !_featureEnabled.value) return
        save(TailscaleSetting.Enabled, "true")
        serviceController.connectTailscale()
    }

    internal fun disconnect() {
        if (_signingOut.value || !save(TailscaleSetting.Enabled, "false")) return
        stopTailscaleSession()
    }

    internal fun setFeatureEnabled(enabled: Boolean) {
        if (_signingOut.value) return
        val value = enabled.toString()
        if (storage.getString(StorageKeys.TAILSCALE_FEATURE_ENABLED, "false") == value) return
        storage.putString(StorageKeys.TAILSCALE_FEATURE_ENABLED, value)
        _featureEnabled.value = enabled
        if (!enabled) {
            val hadActiveTailscale = save(TailscaleSetting.Enabled, "false")
            if (hadActiveTailscale || vpnStatus.value.standaloneTailscale) stopTailscaleSession()
        }
    }

    private fun stopTailscaleSession() {
        val status = vpnStatus.value
        if (status.standaloneTailscale || !serviceController.hasStartableSession()) {
            if (status.state == ProxyState.Running || status.state == ProxyState.Starting || status.state == ProxyState.Stopping) {
                serviceController.stop()
            }
        } else {
            serviceController.restartWhenReady()
        }
    }

    internal fun signOut(onResult: (Boolean) -> Unit) {
        if (_signingOut.value) return
        _signingOut.value = true
        viewModelScope.launch {
            try {
                val signedOut = serviceController.signOutTailscale()
                if (signedOut) _hasSavedIdentity.value = false
                reload()
                onResult(signedOut)
            } finally {
                _signingOut.value = false
            }
        }
    }

    private fun save(setting: TailscaleSetting, value: String): Boolean {
        if (storage.getString(setting.key, setting.default) == value) return false
        storage.putString(setting.key, value)
        _state.value = _state.value.putting(setting, value)
        return true
    }

    private fun readSettings() = TailscaleSetting.entries.associateWith { setting ->
        storage.getString(setting.key, setting.default)
    }.toPersistentMap()
}

private val dnsLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")

private fun validDnsSuffix(value: String): Boolean {
    if (value.isEmpty()) return true
    val suffix = value.removePrefix(".").removeSuffix(".")
    return suffix.length <= 253 && suffix.split('.').all(dnsLabel::matches)
}

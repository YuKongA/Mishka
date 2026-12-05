package top.yukonga.mishka.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import top.yukonga.mishka.data.repository.OverrideJsonStore
import top.yukonga.mishka.domain.model.ConfigurationOverride
import top.yukonga.mishka.domain.model.parseLoopbackController
import top.yukonga.mishka.domain.model.resolveExternalController

/**
 * ExternalControlScreen 的 ViewModel：mihomo HTTP API 监听地址 + Bearer secret。
 */
class ExternalControlViewModel(
    private val store: OverrideJsonStore,
) : ViewModel() {

    val state: StateFlow<ExternalControlUiState> = store.state
        .map(::uiState)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = uiState(store.state.value),
        )

    private fun uiState(override: ConfigurationOverride) =
        ExternalControlUiState(externalController = override.resolveExternalController(), secret = override.secret)

    fun setExternalController(value: String?): Boolean {
        val address = if (value.isNullOrBlank()) null else parseLoopbackController(value) ?: return false
        store.update { it.copy(externalController = address) }
        return true
    }

    fun setSecret(value: String?) {
        store.update { it.copy(secret = value) }
    }
}

@Immutable
data class ExternalControlUiState(
    val externalController: String,
    val secret: String? = null,
)

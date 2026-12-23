package top.yukonga.mishka.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import top.yukonga.mishka.platform.AppFunctionsController
import top.yukonga.mishka.platform.ExternalControlPolicy
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys

/**
 * AutomationScreen 的 ViewModel：外部 intent 控制与 Android AppFunctions 开关。
 *
 * intent 控制经 [ExternalControlPolicy] 与 [StorageKeys.EXTERNAL_CONTROL_ALLOWED]，
 * AppFunctions 经 [AppFunctionsController] 同步本地偏好与系统索引状态。
 */
class AutomationViewModel(
    private val storage: PlatformStorage,
    private val appFunctionsController: AppFunctionsController,
) : ViewModel() {

    private val _state = MutableStateFlow(
        AutomationUiState(
            allowed = ExternalControlPolicy.isAllowed(storage),
            appFunctionsSupported = appFunctionsController.isSupported,
            appFunctionsEnabled = appFunctionsController.isEnabled(),
        )
    )
    val state: StateFlow<AutomationUiState> = _state.asStateFlow()

    fun setAllowed(allowed: Boolean) {
        storage.putString(StorageKeys.EXTERNAL_CONTROL_ALLOWED, allowed.toString())
        _state.update { it.copy(allowed = allowed) }
    }

    fun setAppFunctionsEnabled(enabled: Boolean) {
        appFunctionsController.setEnabled(enabled)
        _state.update { it.copy(appFunctionsEnabled = enabled) }
    }
}

@Immutable
data class AutomationUiState(
    val allowed: Boolean = false,
    val appFunctionsSupported: Boolean = false,
    val appFunctionsEnabled: Boolean = false,
)

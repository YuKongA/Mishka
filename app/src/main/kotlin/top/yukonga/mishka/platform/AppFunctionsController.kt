package top.yukonga.mishka.platform

import android.os.Build
import android.util.Log
import androidx.appfunctions.AppFunctionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.yukonga.mishka.appfunctions.MishkaAppFunctionService

/**
 * Android AppFunctions 总开关与系统状态同步器。
 *
 * 默认关闭：全部 `@AppFunctionDeclaration` 静态声明为 `isEnabled = false`，同时服务入口在运行时
 * 复核 [StorageKeys.APP_FUNCTIONS_ENABLED]，即使系统索引尚未同步完成或被外部改写也会立即拒绝调用。
 */
class AppFunctionsController(
    private val context: PlatformContext,
    private val storage: PlatformStorage,
    private val appScope: CoroutineScope,
) {
    private val syncMutex = Mutex()

    val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= MIN_APP_FUNCTIONS_SDK

    fun isEnabled(): Boolean = isEnabled(storage)

    fun setEnabled(enabled: Boolean) {
        storage.putString(StorageKeys.APP_FUNCTIONS_ENABLED, enabled.toString())
        syncEnabledState()
    }

    /**
     * 将系统 [AppFunctionManager] 中各函数的启用态与本地偏好对齐。
     * 锁内重读最新偏好，确保连续拨动开关或备份恢复后收敛到最终状态。
     */
    fun syncEnabledState() {
        if (!isSupported) return
        appScope.launch(Dispatchers.IO) {
            syncMutex.withLock {
                val enabled = isEnabled()
                val manager = AppFunctionManager.getInstance(context) ?: return@withLock
                val targetState = if (enabled) {
                    AppFunctionManager.APP_FUNCTION_STATE_ENABLED
                } else {
                    AppFunctionManager.APP_FUNCTION_STATE_DISABLED
                }
                for (functionId in ALL_FUNCTION_IDS) {
                    try {
                        manager.setAppFunctionEnabled(functionId, targetState)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to sync AppFunction state ($functionId -> $enabled)", e)
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "AppFunctionsController"
        private const val MIN_APP_FUNCTIONS_SDK = 36

        // 编译期内联的字符串常量，Android 15 及以下不触发 MishkaAppFunctionService 类加载。
        private val ALL_FUNCTION_IDS = listOf(
            MishkaAppFunctionService.FUNCTION_ID_GET_PROXY_STATUS,
            MishkaAppFunctionService.FUNCTION_ID_START_PROXY,
            MishkaAppFunctionService.FUNCTION_ID_STOP_PROXY,
            MishkaAppFunctionService.FUNCTION_ID_SET_ROUTING_MODE,
            MishkaAppFunctionService.FUNCTION_ID_GET_APP_PROXY_CONFIG,
            MishkaAppFunctionService.FUNCTION_ID_LIST_PROXYABLE_APPS,
            MishkaAppFunctionService.FUNCTION_ID_SET_APP_PROXY_CONFIG,
            MishkaAppFunctionService.FUNCTION_ID_LIST_PROXY_GROUPS,
            MishkaAppFunctionService.FUNCTION_ID_SELECT_PROXY_NODE,
            MishkaAppFunctionService.FUNCTION_ID_TEST_PROXY_GROUP_LATENCY,
            MishkaAppFunctionService.FUNCTION_ID_LIST_SUBSCRIPTIONS,
            MishkaAppFunctionService.FUNCTION_ID_SWITCH_SUBSCRIPTION,
            MishkaAppFunctionService.FUNCTION_ID_UPDATE_SUBSCRIPTION,
            MishkaAppFunctionService.FUNCTION_ID_SAVE_SUBSCRIPTION,
            MishkaAppFunctionService.FUNCTION_ID_DELETE_SUBSCRIPTION,
            MishkaAppFunctionService.FUNCTION_ID_LIST_ACTIVE_CONNECTIONS,
            MishkaAppFunctionService.FUNCTION_ID_CLOSE_CONNECTIONS,
            MishkaAppFunctionService.FUNCTION_ID_QUERY_DNS,
            MishkaAppFunctionService.FUNCTION_ID_LIST_RULES,
            MishkaAppFunctionService.FUNCTION_ID_UPDATE_PROVIDERS,
            MishkaAppFunctionService.FUNCTION_ID_GET_RECENT_LOGS,
            MishkaAppFunctionService.FUNCTION_ID_GET_TAILSCALE_STATUS,
            MishkaAppFunctionService.FUNCTION_ID_LIST_TAILSCALE_DEVICES,
            MishkaAppFunctionService.FUNCTION_ID_PROBE_TAILSCALE_DEVICE,
            MishkaAppFunctionService.FUNCTION_ID_SET_TAILSCALE_ENABLED,
            MishkaAppFunctionService.FUNCTION_ID_SET_TAILSCALE_ROUTING,
        )

        fun isEnabled(storage: PlatformStorage): Boolean =
            storage.getString(StorageKeys.APP_FUNCTIONS_ENABLED, "false") == "true"
    }
}

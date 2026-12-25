package top.yukonga.mishka.ui.screen.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.mishka.BuildConfig
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.BootStartManager
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.CardItem
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.PageBackdropBox
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.component.groupedCardItems
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.navigation.Route
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 0.dp,
    selectedRoute: Route? = null,
    onNavigateVpnSettings: () -> Unit = {},
    onNavigateNetworkSettings: () -> Unit = {},
    onNavigateMetaSettings: () -> Unit = {},
    onNavigateExternalControl: () -> Unit = {},
    onNavigateAutomation: () -> Unit = {},
    onNavigateAppProxy: () -> Unit = {},
    onNavigateWifiPolicy: () -> Unit = {},
    onNavigateThemeSettings: () -> Unit = {},
    onNavigateFileManager: () -> Unit = {},
    onNavigateBackup: () -> Unit = {},
    onNavigateAbout: () -> Unit = {},
    bootStartManager: BootStartManager? = null,
    storage: PlatformStorage? = null,
    onHideTaskCardChange: ((Boolean) -> Unit)? = null,
    tailscaleEnabled: Boolean = false,
    onTailscaleEnabledChange: (Boolean) -> Unit = {},
) {
    val scrollBehavior = MiuixScrollBehavior()
    var isAutoStartEnabled by remember {
        mutableStateOf(bootStartManager?.isEnabled() ?: false)
    }
    var isAutoConnectEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.AUTO_CONNECT_ON_LAUNCH, "false") == "true")
    }
    var isDynamicNotificationEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.DYNAMIC_NOTIFICATION, "true") != "false")
    }
    var isUpdateViaProxyEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY, "true") != "false")
    }
    var isRestartAfterUpdateEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.RESTART_AFTER_PROFILE_UPDATE, "true") != "false")
    }
    var isHideTaskCardEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.HIDE_TASK_CARD, "false") == "true")
    }
    val backdrop = rememberBlurBackdrop()
    val blurActive = backdrop != null

    Scaffold(
        modifier = modifier,
        topBar = {
            BlurredBar(backdrop = backdrop, blurActive = blurActive) {
                AdaptiveTopAppBar(
                    title = stringResource(R.string.settings_title),
                    scrollBehavior = scrollBehavior,
                )
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                .horizontalCutoutPadding()
                .semantics { testTagsAsResourceId = true }
                .testTag("settings_list")
                .scrollEndHaptic()
                .overScrollVertical(scrollBehavior)
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding(),
                bottom = bottomPadding,
            ),
        ) {
            item {
                SmallTitle(text = stringResource(R.string.settings_network))
            }
            groupedCardItems(
                keyPrefix = "settings_network",
                items = buildList {
                    add(CardItem("vpnSettings") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_vpn_settings),
                            summary = stringResource(R.string.settings_vpn_summary),
                            onClick = onNavigateVpnSettings,
                            holdDownState = selectedRoute is Route.VpnSettings,
                        )
                    })
                    add(CardItem("override") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_override_settings),
                            summary = stringResource(R.string.settings_override_summary),
                            onClick = onNavigateNetworkSettings,
                            holdDownState = selectedRoute is Route.NetworkSettings,
                        )
                    })
                    add(CardItem("meta") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_meta_settings),
                            summary = stringResource(R.string.settings_meta_summary),
                            onClick = onNavigateMetaSettings,
                            holdDownState = selectedRoute is Route.MetaSettings,
                        )
                    })
                    add(CardItem("externalControl") {
                        ArrowPreference(
                            title = stringResource(R.string.external_control_title),
                            summary = stringResource(R.string.settings_external_control_summary),
                            onClick = onNavigateExternalControl,
                            holdDownState = selectedRoute is Route.ExternalControl,
                        )
                    })
                    add(CardItem("automation") {
                        ArrowPreference(
                            title = stringResource(R.string.automation_title),
                            summary = stringResource(R.string.settings_automation_summary),
                            onClick = onNavigateAutomation,
                            holdDownState = selectedRoute is Route.Automation,
                        )
                    })
                    add(CardItem("appProxy") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_app_proxy),
                            summary = stringResource(R.string.settings_app_proxy_summary),
                            onClick = onNavigateAppProxy,
                            holdDownState = selectedRoute is Route.AppProxy,
                        )
                    })
                    add(CardItem("wifiPolicy") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_wifi_policy),
                            summary = stringResource(R.string.settings_wifi_policy_summary),
                            onClick = onNavigateWifiPolicy,
                            holdDownState = selectedRoute is Route.WifiPolicy,
                        )
                    })
                    add(CardItem("fileManager") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_file_manager),
                            summary = stringResource(R.string.settings_file_manager_summary),
                            onClick = onNavigateFileManager,
                            holdDownState = selectedRoute is Route.FileManager || selectedRoute is Route.FileManagerEditor,
                        )
                    })
                    add(CardItem("backup") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_backup),
                            summary = stringResource(R.string.settings_backup_summary),
                            onClick = onNavigateBackup,
                            holdDownState = selectedRoute is Route.BackupRestore,
                        )
                    })
                },
            )
            item {
                SmallTitle(text = stringResource(R.string.settings_general))
            }
            groupedCardItems(
                keyPrefix = "settings_general",
                outerBottomPadding = 12.dp,
                items = buildList {
                    add(CardItem("tailscale") {
                        SwitchPreference(
                            title = stringResource(R.string.tailscale_settings_title),
                            summary = stringResource(R.string.settings_tailscale_summary),
                            checked = tailscaleEnabled,
                            onCheckedChange = onTailscaleEnabledChange,
                        )
                    })
                    if (onHideTaskCardChange != null) {
                        add(CardItem("hideTaskCard") {
                            SwitchPreference(
                                title = stringResource(R.string.settings_hide_task_card),
                                summary = stringResource(R.string.settings_hide_task_card_summary),
                                checked = isHideTaskCardEnabled,
                                onCheckedChange = { checked ->
                                    storage?.putString(StorageKeys.HIDE_TASK_CARD, if (checked) "true" else "false")
                                    isHideTaskCardEnabled = checked
                                    onHideTaskCardChange(checked)
                                },
                            )
                        })
                    }
                    add(CardItem("dynamicNotification") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_dynamic_notification),
                            summary = stringResource(R.string.settings_dynamic_notification_summary),
                            checked = isDynamicNotificationEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(StorageKeys.DYNAMIC_NOTIFICATION, if (checked) "true" else "false")
                                isDynamicNotificationEnabled = checked
                                ProxyServiceBridge.requestNotificationRefresh()
                            },
                        )
                    })
                    add(CardItem("subscriptionViaProxy") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_subscription_via_proxy),
                            summary = stringResource(R.string.settings_subscription_via_proxy_summary),
                            checked = isUpdateViaProxyEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY, if (checked) "true" else "false")
                                isUpdateViaProxyEnabled = checked
                            },
                        )
                    })
                    add(CardItem("restartAfterUpdate") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_restart_after_update),
                            summary = stringResource(R.string.settings_restart_after_update_summary),
                            checked = isRestartAfterUpdateEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(
                                    StorageKeys.RESTART_AFTER_PROFILE_UPDATE,
                                    if (checked) "true" else "false",
                                )
                                isRestartAfterUpdateEnabled = checked
                            },
                        )
                    })
                    add(CardItem("autoConnect") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_auto_connect),
                            summary = stringResource(R.string.settings_auto_connect_summary),
                            checked = isAutoConnectEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(StorageKeys.AUTO_CONNECT_ON_LAUNCH, if (checked) "true" else "false")
                                isAutoConnectEnabled = checked
                            },
                        )
                    })
                    if (bootStartManager != null) {
                        add(CardItem("autoRestart") {
                            SwitchPreference(
                                title = stringResource(R.string.settings_auto_restart),
                                summary = stringResource(R.string.settings_auto_restart_summary),
                                checked = isAutoStartEnabled,
                                onCheckedChange = { checked ->
                                    bootStartManager.setEnabled(checked)
                                    isAutoStartEnabled = checked
                                },
                            )
                        })
                    }
                    add(CardItem("theme") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_theme_title),
                            summary = stringResource(R.string.settings_theme_summary),
                            onClick = onNavigateThemeSettings,
                            holdDownState = selectedRoute is Route.ThemeSettings,
                        )
                    })
                    add(CardItem("about") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_about),
                            summary = "Mishka v${BuildConfig.VERSION_NAME}",
                            onClick = onNavigateAbout,
                            holdDownState = selectedRoute is Route.About,
                        )
                    })
                },
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    MiuixTheme {
        PageBackdropBox {
            SettingsScreen()
        }
    }
}

@Preview(showBackground = true, widthDp = 1280, heightDp = 800)
@Composable
private fun SettingsScreenWidePreview() {
    MiuixTheme {
        PageBackdropBox(modifier = Modifier.fillMaxSize()) {
            Row(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .width(360.dp)
                        .fillMaxHeight(),
                ) {
                    SettingsScreen(selectedRoute = Route.About)
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    AboutScreen(
                        onBack = {},
                        mihomoVersion = "1.19.0",
                        onOpenUrl = {},
                    )
                }
            }
        }
    }
}

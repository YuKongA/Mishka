package top.yukonga.mishka.ui.screen.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableMap
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.showToast
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.BackNavigationIcon
import top.yukonga.mishka.ui.component.CardItem
import top.yukonga.mishka.ui.component.GlassDialogTextButton
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.LocalPageBackdrop
import top.yukonga.mishka.ui.component.blur.PageBackdropBox
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.component.groupedCardItems
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.mishka.viewmodel.TailscaleSetting
import top.yukonga.mishka.viewmodel.TailscaleSettingsViewModel
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

internal fun Context.canUseTailscaleLocalNetwork(): Boolean = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun TailscaleSettingsScreen(viewModel: TailscaleSettingsViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val signingOut by viewModel.signingOut.collectAsStateWithLifecycle()
    val session by viewModel.session.collectAsStateWithLifecycle()
    val hasSavedIdentity by viewModel.hasSavedIdentity.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var localNetworkGranted by remember(context) { mutableStateOf(context.canUseTailscaleLocalNetwork()) }
    val requestLocalNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        localNetworkGranted = granted
    }
    LaunchedEffect(viewModel) { viewModel.reload() }
    LaunchedEffect(viewModel, session.phase, signingOut) { viewModel.refreshSavedIdentity() }
    TailscaleSettingsContent(
        state = state,
        signingOut = signingOut,
        hasSavedIdentity = hasSavedIdentity == true,
        onChange = viewModel::update,
        onSignOut = {
            val appContext = context.applicationContext
            viewModel.signOut { success ->
                val message = if (success) R.string.tailscale_signed_out else R.string.tailscale_sign_out_failed
                showToast(appContext.getString(message), long = !success)
            }
        },
        onBack = onBack,
        onRequestLocalNetwork = if (localNetworkGranted) null else {
            { requestLocalNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }
        },
    )
}

private val PasswordMaskTransformation = OutputTransformation { replace(0, length, "•".repeat(length)) }

private data class TailscaleTextEdit(
    val setting: TailscaleSetting,
    val title: String,
    val summary: String,
    val textState: TextFieldState,
)

@Composable
private fun TailscaleSettingsContent(
    state: ImmutableMap<TailscaleSetting, String>,
    signingOut: Boolean,
    hasSavedIdentity: Boolean,
    onChange: (TailscaleSetting, String) -> Int?,
    onSignOut: () -> Unit,
    onBack: () -> Unit,
    onRequestLocalNetwork: (() -> Unit)?,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()
    var editing by remember { mutableStateOf<TailscaleTextEdit?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var showSignOut by remember { mutableStateOf(false) }
    var editError by remember(editing) { mutableStateOf<Int?>(null) }
    LaunchedEffect(hasSavedIdentity) {
        if (!hasSavedIdentity) showSignOut = false
    }

    fun switch(setting: TailscaleSetting, title: Int, summary: Int) = CardItem(setting.name) {
        SwitchPreference(
            title = stringResource(title),
            summary = stringResource(summary),
            checked = (state[setting] ?: setting.default) == "true",
            enabled = !signingOut,
            onCheckedChange = { checked ->
                val _ = onChange(setting, checked.toString())
            },
        )
    }

    fun text(setting: TailscaleSetting, title: Int, summary: Int, emptySummary: Int = summary) = CardItem(setting.name) {
        val label = stringResource(title)
        val description = stringResource(summary)
        val value = state[setting] ?: setting.default
        ArrowPreference(
            title = label,
            summary = when {
                value.isBlank() -> if (emptySummary == summary) description else stringResource(emptySummary)
                setting == TailscaleSetting.AuthKey -> stringResource(R.string.tailscale_auth_key_configured)
                setting == TailscaleSetting.Routes -> value.lines().joinToString(", ")
                else -> value
            },
            enabled = !signingOut,
            holdDownState = showEditor && editing?.setting == setting,
            onClick = {
                editing = TailscaleTextEdit(setting, label, description, TextFieldState(value))
                showEditor = true
            },
        )
    }

    PageBackdropBox(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                BlurredBar(backdrop = backdrop, blurActive = backdrop != null) {
                    AdaptiveTopAppBar(
                        title = stringResource(R.string.tailscale_configuration),
                        scrollBehavior = scrollBehavior,
                        navigationIcon = { BackNavigationIcon(onBack) },
                    )
                }
            },
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .horizontalCutoutPadding()
                    .scrollEndHaptic()
                    .overScrollVertical(scrollBehavior)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(top = innerPadding.calculateTopPadding()),
            ) {
                item(key = "tailnetAccessTitle") { SmallTitle(text = stringResource(R.string.tailscale_access)) }
                groupedCardItems(
                    keyPrefix = "tailnetAccess",
                    items = listOf(
                        switch(TailscaleSetting.Only, R.string.tailscale_only, R.string.tailscale_only_summary),
                        text(TailscaleSetting.Routes, R.string.tailscale_routes, R.string.tailscale_routes_summary, R.string.tailscale_routes_hint),
                        switch(TailscaleSetting.AcceptRoutes, R.string.tailscale_accept_routes, R.string.tailscale_accept_routes_summary),
                    ),
                )
                item(key = "tailscaleIdentityTitle") { SmallTitle(text = stringResource(R.string.tailscale_identity)) }
                groupedCardItems(
                    keyPrefix = "tailscaleIdentity",
                    items = listOfNotNull(
                        text(TailscaleSetting.AuthKey, R.string.tailscale_auth_key, R.string.tailscale_auth_key_summary),
                        text(TailscaleSetting.Hostname, R.string.tailscale_hostname, R.string.tailscale_hostname_summary),
                        text(TailscaleSetting.ControlUrl, R.string.tailscale_control_url, R.string.tailscale_control_url_summary),
                        if (hasSavedIdentity) CardItem("signOut") {
                            ArrowPreference(
                                title = stringResource(R.string.tailscale_sign_out),
                                summary = stringResource(if (signingOut) R.string.tailscale_signing_out else R.string.tailscale_sign_out_summary),
                                enabled = !signingOut,
                                holdDownState = showSignOut,
                                onClick = { showSignOut = true },
                            )
                        } else null,
                    ),
                )
                item(key = "tailscaleRoutingTitle") { SmallTitle(text = stringResource(R.string.tailscale_routing)) }
                groupedCardItems(
                    keyPrefix = "tailscaleRouting",
                    outerBottomPadding = 0.dp,
                    items = listOfNotNull(
                        text(TailscaleSetting.ExitNode, R.string.tailscale_exit_node, R.string.tailscale_exit_node_summary),
                        switch(TailscaleSetting.ExitNodeAllowLan, R.string.tailscale_exit_node_lan, R.string.tailscale_exit_node_lan_summary),
                        text(TailscaleSetting.MagicDnsSuffix, R.string.tailscale_magic_dns, R.string.tailscale_magic_dns_summary),
                        switch(TailscaleSetting.Udp, R.string.tailscale_udp, R.string.tailscale_udp_summary),
                        onRequestLocalNetwork?.let { request ->
                            CardItem("localNetworkPermission") {
                                ArrowPreference(
                                    title = stringResource(R.string.tailscale_local_network),
                                    summary = stringResource(R.string.tailscale_local_network_summary),
                                    onClick = request,
                                )
                            }
                        },
                    ),
                )
                item { Spacer(Modifier.navigationBarsPadding().height(24.dp)) }
            }
        }

        GlassDialog(
            show = showSignOut && hasSavedIdentity,
            backdrop = LocalPageBackdrop.current,
            title = stringResource(R.string.tailscale_sign_out_title),
            summary = stringResource(R.string.tailscale_sign_out_confirm),
            onDismissRequest = { showSignOut = false },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassDialogTextButton(
                    text = stringResource(R.string.common_cancel),
                    modifier = Modifier.weight(1f),
                    onClick = { showSignOut = false },
                )
                GlassDialogTextButton(
                    text = stringResource(R.string.tailscale_sign_out),
                    modifier = Modifier.weight(1f),
                    role = GlassDialogButtonRole.Primary,
                    onClick = {
                        showSignOut = false
                        onSignOut()
                    },
                )
            }
        }

        editing?.let { edit ->
            key(edit) {
                val isAuthKey = edit.setting == TailscaleSetting.AuthKey
                val isRoutes = edit.setting == TailscaleSetting.Routes
                GlassDialog(
                    show = showEditor,
                    backdrop = LocalPageBackdrop.current,
                    title = edit.title,
                    summary = edit.summary,
                    onDismissRequest = { showEditor = false },
                    onDismissFinished = { if (editing === edit && !showEditor) editing = null },
                ) {
                    GlassTextField(
                        state = edit.textState,
                        modifier = Modifier.fillMaxWidth(),
                        label = stringResource(if (isRoutes) R.string.network_one_per_line else R.string.network_input_value),
                        keyboardOptions = if (isAuthKey) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
                        lineLimits = if (isRoutes) TextFieldLineLimits.MultiLine(maxHeightInLines = 5) else TextFieldLineLimits.SingleLine,
                        outputTransformation = if (isAuthKey) PasswordMaskTransformation else null,
                    )
                    editError?.let { error ->
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(error), color = MiuixTheme.colorScheme.error)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlassDialogTextButton(
                            text = stringResource(R.string.common_cancel),
                            modifier = Modifier.weight(1f),
                            onClick = { showEditor = false },
                        )
                        GlassDialogTextButton(
                            text = stringResource(R.string.common_save),
                            modifier = Modifier.weight(1f),
                            role = GlassDialogButtonRole.Primary,
                            onClick = {
                                val error = onChange(edit.setting, edit.textState.text.toString())
                                editError = error
                                if (error == null) showEditor = false
                            },
                        )
                    }
                }
            }
        }
    }
}


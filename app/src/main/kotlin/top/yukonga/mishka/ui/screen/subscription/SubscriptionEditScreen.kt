package top.yukonga.mishka.ui.screen.subscription

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.mishka.R
import top.yukonga.mishka.domain.model.ProfileType
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.BackNavigationIcon
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.PageBackdropBox
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.mishka.viewmodel.SubscriptionViewModel
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 订阅编辑页面 —— 编辑名称、URL、自动更新间隔
 */
@Composable
fun SubscriptionEditScreen(
    uuid: String,
    viewModel: SubscriptionViewModel,
    onBack: () -> Unit = {},
    onSaved: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val subscription = uiState.subscriptions.find { it.id == uuid }
    val scrollBehavior = MiuixScrollBehavior()

    val nameState = key(uuid) { rememberTextFieldState(initialText = subscription?.name ?: "") }
    val urlState = key(uuid) { rememberTextFieldState(initialText = subscription?.url ?: "") }
    val userAgentState = key(uuid) { rememberTextFieldState(initialText = subscription?.userAgent ?: "") }
    val ageSecretKeyState = key(uuid) { rememberTextFieldState(initialText = subscription?.ageSecretKey ?: "") }
    val storedIntervalText = formatSubscriptionInterval(subscription?.interval ?: 0L)
    val intervalState = key(uuid) { rememberTextFieldState(initialText = storedIntervalText) }
    val name = nameState.text.toString()
    val url = urlState.text.toString()
    val userAgent = userAgentState.text.toString()
    val ageSecretKey = ageSecretKeyState.text.toString()
    val intervalMinutes = intervalState.text.toString()

    if (subscription == null) {
        onBack()
        return
    }

    val isFile = subscription.type == ProfileType.File
    val isIntervalValid = isFile || parseSubscriptionInterval(intervalMinutes) != null
    var saveError by rememberSaveable(uuid) { mutableStateOf("") }
    val error = if (isIntervalValid) saveError else stringResource(
        R.string.subscription_auto_update_invalid,
        MIN_SUBSCRIPTION_INTERVAL_MINUTES,
        MAX_SUBSCRIPTION_INTERVAL_MINUTES,
    )
    val hasChanges = name != subscription.name ||
            url != subscription.url ||
            userAgent.trim() != subscription.userAgent ||
            ageSecretKey.trim() != subscription.ageSecretKey ||
            (!isFile && intervalMinutes != storedIntervalText)

    val backdrop = rememberBlurBackdrop()
    val blurActive = backdrop != null

    PageBackdropBox {
        Scaffold(
            topBar = {
                BlurredBar(backdrop = backdrop, blurActive = blurActive) {
                    AdaptiveTopAppBar(
                        title = stringResource(R.string.subscription_edit),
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
                contentPadding = PaddingValues(
                    top = innerPadding.calculateTopPadding(),
                ),
            ) {
                item {
                    SmallTitle(text = stringResource(R.string.subscription_config_name))
                    TextField(
                        state = nameState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 6.dp),
                    )
                    if (!isFile) {
                        SmallTitle(text = stringResource(R.string.subscription_sub_url))
                        TextField(
                            state = urlState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 6.dp),
                        )
                        SmallTitle(text = stringResource(R.string.subscription_user_agent))
                        TextField(
                            state = userAgentState,
                            label = stringResource(R.string.subscription_user_agent_placeholder),
                            useLabelAsPlaceholder = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 6.dp),
                        )
                        SmallTitle(text = stringResource(R.string.subscription_age_secret_key))
                        TextField(
                            state = ageSecretKeyState,
                            label = stringResource(R.string.subscription_age_secret_key_placeholder),
                            useLabelAsPlaceholder = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 6.dp),
                        )
                        SmallTitle(text = stringResource(R.string.subscription_auto_update))
                        TextField(
                            state = intervalState,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = stringResource(R.string.subscription_auto_update_placeholder),
                            useLabelAsPlaceholder = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 6.dp),
                        )
                    }
                }

                if (error.isNotEmpty()) {
                    item(key = "error") {
                        SubscriptionErrorCard(
                            message = error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
                        )
                    }
                }

                item {
                    TextButton(
                        text = stringResource(R.string.common_save),
                        onClick = save@{
                            val intervalMs = if (isFile) subscription.interval else {
                                parseSubscriptionInterval(intervalState.text) ?: return@save
                            }
                            viewModel.editSubscription(
                                uuid = uuid,
                                name = name,
                                source = url,
                                interval = intervalMs,
                                userAgent = userAgent.trim(),
                                ageSecretKey = ageSecretKey.trim(),
                                onError = { saveError = it },
                                onComplete = onSaved,
                            )
                        },
                        enabled = hasChanges && isIntervalValid && !uiState.isLoading && name.isNotBlank(),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    )
                }

                item(key = "bottom_spacer") {
                    Spacer(
                        Modifier
                            .height(24.dp)
                            .navigationBarsPadding()
                    )
                }
            }
        }
    }
}

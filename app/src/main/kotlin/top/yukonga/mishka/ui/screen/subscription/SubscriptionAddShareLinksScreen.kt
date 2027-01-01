package top.yukonga.mishka.ui.screen.subscription

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.mishka.R
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.BackNavigationIcon
import top.yukonga.mishka.ui.component.HintCard
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.PageBackdropBox
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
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

@Composable
fun SubscriptionAddShareLinksScreen(
    viewModel: SubscriptionViewModel,
    initialText: String = "",
    onBack: () -> Unit = {},
    onSaved: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scrollBehavior = MiuixScrollBehavior()
    val nameState = rememberTextFieldState()
    val linksState = rememberTextFieldState(initialText = initialText)
    var importError by rememberSaveable { mutableStateOf("") }
    val backdrop = rememberBlurBackdrop()

    PageBackdropBox {
        Scaffold(
            topBar = {
                BlurredBar(backdrop = backdrop, blurActive = backdrop != null) {
                    AdaptiveTopAppBar(
                        title = stringResource(R.string.share_link_import_title),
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
                item(key = "hint") {
                    HintCard(
                        text = stringResource(R.string.share_link_import_hint),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                item(key = "name_title") { SmallTitle(text = stringResource(R.string.subscription_name)) }
                item(key = "name_field") {
                    TextField(
                        state = nameState,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp),
                        label = stringResource(R.string.share_link_name_placeholder),
                        useLabelAsPlaceholder = true,
                    )
                }
                item(key = "links_title") { SmallTitle(text = stringResource(R.string.share_link_text_label)) }
                item(key = "links_field") {
                    TextField(
                        state = linksState,
                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 8),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
                        label = stringResource(R.string.share_link_text_placeholder),
                        useLabelAsPlaceholder = true,
                    )
                }
                item(key = "save") {
                    TextButton(
                        text = stringResource(R.string.share_link_import_button),
                        onClick = {
                            viewModel.addFromShareLinks(
                                name = nameState.text.toString(),
                                text = linksState.text.toString(),
                                onError = { importError = it },
                                onComplete = onSaved,
                            )
                        },
                        enabled = linksState.text.isNotBlank() && !uiState.isLoading,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
                if (importError.isNotEmpty()) {
                    item(key = "error") {
                        SubscriptionErrorCard(
                            message = importError,
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                        )
                    }
                }
                item(key = "bottom_spacer") { Spacer(Modifier.height(24.dp).navigationBarsPadding()) }
            }
        }
        ImportProgressDialog(
            show = uiState.isLoading,
            step = uiState.importProgress?.let { importStepLabel(it) } ?: stringResource(R.string.common_processing),
            onCancel = { viewModel.cancelCurrentUpdate() },
        )
    }
}

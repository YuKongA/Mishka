package top.yukonga.mishka.ui.screen.settings

import android.annotation.SuppressLint
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.showToast
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.BackNavigationIcon
import top.yukonga.mishka.ui.component.TopBarIconButton
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.theme.LocalAppDarkMode
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.mishka.util.describe
import top.yukonga.mishka.viewmodel.SubscriptionViewModel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.scripta.editor.CodeEditor
import top.yukonga.scripta.editor.EditorColors
import top.yukonga.scripta.editor.EditorLanguage
import top.yukonga.scripta.editor.rememberCodeEditorController
import top.yukonga.miuix.kmp.icon.glass.Ok as GlassOk

@SuppressLint("LocalContextGetResourceValueCall")
@Composable
fun FileManagerEditorScreen(
    uuid: String,
    relativePath: String,
    subscriptionViewModel: SubscriptionViewModel? = null,
    onBack: () -> Unit = {},
) {
    val fileManager = subscriptionViewModel?.fileManager
    val controller = rememberCodeEditorController()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var isSaving by remember { mutableStateOf(false) }
    var loaded by remember(uuid, relativePath, fileManager) { mutableStateOf(false) }

    LaunchedEffect(uuid, relativePath, fileManager) {
        if (fileManager == null) return@LaunchedEffect
        try {
            val content = withContext(Dispatchers.IO) { fileManager.readImportedFile(uuid, relativePath) }
            if (content == null) {
                showToast(context.getString(R.string.file_manager_read_failed, relativePath), long = true)
            } else {
                controller.setDocument(content)
                loaded = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showToast(context.getString(R.string.file_manager_read_failed, e.describe()), long = true)
        }
    }

    val backdrop = rememberBlurBackdrop()
    val blurActive = backdrop != null

    Scaffold(
        topBar = {
            BlurredBar(backdrop = backdrop, blurActive = blurActive) {
                // 编辑屏纵向空间优先，固定小顶栏（编辑器内部滚动不经宿主 nestedScroll，大标题也无法折叠）
                AdaptiveTopAppBar(
                    title = relativePath,
                    expandable = false,
                    navigationIcon = { BackNavigationIcon(onBack) },
                    actions = {
                        val canSave = loaded && controller.isModified && !isSaving
                        TopBarIconButton(
                            enabled = canSave,
                            isLoading = isSaving,
                            glassIcon = MiuixIcons.Glass.GlassOk,
                            contentDescription = stringResource(R.string.file_manager_save),
                            onClick = onSave@{
                                if (subscriptionViewModel == null) return@onSave
                                // 版本号与文本必须同刻捕获：校验期间的继续编辑不能被 markSaved 误吞
                                val version = controller.documentVersion
                                val newContent = controller.getText(controller.lineEnding)
                                isSaving = true
                                scope.launch {
                                    try {
                                        subscriptionViewModel.saveEditedFile(uuid, relativePath, newContent, isYamlPath(relativePath))
                                        controller.markSaved(version)
                                        showToast(context.getString(R.string.file_manager_saved))
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        showToast(context.getString(R.string.file_manager_save_failed, e.describe()), long = true)
                                    } finally {
                                        isSaving = false
                                    }
                                }
                            },
                        )
                    },
                )
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                .horizontalCutoutPadding()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.file_manager_edit_warning),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }

            // 编辑器自行消费底部系统栏 / IME insets，外层不加 imePadding / navigationBarsPadding。
            // 断开 MiuixTheme 全局注入的弹簧越界工厂：编辑器滚动保持硬钳制。
            CompositionLocalProvider(LocalOverscrollFactory provides null) {
                CodeEditor(
                    controller = controller,
                    readOnly = !loaded,
                    language = when {
                        isYamlPath(relativePath) -> EditorLanguage.Yaml
                        isJavaScriptPath(relativePath) -> EditorLanguage.JavaScript
                        else -> EditorLanguage.PlainText
                    },
                    colors = if (LocalAppDarkMode.current) EditorColors.Default else EditorColors.Light,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }
    }
}

private fun isYamlPath(path: String): Boolean =
    path.endsWith(".yaml", ignoreCase = true) || path.endsWith(".yml", ignoreCase = true)

private fun isJavaScriptPath(path: String): Boolean =
    path.endsWith(".js", ignoreCase = true) ||
            path.endsWith(".mjs", ignoreCase = true) ||
            path.endsWith(".cjs", ignoreCase = true)

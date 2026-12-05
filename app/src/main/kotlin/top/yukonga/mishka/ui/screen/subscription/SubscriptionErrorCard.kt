package top.yukonga.mishka.ui.screen.subscription

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun SubscriptionErrorCard(message: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier, insideMargin = PaddingValues(16.dp)) {
        Text(text = message, fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)
    }
}

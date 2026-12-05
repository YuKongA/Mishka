package top.yukonga.mishka.ui.screen.subscription

private const val MILLIS_PER_MINUTE = 60_000L
internal const val MIN_SUBSCRIPTION_INTERVAL_MINUTES = 15L
internal const val MAX_SUBSCRIPTION_INTERVAL_MINUTES = 30L * 24 * 60

internal fun parseSubscriptionInterval(text: CharSequence): Long? {
    val input = text.toString().trim()
    if (input.isEmpty()) return 0L
    val minutes = input.toLongOrNull() ?: return null
    return when (minutes) {
        0L -> 0L
        in MIN_SUBSCRIPTION_INTERVAL_MINUTES..MAX_SUBSCRIPTION_INTERVAL_MINUTES -> minutes * MILLIS_PER_MINUTE
        else -> null
    }
}

internal fun formatSubscriptionInterval(intervalMs: Long): String =
    if (intervalMs > 0) (intervalMs / MILLIS_PER_MINUTE).toString() else ""

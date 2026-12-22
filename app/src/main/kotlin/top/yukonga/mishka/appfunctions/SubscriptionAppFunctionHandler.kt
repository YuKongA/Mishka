package top.yukonga.mishka.appfunctions

import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import top.yukonga.mishka.data.database.ImportedDao
import top.yukonga.mishka.data.database.ImportedEntity
import top.yukonga.mishka.data.repository.ProfileProcessor
import top.yukonga.mishka.domain.model.ProfileType
import top.yukonga.mishka.domain.model.Subscription
import top.yukonga.mishka.domain.repository.SubscriptionRepository
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.util.describe
import java.net.URI

/** 订阅列表、切换、刷新、导入、编辑与删除的 AppFunctions 实现。 */
internal class SubscriptionAppFunctionHandler(
    private val storage: PlatformStorage,
    private val importedDao: ImportedDao,
    private val subscriptionRepository: SubscriptionRepository,
    private val profileProcessor: ProfileProcessor,
    private val serviceController: ProxyServiceController,
) {
    suspend fun listSubscriptions(): List<SubscriptionSummary> = withContext(Dispatchers.IO) {
        loadSnapshot().map { it.toSummary() }
    }

    suspend fun switchSubscription(subscriptionIdOrName: String): ProxyActionResult = withContext(Dispatchers.IO) {
        val target = resolveSubscription(subscriptionIdOrName)
        if (target.isActive) {
            return@withContext ProxyActionResult("unchanged", "Subscription '${target.name}' is already active.", null)
        }
        subscriptionRepository.setActive(target.id)
        val wasActive = serviceController.status.value.state in ACTIVE_STATES
        if (wasActive) {
            serviceController.restartWhenReady(target.id)
        }
        ProxyActionResult(
            state = if (wasActive) "restarting" else "switched",
            message = if (wasActive) {
                "Switched active subscription to '${target.name}' and scheduled proxy restart."
            } else {
                "Switched active subscription to '${target.name}'."
            },
            authorizationIntent = null,
        )
    }

    suspend fun updateSubscription(subscriptionIdOrName: String?): SubscriptionUpdateResult = withContext(Dispatchers.IO) {
        val selector = subscriptionIdOrName?.trim().orEmpty()
        val allSubs = loadSnapshot()
        val targets = when {
            selector.equals("all", ignoreCase = true) ->
                allSubs.filter { it.type == ProfileType.Url && it.url.isNotBlank() }

            selector.isEmpty() -> {
                val active = allSubs.firstOrNull { it.isActive }
                    ?: throw AppFunctionElementNotFoundException("No active subscription profile is selected.")
                listOf(active)
            }

            else -> listOf(resolveSubscription(selector, allSubs))
        }
        if (targets.isEmpty()) {
            throw AppFunctionElementNotFoundException("No URL subscription profiles are available to update.")
        }
        if (targets.size == 1 && (targets.single().type != ProfileType.Url || targets.single().url.isBlank())) {
            throw AppFunctionInvalidArgumentException(
                "Subscription '${targets.single().name}' is a local file profile and cannot be updated from a URL.",
            )
        }

        val updatedIds = mutableListOf<String>()
        val updatedNames = mutableListOf<String>()
        val errors = mutableListOf<String>()
        for (sub in targets) {
            try {
                profileProcessor.update(sub.id)
                updatedIds += sub.id
                updatedNames += sub.name
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                errors += "${sub.name}: ${e.describe()}"
            }
        }

        val activeId = storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "")
        val willRestart = activeId in updatedIds &&
            storage.getString(StorageKeys.RESTART_AFTER_PROFILE_UPDATE, "true") == "true" &&
            serviceController.status.value.state in ACTIVE_STATES
        updatedIds.forEach { serviceController.restartAfterProfileUpdate(it) }

        if (updatedIds.isEmpty() && errors.isNotEmpty()) {
            throw AppFunctionAppUnknownException("Subscription update failed: ${errors.joinToString("; ")}")
        }
        SubscriptionUpdateResult(updatedIds.size, errors.size, updatedNames, errors, willRestart)
    }

    suspend fun saveSubscription(
        subscriptionIdOrName: String?,
        url: String?,
        name: String?,
        updateIntervalMinutes: Long,
        userAgent: String?,
        ageSecretKey: String?,
    ): SubscriptionSummary = withContext(Dispatchers.IO) {
        val selector = subscriptionIdOrName?.trim().orEmpty()
        if (selector.isEmpty()) {
            val cleanUrl = url?.trim().orEmpty()
            validateHttpUrl(cleanUrl)
            val intervalMs = parseIntervalMinutesToMs(
                minutes = if (updateIntervalMinutes < 0L) 0L else updateIntervalMinutes,
            )
            val created = subscriptionRepository.create(
                type = ProfileType.Url,
                name = name?.trim().orEmpty(),
                source = cleanUrl,
                interval = intervalMs,
                userAgent = userAgent?.trim().orEmpty(),
                ageSecretKey = ageSecretKey?.trim().orEmpty(),
            )
            runPendingOrRelease(created.id, "Failed to import subscription") {
                profileProcessor.apply(created.id)
            }
            return@withContext loadFreshSummary(created.id) ?: created.toSummary()
        }

        val target = resolveSubscription(selector)
        val entity = importedDao.queryByUUID(target.id)
            ?: throw AppFunctionElementNotFoundException("Subscription '${target.name}' was not found in database.")
        val newName = name?.trim() ?: entity.name
        val newUrl = url?.trim() ?: entity.source
        if (entity.type == ProfileType.Url && url != null) validateHttpUrl(newUrl)
        val newIntervalMs = if (updateIntervalMinutes < 0L) {
            entity.interval
        } else {
            parseIntervalMinutesToMs(updateIntervalMinutes)
        }
        val newUa = userAgent?.trim() ?: entity.userAgent
        val newAgeKey = ageSecretKey?.trim() ?: entity.ageSecretKey

        subscriptionRepository.patch(entity.uuid, newName, newUrl, newIntervalMs, newUa, newAgeKey)
        runPendingOrRelease(entity.uuid, "Failed to update subscription '${entity.name}'") {
            if (subscriptionRepository.validatePendingForCommit(entity.uuid)) {
                profileProcessor.apply(entity.uuid)
            } else {
                subscriptionRepository.commitPendingProfile(entity.uuid)
            }
        }
        serviceController.restartAfterProfileUpdate(entity.uuid)
        loadFreshSummary(entity.uuid)
            ?: target.copy(name = newName, url = newUrl, interval = newIntervalMs, userAgent = newUa).toSummary()
    }

    suspend fun deleteSubscription(subscriptionIdOrName: String): ProxyActionResult = withContext(Dispatchers.IO) {
        val target = resolveSubscription(subscriptionIdOrName)
        subscriptionRepository.delete(target.id)
        val state = if (target.isActive && serviceController.status.value.state in ACTIVE_STATES) {
            val nextActive = storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "")
            if (nextActive.isNotBlank()) {
                serviceController.restartWhenReady(nextActive)
                "deleted_and_restarting"
            } else {
                serviceController.stop()
                "deleted_and_stopped"
            }
        } else {
            "deleted"
        }
        ProxyActionResult(state, "Deleted subscription '${target.name}'.", null)
    }

    private suspend fun runPendingOrRelease(
        uuid: String,
        failurePrefix: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: CancellationException) {
            releasePendingQuietly(uuid)
            throw e
        } catch (e: Throwable) {
            releasePendingQuietly(uuid)
            throw AppFunctionAppUnknownException("$failurePrefix: ${e.describe()}")
        }
    }

    private suspend fun releasePendingQuietly(uuid: String) {
        withContext(NonCancellable) {
            try {
                subscriptionRepository.release(uuid)
            } catch (_: Throwable) {
                // 失败或取消回滚时清理残留 pending，不覆盖原始异常
            }
        }
    }

    private suspend fun loadFreshSummary(uuid: String): SubscriptionSummary? {
        val entity = importedDao.queryByUUID(uuid) ?: return null
        val activeId = storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "")
        return entity.toSubscription(isActive = entity.uuid == activeId).toSummary()
    }

    private fun parseIntervalMinutesToMs(minutes: Long): Long {
        if (minutes == 0L) return 0L
        if (minutes < MIN_INTERVAL_MINUTES) {
            throw AppFunctionInvalidArgumentException(
                "updateIntervalMinutes must be 0 (disabled) or at least $MIN_INTERVAL_MINUTES minutes.",
            )
        }
        return minutes * MILLIS_PER_MINUTE
    }

    private suspend fun loadSnapshot(): List<Subscription> {
        val inMemory = subscriptionRepository.subscriptions.value
        if (inMemory.isNotEmpty()) return inMemory
        val activeId = storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "")
        return importedDao.queryAll().map { it.toSubscription(isActive = it.uuid == activeId) }
    }

    private suspend fun resolveSubscription(
        idOrName: String,
        cached: List<Subscription>? = null,
    ): Subscription {
        val key = idOrName.trim()
        if (key.isEmpty()) {
            throw AppFunctionInvalidArgumentException("subscriptionIdOrName must be non-empty.")
        }
        val list = cached ?: loadSnapshot()
        list.firstOrNull { it.id == key }?.let { return it }
        val byName = list.filter { it.name.equals(key, ignoreCase = true) }
        return when (byName.size) {
            1 -> byName.single()
            in 2..Int.MAX_VALUE -> throw AppFunctionInvalidArgumentException(
                "Multiple subscriptions match name '$key'. Specify the exact UUID: ${byName.joinToString(", ") { it.id }}.",
            )

            else -> throw AppFunctionElementNotFoundException("Subscription '$key' was not found.")
        }
    }

    private fun validateHttpUrl(url: String) {
        val parsed = runCatching { URI(url) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase()
        if (parsed == null || (scheme != "http" && scheme != "https") || parsed.host.isNullOrBlank()) {
            throw AppFunctionInvalidArgumentException("Subscription URL must be a valid http:// or https:// URL.")
        }
    }

    private fun ImportedEntity.toSubscription(isActive: Boolean): Subscription = Subscription(
        id = uuid,
        name = name,
        type = type,
        url = source,
        userAgent = userAgent,
        ageSecretKey = ageSecretKey,
        interval = interval,
        upload = upload,
        download = download,
        total = total,
        expire = expire,
        updatedAt = createdAt,
        isActive = isActive,
        imported = true,
        pending = false,
    )

    private fun Subscription.toSummary(): SubscriptionSummary = SubscriptionSummary(
        id = id,
        name = name,
        type = type.name.lowercase(),
        isActive = isActive,
        url = url,
        userAgent = userAgent,
        hasAgeSecretKey = ageSecretKey.isNotBlank(),
        updateIntervalMinutes = if (interval > 0L) interval / MILLIS_PER_MINUTE else 0L,
        uploadBytes = upload,
        downloadBytes = download,
        totalBytes = total,
        expireTimestampSec = expire,
        updatedAtMillis = updatedAt,
    )

    private companion object {
        val ACTIVE_STATES = setOf(ProxyState.Running, ProxyState.Starting)
        const val MILLIS_PER_MINUTE = 60_000L
        const val MIN_INTERVAL_MINUTES = 15L
    }
}

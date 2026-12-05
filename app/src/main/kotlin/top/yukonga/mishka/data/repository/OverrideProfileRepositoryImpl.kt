package top.yukonga.mishka.data.repository

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import top.yukonga.mishka.data.store.OverrideProfileStore
import top.yukonga.mishka.data.store.OverrideReplacement
import top.yukonga.mishka.domain.model.OverrideFormat
import top.yukonga.mishka.domain.model.OverrideProfile
import top.yukonga.mishka.domain.model.OverrideSourceType
import top.yukonga.mishka.domain.model.Subscription
import top.yukonga.mishka.domain.model.orderedOverrideIds
import top.yukonga.mishka.domain.repository.OverrideProfileRepository
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

sealed class OverrideInputError(message: String) : Exception(message) {
    class NameRequired : OverrideInputError("empty override name")
    class InvalidUrl : OverrideInputError("override url must start with http:// or https://")
}

class OverrideProfileRepositoryImpl(
    private val store: OverrideProfileStore,
    private val processor: ProfileProcessor,
    private val subscriptions: SubscriptionRepositoryImpl,
    scope: CoroutineScope,
) : OverrideProfileRepository {
    private val lock = Mutex()

    override val profiles: StateFlow<ImmutableList<OverrideProfile>> = store.profiles
        .map { it.toPersistentList() }
        .stateIn(scope, SharingStarted.Eagerly, store.all().toPersistentList())

    override suspend fun isUsedByCurrent(id: String): Boolean =
        subscriptions.loadActiveRuntimeSubscription()?.orderedOverrideIds?.contains(id) == true

    override suspend fun readContent(id: String): String = withContext(Dispatchers.IO) {
        store.find(id)?.let(store::readContent).orEmpty()
    }

    override suspend fun addRemote(name: String, url: String, format: OverrideFormat): OverrideProfile {
        requireName(name); requireUrl(url)
        val content = download(url.trim())
        val profile = newProfile(name, OverrideSourceType.Remote, format, url.trim())
        mutate { subscriptions.withProfileLock { store.save(profile, content) } }
        return profile
    }

    override suspend fun addLocal(name: String, fileName: String, format: OverrideFormat, content: String): OverrideProfile {
        requireName(name)
        val profile = newProfile(name, OverrideSourceType.Local, format, fileName)
        mutate { subscriptions.withProfileLock { store.save(profile, content) } }
        return profile
    }

    override suspend fun addBlank(name: String, format: OverrideFormat): OverrideProfile {
        requireName(name)
        val profile = newProfile(name, OverrideSourceType.Local, format, "")
        mutate { subscriptions.withProfileLock { store.save(profile, "") } }
        return profile
    }

    override suspend fun edit(id: String, name: String, url: String, format: OverrideFormat) = mutate {
        val profile = store.find(id) ?: throw IllegalArgumentException("Override $id not found")
        requireName(name)
        if (profile.isRemote) requireUrl(url)
        val next = profile.copy(
            name = name.trim(),
            sourceLocation = if (profile.isRemote) url.trim() else profile.sourceLocation,
            format = format,
        )
        if (format != profile.format) validateForCurrent(profile, format, null)
        subscriptions.withProfileLock { store.save(next) }
    }

    override suspend fun saveContent(id: String, content: String) = mutate {
        val profile = store.find(id) ?: throw IllegalArgumentException("Override $id not found")
        validateForCurrent(profile, profile.format, content)
        subscriptions.withProfileLock { store.save(profile, content) }
    }

    override suspend fun update(id: String) = withContext(Dispatchers.IO) {
        val profile = store.find(id) ?: throw IllegalArgumentException("Override $id not found")
        require(profile.isRemote) { "Override $id is local" }
        val content = download(profile.sourceLocation)
        mutate {
            val current = store.find(id) ?: return@mutate
            if (current.sourceLocation != profile.sourceLocation) return@mutate
            validateForCurrent(current, current.format, content)
            subscriptions.withProfileLock { store.save(current.copy(lastUpdatedAt = System.currentTimeMillis()), content) }
        }
    }

    override suspend fun delete(id: String) = mutate {
        val current = subscriptions.loadActiveRuntimeSubscription()
        if (current != null && id in current.overrideIds) {
            val candidate = current.copy(
                overrideIds = current.overrideIds.filterNot { it == id }.toPersistentList(),
                overrideSortPreference = current.overrideSortPreference.filterNot { it == id }.toPersistentList(),
            )
            validate(candidate, null)
        }
        subscriptions.removeOverrideReferences(id)
        store.delete(id)
    }

    override suspend fun setSelection(subscriptionId: String, overrideIds: List<String>, sortPreference: List<String>) {
        mutate {
            val subscription = subscriptions.loadRuntimeSubscription(subscriptionId)
                ?: throw IllegalArgumentException("Profile $subscriptionId not found")
            val next =
                subscription.copy(overrideIds = overrideIds.toPersistentList(), overrideSortPreference = sortPreference.toPersistentList())
            validate(next, null)
            subscriptions.setOverrideSelection(subscriptionId, overrideIds, sortPreference)
        }
    }

    private suspend fun mutate(block: suspend () -> Unit) = lock.withLock {
        ProfileProcessor.withProcessLock(block)
    }

    private suspend fun validateForCurrent(profile: OverrideProfile, format: OverrideFormat, content: String?) {
        val current = subscriptions.loadActiveRuntimeSubscription()
            ?.takeIf { profile.id in it.overrideIds } ?: return
        validate(current, OverrideReplacement(profile.id, format, content))
    }

    private suspend fun validate(subscription: Subscription, replacement: OverrideReplacement?) =
        processor.validateOverrides(subscription, replacement)

    private suspend fun download(url: String): String = processor.downloadOverride(url)

    @OptIn(ExperimentalUuidApi::class)
    private fun newProfile(name: String, sourceType: OverrideSourceType, format: OverrideFormat, sourceLocation: String) =
        OverrideProfile(
            id = Uuid.random().toHexString(),
            name = name.trim(),
            sourceType = sourceType,
            format = format,
            sourceLocation = sourceLocation,
            createdAt = System.currentTimeMillis(),
            lastUpdatedAt = System.currentTimeMillis(),
        )

    private fun requireName(name: String) {
        if (name.isBlank()) throw OverrideInputError.NameRequired()
    }

    private fun requireUrl(url: String) {
        val lower = url.trim().lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) throw OverrideInputError.InvalidUrl()
    }
}

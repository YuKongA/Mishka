package top.yukonga.mishka.platform

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal enum class TailscalePhase { Stopped, Connecting, NeedsLogin, Connected, Error }

@Serializable
internal enum class TailscaleExitPhase {
    Inactive,
    @SerialName("pending") Pending,
    @SerialName("active") Active,
    @SerialName("error") Error,
}

@Immutable
@Serializable
internal data class TailscaleExitStatus(
    val phase: TailscaleExitPhase = TailscaleExitPhase.Inactive,
    val node: String? = null,
)

@Immutable
@Serializable
internal data class TailscaleDevice(
    val id: String,
    val name: String,
    val address: String,
    val dnsName: String,
    val os: String,
    val online: Boolean?,
)

@Serializable
private data class TailscaleSnapshot(
    val selfAddress: String = "",
    val devices: List<TailscaleDevice> = emptyList(),
)

@Immutable
internal data class TailscaleStatus(
    val phase: TailscalePhase = TailscalePhase.Stopped,
    val loginUrl: String = "",
    val selfAddress: String = "",
    val devices: ImmutableList<TailscaleDevice>? = null,
    val generation: Long = 0,
)

internal object TailscaleRuntime {
    private val current = MutableStateFlow(TailscaleStatus())
    val state = current.asStateFlow()
    private val currentExit = MutableStateFlow(TailscaleExitStatus())
    val exitState = currentExit.asStateFlow()

    fun update(phase: TailscalePhase, loginUrl: String = "") {
        if (phase == TailscalePhase.Stopped) currentExit.value = TailscaleExitStatus()
        current.update { status ->
            if (phase == TailscalePhase.Connected && status.phase == phase) status
            else TailscaleStatus(
                phase = phase,
                loginUrl = loginUrl,
                generation = if (phase == TailscalePhase.Connected) status.generation + 1 else status.generation,
            )
        }
    }

    fun updateExit(payload: ByteArray) {
        val exit = try {
            Json.decodeFromString<TailscaleExitStatus>(payload.decodeToString())
        } catch (_: SerializationException) {
            return
        }
        currentExit.value = exit
    }

    fun updateDevices(payload: ByteArray?) {
        val owner = current.value
        if (payload == null || owner.phase != TailscalePhase.Connected) return
        val raw = payload.decodeToString()
        val snapshot = try {
            if (raw.trimStart().startsWith("[")) {
                TailscaleSnapshot(devices = Json.decodeFromString<List<TailscaleDevice>>(raw))
            } else {
                Json.decodeFromString<TailscaleSnapshot>(raw)
            }
        } catch (_: SerializationException) {
            return
        }
        val devices = snapshot.devices.toPersistentList()
        current.update { status ->
            if (status.phase == TailscalePhase.Connected && status.generation == owner.generation) {
                status.copy(selfAddress = snapshot.selfAddress, devices = devices)
            } else {
                status
            }
        }
    }
}

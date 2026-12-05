package top.yukonga.mishka.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.isSuccess
import top.yukonga.mishka.data.bridge.CoreFetchResult
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.yukonga.mishka.BuildConfig
import top.yukonga.mishka.data.bridge.MishkaCoreBridge
import top.yukonga.mishka.platform.SystemDnsObserver
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

internal object ProfileProtocol {
    const val START = 1
    const val CANCEL = 2
    const val PROGRESS = 3
    const val DONE = 4
    const val ERROR = 5
    const val ID = "id"
    const val TEXT_LIMIT = 4096
    fun message(kind: Int, id: String, payload: Bundle = Bundle()) = Message.obtain().apply {
        what = kind
        payload.putString(ID, id)
        data = payload
    }
}

/** This private process owns native import globals, never the live VPN, a Room database or a commit. */
class ProfileProcessingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Protects native globals even across service instance replacement in the same worker process.
    private companion object { val nativeLock = Mutex() }

    private val requests = mutableMapOf<String, Job>() // accessed only on main looper
    private val main = Handler(Looper.getMainLooper())
    private val input = Messenger(Handler(Looper.getMainLooper()) { message ->
        val id = message.data.getString(ProfileProtocol.ID) ?: return@Handler true
        when (message.what) {
            ProfileProtocol.START -> start(id, message.data, message.replyTo ?: return@Handler true)
            ProfileProtocol.CANCEL -> requests[id]?.cancel()
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = input.binder

    private fun start(id: String, data: Bundle, reply: Messenger) {
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id || id in requests) return
        val job = scope.async(start = CoroutineStart.LAZY) {
            val result = nativeLock.withLock {
                val stage = ProfileFileOps.profileDir(this@ProfileProcessingService, "processing", id)
                // A restarted main process may reap an abandoned request, but never while Go can write to it.
                FileChannel.open(File(stage, ".mishka/lock").toPath(), WRITE).use { channel ->
                    channel.lock().use {
                        check(File(stage, ".mishka/lock").isFile) { "Profile request was abandoned" }
                        MishkaCoreBridge.init(
                            homeDir = ProfileFileOps.getGeodataDir(this@ProfileProcessingService).absolutePath,
                            userAgent = "ClashMetaForAndroid/${BuildConfig.VERSION_NAME}",
                        )
                        val observer = SystemDnsObserver(this@ProfileProcessingService)
                        MishkaCoreBridge.updateSystemDns(observer.snapshot())
                        coroutineScope {
                            val dns = launch { observer.observe().collect { MishkaCoreBridge.updateSystemDns(it) } }
                            try {
                                if (data.getBoolean("downloadOverride")) {
                                    downloadOverride(stage, data.getString("url").orEmpty(), data.getString("proxy"))
                                    return@coroutineScope CoreFetchResult()
                                }
                                MishkaCoreBridge.fetchAndValid(stage.path, data.getString("url").orEmpty(),
                                    data.getBoolean("force"), data.getString("proxy"), data.getString("ua").orEmpty(),
                                    data.getString("key").orEmpty()) { p ->
                                    reply.send(ProfileProtocol.message(ProfileProtocol.PROGRESS, id, Bundle().apply {
                                        putString("action", p.action.take(ProfileProtocol.TEXT_LIMIT))
                                        putString("name", p.args.firstOrNull()?.take(ProfileProtocol.TEXT_LIMIT))
                                        putInt("current", p.progress)
                                        putInt("max", p.max)
                                    }))
                                }
                            } finally { dns.cancel() }
                        }
                    }
                }
            }
            reply.send(ProfileProtocol.message(ProfileProtocol.DONE, id, Bundle().apply {
                putLong("upload", result.upload)
                putLong("download", result.download)
                putLong("total", result.total)
                putLong("expire", result.expire)
                putString("name", result.fileName.take(ProfileProtocol.TEXT_LIMIT))
            }))
        }
        requests[id] = job
        val death = IBinder.DeathRecipient { job.cancel() }
        job.invokeOnCompletion { error ->
            runCatching { reply.binder.unlinkToDeath(death, 0) }
            if (error != null) runCatching {
                reply.send(ProfileProtocol.message(ProfileProtocol.ERROR, id, Bundle().apply {
                    putString("error", (error.message ?: "Profile request stopped").take(ProfileProtocol.TEXT_LIMIT))
                }))
            }
            main.post { requests.remove(id, job) }
        }
        try {
            reply.binder.linkToDeath(death, 0)
            job.start()
        } catch (_: RemoteException) {
            job.cancel()
        }
    }

    private suspend fun downloadOverride(stage: File, url: String, proxyUrl: String?) {
        HttpClient {
            install(HttpTimeout) { requestTimeoutMillis = 30_000L }
            if (proxyUrl != null) engine { proxy = ProxyBuilder.http(Url(proxyUrl)) }
        }.use { client ->
            val response = client.get(url)
            check(response.status.isSuccess()) { "HTTP ${response.status.value}: ${response.status.description}" }
            File(stage, "content").writeText(response.bodyAsText())
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

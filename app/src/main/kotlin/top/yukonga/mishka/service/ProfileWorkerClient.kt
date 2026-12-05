package top.yukonga.mishka.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import top.yukonga.mishka.data.bridge.CoreFetchProgress
import top.yukonga.mishka.data.bridge.CoreFetchResult
import top.yukonga.mishka.data.bridge.MishkaCoreError
import java.io.File

/** One binding and reply endpoint per staged request. No connection or task is retained after acknowledgement. */
class ProfileWorkerClient(private val context: Context) {
    suspend fun process(
        stage: File, url: String, force: Boolean, profileEgress: String?, userAgent: String,
                        ageSecretKey: String,
                        onProgress: (CoreFetchProgress) -> Unit = {}): CoreFetchResult {
        val id = stage.name
        // Keep Binder a control channel, including when a pasted URL/header is malformed or absurdly long.
        require(url.length.toLong() + (profileEgress?.length ?: 0) + userAgent.length + ageSecretKey.length < 64 * 1024) {
            "Profile request metadata is too large"
        }
        val connected = CompletableDeferred<IBinder>()
        val terminal = CompletableDeferred<CoreFetchResult>()
        val progress = Channel<CoreFetchProgress>(Channel.CONFLATED)
        fun fail(error: Throwable) {
            connected.completeExceptionally(error)
            terminal.completeExceptionally(error)
            progress.close()
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            val b = message.data
            if (b.getString(ProfileProtocol.ID) == id) when (message.what) {
                ProfileProtocol.PROGRESS -> progress.trySend(CoreFetchProgress(
                    b.getString("action").orEmpty(), listOfNotNull(b.getString("name")), b.getInt("current"), b.getInt("max")))
                ProfileProtocol.DONE -> {
                    terminal.complete(CoreFetchResult(
                        upload = b.getLong("upload"),
                        download = b.getLong("download"),
                        total = b.getLong("total"),
                        expire = b.getLong("expire"),
                        fileName = b.getString("name").orEmpty(),
                        updateIntervalMillis = b.getLong("updateIntervalMillis"),
                    ))
                    progress.close()
                }
                ProfileProtocol.ERROR -> fail(MishkaCoreError(b.getString("error") ?: "Profile processing failed"))
            }
            true
        })
        val death = IBinder.DeathRecipient { fail(MishkaCoreError("Profile worker process died")) }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { connected.complete(service) }
            override fun onServiceDisconnected(name: ComponentName) { death.binderDied() }
            override fun onNullBinding(name: ComponentName) { fail(MishkaCoreError("Profile worker binding refused")) }
            override fun onBindingDied(name: ComponentName) { if (!connected.isCompleted) death.binderDied() }
        }
        check(context.bindService(Intent(context, ProfileProcessingService::class.java), connection, Context.BIND_AUTO_CREATE)) {
            "Cannot bind profile worker"
        }
        try {
            val binder = connected.await()
            binder.linkToDeath(death, 0)
            try {
                val worker = Messenger(binder)
                worker.send(ProfileProtocol.message(ProfileProtocol.START, id, Bundle().apply {
                    putString("url", url)
                    putString("profileEgress", profileEgress)
                    putString("ua", userAgent)
                    putString("key", ageSecretKey)
                    putBoolean("force", force)
                }).apply { replyTo = reply })
                try {
                    for (p in progress) onProgress(p)
                    return terminal.await()
                } finally {
                    // Do not release the stage just because the requesting coroutine stopped waiting.
                    if (!terminal.isCompleted) withContext(NonCancellable) {
                        val _ = runCatching { worker.send(ProfileProtocol.message(ProfileProtocol.CANCEL, id)) }
                        terminal.join()
                    }
                }
            } finally {
                val _ = runCatching { binder.unlinkToDeath(death, 0) }
            }
        } finally { context.unbindService(connection) }
    }
}

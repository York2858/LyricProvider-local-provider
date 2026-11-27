package io.github.proify.lyricon.localprovider.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.Messenger
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 播放器进程内的配置订阅端。
 *
 * 向 SystemUI 注册一个 Messenger；注册成功后 SystemUI 立即回送当前配置，
 * 之后配置变化时会继续推送。连接失败按 1s -> 30s 指数退避重试，永不放弃。
 * SystemUI 重启后会广播 [ConfigHubProtocol.ACTION_READY]，播放器收到后立即重连。
 */
internal object ConfigHubClient {
    private const val TAG = "LocalProvider.ConfigHubClient"
    private const val TIMEOUT_MS = 3_000L
    private const val INITIAL_RETRY_MS = 1_000L
    private const val MAX_RETRY_MS = 30_000L

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var messenger: Messenger? = null
    private var appContext: Context? = null
    private var onConfig: ((Bundle) -> Unit)? = null
    private var connected = false
    private var retryDelay = INITIAL_RETRY_MS

    private val timeout = Runnable { onTimeout() }
    private val retry = Runnable { connect() }

    fun start(context: Context, callback: (Bundle) -> Unit) {
        synchronized(lock) {
            if (onConfig != null) return
            appContext = context.applicationContext
            onConfig = callback
        }
        val worker = HandlerThread("local-provider-config-hub").apply { start() }
        val threadHandler = Handler(worker.looper)
        val clientHandler = Handler(worker.looper, object : Handler.Callback {
            override fun handleMessage(msg: Message): Boolean {
                if (msg.what != ConfigHubProtocol.MSG_CONFIG) return false
                val data = msg.data ?: return true
                synchronized(lock) {
                    connected = true
                    retryDelay = INITIAL_RETRY_MS
                    threadHandler.removeCallbacks(timeout)
                    threadHandler.removeCallbacks(retry)
                }
                Log.i(TAG, "config received from systemui")
                runCatching { onConfig?.invoke(Bundle(data)) }
                    .onFailure { Log.w(TAG, "apply config failed: ${it.javaClass.simpleName}") }
                return true
            }
        })
        val localMessenger = Messenger(clientHandler)
        synchronized(lock) {
            thread = worker
            handler = threadHandler
            messenger = localMessenger
        }
        val app = appContext ?: return
        runCatching {
            ContextCompat.registerReceiver(
                app,
                readyReceiver,
                IntentFilter(ConfigHubProtocol.ACTION_READY),
                ContextCompat.RECEIVER_EXPORTED
            )
        }
        connect()
    }

    /** 主动重新注册/请求一次配置（换歌、收到 REFRESH 或配置文件变化时使用）。 */
    fun requestNow() {
        synchronized(lock) {
            if (appContext == null) return
            connected = false
            retryDelay = INITIAL_RETRY_MS
            handler?.removeCallbacks(timeout)
            handler?.removeCallbacks(retry)
        }
        connect()
    }

    private fun connect() {
        val app = synchronized(lock) { appContext } ?: return
        val sender = synchronized(lock) { messenger } ?: return
        val threadHandler = synchronized(lock) { handler } ?: return
        synchronized(lock) {
            threadHandler.removeCallbacks(timeout)
            threadHandler.removeCallbacks(retry)
            threadHandler.postDelayed(timeout, TIMEOUT_MS)
        }
        val intent = Intent(ConfigHubProtocol.ACTION_REGISTER)
            .setPackage(ConfigHubProtocol.SYSTEM_UI_PACKAGE)
            .putExtra(ConfigHubProtocol.EXTRA_MESSENGER, sender)
            .putExtra(ConfigHubProtocol.EXTRA_PACKAGE, app.packageName)
        runCatching { app.sendBroadcast(intent) }
            .onFailure { Log.w(TAG, "register failed: ${it.javaClass.simpleName}") }
    }

    private fun onTimeout() {
        val threadHandler = synchronized(lock) { handler } ?: return
        val wait = synchronized(lock) {
            if (connected) return
            threadHandler.removeCallbacks(retry)
            retryDelay.also { retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS) }
        }
        threadHandler.postDelayed(retry, wait)
        Log.d(TAG, "systemui config hub unavailable, retry in ${wait}ms")
    }

    private val readyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ConfigHubProtocol.ACTION_READY) return
            synchronized(lock) {
                connected = false
                retryDelay = INITIAL_RETRY_MS
            }
            connect()
        }
    }
}

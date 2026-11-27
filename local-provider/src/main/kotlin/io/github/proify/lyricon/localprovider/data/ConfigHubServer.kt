package io.github.proify.lyricon.localprovider.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 运行在 SystemUI 内的配置代理。
 *
 * - 模块 App 通过 [ConfigHubProtocol.ACTION_PUSH] 推送最新配置；
 * - 播放器通过 [ConfigHubProtocol.ACTION_REGISTER] 注册并立即收到当前配置；
 * - SystemUI 重启后先读本地持久化的副本继续服务，再向模块 App 补拉一次；
 * - 模块 App 进程不可用时，播放器仍能拿到最近一次保存的配置或模块默认配置。
 */
internal object ConfigHubServer {
    private const val TAG = "LocalProvider.ConfigHub"
    private const val PREFS = "local_provider_config_hub"
    private const val PULL_THROTTLE_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pullMutex = Mutex()
    private val lock = Any()
    private val subscribers = LinkedHashMap<String, Messenger>()
    private val deathRecipients = HashMap<String, IBinder.DeathRecipient>()

    @Volatile private var installed = false
    @Volatile private var lastPullAt = 0L

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        ContextCompat.registerReceiver(
            app,
            receiver,
            IntentFilter().apply {
                addAction(ConfigHubProtocol.ACTION_PUSH)
                addAction(ConfigHubProtocol.ACTION_REGISTER)
            },
            ContextCompat.RECEIVER_EXPORTED
        )
        // SystemUI 重启：先让持久化副本继续服务，再补拉模块 App 的最新配置。
        broadcastReady(app)
        pullAsync(app, force = true)
        Log.i(TAG, "installed in systemui")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 仅在 onReceive 内可以拿到真实发送方；旧系统回退到 Intent 里的包名。
            @Suppress("NewApi")
            val actual = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) sentFromPackage else null
            when (intent.action) {
                ConfigHubProtocol.ACTION_PUSH -> handlePush(context, intent, actual)
                ConfigHubProtocol.ACTION_REGISTER -> handleRegister(context, intent, actual)
            }
        }
    }

    private fun handlePush(context: Context, intent: Intent, actualSender: String?) {
        val sender = actualSender ?: intent.getStringExtra(ConfigHubProtocol.EXTRA_PACKAGE)
        if (sender != null && sender != ConfigHubProtocol.PROVIDER_PACKAGE) {
            Log.w(TAG, "ignored config push from $sender")
            return
        }
        val extras = intent.extras ?: return
        store(context, extras, fromPull = false) ?: return
        dispatch(context)
    }

    private fun handleRegister(context: Context, intent: Intent, actualSender: String?) {
        val messenger = messengerExtra(intent) ?: return
        val packageName = actualSender ?: intent.getStringExtra(ConfigHubProtocol.EXTRA_PACKAGE) ?: return
        // 作用域可能刚变化：先补拉一次，避免用旧副本误拒新加入的播放器。
        pullAsync(context, force = false)
        val cache = read(context)
        val players = cache?.players.orEmpty()
        if (players.isNotEmpty() && packageName !in players) {
            Log.w(TAG, "ignored config registration from $packageName")
            return
        }
        registerSubscriber(packageName, messenger)
        if (cache != null) {
            send(messenger, packageName, if (players.isEmpty()) sanitize(cache) else cache.bundle())
        }
    }

    private fun dispatch(context: Context) {
        val cache = read(context) ?: return
        val players = cache.players
        val current = synchronized(lock) { subscribers.toMap() }
        current.forEach { (packageName, messenger) ->
            when {
                players.isEmpty() -> send(messenger, packageName, sanitize(cache))
                packageName in players -> send(messenger, packageName, cache.bundle())
                else -> unregister(packageName)
            }
        }
    }

    private fun send(messenger: Messenger, packageName: String, bundle: Bundle) {
        runCatching {
            messenger.send(Message.obtain(null, ConfigHubProtocol.MSG_CONFIG).apply {
                data = Bundle(bundle)
            })
        }.onFailure {
            // 播放器进程已经退出，直接移除订阅。
            unregister(packageName)
        }
    }

    private fun registerSubscriber(packageName: String, messenger: Messenger) {
        synchronized(lock) {
            unregisterLocked(packageName)
            val death = IBinder.DeathRecipient {
                synchronized(lock) {
                    if (subscribers[packageName]?.binder === messenger.binder) {
                        subscribers.remove(packageName)
                        deathRecipients.remove(packageName)
                    }
                }
            }
            runCatching { messenger.binder.linkToDeath(death, 0) }.onFailure { return }
            subscribers[packageName] = messenger
            deathRecipients[packageName] = death
        }
    }

    private fun unregister(packageName: String) {
        synchronized(lock) { unregisterLocked(packageName) }
    }

    private fun unregisterLocked(packageName: String) {
        subscribers.remove(packageName)?.let { messenger ->
            deathRecipients.remove(packageName)?.let { death ->
                runCatching { messenger.binder.unlinkToDeath(death, 0) }
            }
        }
    }

    private fun pullAsync(context: Context, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPullAt < PULL_THROTTLE_MS) return
        lastPullAt = now
        scope.launch {
            pullMutex.withLock {
                val app = context.applicationContext
                var result: Bundle? = null
                for (attempt in 0 until 3) {
                    result = runCatching {
                        app.contentResolver.call(ProviderStore.URI, "config", null, null)
                    }.onFailure {
                        Log.d(TAG, "pull attempt ${attempt + 1} failed: ${it.javaClass.simpleName}")
                    }.getOrNull()
                    if (result != null) break
                    delay(800L * (attempt + 1))
                }
                val bundle = result ?: return@withLock
                if (store(app, bundle, fromPull = true) != null) dispatch(app)
            }
        }
    }

    private fun store(context: Context, bundle: Bundle, fromPull: Boolean): Cache? {
        val json = bundle.getString(ConfigHubProtocol.KEY_JSON) ?: return null
        if (json.length > ConfigHubProtocol.MAX_JSON) return null
        val seeds = bundle.getString(ConfigHubProtocol.KEY_FAVORITE_SEEDS).orEmpty()
            .takeIf { it.length <= ConfigHubProtocol.MAX_SEEDS }.orEmpty()
        val players = bundle.getStringArray(ConfigHubProtocol.KEY_PLAYERS)?.toSet().orEmpty()
        val revision = bundle.getLong(ConfigHubProtocol.KEY_REVISION, 0)
        val instance = bundle.getString(ConfigHubProtocol.KEY_INSTANCE).orEmpty()
        val cache = Cache(
            json = json,
            retry = bundle.getLong(ConfigHubProtocol.KEY_RETRY, 0),
            previewUntil = bundle.getLong(ConfigHubProtocol.KEY_PREVIEW_UNTIL, 0),
            seeds = seeds,
            players = players,
            revision = revision,
            instance = instance
        )
        synchronized(lock) {
            val previous = read(context)
            // 补拉结果可能晚于一次更新的推送到达，旧结果不能覆盖新配置。
            if (fromPull && previous != null && previous.instance == instance &&
                revision < previous.revision
            ) return previous
            prefs(context).edit()
                .putString(ConfigHubProtocol.KEY_JSON, cache.json)
                .putLong(ConfigHubProtocol.KEY_RETRY, cache.retry)
                .putLong(ConfigHubProtocol.KEY_PREVIEW_UNTIL, cache.previewUntil)
                .putString(ConfigHubProtocol.KEY_FAVORITE_SEEDS, cache.seeds)
                .putStringSet(ConfigHubProtocol.KEY_PLAYERS, cache.players)
                .putLong(ConfigHubProtocol.KEY_REVISION, cache.revision)
                .putString(ConfigHubProtocol.KEY_INSTANCE, cache.instance)
                .apply()
            return cache
        }
    }

    private fun read(context: Context): Cache? {
        val prefs = prefs(context)
        val json = prefs.getString(ConfigHubProtocol.KEY_JSON, null) ?: return null
        return Cache(
            json = json,
            retry = prefs.getLong(ConfigHubProtocol.KEY_RETRY, 0),
            previewUntil = prefs.getLong(ConfigHubProtocol.KEY_PREVIEW_UNTIL, 0),
            seeds = prefs.getString(ConfigHubProtocol.KEY_FAVORITE_SEEDS, "").orEmpty(),
            players = prefs.getStringSet(ConfigHubProtocol.KEY_PLAYERS, emptySet()).orEmpty().toSet(),
            revision = prefs.getLong(ConfigHubProtocol.KEY_REVISION, 0),
            instance = prefs.getString(ConfigHubProtocol.KEY_INSTANCE, "").orEmpty()
        )
    }

    private fun sanitize(cache: Cache): Bundle {
        val settings = runCatching {
            ProviderStore.json.decodeFromString<ProviderSettings>(cache.json)
        }.getOrNull() ?: return cache.bundle()
        // 尚未确认播放器作用域时，只下发不含凭据的配置。
        val safe = settings.copy(
            players = emptySet(),
            appleUserToken = "",
            appleDeveloperToken = ""
        )
        return Bundle().apply {
            putString(
                ConfigHubProtocol.KEY_JSON,
                runCatching { ProviderStore.json.encodeToString(safe) }.getOrElse { cache.json }
            )
            putLong(ConfigHubProtocol.KEY_RETRY, cache.retry)
            putLong(ConfigHubProtocol.KEY_PREVIEW_UNTIL, cache.previewUntil)
            putStringArray(ConfigHubProtocol.KEY_PLAYERS, emptyArray<String>())
            putLong(ConfigHubProtocol.KEY_REVISION, cache.revision)
            putString(ConfigHubProtocol.KEY_INSTANCE, cache.instance)
        }
    }

    private fun broadcastReady(context: Context) {
        val players = read(context)?.players.orEmpty()
        if (players.isEmpty()) {
            // 还不知道播放器作用域时用普通广播唤醒所有已注入的播放器重新注册。
            runCatching { context.sendBroadcast(Intent(ConfigHubProtocol.ACTION_READY)) }
        } else {
            players.forEach { packageName ->
                runCatching { context.sendBroadcast(Intent(ConfigHubProtocol.ACTION_READY).setPackage(packageName)) }
            }
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun messengerExtra(intent: Intent): Messenger? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(ConfigHubProtocol.EXTRA_MESSENGER, Messenger::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(ConfigHubProtocol.EXTRA_MESSENGER) as? Messenger
        }

    private data class Cache(
        val json: String,
        val retry: Long,
        val previewUntil: Long,
        val seeds: String,
        val players: Set<String>,
        val revision: Long,
        val instance: String
    ) {
        fun bundle(): Bundle = Bundle().apply {
            putString(ConfigHubProtocol.KEY_JSON, json)
            putLong(ConfigHubProtocol.KEY_RETRY, retry)
            putLong(ConfigHubProtocol.KEY_PREVIEW_UNTIL, previewUntil)
            if (seeds.isNotEmpty()) putString(ConfigHubProtocol.KEY_FAVORITE_SEEDS, seeds)
            putStringArray(ConfigHubProtocol.KEY_PLAYERS, players.toTypedArray())
            putLong(ConfigHubProtocol.KEY_REVISION, revision)
            putString(ConfigHubProtocol.KEY_INSTANCE, instance)
        }
    }
}

package io.github.proify.lyricon.localprovider.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.core.content.ContextCompat
import io.github.proify.lyricon.lyric.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString

/** Lives in a hooked player, without reading the module's private files. */
object RuntimeBridge {
    @Volatile private var artworkMetadata: android.media.MediaMetadata? = null
    @Volatile private var lastAudioPath: String? = null
    private var artworkJob: kotlinx.coroutines.Job? = null
    private var publishedArtwork: Pair<String, String>? = null
    @Synchronized fun captureArtwork(metadata: android.media.MediaMetadata) {
        artworkMetadata = metadata
        artworkJob?.cancel()
        artworkJob = scope.launch { kotlinx.coroutines.delay(100); publishArtwork(metadata) }
    }
    private fun publishArtwork(metadata: android.media.MediaMetadata) {
        val app = context ?: return
        if (!providerAvailableNow()) return
        val title = metadata.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
        val artist = metadata.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST)
        if (trackKey(title, artist) != trackKey(trackMetadata.title, trackMetadata.artist)) return
        runCatching {
            val artwork = io.github.proify.lyricon.localprovider.artwork.ArtworkCapture.capture(app, metadata, lastAudioPath) ?: return
            val identity = trackKey(title, artist) to artwork
            if (publishedArtwork == identity) return
            val result = app.contentResolver.call(ProviderStore.URI, "artwork", null, Bundle().apply {
                putString("player", app.packageName); putString("title", title); putString("artist", artist); putString("artwork", artwork)
            })
            // A cover arriving before the track report must be retried after that report.
            if (result?.getBoolean("accepted") == true) publishedArtwork = identity
        }
    }
    private val scope = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob())
    @Volatile var settings = ProviderSettings()
        private set
    private var context: Context? = null
    val appContext: Context? get() = context
    private var retryVersion = -1L
    private var receiver: BroadcastReceiver? = null
    private var onReload: (() -> Unit)? = null
    /** 模块 App 不可用期间短暂跳过非关键调用，避免每个进度/封面都去撞一次 Provider。 */
    @Volatile private var providerRetryAt = 0L
    internal fun providerAvailableNow(): Boolean =
        android.os.SystemClock.elapsedRealtime() >= providerRetryAt
    internal fun markProviderFailure() {
        providerRetryAt = android.os.SystemClock.elapsedRealtime() + 30_000L
    }
    internal fun markProviderSuccess() {
        providerRetryAt = 0L
    }
    @Volatile private var trackMetadata = io.github.proify.lyricon.localprovider.search.MatchTarget()
    fun currentTrackMetadata() = trackMetadata
    fun setTrackMetadata(title: String?, artist: String?, album: String?, duration: Long) {
        if (trackKey(trackMetadata.title, trackMetadata.artist) != trackKey(title, artist)) {
            lastAudioPath = null; publishedArtwork = null
        }
        trackMetadata = io.github.proify.lyricon.localprovider.search.MatchTarget(title, artist, album, duration)
    }
    @Volatile private var lastPlayback: io.github.proify.lyricon.localprovider.preview.PlaybackSnapshot? = null
    @Volatile private var previewUntil = 0L
    fun isPlaybackPreviewActive(): Boolean =
        android.os.SystemClock.elapsedRealtime() < previewUntil

    fun reportPlayback(state: android.media.session.PlaybackState) {
        val app = context ?: return
        val metadata = trackMetadata
        if (metadata.title.isNullOrBlank()) return
        val next = io.github.proify.lyricon.localprovider.preview.PlaybackSnapshot(
            app.packageName, trackKey(metadata.title, metadata.artist), state.position,
            state.lastPositionUpdateTime, state.playbackSpeed,
            state.state == android.media.session.PlaybackState.STATE_PLAYING)
        if (!next.speed.isFinite()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val old = lastPlayback
        if (old != null && old.track == next.track && old.playing == next.playing && old.speed == next.speed &&
            next.updatedElapsedMs - old.updatedElapsedMs in 0..499 &&
            kotlin.math.abs(old.positionAt(now) - next.positionAt(now)) < 200) return
        lastPlayback = next
        if (now < previewUntil) scope.launch { publishPlayback(next) }
    }
    private fun publishPlayback(value: io.github.proify.lyricon.localprovider.preview.PlaybackSnapshot) {
        val app = context ?: return
        if (!providerAvailableNow()) return
        if (android.os.SystemClock.elapsedRealtime() >= previewUntil) return
        runCatching { app.contentResolver.call(ProviderStore.URI, "playback", null, Bundle().apply {
            putString("json", ProviderStore.json.encodeToString(value))
        }) }
    }
    fun bindPlaybackIdentity(song: Song): Song = io.github.proify.lyricon.localprovider.search.PlaybackIdentity.bind(song, trackMetadata)

    /** 配置是否已经从 SystemUI 或模块 App 成功读到过。 */
    @Volatile var configLoaded = false
        private set

    /**
     * 播放器是否应工作。
     *
     * 钩子能进入某个播放器进程，本身就说明它在 LSPosed 作用域里；配置没读到、
     * 或作用域暂时未知（players 为空）时不能因此停掉歌词。只有明确读到一份
     * 非空作用域且当前包不在其中时才禁用。
     */
    fun isEnabled(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (!configLoaded) return true
        val players = settings.players
        return players.isEmpty() || packageName in players
    }

    fun initialize(app: Context, reload: () -> Unit) {
        if (receiver != null) return
        context = app.applicationContext
        io.github.proify.lyricon.localprovider.xposed.PlayerFavoriteReceiver.initialize(app.applicationContext)
        onReload = reload
        // SystemUI 常驻，优先从它取配置；它不可用时再走模块 App 的 Provider。
        ConfigHubClient.start(app.applicationContext) { bundle -> applyFromHub(bundle) }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // A broadcast is only a wake-up signal; the authorized provider owns commands.
                val pending = goAsync()
                scope.launch { try { refresh() } finally { pending.finish() } }
            }
        }.also { ContextCompat.registerReceiver(app, it, IntentFilter(ProviderStore.ACTION_REFRESH), ContextCompat.RECEIVER_EXPORTED) }
        scope.launch { providerFallbackLoop(app.applicationContext) }
    }

    /** 配置尚未就绪时，在换歌等关键节点主动催一次。 */
    fun ensureConfig() {
        if (configLoaded) return
        ConfigHubClient.requestNow()
    }

    private fun applyFromHub(bundle: Bundle) {
        val app = context ?: return
        runCatching { applyConfig(app, bundle, reload = true) }
            .onSuccess {
                android.util.Log.i(
                    "LocalProvider",
                    "config received from systemui hub: players=${settings.players.size}, revision=${settings.revision}"
                )
            }
            .onFailure { logConfigFailure(it) }
    }

    private fun refresh() {
        val app = context ?: return
        ConfigHubClient.requestNow()
        // 一次性补拉：模块 App 若恰好可用，能拿到比 SystemUI 副本更新的配置。
        scope.launch {
            val result = runCatching { ModuleConnection.callOnce(app, "config") }
                .onSuccess { markProviderSuccess() }
                .onFailure { markProviderFailure() }
                .getOrNull() ?: return@launch
            runCatching { applyConfig(app, result, reload = true) }
                .onFailure { logConfigFailure(it) }
        }
    }

    /**
     * 模块 App 的兜底通道：1s -> 30s 指数退避，直到成功或 SystemUI 先送来配置。
     * 不再像旧实现那样约 4 秒后永久放弃。
     */
    private suspend fun providerFallbackLoop(app: Context) {
        var wait = 1_000L
        var attempt = 0
        while (!configLoaded) {
            if (attempt == 0) runCatching { ModuleConnection.wake(app) }
            val result = runCatching { ModuleConnection.callOnce(app, "config") }
                .onSuccess { markProviderSuccess() }
                .onFailure { markProviderFailure() }
                .getOrNull()
            if (result != null) {
                runCatching { applyConfig(app, result, reload = true) }
                    .onFailure { logConfigFailure(it) }
                return
            }
            kotlinx.coroutines.delay(wait)
            wait = (wait * 2).coerceAtMost(30_000L)
            attempt += 1
        }
    }

    private fun logConfigFailure(error: Throwable) {
        android.util.Log.w(
            "LocalProvider",
            "Module settings unavailable from ${if (configLoaded) "hub/provider" else "any source"}: ${error.javaClass.simpleName}"
        )
    }

    @Synchronized private fun applyConfig(app: Context, result: Bundle, reload: Boolean) {
        val next = ProviderStore.json.decodeFromString<ProviderSettings>(
            result.getString(ConfigHubProtocol.KEY_JSON) ?: return
        )
        val version = result.getLong(ConfigHubProtocol.KEY_RETRY)
        val changed = next != settings || version != retryVersion
        val wasPreviewing = android.os.SystemClock.elapsedRealtime() < previewUntil
        previewUntil = result.getLong(ConfigHubProtocol.KEY_PREVIEW_UNTIL)
        settings = next
        retryVersion = version
        configLoaded = true
        result.getString(ConfigHubProtocol.KEY_FAVORITE_SEEDS)?.let { raw ->
            val journal = io.github.proify.lyricon.localprovider.xposed.PlayerFavoriteJournal(app)
            ProviderStore.json.decodeFromString<List<PreferenceObservation>>(raw).filter { it.player == app.packageName }
                .forEach { value -> value.favorite?.let { journal.write(value, it, seed = true) } }
        }
        if (reload && !wasPreviewing) lastPlayback?.takeIf { it.track == trackKey(trackMetadata.title, trackMetadata.artist) }?.let(::publishPlayback)
        if (reload && changed) onReload?.invoke()
    }
    data class LocalMatch(val song: Song, val manual: Boolean, val ttml: String?, val embedded: Boolean)

    suspend fun find(title: String?, artist: String?, path: String?): LocalMatch? = runCatching {
        val app = context ?: return null
        if (!providerAvailableNow()) return null
        val result = ModuleConnection.call(app, "find", Bundle().apply {
            putString("title", title); putString("artist", artist); putString("path", path)
        }, attempts = 2)
        markProviderSuccess()
        val song = ProviderStore.json.decodeFromString<Song>(result.getString("song") ?: return null)
        LocalMatch(song, result.getBoolean("manual"), result.getString("ttml"), result.getBoolean("embedded"))
    }.getOrElse {
        if (it is kotlinx.coroutines.CancellationException) throw it
        markProviderFailure()
        android.util.Log.w("LocalProvider", "Directory lyrics unavailable: ${it.javaClass.simpleName}")
        null
    }
    fun report(song: Song?, source: String, path: String?, message: String, error: Boolean = false) {
        val app = context ?: return
        lastAudioPath = path
        val metadata = trackMetadata.takeIf { trackKey(it.title, it.artist) == trackKey(song?.name, song?.artist) }
        val report = RuntimeSnapshot(app.packageName, System.currentTimeMillis(), source, path, message,
            song?.copy(duration = metadata?.durationMs?.takeIf { it > 0 } ?: song.duration), error,
            metadata?.album.orEmpty())
        scope.launch {
            if (!providerAvailableNow()) {
                artworkMetadata?.let(::publishArtwork)
                return@launch
            }
            runCatching {
                val raw = ProviderStore.json.encodeToString(report)
                if (raw.length <= 380_000) ModuleConnection.call(app, "report",
                    Bundle().apply { putString("json", raw) }, attempts = 2)
            }.onSuccess { markProviderSuccess() }
                .onFailure {
                    markProviderFailure()
                    android.util.Log.w("LocalProvider", "Runtime report unavailable: ${it.javaClass.simpleName}")
                }
            artworkMetadata?.let(::publishArtwork)
        }
    }
}

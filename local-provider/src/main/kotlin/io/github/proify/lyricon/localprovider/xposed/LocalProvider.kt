/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.localprovider.xposed

import io.github.proify.lyricon.localprovider.lyrics.LyricTiming
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.kyant.taglib.TagLib
import io.github.proify.lrckit.EnhanceLrcParser
import io.github.proify.lyricon.localprovider.model.ProviderLyrics
import io.github.proify.lyricon.localprovider.model.LyricsResult
import io.github.proify.lyricon.lyric.model.LyricMetadata
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import io.github.proify.lyricon.localprovider.data.RuntimeBridge

object LocalProvider : DownloadCallback {
    private const val TAG = "LocalProvider"
    private val LOCAL_PATH_RETRY_DELAYS_MS = longArrayOf(300L, 900L, 1800L)

    private val lyricTagRegex by lazy { Regex("(?i)\\b(LYRICS|LYRICS\\d*|USLT)\\b") }
    private val retryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var provider: LyriconProvider? = null
    private var lastMediaSignature: String? = null
    private var lastPathHint: Pair<String?, String?>? = null
    private var pendingLocalRetry: Job? = null
    private var lastMetadata: MediaMetadata? = null

    private var appContext: Context? = null
    private var processName = ""

    internal fun start(context: Context, process: String, hooks: MethodHooks) {
        if (appContext != null) return
        appContext = context
        processName = process
        runCatching { initProvider(context) }
            .onFailure { Log.e(TAG, "Failed to initialize LocalProvider", it) }
        runCatching { hookMediaSession(hooks) }
            .onFailure { Log.e(TAG, "Failed to hook MediaSession", it) }
    }

    private fun initProvider(context: Context) {
        runCatching { NeutronLyricPublisher.initialize(context) }.onFailure(NeutronLyricPublisher::logFailure)
        RuntimeBridge.initialize(context) {
            if (!RuntimeBridge.isEnabled(context.packageName)) {
                DownloadManager.cancel()
                provider?.unregister()
                if (context.packageName == Constants.NEUTRON_PLAYER_PACKAGE) NeutronLyricPublisher.clear()
            } else {
                provider?.register()
                lastMediaSignature = null
                lastMetadata?.let { handleMetadata(it) }
            }
        }

        // ----- 新增：从本地文件读取自定义黑名单并应用到解析器 -----
        val blacklistConfig = BlacklistFileLoader.loadConfig()
        AppleMusicConfigLoader.loadConfig()
        EnhanceLrcParser.customStaffRoleExact.clear()
        EnhanceLrcParser.customStaffRoleExact.addAll(blacklistConfig.customExact + RuntimeBridge.settings.exactRules)
        
        EnhanceLrcParser.customStaffRoleKeywords.clear()
        EnhanceLrcParser.customStaffRoleKeywords.addAll(blacklistConfig.customKeywords + RuntimeBridge.settings.keywordRules)
        // -----------------------------------------------------------

        provider = LyriconFactory.createProvider(
            context = context,
            providerPackageName = Constants.PROVIDER_PACKAGE_NAME,
            playerPackageName = context.packageName,
            processName = processName
        ).apply {
            player.setDisplayTranslation(true)
            player.setDisplayRoma(true)
            if (RuntimeBridge.isEnabled(context.packageName)) register()
        }
    }

    private fun hookMediaSession(hooks: MethodHooks) {
        val sessionType = MediaSession::class.java
        hooks.install(sessionType.getMethod("setPlaybackState", PlaybackState::class.java),
            before = ::preparePlaybackState, after = ::publishPlaybackState)
        hooks.install(sessionType.getMethod("setMetadata", MediaMetadata::class.java),
            before = ::prepareMetadata, after = ::publishMetadata)
    }

    private fun preparePlaybackState(call: HookCall) {
        if (appContext?.packageName != Constants.NEUTRON_PLAYER_PACKAGE ||
            NeutronLyricPublisher.isWritingPlaybackState()) return
        val session = call.instance as MediaSession
        val state = call.args[0] as? PlaybackState ?: return
        runCatching { call.args[0] = NeutronLyricPublisher.preparePlaybackState(session, state) }
            .onFailure(NeutronLyricPublisher::logFailure)
    }

    private fun publishPlaybackState(call: HookCall) {
        val context = appContext ?: return
        if (!RuntimeBridge.isEnabled(context.packageName) ||
            (context.packageName == Constants.NEUTRON_PLAYER_PACKAGE && NeutronLyricPublisher.isWritingPlaybackState())
        ) return
        val state = call.args[0] as? PlaybackState ?: return
        runCatching {
            PreferenceReporter.playback(context, call.instance as MediaSession, state)
            RuntimeBridge.reportPlayback(state)
            provider?.player?.setPlaybackState(state)
            BridgeV4Sender.sendPlaybackState(context, processName, state)
        }.onFailure { Log.e(TAG, "Failed to handle playback state callback", it) }
    }

    private fun prepareMetadata(call: HookCall) {
        if (appContext?.packageName != Constants.NEUTRON_PLAYER_PACKAGE ||
            !RuntimeBridge.isEnabled(Constants.NEUTRON_PLAYER_PACKAGE) ||
            NeutronLyricPublisher.isWritingMetadata()
        ) return
        runCatching {
            val session = call.instance as MediaSession
            call.args[0] = NeutronLyricPublisher.prepare(session, call.args[0] as? MediaMetadata)
        }.onFailure(NeutronLyricPublisher::logFailure)
    }

    private fun publishMetadata(call: HookCall) {
        val context = appContext ?: return
        val neutron = context.packageName == Constants.NEUTRON_PLAYER_PACKAGE
        if (neutron && NeutronLyricPublisher.isWritingMetadata()) return
        runCatching {
            val session = call.instance as MediaSession
            val metadata = call.args[0] as? MediaMetadata
            if (neutron) NeutronLyricPublisher.onMetadataPublished(session, metadata)
            if (metadata == null) return
            PreferenceReporter.metadata(context, session, metadata)
            handleMetadata(metadata, session)
            if (RuntimeBridge.isPlaybackPreviewActive()) {
                session.controller.playbackState?.let(RuntimeBridge::reportPlayback)
            }
        }.onFailure { Log.e(TAG, "Failed to handle metadata callback", it) }
    }

    private fun handleMetadata(metadata: MediaMetadata, session: MediaSession? = null) {
        lastMetadata = metadata
        RuntimeBridge.ensureConfig()
        if (!RuntimeBridge.isEnabled(appContext?.packageName)) return
        val neutronRequest = if (appContext?.packageName == Constants.NEUTRON_PLAYER_PACKAGE) {
            NeutronLyricPublisher.capture(session, metadata)
        } else null

        val id = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
        val album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)

        val signature = calculateSignature(id, title, artist, album)
        val pathHint = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_URI) to metadata.getString("filePath")
        RuntimeBridge.setTrackMetadata(title, artist, album, duration)
        RuntimeBridge.captureArtwork(metadata)
        // Artwork/duration can arrive later, but identical metadata need not query MediaStore again.
        if (signature == lastMediaSignature && pathHint == lastPathHint) return
        lastPathHint = pathHint
        var resolvedPath = resolveAudioPath(metadata)

        if (resolvedPath == null && !title.isNullOrBlank()) {
            resolvedPath = getPathFromMediaStoreExact(title, artist)
        }

        Log.d(TAG, "LocalProvider resolved audio path: $resolvedPath")

        if (signature == lastMediaSignature && resolvedPath == null) resolvedPath = DownloadManager.currentAudioPath
        if (signature == lastMediaSignature && resolvedPath == DownloadManager.currentAudioPath) return
        DownloadManager.setCurrentAudioPath(resolvedPath)
        pendingLocalRetry?.cancel()
        lastMediaSignature = signature
        val blacklist = BlacklistFileLoader.loadConfig()
        EnhanceLrcParser.customStaffRoleExact.apply { clear(); addAll(blacklist.customExact + RuntimeBridge.settings.exactRules) }
        EnhanceLrcParser.customStaffRoleKeywords.apply { clear(); addAll(blacklist.customKeywords + RuntimeBridge.settings.keywordRules) }
        RuntimeBridge.setTrackMetadata(title, artist, album, duration)
        RuntimeBridge.report(Song(name = title, artist = artist, duration = duration), "", resolvedPath, "正在匹配歌词")

        provider?.player?.setSong(Song(name = title, artist = artist))
        BridgeV4Sender.sendTrack(
            appContext ?: return, processName,
            Song(id = id, name = title, artist = artist, duration = duration)
        )

        DownloadManager.cancel()
        DownloadManager.search(downloadCallback(neutronRequest)) {
            trackName = title
            artistName = artist
            albumName = album
            durationMs = duration
            enableLocalSearch = true
            audioFilePath = resolvedPath
        }

        if (resolvedPath == null) {
            Log.w(
                TAG,
                "Audio path is null, scheduling local path retry: title=$title, artist=$artist, album=$album, duration=$duration"
            )
            scheduleLocalPathRetry(
                signature = signature,
                title = title,
                artist = artist,
                album = album,
                duration = duration,
                neutronRequest = neutronRequest
            )
        }
    }

    private fun resolveAudioPath(metadata: MediaMetadata): String? {
        val mediaUriString = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
        val filePath = metadata.getString("filePath")

        return when {
            !mediaUriString.isNullOrBlank() -> {
                val uri = Uri.parse(mediaUriString)
                when (uri.scheme) {
                    "file" -> uri.path
                    "content" -> getPathFromContentUri(uri)
                    else -> null
                }
            }
            !filePath.isNullOrBlank() -> filePath
            else -> null
        }
    }

    private fun getPathFromContentUri(uri: Uri): String? {
        return runCatching {
            val projection = arrayOf(MediaStore.Audio.Media.DATA)
            appContext?.contentResolver?.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val columnIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                if (columnIndex < 0) {
                    Log.w(TAG, "MediaStore DATA column unavailable for content uri: $uri")
                    return@use null
                }
                cursor.getString(columnIndex)
            }
        }.onFailure { error ->
            Log.w(TAG, "Failed to resolve file path from content uri: $uri, reason=${error.message}")
        }.getOrNull()
    }

    private fun getPathFromMediaStoreExact(title: String?, artist: String?): String? {
        if (title.isNullOrBlank()) return null
        return runCatching {
            val projection = arrayOf(MediaStore.Audio.Media.DATA)
            val selection = java.lang.StringBuilder()
            val selectionArgs = mutableListOf<String>()
            selection.append("${MediaStore.Audio.Media.TITLE} = ?")
            selectionArgs.add(title)
            if (!artist.isNullOrBlank()) {
                selection.append(" AND ${MediaStore.Audio.Media.ARTIST} = ?")
                selectionArgs.add(artist)
            }
            appContext?.contentResolver?.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection.toString(),
                selectionArgs.toTypedArray(),
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val columnIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                if (columnIndex < 0) {
                    Log.w(TAG, "MediaStore DATA column unavailable for title=$title, artist=$artist")
                    return@use null
                }
                cursor.getString(columnIndex)
            }
        }.onFailure { error ->
            Log.w(
                TAG,
                "Failed to resolve file path from MediaStore for title=$title, artist=$artist, reason=${error.message}"
            )
        }.getOrNull()
    }

    private fun tryLoadEmbeddedLyrics(filePath: String, title: String?, artist: String?): List<io.github.proify.lyricon.lyric.model.RichLyricLine>? {
        val audioFile = File(filePath)
        if (!audioFile.exists()) {
            Log.d(TAG, "音频文件不存在: $filePath")
            return null
        }

        val uri = Uri.fromFile(audioFile)
        return try {
            appContext?.contentResolver?.openFileDescriptor(uri, "r")?.use { pfd ->
                TagLib.getMetadata(pfd.dup().detachFd())?.let { metadata ->
                    metadata.propertyMap.entries.firstOrNull { (key, _) ->
                        lyricTagRegex.matches(key)
                    }?.value?.firstOrNull()?.let { rawLyric ->
                        Log.i(TAG, "找到内嵌歌词，长度=${rawLyric.length}")
                        val doc = EnhanceLrcParser.parse(rawLyric)
                        doc.lines.filter { !it.text.isNullOrBlank() }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "读取内嵌歌词失败", e)
            null
        }
    }

    private fun calculateSignature(vararg data: String?): String {
        return data.joinToString("") { it?.hashCode()?.toString() ?: "0" }.hashCode().toString()
    }

    private fun scheduleLocalPathRetry(
        signature: String,
        title: String?,
        artist: String?,
        album: String?,
        duration: Long,
        neutronRequest: NeutronLyricPublisher.Request?
    ) {
        if (title.isNullOrBlank()) {
            Log.w(TAG, "Skip local path retry because title is blank")
            return
        }

        pendingLocalRetry = retryScope.launch {
            LOCAL_PATH_RETRY_DELAYS_MS.forEachIndexed { index, delayMs ->
                delay(delayMs)
                if (lastMediaSignature != signature) return@launch

                val retryPath = getPathFromMediaStoreExact(title, artist)
                Log.w(
                    TAG,
                    "Retry local path resolution ${index + 1}/${LOCAL_PATH_RETRY_DELAYS_MS.size} after ${delayMs}ms: $retryPath"
                )

                if (retryPath.isNullOrBlank()) return@forEachIndexed

                DownloadManager.setCurrentAudioPath(retryPath)
                if (lastMediaSignature != signature) return@launch

                Log.w(TAG, "Resolved audio path on retry, rerunning local/embedded search: $retryPath")
                DownloadManager.cancel()
                DownloadManager.search(downloadCallback(neutronRequest)) {
                    trackName = title
                    artistName = artist
                    albumName = album
                    durationMs = duration
                    enableLocalSearch = true
                    audioFilePath = retryPath
                }
                return@launch
            }

            if (lastMediaSignature == signature) {
                Log.w(TAG, "Local path retry exhausted without resolving path")
            }
        }
    }

    private fun downloadCallback(request: NeutronLyricPublisher.Request?): DownloadCallback =
        if (request == null) this else object : NeutronDownloadCallback {
            private var bridgeTtml: String? = null

            override fun onBridgeTtml(ttml: String?) { bridgeTtml = ttml }

            override fun onDownloadFinished(response: List<ProviderLyrics>) =
                handleDownloadFinished(response, request, bridgeTtml)

            override fun onDownloadProvisional(response: List<ProviderLyrics>) =
                handleProvisional(response, request, bridgeTtml)

            override fun onDownloadFailed(e: Exception) = this@LocalProvider.onDownloadFailed(e)
        }

    override fun onDownloadFinished(response: List<ProviderLyrics>) =
        handleDownloadFinished(response, null)

    override fun onDownloadProvisional(response: List<ProviderLyrics>) =
        handleProvisional(response, null, null)

    /** 除最后一个云端来源外都已返回时，先交付一版，避免被慢源拖住。 */
    private fun handleProvisional(
        response: List<ProviderLyrics>,
        neutronRequest: NeutronLyricPublisher.Request?,
        bridgeTtml: String?
    ) {
        val firstResult = response.firstOrNull() ?: return
        val source = firstResult.provider.id
        val newSong = firstResult.lyrics.toSong().let(RuntimeBridge::bindPlaybackIdentity)
        if (neutronRequest != null) {
            val sourceId = NeutronLyricPublisher.publish(
                neutronRequest,
                newSong.lyrics.orEmpty(),
                bridgeTtml ?: firstResult.lyrics.ttml
            )
            if (sourceId != null) {
                newSong.metadata = LyricMetadata(
                    newSong.metadata.orEmpty() + (NeutronLyricPublisher.SOURCE_KEY to sourceId)
                )
            }
        }
        if (newSong.lyrics?.isNotEmpty() == true) {
            provider?.player?.setSong(newSong)
            BridgeV4Sender.sendLyrics(appContext ?: return, processName, newSong)
            RuntimeBridge.report(
                newSong, source, DownloadManager.currentAudioPath,
                "已发送歌词到词幕 · 等待其余来源"
            )
            Log.d(TAG, "提前交付歌词，source=$source，共 ${newSong.lyrics?.size} 行")
        }
    }

    private fun handleDownloadFinished(
        response: List<ProviderLyrics>,
        neutronRequest: NeutronLyricPublisher.Request?,
        bridgeTtml: String? = null
    ) {
        val firstResult = response.firstOrNull()
        val source = firstResult?.provider?.id ?: "Unknown"
        val newSong = firstResult?.lyrics?.toSong()?.let(RuntimeBridge::bindPlaybackIdentity)
        if (neutronRequest != null) {
            val sourceId = NeutronLyricPublisher.publish(neutronRequest, newSong?.lyrics.orEmpty(),
                bridgeTtml ?: firstResult?.lyrics?.ttml)
            if (sourceId != null && newSong != null) {
                newSong.metadata = LyricMetadata(newSong.metadata.orEmpty() + (NeutronLyricPublisher.SOURCE_KEY to sourceId))
            }
        }
        if (newSong != null && newSong.lyrics?.isNotEmpty() == true) {
            provider?.player?.setSong(newSong)
            BridgeV4Sender.sendLyrics(
                appContext ?: return, processName,
                newSong
            )
            RuntimeBridge.report(newSong, source, DownloadManager.currentAudioPath, "已发送歌词到词幕")
            Log.d(TAG, "成功加载歌词，source=$source，共 ${newSong.lyrics?.size} 行")
        } else {
            RuntimeBridge.report(lastMetadata?.let { Song(name = it.getString(MediaMetadata.METADATA_KEY_TITLE), artist = it.getString(MediaMetadata.METADATA_KEY_ARTIST)) }, "", DownloadManager.currentAudioPath, "未找到可用歌词")
            Log.d(TAG, "未找到歌词，保留现有歌词")
        }
    }

    override fun onDownloadFailed(e: Exception) {
        RuntimeBridge.report(lastMetadata?.let { Song(name = it.getString(MediaMetadata.METADATA_KEY_TITLE), artist = it.getString(MediaMetadata.METADATA_KEY_ARTIST)) }, "", DownloadManager.currentAudioPath, "歌词匹配失败：${e.javaClass.simpleName}", true)
        Log.e(TAG, "歌词搜索失败: ${e.message}")
    }

    private fun LyricsResult.toSong() = Song().apply {
        name = trackName
        artist = artistName
        val normalizedLyrics = normalizeForTripleLine(rich)
        lyrics = normalizedLyrics
        duration = normalizedLyrics.lastOrNull()?.end ?: 0L
    }

    private fun containsWordLevelLyrics(lines: List<RichLyricLine>): Boolean {
        return LyricTiming.hasWordTiming(lines)
    }

    internal fun normalizeForTripleLine(lines: List<RichLyricLine>): List<RichLyricLine> =
        io.github.proify.lyricon.localprovider.lyrics.LyricNormalizer.normalizeForTripleLine(lines)

    internal fun release() {
        pendingLocalRetry?.cancel()
        pendingLocalRetry = null
        Log.i(TAG, "LocalProvider released")
    }
}

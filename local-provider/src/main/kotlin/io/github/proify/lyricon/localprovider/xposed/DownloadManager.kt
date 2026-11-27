/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.proify.lyricon.localprovider.xposed

import io.github.proify.lyricon.localprovider.lyrics.LyricTiming
import android.util.Log
import io.github.proify.cloudlyric.CloudLyrics
import io.github.proify.cloudlyric.provider.LyricsConfig
import io.github.proify.cloudlyric.provider.apple.AppleMusicProvider
import io.github.proify.cloudlyric.provider.qq.QQMusicProvider
import io.github.proify.lyricon.localprovider.model.ProviderLyrics
import io.github.proify.lyricon.localprovider.model.LyricsResult
import io.github.proify.lyricon.localprovider.local.ExternalLrcProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import io.github.proify.lyricon.localprovider.data.RuntimeBridge

object DownloadManager {
    private const val TAG = "LocalProvider"
    private const val EARLY_ACCEPT_WORD_LEVEL_SCORE = 175
    private const val PROVIDER_TIMEOUT_MS = 20_000L

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var currentTask: Job? = null
    private val externalProvider = ExternalLrcProvider()
    private val requestGeneration = java.util.concurrent.atomic.AtomicInteger()
    private var appleMusicProvider: AppleMusicProvider? = null
    private var appleMusicConfigSignature: String? = null

    @Volatile
    var currentAudioPath: String? = null
        private set

    fun setCurrentAudioPath(path: String?) {
        currentAudioPath = path
    }

    private data class CloudCandidate(
        val item: io.github.proify.cloudlyric.ProviderLyrics,
        val finalScore: Int,
        val titleScore: Int,
        val artistScore: Int,
        val albumScore: Int,
        val durationScore: Int,
        val isWordLevel: Boolean
    )

    private data class ProviderBatchResult(
        val providerId: String,
        val candidates: List<CloudCandidate>
    )

    private fun createCloudProviders(): MutableList<io.github.proify.cloudlyric.LyricsProvider> {
        val providers = LyricsConfig.ALL_PROVIDERS.filter { it.id !in RuntimeBridge.settings.disabledSources }.toMutableList()
        val appleConfig = AppleMusicConfigLoader.loadConfig()
        if (appleConfig != null) {
            val signature = listOf(
                appleConfig.storefront,
                appleConfig.mediaUserToken,
                appleConfig.language,
                appleConfig.developerToken,
                appleConfig.lyricsTypePreference
            ).joinToString("|")
            if (appleMusicProvider == null || appleMusicConfigSignature != signature) {
                appleMusicProvider = AppleMusicProvider(appleConfig)
                appleMusicConfigSignature = signature
            }
            appleMusicProvider?.let(providers::add)
        } else {
            appleMusicProvider = null
            appleMusicConfigSignature = null
        }
        return providers
    }

    private fun createCloudLyrics(): CloudLyrics {
        val providers = createCloudProviders()
        return CloudLyrics(
            providers = providers,
            logger = { message ->
                Log.w(TAG, message)
            }
        )
    }

    fun search(downloadCallback: DownloadCallback, block: SearchOptions.() -> Unit) {
        val generation = requestGeneration.incrementAndGet()
        val guardedCallback = object : DownloadCallback {
            override fun onDownloadFinished(response: List<ProviderLyrics>) {
                if (generation == requestGeneration.get()) downloadCallback.onDownloadFinished(response)
            }
            override fun onDownloadFailed(e: Exception) {
                if (generation == requestGeneration.get()) downloadCallback.onDownloadFailed(e)
            }
            override fun onDownloadProvisional(response: List<ProviderLyrics>) {
                if (generation == requestGeneration.get()) downloadCallback.onDownloadProvisional(response)
            }
        }
        currentTask?.cancel()
        currentTask = scope.launch {
            val options = SearchOptions().apply(block)
            RuntimeBridge.setTrackMetadata(options.trackName, options.artistName, options.albumName, options.durationMs)
            val path = options.audioFilePath ?: currentAudioPath
            val settings = RuntimeBridge.settings

            // 【新增拦截逻辑】：过滤播放器广播的无效加载状态
            if (isInvalidMetadata(options)) {
                guardedCallback.onDownloadFinished(emptyList())
                return@launch
            }

            fun progress(stage: String) {
                if (generation == requestGeneration.get()) RuntimeBridge.report(
                    io.github.proify.lyricon.lyric.model.Song(name = options.trackName, artist = options.artistName, duration = options.durationMs),
                    "", path, "正在匹配 · $stage")
            }
            progress("检查手动选择与目录歌词")
            var fallbackLocalResult: ProviderLyrics? = null
            val catalogMatch = RuntimeBridge.find(options.trackName, options.artistName, path)
            val catalogResult = catalogMatch?.let { match ->
                val result = LyricsResult(trackName = options.trackName, artistName = options.artistName,
                    albumName = options.albumName, rich = match.song.lyrics.orEmpty(), ttml = match.ttml)
                ProviderLyrics(CloudProviderPlaceholder(if (match.manual) "手动选择" else "目录歌词"), result)
            }
            if (downloadCallback is NeutronDownloadCallback && generation == requestGeneration.get()) {
                // Keep the regular lyric selection intact. An explicit manual choice wins,
                // including when its offset requires publishing just the adjusted LRC.
                val bridgeTtml = if (catalogMatch?.manual == true) catalogMatch.ttml
                    else path?.let(externalProvider::bridgeTtmlByAudioFile) ?: catalogMatch?.ttml
                downloadCallback.onBridgeTtml(bridgeTtml)
            }
            suspend fun findSidecar() = path?.let {
                externalProvider.searchByAudioFile(it, options.trackName, options.artistName, options.albumName)
            }
            suspend fun findInFileFolders() = if (options.enableLocalSearch) {
                externalProvider.searchByMetadata(options.trackName, options.artistName, options.albumName)
            } else null

            if (catalogMatch?.manual == true && catalogResult != null) {
                guardedCallback.onDownloadFinished(listOf(catalogResult))
                return@launch
            }
            if (settings.preferExternalLyrics) {
                progress("优先检查外部歌词文件")
                val preferred = catalogResult?.takeIf { catalogMatch?.embedded == false }
                    ?: (findSidecar() ?: findInFileFolders())?.let { ProviderLyrics(externalProvider, it) }
                if (preferred != null) {
                    guardedCallback.onDownloadFinished(listOf(preferred))
                    return@launch
                }
            }
            if (catalogResult != null) {
                if (!settings.wordFirst || containsWordLevelLyrics(catalogResult.lyrics)) {
                    guardedCallback.onDownloadFinished(listOf(catalogResult))
                    return@launch
                }
                fallbackLocalResult = catalogResult
            }
            Log.w(
                TAG,
                "[搜索中] title=${options.trackName}, artist=${options.artistName}, album=${options.albumName}, path=$path"
            )

            // 1. 本地搜索阶段
            if (path != null) {
                progress("读取音乐内嵌歌词")
                val embeddedResult = EmbeddedLyricsProvider.searchByAudioFile(
                    audioFilePath = path,
                    trackName = options.trackName,
                    artistName = options.artistName,
                    albumName = options.albumName
                )
                if (embeddedResult != null) {
                    val payload = ProviderLyrics(EmbeddedProviderPlaceholder, embeddedResult)
                    if (!settings.wordFirst || containsWordLevelLyrics(embeddedResult)) {
                        Log.w(TAG, "命中内嵌逐字歌词，直接返回")
                        guardedCallback.onDownloadFinished(listOf(payload))
                        return@launch
                    }
                    Log.w(
                        TAG,
                        "内嵌歌词无逐字，记录为回退候选，共 ${embeddedResult.rich.size} 行"
                    )
                    if (fallbackLocalResult == null) fallbackLocalResult = payload
                }

                progress("检查音乐同目录歌词")
                val externalResult = if (settings.preferExternalLyrics) null else findSidecar()
                if (externalResult != null) {
                    val payload = ProviderLyrics(externalProvider, externalResult)
                    if (!settings.wordFirst || containsWordLevelLyrics(externalResult)) {
                        Log.w(TAG, "命中同目录逐字歌词，直接返回")
                        guardedCallback.onDownloadFinished(listOf(payload))
                        return@launch
                    }
                    Log.w(
                        TAG,
                        "同目录歌词无逐字，记录为回退候选，共 ${externalResult.rich.size} 行"
                    )
                    if (fallbackLocalResult == null) fallbackLocalResult = payload
                }
            }

            if (options.enableLocalSearch && !settings.preferExternalLyrics) {
            progress("搜索本地歌词库")
            val metadataResult = findInFileFolders()
            if (metadataResult != null) {
                val payload = ProviderLyrics(externalProvider, metadataResult)
                if (!settings.wordFirst || containsWordLevelLyrics(metadataResult)) {
                    Log.w(TAG, "命中路径库逐字歌词，直接返回")
                    guardedCallback.onDownloadFinished(listOf(payload))
                    return@launch
                }
                Log.w(
                    TAG,
                    "路径库歌词无逐字，记录为回退候选，共 ${metadataResult.rich.size} 行"
                )
                if (fallbackLocalResult == null) fallbackLocalResult = payload
            }

            // 2. 云端搜索阶段（不再被本地结果包裹，独立执行）
            }
            val cloudOutcome = if (settings.cloudEnabled) searchCloudWordLevelLyricsIncremental(
                options = options,
                progress = ::progress,
                onProvisional = { guardedCallback.onDownloadProvisional(listOf(it)) },
                canProvisional = { item ->
                    // 与最终选择保持一致：逐字/对唱结果才优先于本地普通歌词，
                    // 否则有本地备胎时不抢先发送。
                    containsWordLevelLyrics(item.lyrics) || fallbackLocalResult == null
                }
            ) else null
            val cloudResult = cloudOutcome?.result
            val deliverFinal = cloudOutcome?.deliverFinal ?: true

            if (cloudResult != null) {
                // 判断云端搜到的是否包含逐字时间轴
                val isCloudWordLevel = containsWordLevelLyrics(cloudResult.lyrics)

                if (isCloudWordLevel) {
                    Log.w(TAG, "云端命中逐字歌词，优先使用: ${cloudResult.provider.id}")
                    saveToLrcFile(path, cloudResult.lyrics)
                    if (deliverFinal) guardedCallback.onDownloadFinished(listOf(cloudResult))
                    return@launch
                }

                // 云端只是普通歌词，此时如果本地有普通歌词备胎，优先用本地的！
                if (fallbackLocalResult != null) {
                    Log.w(
                        TAG,
                        "云端仅为普通歌词，优先使用本地备胎: ${fallbackLocalResult.provider.id}"
                    )
                    guardedCallback.onDownloadFinished(listOf(fallbackLocalResult))
                    return@launch
                }

                // 云端是普通歌词，且本地完全没有歌词 (例如 WebDAV)
                Log.w(TAG, "本地无歌词，命中云端普通歌词: ${cloudResult.provider.id}")
                if (deliverFinal) guardedCallback.onDownloadFinished(listOf(cloudResult))
                return@launch
            }

            // 3. 云端完全没搜到，但本地有备胎
            if (fallbackLocalResult != null) {
                Log.w(TAG, "云端无可用结果，使用本地备胎: ${fallbackLocalResult.provider.id}")
                guardedCallback.onDownloadFinished(listOf(fallbackLocalResult))
                return@launch
            }

            // 4. 彻底没歌词
            Log.w(TAG, "未找到可用歌词结果")
            guardedCallback.onDownloadFinished(emptyList())
        }
    }

    fun cancel() {
        requestGeneration.incrementAndGet()
        currentTask?.cancel()
        currentTask = null
    }

    /**
     * 判断传入的元数据是否是播放器广播的无效加载状态
     */
    private fun isInvalidMetadata(options: SearchOptions): Boolean {
        val title = options.trackName?.lowercase(Locale.getDefault()) ?: ""
        val artist = options.artistName?.lowercase(Locale.getDefault()) ?: ""
        val album = options.albumName?.lowercase(Locale.getDefault()) ?: ""
        val normalizedTitle = title.trim()
        val normalizedArtist = artist.trim()
        val normalizedAlbum = album.trim()

        // 定义播放器加载、扫描等状态的常见占位关键词
        val invalidKeywords = listOf(
            "正在扫描", "正在加载", "neutron music player", 
            "正在进行的任务", "媒体渲染器","媒体服务器媒体渲染器"
        )
        

        // 只要包含其中一个关键词，就认为是假的元数据
        if (invalidKeywords.any { title.contains(it) || artist.contains(it) || album.contains(it) }) {
            return true
        }

        val invalidPlaceholders = setOf("-", "--", "-/-", "/", "//", "unknown", "<unknown>", "null", "n/a")
        val titleIsPlaceholder = normalizedTitle in invalidPlaceholders
        val artistIsPlaceholder = normalizedArtist in invalidPlaceholders
        val albumIsPlaceholder = normalizedAlbum in invalidPlaceholders || normalizedAlbum.isBlank()
        if (titleIsPlaceholder && artistIsPlaceholder && albumIsPlaceholder) {
            Log.w(
                TAG,
                "跳过无用歌曲: title=${options.trackName}, artist=${options.artistName}, album=${options.albumName}"
            )
            return true
        }

        // 顺便拦截：如果歌名和歌手都是空的，那也没必要搜了
        if (title.isBlank() && artist.isBlank()) {
            return true
        }

        return false
    }

    private fun saveToLrcFile(audioFilePath: String?, result: LyricsResult) {
        val settings = RuntimeBridge.settings
        if (!settings.saveCloud || audioFilePath.isNullOrBlank() || !audioFilePath.startsWith("/")) return
        try {
            val saved = io.github.proify.lyricon.localprovider.lyrics.CloudLyricsFileSaver.save(
                java.io.File(audioFilePath), result, settings.overwriteCloud)
            if (saved) Log.i(TAG, "云端歌词已完整保存到音乐同目录")
        } catch (error: Exception) {
            // The in-memory result can still be delivered to Lyricon if disk access fails.
            Log.e(TAG, "保存云端歌词失败，原文件已保留: ${error.javaClass.simpleName}")
        }
    }

        private object EmbeddedProviderPlaceholder : io.github.proify.lyricon.localprovider.model.LyricsProvider {
            override val id = "Embedded"
            override suspend fun search(
                query: String?,
                trackName: String?,
                artistName: String?,
                albumName: String?,
                limit: Int
            ): List<io.github.proify.lyricon.localprovider.model.LyricsResult> = emptyList()
        }

        private class CloudProviderPlaceholder(override val id: String) :
            io.github.proify.lyricon.localprovider.model.LyricsProvider {
            override suspend fun search(
                query: String?,
                trackName: String?,
                artistName: String?,
                albumName: String?,
                limit: Int
            ): List<io.github.proify.lyricon.localprovider.model.LyricsResult> = emptyList()
        }

        private fun containsWordLevelLyrics(result: LyricsResult): Boolean {
            return LyricTiming.hasWordTiming(result.rich)
        }

        private suspend fun searchCloudWordLevelLyrics(options: SearchOptions): ProviderLyrics? {
            val normalizedTitle = normalizeTitle(options.trackName)
            val normalizedArtist = normalizeArtist(options.artistName)
            val normalizedAlbum = normalizeAlbum(options.albumName)
            val artistTokens = normalizedArtist?.split(" ")?.filter { it.isNotBlank() }?.toSet().orEmpty()
            val searchTitle = normalizeTitle(options.trackName) ?: options.trackName
            val searchArtist = normalizeArtist(options.artistName) ?: options.artistName
            val searchAlbum = normalizeAlbum(options.albumName) ?: options.albumName

            Log.w(
                TAG,
                "[搜索中...] title=$searchTitle, artist=$searchArtist, album=$searchAlbum, durationMs=${options.durationMs}"
            )
            val cloudResults = createCloudLyrics().search {
                trackName = searchTitle
                artistName = searchArtist
                albumName = searchAlbum
                perProviderLimit = 3
                maxTotalResults = 18
                filter { item ->
                    val titleScore = titleMatchScore(normalizedTitle, item.lyrics.trackName)
                    val artistScore = if (artistTokens.isNotEmpty()) {
                        artistMatchScore(artistTokens, item.lyrics.artistName)
                    } else {
                        0
                    }
                    val lyricDuration = effectiveDurationMs(item.lyrics)
                    val durationScore = durationMatchScore(options.durationMs, lyricDuration)

                    Log.w(
                        TAG,
                        "Filter check: [${item.provider.id}] ${item.lyrics.trackName} - ${item.lyrics.artistName}" +
                                "\n标题: ${item.lyrics.trackName} vs $normalizedTitle (Score: $titleScore)" +
                                "\n歌手: ${item.lyrics.artistName} vs $artistTokens (Score: $artistScore)" +
                                "\n时长: ${lyricDuration / 1000.0}s vs ${options.durationMs / 1000.0}s (Score: $durationScore)"
                    )

                    if (titleScore == 0) return@filter false
                    if (artistTokens.isNotEmpty() && artistScore == 0) return@filter false
                    true
                }
                prefer(40) { item -> titleMatchScore(normalizedTitle, item.lyrics.trackName) >= 3 }
                prefer(30) { item -> artistMatchScore(artistTokens, item.lyrics.artistName) > 0 }
                prefer(2) { item -> item.provider.id == AppleMusicProvider.ID }
                prefer(2) { item -> albumMatchScore(normalizedAlbum, item.lyrics.albumName) > 0 }
                if (options.durationMs > 0) {
                    prefer(3) { item ->
                        val lyricDuration = effectiveDurationMs(item.lyrics)
                        durationMatchScore(options.durationMs, lyricDuration) >= 3
                    }
                    prefer(2) { item ->
                        val lyricDuration = effectiveDurationMs(item.lyrics)
                        durationMatchScore(options.durationMs, lyricDuration) >= 2
                    }
                    prefer(1) { item ->
                        val lyricDuration = effectiveDurationMs(item.lyrics)
                        durationMatchScore(options.durationMs, lyricDuration) >= 1
                    }
                }
            }
            val topResults = cloudResults.take(10).mapIndexed { index, item ->
                val duration = effectiveDurationMs(item.lyrics)
                "${index + 1}. [${item.provider.id}] ${item.lyrics.trackName} - ${item.lyrics.artistName} [${item.lyrics.albumName}] (${formatDuration(duration)})"
            }
            if (topResults.isNotEmpty()) {
                Log.w(TAG, "云搜索结果:\n${topResults.joinToString("\n")}")
            } else {
                Log.w(TAG, "云搜索结果为空")
            }
            
            // 优先获取逐字/对唱歌词，如果找不到，则拿回匹配度最高的普通云端歌词保底
            val rawCloudResult = cloudResults.firstOrNull { containsWordLevelOrDuetLyrics(it.lyrics) }
                ?: cloudResults.firstOrNull() 
                ?: return null

            val localResult = LyricsResult(
                trackName = rawCloudResult.lyrics.trackName,
                artistName = rawCloudResult.lyrics.artistName,
                albumName = rawCloudResult.lyrics.albumName,
                rich = rawCloudResult.lyrics.rich,
                instrumental = rawCloudResult.lyrics.instrumental
            )

            return ProviderLyrics(
                provider = CloudProviderPlaceholder(rawCloudResult.provider.id),
                lyrics = localResult
            )
        }

        private data class SelectedLyrics(
            val item: io.github.proify.cloudlyric.ProviderLyrics,
            val score: Int,
            val wordLevel: Boolean
        )

        private data class CloudOutcome(
            val result: ProviderLyrics?,
            /** 最终结果是否需要再交付一次；已提前交付且没有更好结果时为 false。 */
            val deliverFinal: Boolean
        )

        private fun selectedLyrics(candidate: CloudCandidate): SelectedLyrics =
            SelectedLyrics(
                candidate.item,
                candidate.finalScore,
                containsWordLevelOrDuetLyrics(candidate.item.lyrics)
            )

        private fun selectBest(candidates: List<CloudCandidate>): SelectedLyrics? {
            if (candidates.isEmpty()) return null
            val sorted = candidates.sortedByDescending { it.finalScore }
            val chosen = sorted.firstOrNull {
                RuntimeBridge.settings.wordFirst && containsWordLevelOrDuetLyrics(it.item.lyrics)
            } ?: sorted.first()
            return selectedLyrics(chosen)
        }

        /** 同一歌词身份（来源 + 歌曲信息）不重复推送。 */
        private fun sameSelection(a: SelectedLyrics, b: SelectedLyrics): Boolean =
            a.item.provider.id == b.item.provider.id &&
                a.item.lyrics.trackName == b.item.lyrics.trackName &&
                a.item.lyrics.artistName == b.item.lyrics.artistName &&
                a.item.lyrics.albumName == b.item.lyrics.albumName &&
                a.item.lyrics.durationMs == b.item.lyrics.durationMs

        private fun betterSelection(a: SelectedLyrics, b: SelectedLyrics): Boolean =
            if (RuntimeBridge.settings.wordFirst && a.wordLevel != b.wordLevel) a.wordLevel
            else a.score > b.score

        private suspend fun searchCloudWordLevelLyricsIncremental(
            options: SearchOptions,
            progress: (String) -> Unit,
            onProvisional: (ProviderLyrics) -> Unit,
            canProvisional: (io.github.proify.cloudlyric.ProviderLyrics) -> Boolean
        ): CloudOutcome? {
            val normalizedTitle = normalizeTitle(options.trackName)
            val normalizedArtist = normalizeArtist(options.artistName)
            val normalizedAlbum = normalizeAlbum(options.albumName)
            val artistTokens = normalizedArtist?.split(" ")?.filter { it.isNotBlank() }?.toSet().orEmpty()
            val searchTitle = normalizeTitle(options.trackName) ?: options.trackName
            val searchArtist = normalizeArtist(options.artistName) ?: options.artistName
            val searchAlbum = normalizeAlbum(options.albumName) ?: options.albumName

            Log.w(
                TAG,
                "[搜索中...] title=$searchTitle, artist=$searchArtist, album=$searchAlbum, durationMs=${options.durationMs}"
            )

            val providers = createCloudProviders()
            if (providers.isEmpty()) return null

            val providerScope = CoroutineScope(kotlinx.coroutines.currentCoroutineContext() + Dispatchers.IO + SupervisorJob(kotlinx.coroutines.currentCoroutineContext()[Job]))
            val channel = Channel<ProviderBatchResult>(Channel.UNLIMITED)

            providers.forEach { provider ->
                providerScope.launch {
                    val rawResults = runCatching {
                        kotlinx.coroutines.withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                            provider.search(
                                query = null,
                                trackName = searchTitle,
                                artistName = searchArtist,
                                albumName = searchAlbum,
                                limit = 3
                            ).take(3)
                        }
                    }.getOrElse { error ->
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        Log.w(
                            TAG,
                            "Provider failed: ${provider.id}, reason=${error::class.java.simpleName}: ${error.message.orEmpty()}"
                        )
                        emptyList()
                    } ?: run {
                        Log.w(TAG, "Provider timed out: ${provider.id}")
                        emptyList()
                    }

                    val candidates = rawResults.mapNotNull { lyrics ->
                        evaluateCloudCandidate(
                            item = io.github.proify.cloudlyric.ProviderLyrics(provider, lyrics),
                            normalizedTitle = options.trackName,
                            normalizedAlbum = options.albumName,
                            artistTokens = options.artistName?.let { setOf(it) }.orEmpty(),
                            durationMs = options.durationMs
                        )
                    }

                    channel.trySend(ProviderBatchResult(provider.id, candidates))
                }
            }

            progress("搜索云端歌词 · 0/${providers.size} 个来源完成")
            val collectedCandidates = mutableListOf<CloudCandidate>()
            var provisional: SelectedLyrics? = null
            try {
                repeat(providers.size) { completed ->
                    val batchResult = channel.receive()
                    collectedCandidates += batchResult.candidates
                    progress("云端搜索与评分 · ${completed + 1}/${providers.size} 个来源完成")

                    val earlyAccepted = batchResult.candidates
                        .filter { RuntimeBridge.settings.wordFirst && it.isWordLevel && it.finalScore >= 99 }
                        .maxByOrNull { it.finalScore }

                    if (earlyAccepted != null) {
                        val selected = selectedLyrics(earlyAccepted)
                        Log.w(
                            TAG,
                            "提前获的歌词的源: [${earlyAccepted.item.provider.id}] ${earlyAccepted.item.lyrics.trackName} - ${earlyAccepted.item.lyrics.artistName} (score=${earlyAccepted.finalScore})"
                        )
                        val deliver = provisional == null ||
                            (!sameSelection(selected, provisional) && betterSelection(selected, provisional))
                        return CloudOutcome(cloudResultToLocal(selected.item), deliver)
                    }

                    // 除最后一个来源外都已返回：先把当前最优结果发出去，不等慢源。
                    if (provisional == null && providers.size > 1 && completed == providers.size - 2) {
                        val selected = selectBest(collectedCandidates)
                        if (selected != null && canProvisional(selected.item)) {
                            provisional = selected
                            Log.w(
                                TAG,
                                "提前交付云端结果: [${selected.item.provider.id}] ${selected.item.lyrics.trackName} - ${selected.item.lyrics.artistName} (score=${selected.score})"
                            )
                            onProvisional(cloudResultToLocal(selected.item))
                        }
                    }
                }
            } finally {
                channel.close()
                providerScope.coroutineContext[Job]?.cancel()
            }

            val sortedCandidates = collectedCandidates.sortedByDescending { it.finalScore }
            val cloudResults = sortedCandidates.map { it.item }
            val topResults = cloudResults.take(10).mapIndexed { index, item ->
                val duration = effectiveDurationMs(item.lyrics)
                "${index + 1}. [${item.provider.id}] ${item.lyrics.trackName} - ${item.lyrics.artistName} [${item.lyrics.albumName}] (${formatDuration(duration)})"
            }
            if (topResults.isNotEmpty()) {
                Log.w(TAG, "云搜索结果:\n${topResults.joinToString("\n")}")
            } else {
                Log.w(TAG, "云搜索结果为空")
            }

            val finalSelected = selectBest(collectedCandidates)
            val finalResult = finalSelected?.let { cloudResultToLocal(it.item) }
            val deliverFinal = when {
                provisional == null -> true
                finalSelected == null -> false
                else -> !sameSelection(finalSelected, provisional) &&
                    betterSelection(finalSelected, provisional)
            }
            if (finalSelected != null && provisional != null && !deliverFinal) {
                Log.w(TAG, "最后一个来源未产生更好结果，保留提前交付的歌词")
            }
            return CloudOutcome(finalResult, deliverFinal)
        }

        private fun evaluateCloudCandidate(
            item: io.github.proify.cloudlyric.ProviderLyrics,
            normalizedTitle: String?,
            normalizedAlbum: String?,
            artistTokens: Set<String>,
            durationMs: Long
        ): CloudCandidate? {
            val score = io.github.proify.lyricon.localprovider.search.MatchScorer.evaluate(
                io.github.proify.lyricon.localprovider.search.MatchTarget(normalizedTitle, artistTokens.joinToString(" "), normalizedAlbum, durationMs),
                io.github.proify.lyricon.localprovider.search.MatchTarget(item.lyrics.trackName, item.lyrics.artistName, item.lyrics.albumName, item.lyrics.durationMs),
                RuntimeBridge.settings.matchRules
            )
            if (!score.eligible) return null
            return CloudCandidate(item, score.total,
                (score.parts[0].similarity.orZero() * 100).toInt(),
                (score.parts[1].similarity.orZero() * 100).toInt(),
                (score.parts[2].similarity.orZero() * 100).toInt(),
                (score.parts[3].similarity.orZero() * 100).toInt(), containsWordLevelLyrics(item.lyrics))
        }
        private fun Double?.orZero(): Double = this ?: 0.0

        private fun calculateCloudIntegrityScore(lyrics: io.github.proify.cloudlyric.LyricsResult): Int {
            var score = 0
            if (lyrics.trackName.isNullOrBlank().not()) score += 20
            if (lyrics.artistName.isNullOrBlank().not()) score += 20
            if (lyrics.albumName.isNullOrBlank().not()) score += 10
            if (lyrics.rich.isNotEmpty()) score += 50
            return score
        }

        private fun cloudResultToLocal(item: io.github.proify.cloudlyric.ProviderLyrics): ProviderLyrics {
            val localResult = LyricsResult(
                trackName = item.lyrics.trackName,
                artistName = item.lyrics.artistName,
                albumName = item.lyrics.albumName,
                rich = item.lyrics.rich,
                instrumental = item.lyrics.instrumental
            )
            return ProviderLyrics(
                provider = CloudProviderPlaceholder(item.provider.id),
                lyrics = localResult
            )
        }

        private fun containsWordLevelLyrics(result: io.github.proify.cloudlyric.LyricsResult): Boolean {
            return LyricTiming.hasWordTiming(result.rich)
        }

        private fun containsWordLevelOrDuetLyrics(result: io.github.proify.cloudlyric.LyricsResult): Boolean {
            return LyricTiming.hasWordTiming(result.rich) || result.rich.any { line ->
                !line.secondary.isNullOrBlank() || line.isAlignedRight
            }
        }

        private fun effectiveDurationMs(result: io.github.proify.cloudlyric.LyricsResult): Long {
            return result.durationMs.takeIf { it > 0L }
                ?: result.rich.lastOrNull()?.end
                ?: 0L
        }

        private fun normalizeTitle(text: String?): String? {
            if (text.isNullOrBlank()) return null
            val lower = text.lowercase(Locale.getDefault())
            val keepKeywords = listOf(
                "version", "ver", "demo", "remix", "live", "edition",
                "国语", "国语版", "粤语", "粤语版", "日语", "日语版", "英语", "英语版", "粤", "国",
                "acoustic", "instrumental", "inst", "伴奏", "伴唱",
                "remaster", "remastered", "edit", "radio",
                "ost", "tv size", "short", "original", "bonus"
            )
            val removedBrackets = lower.replace(
                Regex("""[\(（\[\【]([^\)\）\]\】]*)[\)\）\]\】]""")
            ) { matchResult ->
                val fullMatch = matchResult.value
                val bracketContent = matchResult.groupValues[1]
                if (keepKeywords.any { bracketContent.contains(it) }) {
                    if (fullMatch.startsWith("(") && fullMatch.endsWith(")")) fullMatch else bracketContent
                } else {
                    " "
                }
            }
            return removedBrackets
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { null }
        }

        private fun normalizeArtist(text: String?): String? {
            val normalized = normalizeCommon(text) ?: return null
            val connectionWordsRegex = Regex("\\b(feat\\.|feat|ft\\.|ft|with|vs\\.|vs)\\b")
            return normalized
                .replace(connectionWordsRegex, " ")
                .replace("/", " ")
                .replace(",", " ")
                .replace("、", " ")
                .replace("&", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { null }
        }

        private fun normalizeAlbum(text: String?): String? {
            val normalized = normalizeCommon(text) ?: return null
            return normalized
                .replace(Regex("\\s+-\\s+(single|ep|album)$"), "")
                .replace(Regex("\\b(ep)\\b"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { null }
        }

        private fun normalizeCommon(text: String?): String? {
            if (text.isNullOrBlank()) return null
            val lower = text.lowercase(Locale.getDefault())
            val removedBrackets = lower.replace(Regex("[\\(（\\[【].*?[\\)）\\]】]"), " ")
            return removedBrackets
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { null }
        }

        private fun titleMatchScore(targetTitle: String?, resultTitle: String?): Int {
            val target = normalizeTitle(targetTitle) ?: return 0
            val result = normalizeTitle(resultTitle) ?: return 0
            if (target == result) return 3
            if (result.contains(target) || target.contains(result)) return 2
            val targetTokens = target.split(" ").filter { it.isNotBlank() }.toSet()
            val resultTokens = result.split(" ").filter { it.isNotBlank() }.toSet()
            return if (targetTokens.intersect(resultTokens).isNotEmpty()) 1 else 0
        }

        private fun artistMatchScore(targetTokens: Set<String>, resultArtist: String?): Int {
            if (targetTokens.isEmpty()) return 0
            val resultTokens = normalizeArtist(resultArtist)
                ?.split(" ")
                ?.filter { it.isNotBlank() }
                ?.toSet()
                .orEmpty()
            return if (targetTokens.intersect(resultTokens).isNotEmpty()) 2 else 0
        }

        private fun albumMatchScore(targetAlbum: String?, resultAlbum: String?): Int {
            val target = normalizeAlbum(targetAlbum) ?: return 0
            val result = normalizeAlbum(resultAlbum) ?: return 0
            return if (target == result || result.contains(target) || target.contains(result)) 1 else 0
        }

        private fun durationMatchScore(targetDuration: Long, resultDuration: Long): Int {
            if (targetDuration <= 0 || resultDuration <= 0) return 0
            val diff = abs(targetDuration - resultDuration)
            return when {
                diff < 1000 -> 3
                diff < 2000 -> 2
                diff < 5000 -> 1
                else -> 0
            }
        }

        private fun formatDuration(durationMs: Long): String {
            val totalSeconds = (durationMs / 1000).coerceAtLeast(0)
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            return "%02d:%02d".format(minutes, seconds)
        }
    }

data class SearchOptions(
    var trackName: String? = null,
    var artistName: String? = null,
    var albumName: String? = null,
    var durationMs: Long = 0L,
    var enableLocalSearch: Boolean = false,
    var audioFilePath: String? = null
)

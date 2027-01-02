package io.legado.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.script.ScriptException
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.repository.BookRepository
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudContentSplitter
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCursor
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackQueue
import io.legado.app.domain.model.readaloud.ReadAloudSplitUnit
import io.legado.app.domain.model.readaloud.mergeSmartSpeechUnits
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.RoutedSpeechVoice
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechEngineRoute
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechVoiceRouter
import io.legado.app.domain.model.readaloud.SpeechVoiceSelection
import io.legado.app.domain.model.readaloud.shouldSpeakChapterTitle
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.usecase.AutoCastOnlineVoicesUseCase
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.domain.usecase.RefineSpeechWithAiUseCase
import io.legado.app.domain.usecase.resolveEffectiveSpeechAnalysisMode
import io.legado.app.domain.usecase.ruleResolverVersion
import io.legado.app.exception.NoStackTraceException
import io.legado.app.feature.reader.core.cast.CastMarkers
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.feature.reader.core.readaloud.readAloudSpeechText
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.exoplayer.InputStreamDataSource
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.readaloud.cast.CastSpeechOverlay
import io.legado.app.help.readaloud.cast.LegacyVoiceBindingBackfill
import io.legado.app.help.readaloud.playback.ChapterAudioPreCacheCoordinator
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.help.readaloud.playback.CloudTtsAudioSynthesizer
import io.legado.app.help.readaloud.playback.DynamicConcurrencyLimiter
import io.legado.app.help.readaloud.playback.FishAudioCloudTtsProvider
import io.legado.app.help.readaloud.playback.FishAudioErrorKind
import io.legado.app.help.readaloud.playback.FishAudioException
import io.legado.app.help.readaloud.playback.PlaybackSpeedLimits
import io.legado.app.help.readaloud.playback.plainPlaybackParameters
import io.legado.app.help.readaloud.playback.KeyedMutexRegistry
import io.legado.app.help.readaloud.playback.PreCacheChapterPlan
import io.legado.app.help.readaloud.playback.PreCacheCueItem
import io.legado.app.help.readaloud.playback.PreCacheExemptionStore
import io.legado.app.help.readaloud.playback.ReadAloudAudioStore
import io.legado.app.help.readaloud.playback.cloudTtsAudioCacheSourceKey
import io.legado.app.help.readaloud.playback.commitSpeakPartFile
import io.legado.app.help.readaloud.playback.createUniqueSpeakPartFile
import io.legado.app.help.readaloud.playback.preCacheSpeakFileName
import io.legado.app.help.readaloud.playback.preCacheSynthesisSpeechRate
import io.legado.app.help.readaloud.playback.readAloudPlaybackSpeed
import io.legado.app.help.readaloud.playback.shouldSkipCloudSpeech
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudConfigurationIssue
import io.legado.app.model.resolveReadAloudSynthesisIssue
import io.legado.app.model.ReadBook
import io.legado.app.service.readaloud.ReadAloudBookSession
import io.legado.app.ui.config.readConfig.ReadConfig
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.StringUtils
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import org.koin.java.KoinJavaComponent.get
import org.mozilla.javascript.WrappedException
import splitties.init.appCtx
import splitties.systemservices.notificationManager

internal data class EnqueueCueTicket(
    val sessionGeneration: Long,
    val segmentId: String,
    val segmentIds: Set<String> = setOf(segmentId),
)

/** 挂起前原子捕获下标对应的真实片段 id，避免挂起期间计划/代际变化后按旧下标错位登记水位。 */
internal fun buildEnqueueCueTicket(
    hasSpeechPlaybackQueue: Boolean,
    speechPlan: List<SpeechPlanItem>,
    leadingTitleCueCount: Int,
    index: Int,
    sessionGeneration: Long,
): EnqueueCueTicket? {
    if (!hasSpeechPlaybackQueue) return null
    val item = speechPlan.getOrNull(index - leadingTitleCueCount) ?: return null
    val segmentId = item.segment.id
    val segmentIds = item.sourceSegmentIds.ifEmpty { listOf(segmentId) }.toSet()
    return EnqueueCueTicket(sessionGeneration, segmentId, segmentIds)
}

/** 主线程原子捕获的片段快照：cue、合成文本与预留 segmentId 必须来自同一份队列/计划。 */
internal data class CapturedCueSnapshot(
    val sessionGeneration: Long,
    val segmentId: String?,
    val cue: ReadAloudPlaybackCue?,
    val text: String,
    val segmentIds: Set<String> = setOfNotNull(segmentId),
)

/**
 * 主线程一次读齐这一格的 cue、文本与 segmentId 水位：
 * 队列尾部被同代际替换时，要么整份快照来自旧队列/计划，要么整份来自新队列/计划，
 * 绝不把新句文本与旧 segmentId 拼在一起。
 */
internal fun captureCueSnapshot(
    hasSpeechPlaybackQueue: Boolean,
    speechPlan: List<SpeechPlanItem>,
    leadingTitleCueCount: Int,
    cues: List<ReadAloudPlaybackCue>,
    contentList: List<String>,
    index: Int,
    sessionGeneration: Long,
): CapturedCueSnapshot? {
    val text = contentList.getOrNull(index) ?: return null
    val cue = cues.getOrNull(index)
    val planItem = speechPlan.getOrNull(index - leadingTitleCueCount)
    val ticket = buildEnqueueCueTicket(
        hasSpeechPlaybackQueue = hasSpeechPlaybackQueue,
        speechPlan = speechPlan,
        leadingTitleCueCount = leadingTitleCueCount,
        index = index,
        sessionGeneration = sessionGeneration,
    )
    return CapturedCueSnapshot(
        sessionGeneration = sessionGeneration,
        segmentId = ticket?.segmentId,
        cue = cue,
        text = text,
        segmentIds = ticket?.segmentIds
            ?: planItem?.sourceSegmentIds?.toSet()
            ?: setOfNotNull(ticket?.segmentId),
    )
}

/** 仅当捕获代际仍为当前会话代际时返回要登记的真实片段 id。 */
internal fun resolveEnqueuedSegmentId(
    ticket: EnqueueCueTicket?,
    currentSessionGeneration: Long,
): String? = ticket
    ?.takeIf { it.sessionGeneration == currentSessionGeneration }
    ?.segmentId

/** 合并 cue 可能由多个原始分析片段组成，水位必须登记全部片段 id。 */
internal fun resolveEnqueuedSegmentIds(
    ticket: EnqueueCueTicket?,
    currentSessionGeneration: Long,
): Set<String> = ticket
    ?.takeIf { it.sessionGeneration == currentSessionGeneration }
    ?.segmentIds
    .orEmpty()

/**
 * 在线朗读
 */
@SuppressLint("UnsafeOptInUsageError")
internal fun shouldRecordPreCacheAudioCache(cacheFile: File): Boolean =
    cacheFile.length() > 0L && !ReadAloudAudioStore.isSilentPlaceholder(cacheFile)

class HttpReadAloudService : BaseReadAloudService(),
    Player.Listener {
    override val useSpeechPlaybackQueue: Boolean = true

    protected override val currentSpeechRate: Float
        get() = globalPlaybackSpeed

    private val readAloudSettingsGateway = GlobalContext.get().get<ReadAloudSettingsGateway>()
    @Volatile
    private var readAloudSettings: ReadAloudSettings = readAloudSettingsGateway.currentSettings

    /**
     * 全局语速倍率, 由设置里的朗读语速换算而来, 在播放端 (ExoPlayer) 变速,
     * 对所有来源的音频 (http/系统/云端合成) 统一生效。
     */
    private val globalPlaybackSpeed: Float
        get() = readAloudPlaybackSpeed(readAloudSettings)

    /** 全局任务上限；实际配额在共用合成器中约束。 */
    private fun synthesisConcurrency(): Int = readAloudSettings.ttsConcurrency

    /** 供章节下载/流式预合成共用的动态并发限制器。 */
    private val synthesisLimiter by lazy { DynamicConcurrencyLimiter(readAloudSettings.ttsConcurrency) }

    /** 把最新 TTS 并发数同步到 Fish Audio 供应商、本地合成限流器与整章预缓存协同器，改完即时生效。 */
    private fun applyTtsConcurrency(limit: Int) {
        val clamped = limit.coerceIn(
            DynamicConcurrencyLimiter.MIN_LIMIT,
            DynamicConcurrencyLimiter.MAX_LIMIT,
        )
        FishAudioCloudTtsProvider.updateConcurrency(clamped)
        synthesisLimiter.setLimit(clamped)
        if (::preCacheCoordinator.isInitialized) {
            preCacheCoordinator.updateMaxConcurrency(clamped)
        }
    }

    private data class PreDownloadChapter(
        val chapterIndex: Int,
        val chapterTitle: String,
        val queue: ReadAloudPlaybackQueue,
        val contentList: List<String>,
    )

    private val exoPlayer: ExoPlayer by lazy {
        ExoPlayer.Builder(this).build()
    }

    /** 全局语速只走 ExoPlayer 原生变速，不做变调/变声。 */
    private fun applyPlaybackSpeed() {
        exoPlayer.playbackParameters = plainPlaybackParameters(globalPlaybackSpeed)
    }

    // 缓存目录优先外部存储，externalCacheDir 不可用时退回内部 cacheDir
    private val ttsFolderPath: String by lazy {
        val baseDir = externalCacheDir ?: cacheDir
        baseDir.absolutePath + File.separator + "httpTTS" + File.separator
    }

    private val cache by lazy {
        val baseDir = externalCacheDir ?: cacheDir
        SimpleCache(
            File(baseDir, "httpTTS_cache"),
            LeastRecentlyUsedCacheEvictor(128 * 1024 * 1024),
            StandaloneDatabaseProvider(appCtx)
        )
    }
    private val cacheDataSinkFactory by lazy {
        CacheDataSink.Factory()
            .setCache(cache)
    }
    private val loadErrorHandlingPolicy by lazy {
        CustomLoadErrorHandlingPolicy()
    }
    private val speechRate: Int
        get() = preCacheSynthesisSpeechRate(readAloudSettings)
    private var downloadTask: Coroutine<*>? = null
    private var preDownloadJob: Job? = null
    /** 已完成（或确认无可用引擎提前结束）预下载的 playbackGeneration，避免暂停恢复反复重跑。 */
    @Volatile
    private var preDownloadCompletedGeneration = -1L
    private var preCacheTask: Coroutine<*>? = null
    @Volatile
    private var preCacheTouchChapterAccess: Boolean = false
    private lateinit var preCacheCoordinator: ChapterAudioPreCacheCoordinator
    private var preCacheNotificationShown = false
    private var lastPreCacheNotifyMs = 0L
    private var playIndexJob: Job? = null
    private var playbackGeneration = 0L
    /** 本章合成任务所属代际；STATE_ENDED 据此判断原生产任务是否仍在同代运行。 */
    @Volatile
    private var downloadTaskGeneration = -1L
    /** 预读因后续句配置/合成失败提前停止时的代际；STATE_ENDED 据此决定是否接管下一句。 */
    @Volatile
    private var preReadStoppedGeneration = -1L
    /** STATE_ENDED 发生时原生产任务仍在运行；由该任务收尾时决定是否接管下一句。 */
    @Volatile
    private var queueEndedWhileProducing = false
    private var synthesisNeedsRestart = false
    private var paragraphIntervalJob: Coroutine<*>? = null
    private var paragraphResumeJob: Coroutine<*>? = null
    private var downloadErrorNo: Int = 0
    private var playErrorNo = 0

    /** 当前活跃播放会话的代际（play 时捕获），路由回退上报按它防串章/过期。 */
    @Volatile
    private var liveSessionGeneration: Long = -1L

    /** 已上报过的回退段键，避免同一段在重试/流式双路由里重复刷屏。 */
    private val reportedFallbackCueKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val downloadTaskActiveLock = Mutex()
    private val cloudTtsEngineGateway by lazy { GlobalContext.get().get<CloudTtsEngineGateway>() }
    private val cloudTtsAudioSynthesizer by lazy {
        CloudTtsAudioSynthesizer(cloudTtsEngineGateway)
    }

    override fun startForegroundNotification() {
        if (BaseReadAloudService.isPreCacheOnlyStartPending()) {
            startForegroundSafely(
                PRE_CACHE_NOTIFICATION_ID,
                buildPreCacheNotification(
                    ChapterPreCacheState(status = ChapterPreCacheStatus.Running)
                ),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            return
        }
        super.startForegroundNotification()
    }

    override fun onCreate() {
        super.onCreate()
        preCacheCoordinator = createPreCacheCoordinator()
        ReadAloud.preCacheCoordinator = preCacheCoordinator
        applyTtsConcurrency(readAloudSettings.ttsConcurrency)
        if (!isPreCacheOnlyService) {
            exoPlayer.addListener(this)
            applyPlaybackSpeed()
        }
        // 启动维护：先按当前会话确立活跃播放保护位，避免在保护位缺失时盲删正播章。
        val activeBookUrl = bookSession.book?.bookUrl
        val activeChapterIndex = bookSession.chapterIndex
        if (!activeBookUrl.isNullOrBlank() && activeChapterIndex >= 0) {
            chapterCacheCoordinator?.setActivePlayback(activeBookUrl, activeChapterIndex)
        }
        Coroutine.async { chapterCacheCoordinator?.evictAll() }
        lifecycleScope.launch {
            readAloudSettingsGateway.settings.collectLatest {
                readAloudSettings = it
                applyTtsConcurrency(it.ttsConcurrency)
                // 全局语速为播放端变速, 设置变化即时生效, 无需重新合成
                if (!isPreCacheOnlyService) applyPlaybackSpeed()
            }
        }
    }

    override fun onPlaybackModeActivated() {
        exoPlayer.addListener(this)
        applyPlaybackSpeed()
    }

    override fun onPlaybackStateReplaced() {
        super.onPlaybackStateReplaced()
        reportedFallbackCueKeys.clear()
        speechQueueRevision++
    }

    override fun onDestroy() {
        val preCacheOnly = isPreCacheOnlyService
        super.onDestroy()
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        audioDownloadTask?.cancel()
        if (::preCacheCoordinator.isInitialized) {
            preCacheCoordinator.cancel()
            if (ReadAloud.preCacheCoordinator === preCacheCoordinator) {
                ReadAloud.preCacheCoordinator = null
            }
        }
        preCacheTask?.cancel()
        preCacheTask = null
        preCacheNotificationShown = false
        notificationManager.cancel(PRE_CACHE_NOTIFICATION_ID)
        // 服务被销毁（用户退出朗读、任务被划掉、系统回收）时下载协程会被取消，
        // 而取消不会走 onError：不在这里收尾，界面会一直显示「下载中」。
        ReadAloudAudioStore.finishProgress()
        if (!preCacheOnly) {
            exoPlayer.release()
            cache.release()
        }
        chapterCacheCoordinator?.let { coordinator ->
            coordinator.clearActivePlayback()
            coordinator.clearActivePreCache()
            val ignoreGracePeriod = !preCacheOnly && readAloudSettings.audioCacheKeepChapters <= 0
            Coroutine.async {
                coordinator.evictAll(ignoreGracePeriod = ignoreGracePeriod)
            }
        }
    }

    override fun play() {
        playbackGeneration++
        liveSessionGeneration = bookSession.currentGeneration()
        pageChanged = false
        exoPlayer.stop()
        paragraphIntervalJob?.cancel()
        paragraphResumeJob?.cancel()
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            preparePlayback()
        } else {
            synthesisNeedsRestart = false
            super.play()
            downloadAndPlayAudios()
        }
    }

    /**
     * 段落间隔到点后的续播：只把「现在该播的这一格」交给播放器，不重建本章的合成任务。
     *
     * 约束：不能改用 [play]。它会 cancel 本章的合成循环，而 [createSpeakFile] 每读一块就 ensureActive，
     * 于是正在途的那一句连同服务端已回全的响应一起被丢掉，下一轮再向 TTS 请求同一句，
     * 段间静音就成了「一次完整重合成的耗时」，与 [ReadAloudSettings.ttsParagraphInterval] 无关。
     * 这一格的音频正由 [downloadAndPlayAudios] 那条还在跑的循环写进缓存，这里等它出现即可。
     */
    private fun playNextParagraph() {
        queueEndedWhileProducing = false
        pageChanged = false
        if (!requestFocus()) return
        if (contentList.isEmpty()) return
        super.play()
        liveSessionGeneration = bookSession.currentGeneration()
        val index = nowSpeak
        paragraphResumeJob?.cancel()
        val captured = captureCueSynthesis(index) ?: return
        val bookUrl = bookSession.book?.bookUrl
        val generation = playbackGeneration
        val enqueueTicket = captured.ticket
        paragraphResumeJob = execute(executeContext = IO) {
            val synthesis = cueSynthesisForSuspend(captured)
            val downloaded = downloadedSpeechItem(bookUrl, synthesis)
            val cached = if (downloaded == null) cachedSpeechItem(bookUrl, synthesis) else null
            val local = downloaded ?: cached
            if (local == null && !awaitSpeakFile(synthesis.fileName)) {
                launch(Main) { if (index == nowSpeak && !pause) play() }
                return@execute
            }
            launch(Main) {
                if (generation != playbackGeneration || index != nowSpeak || pause ||
                    exoPlayer.mediaItemCount != 0
                ) return@launch
                if (local != null) {
                    exoPlayer.setMediaItem(local)
                } else {
                    exoPlayer.setMediaItem(
                        MediaItem.Builder().setUri(Uri.fromFile(speakFileForPlay(synthesis.fileName)))
                            .setTag(synthesis.position).build()
                    )
                }
                exoPlayer.prepare()
                recordEnqueuedCue(enqueueTicket)
                lastEnqueuedCueIndex = maxOf(lastEnqueuedCueIndex, index)
                onCueEnqueued(generation)
            }
        }.onError {
            if (it !is CancellationException) failSynthesis(generation, it)
        }
    }

    /**
     * 等到这一格**有音频可播**。就绪只看正式名非空，不看 [hasSpeakFile]：无可发音字符的那一格
     * （空行、只剩角色标记、`——`/`……` 这类纯符号段）不请求引擎，循环给它的只有
     * [createSilentSound] 那份占位，而 [hasSpeakFile] 有意不把占位算成命中（占位是空壳，认了等于
     * 把这一句永久静音）。两边共用 hasSpeakFile 的话这一格永远不就绪，续播要白等满
     * [SPEAK_FILE_WAIT_MILLIS] 才退回 [play]，那段时间播放停死、引擎侧一个请求也没有，
     * 退回后整章重新请求一遍。
     *
     * 只看正式名非空不会认下半截文件：占位与真人声都由 [commitSpeakPart] 改名落成正式名，
     * 写完之前挂的是 `.part` 那个名字。
     */
    private suspend fun awaitSpeakFile(fileName: String): Boolean {
        var waitedMillis = 0L
        while (speakFileForPlay(fileName).length() <= 0L) {
            if (downloadTask?.isActive != true) break
            if (waitedMillis >= SPEAK_FILE_WAIT_MILLIS) break
            delay(SPEAK_FILE_POLL_MILLIS)
            waitedMillis += SPEAK_FILE_POLL_MILLIS
        }
        return speakFileForPlay(fileName).length() > 0L
    }

    /**
     * 段落之间的停顿还没走完。合成循环自己也会给「现在该播的这一格」上条目
     * （见 [downloadAndPlayAudios] 的 ttsParagraphInterval 分支），停顿期间不能让那一条抢先起播，
     * 否则间隔被吃掉；这一格的起播统一交给 [playNextParagraph]。
     */
    private val paragraphGapPending: Boolean
        get() = paragraphIntervalJob?.isActive == true || paragraphResumeJob?.isActive == true

    override fun playStop() {
        playbackGeneration++
        synthesisNeedsRestart = false
        downloadTask?.cancel()
        playIndexJob?.cancel()
        preDownloadJob?.cancel()
        paragraphIntervalJob?.cancel()
        paragraphResumeJob?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
    }

    // ---- 听书音频下载 ----

    /** 当前这一批下载。完成回调要按身份判断自己还是不是「当前」，所以必须跨线程可见。 */
    @Volatile
    private var audioDownloadTask: Coroutine<*>? = null

    /** 句子计数：并发合成时只有这一个写入点，用原子计数免得加锁。 */
    private val audioDownloadSentences = java.util.concurrent.atomic.AtomicInteger(0)

    /** 这一批里合成失败、没落进下载区的句子数。 */
    private val audioDownloadFailed = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 把 [start]..[end] 章的朗读音频合成到下载区（含只有本章：start == end）。
     *
     * 完全复用实时朗读那一条链路——同一个音色路由、同一个文件名算法、同一套引擎分派，
     * 只是不播。每句先合成进缓存目录，再把文件复制进下载区：缓存目录那套「临时名 + 改名」
     * 已经处理过「半截文件被当成缓存」的坑，不重做一遍；而缓存会被清、下载区不会。
     */
    private fun startAudioDownload(bookUrl: String, start: Int, end: Int) {
        val last = end.coerceAtLeast(start)
        // 先把引用摘掉再取消：上一批的完成回调要按这个引用判断自己还是不是「当前」，
        // 只要还挂着，它就会把这一批的进度清掉、甚至把服务停掉
        val previous = audioDownloadTask
        audioDownloadTask = null
        previous?.cancel()
        audioDownloadFailed.set(0)
        // 这里只写内存状态：onStartCommand 跑在主线程，查书、解析合成源都放到下载协程里，
        // 否则服务冷启动时阅读界面会先卡一下（Room 开了 allowMainThreadQueries，不报错只阻塞）
        ReadAloudAudioStore.beginDownload(bookUrl, last - start + 1)
        val task = execute(executeContext = IO) {
            val book = appDb.bookDao.getBook(bookUrl)
            if (book == null) {
                toastOnUi("找不到这本书，听书下载已取消")
                return@execute
            }
            // 下载链路按目标书独立解析路由，避免复用上一次朗读留下的全局 httpTTS/旧书路由。
            val targetRoute = ReadAloud.resolveReadAloudRoute(book)
            if (targetRoute.isUnconfigured || targetRoute.httpTts == null) {
                toastOnUi("听书下载需要先配置云 TTS 引擎")
                return@execute
            }
            val targetDefaultRoute = SpeechEngineRoute(
                engineType = targetRoute.defaultEngineType,
                engineId = targetRoute.defaultEngineId,
                speakerId = targetRoute.defaultSpeakerId,
            )
            var chapterDone = 0
            var consecutiveFailures = 0
            for (index in start..last) {
                ensureActive()
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index) ?: break
                val prepared = try {
                    getPreDownloadChapter(book, chapter)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.put(
                        "听书下载第${chapter.index}章正文准备失败" +
                            "（${classifyPreDownloadFailure(e)}）: ${e.localizedMessage}",
                    )
                    chapterDone++
                    consecutiveFailures++
                    if (consecutiveFailures >= 5) break
                    continue
                }
                chapterDone++
                if (prepared == null) {
                    consecutiveFailures++
                    if (consecutiveFailures >= 5) break
                    continue
                }
                consecutiveFailures = 0
                downloadChapterAudio(
                    book, chapter.index, prepared, chapterDone, targetDefaultRoute,
                )
            }
            upAudioDownloadNotification(force = true)
            toastOnUi("听书音频下载结束")
        }.onError {
            if (it !is CancellationException) {
                AppLog.put("听书音频下载失败\n${it.localizedMessage}", it)
                toastOnUi("听书音频下载失败：${it.localizedMessage}")
            }
        }
        audioDownloadTask = task
        // 正常结束、取消、异常、服务销毁都会走到这里。收尾放在完成回调里，是因为
        // Coroutine 的 onError 在协程被取消时不会执行（dispatchCallback 先看 isActive），
        // 只靠它收尾会让 progress 永远停在 running=true：按钮永久禁用、取消也没得点。
        task.invokeOnCompletion {
            // 已经被新一批下载顶掉时不能收尾：这时 audioDownloadTask 指向新任务，
            // 收尾会清掉新任务的进度，还会把正在跑新任务的服务停掉。
            if (audioDownloadTask !== task) return@invokeOnCompletion
            audioDownloadTask = null
            ReadAloudAudioStore.finishProgress()
            notificationManager.cancel(NotificationId.ReadAloudAudioDownload)
            stopSelfIfIdle()
        }
    }

    private suspend fun downloadChapterAudio(
        book: Book,
        chapterIndex: Int,
        prepared: PreDownloadChapter,
        chapterDone: Int,
        defaultRoute: SpeechEngineRoute,
    ) = coroutineScope {
        val bookUrl = book.bookUrl
        val speakableIndices = prepared.contentList.indices.filter { index ->
            speechText(prepared.contentList[index]).readAloudSpeechText().isNotEmpty()
        }
        val total = speakableIndices.size
        audioDownloadSentences.set(0)
        ReadAloudAudioStore.updateProgress {
            it.copy(
                chapterDone = chapterDone - 1,
                currentChapter = prepared.chapterTitle,
                sentenceTotal = total,
                sentenceDone = 0,
            )
        }
        // 文件名要和朗读时算出来的一模一样，所以文本、引擎、语速全都沿用那一条路径。
        // 全量投递，并发度由 DynamicConcurrencyLimiter 实时控制，避免小批截断吞掉并发调大。
        val files = speakableIndices.map { index ->
            val raw = prepared.contentList[index]
            async {
                synthesisLimiter.withPermit {
                    ensureActive()
                    // 单句上限：引擎不回调、服务端不回应时，这一句按失败处理，
                    // 整章还能往下走。没有它 awaitAll 会永远停在这一句上。
                    // 用完成标记区分「超时」（null）和「合成失败」（也是 null，但失败
                    // 已经在 downloadAudioSentence 里记过账，不能重复计数）。
                    var fileName: String? = null
                    val finished = withTimeoutOrNull(AUDIO_DOWNLOAD_SENTENCE_TIMEOUT_MS) {
                        fileName = downloadAudioSentence(
                            bookUrl, prepared, index, raw, defaultRoute,
                        )
                        true
                    }
                    if (finished == null) {
                        AppLog.put("听书下载单句超时：${prepared.chapterTitle} 第 ${index + 1} 句")
                        audioDownloadFailed.incrementAndGet()
                    }
                    fileName
                }
            }
        }.awaitAll().filterNotNull()
        ReadAloudAudioStore.record(bookUrl, chapterIndex, prepared.chapterTitle, files, total)
        ReadAloudAudioStore.updateProgress {
            it.copy(chapterDone = chapterDone, failed = audioDownloadFailed.get())
        }
        upAudioDownloadNotification(force = true)
    }

    /** 合成并落盘一句，返回文件名；合成失败返回 null，并当场记一次失败计数。 */
    private suspend fun downloadAudioSentence(
        bookUrl: String,
        prepared: PreDownloadChapter,
        index: Int,
        raw: String,
        defaultRoute: SpeechEngineRoute,
    ): String? {
        val content = speechText(raw)
        val routedVoice = voiceForCue(prepared.queue, index, defaultRoute = defaultRoute)
        val cue = prepared.queue.cues.getOrNull(index)
        val cloudSnapshot = resolveCloudCueSnapshot(routedVoice, routedVoice)
        val fileName = md5SpeakFileName(
            content, prepared.chapterTitle,
            sourceKey = sourceKeyForCue(routedVoice, cue, cloudSnapshot),
        )
        if (ReadAloudAudioStore.downloadedFile(bookUrl, fileName) != null) {
            return finishAudioDownloadSentence(bookUrl, fileName)
        }
        if (synthesizeCueWithCloudFile(
                routedVoice, cue, content, prepared.chapterTitle, fileName, cloudSnapshot,
                bookUrl = bookUrl, chapterIndex = prepared.chapterIndex,
            )
        ) {
            return finishAudioDownloadSentence(bookUrl, fileName)
        }
        // 合成失败就什么都不写。落一份无声占位当「下载成功」，这一句以后永远
        // 播空白：朗读侧在缓存里认到同名文件就不再重新合成，下载区那份又优先
        // 于缓存，连清缓存都救不回来。
        audioDownloadFailed.incrementAndGet()
        return null
    }

    /** 合成好的那份从缓存目录落进下载区，顺带推进句子计数。 */
    private suspend fun finishAudioDownloadSentence(
        bookUrl: String,
        fileName: String,
    ): String? {
        ReadAloudAudioStore.saveFrom(
            bookUrl, fileName, getSpeakFileAsMd5(fileName)
        ) ?: run {
            // 合成说成功、缓存里却没有可复制的完整文件（被清/被并发删掉）：
            // 这一句同样没进下载区，计数要跟上，否则界面上是「少了句但 0 失败」
            audioDownloadFailed.incrementAndGet()
            return null
        }
        // 播放先认下载区（见 [speakFileForPlay]），落进下载区后缓存这份副本没有别的用途。即听即焚下
        // 当场删：一次下载能合成整本书，等不到起手那次清扫，占用会一路涨。
        if (cacheBurnAfterRead) {
            FileUtils.delete(getSpeakFileAsMd5(fileName).absolutePath)
            chapterCacheCoordinator?.removeAudioCacheRecord(fileName)
        }
        val done = audioDownloadSentences.incrementAndGet()
        ReadAloudAudioStore.updateProgress {
            it.copy(sentenceDone = maxOf(it.sentenceDone, done))
        }
        if (done % 8 == 0) upAudioDownloadNotification()
        return fileName
    }

    /** 下载与预合成统一走云端文件合成。 */
    private suspend fun synthesizeCueWithCloudFile(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        chapterTitle: String,
        fileName: String,
        cloudSnapshot: CloudCueSnapshot,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
    ): Boolean {
        return try {
            synthesizeSingleCue(
                routedVoice, cue, content, chapterTitle, cloudSnapshot,
                bookUrl = bookUrl, chapterIndex = chapterIndex,
                touchChapterAccess = false,
            )
        } catch (e: FishAudioException) {
            AppLog.put("TTS预合成cue失败: ${e.localizedMessage}")
            false
        }
    }

    private fun cancelAudioDownload() {
        val task = audioDownloadTask
        audioDownloadTask = null
        task?.cancel()
        ReadAloudAudioStore.finishProgress()
        notificationManager.cancel(NotificationId.ReadAloudAudioDownload)
        // 完成回调被上面的身份判断挡掉了（这里已经把 task 置空），
        // 所以空闲收尾得在这一条路上自己走，否则又是僵尸服务
        stopSelfIfIdle()
    }

    /** 下载通知：章节走进度条，句子数写在正文里，两个维度都看得见。 */
    private fun upAudioDownloadNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAudioDownloadNotifyMs < 500L) return
        lastAudioDownloadNotifyMs = now
        val progress = ReadAloudAudioStore.progress.value
        if (!progress.running) {
            notificationManager.cancel(NotificationId.ReadAloudAudioDownload)
            return
        }
        val notification = NotificationCompat.Builder(this, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_download_done)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentTitle(getString(R.string.read_aloud_audio_download))
            .setContentText(
                getString(
                    R.string.read_aloud_audio_download_progress,
                    progress.chapterDone, progress.chapterTotal,
                    progress.sentenceDone, progress.sentenceTotal,
                )
            )
            .setProgress(progress.chapterTotal, progress.chapterDone, false)
            .build()
        notificationManager.notify(NotificationId.ReadAloudAudioDownload, notification)
    }

    private var lastAudioDownloadNotifyMs = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.downloadReadAloudAudio -> startAudioDownload(
                intent.getStringExtra("bookUrl").orEmpty(),
                intent.getIntExtra("startChapter", ReadBook.durChapterIndex),
                intent.getIntExtra("endChapter", ReadBook.durChapterIndex),
            )

            IntentAction.cancelDownloadReadAloudAudio -> cancelAudioDownload()

            IntentAction.preCacheChapter -> startPreCacheChapter(
                intent.getStringExtra("bookUrl").orEmpty(),
                intent.getIntExtra("chapterIndex", -1),
                intent.getBooleanExtra("touchChapterAccess", false),
            )

            IntentAction.cancelPreCacheChapter -> cancelPreCacheChapter()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    // ---- 整章预缓存（独立任务槽，绝不触碰播放/下载任务） ----

    private fun createPreCacheCoordinator(): ChapterAudioPreCacheCoordinator =
        ChapterAudioPreCacheCoordinator(
            scope = lifecycleScope,
            loadChapterItems = { bookUrl, chapterIndex ->
                loadPreCacheChapterPlan(bookUrl, chapterIndex)
            },
            loadProbeChapterItems = { bookUrl, chapterIndex ->
                loadPreCacheChapterPlan(bookUrl, chapterIndex, readOnly = true)
            },
            isCached = { item -> isPreCacheItemCached(item) },
            synthesize = { item -> synthesizePreCacheItem(item) },
            maxConcurrency = synthesisConcurrency(),
            onItemCached = { item ->
                rememberPreCachedFileName("${item.fileName}.mp3")
                val touch = preCacheTouchChapterAccess
                Coroutine.async { recordPreCacheAudioCache(item, touch) }
            },
            onStateChanged = { state ->
                val coordinator = chapterCacheCoordinator
                if (coordinator != null) {
                    if (state.status == ChapterPreCacheStatus.Running) {
                        coordinator.setActivePreCache(
                            state.bookUrl,
                            setOf(state.chapterIndex),
                        )
                    } else {
                        coordinator.clearActivePreCache()
                    }
                }
                if (ReadAloud.preCacheCoordinator === preCacheCoordinator) {
                    ReadAloud.updatePreCacheState(state)
                    upPreCacheNotification(state)
                }
            },
        )

    private suspend fun loadPreCacheChapterPlan(
        bookUrl: String,
        chapterIndex: Int,
        readOnly: Boolean = false,
    ): PreCacheChapterPlan? = ChapterPreCachePlanLoader.load(bookUrl, chapterIndex, readOnly)

    private fun isPreCacheItemCached(item: PreCacheCueItem): Boolean =
        isPreCacheFileCached(item.bookUrl, item.fileName)

    private suspend fun synthesizePreCacheItem(item: PreCacheCueItem): Result<Unit> {
        val routedVoice = item.routedVoice
            ?: return Result.failure(NoStackTraceException("预缓存音色缺失"))
        if (routedVoice.engineType != ReadAloudVoice.ENGINE_CLOUD) {
            return Result.failure(NoStackTraceException("预缓存仅支持云端 TTS 引擎"))
        }
        if (hasSpeakFileForBook(item.bookUrl, item.fileName)) {
            recordPreCacheAudioCache(item, preCacheTouchChapterAccess)
            return Result.success(Unit)
        }
        return withSpeakFileLock(item.fileName) {
            if (hasSpeakFileForBook(item.bookUrl, item.fileName)) {
                recordPreCacheAudioCache(item, preCacheTouchChapterAccess)
                return@withSpeakFileLock Result.success(Unit)
            }
            try {
                val cloudEngine = item.cloudEngine
                    ?: return@withSpeakFileLock Result.failure(
                        NoStackTraceException("云端 TTS 引擎配置快照缺失")
                    )
                val synthesized = synthesizeSpeakFile(
                    fileName = item.fileName,
                    bookUrl = item.bookUrl,
                    chapterIndex = item.chapterIndex,
                    touchChapterAccess = preCacheTouchChapterAccess,
                ) { output ->
                    cloudTtsAudioSynthesizer.synthesize(
                        engine = cloudEngine,
                        voice = routedVoice,
                        text = item.speakText,
                        output = output,
                        styleOverride = item.cue?.emotion.orEmpty(),
                        characterPerformance = item.cue?.characterPerformance,
                        roleType = item.cue?.roleType ?: SpeechRoleType.Unknown,
                        enableSpeechEmotion = item.enableSpeechEmotion,
                    )
                }
                if (synthesized) {
                    writeTextIndexEntry(item.fileName, item.speakText)
                    Result.success(Unit)
                } else {
                    Result.failure(NoStackTraceException("云端引擎未返回当前句的音频"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    private suspend fun recordPreCacheAudioCache(
        item: PreCacheCueItem,
        touchChapterAccess: Boolean,
    ) {
        val coordinator = chapterCacheCoordinator ?: return
        if (item.bookUrl.isBlank() || item.chapterIndex < 0) return
        // 只登记缓存目录里的真实文件；显式下载区里仅存在同名文件时不得写入 0 字节清单行。
        val cacheFile = getSpeakFileAsMd5(item.fileName)
        if (!shouldRecordPreCacheAudioCache(cacheFile)) return
        coordinator.recordAudioCache(
            fileName = item.fileName,
            bookUrl = item.bookUrl,
            chapterIndex = item.chapterIndex,
            sizeBytes = cacheFile.length(),
            touchChapterAccess = touchChapterAccess,
        )
    }

    private fun startPreCacheChapter(
        bookUrl: String,
        chapterIndex: Int,
        touchChapterAccess: Boolean,
    ) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        val previous = preCacheTask
        preCacheTask = null
        previous?.cancel()
        preCacheTouchChapterAccess = touchChapterAccess
        val generation = preCacheCoordinator.prepareStart(bookUrl, chapterIndex)
        upPreCacheNotification(preCacheCoordinator.state.value, force = true)
        val task = execute(executeContext = IO) {
            preCacheCoordinator.run(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                preparedGeneration = generation,
            )
        }
        preCacheTask = task
        task.invokeOnCompletion {
            if (preCacheTask !== task) return@invokeOnCompletion
            preCacheTask = null
            preCacheTouchChapterAccess = false
            preCacheNotificationShown = false
            notificationManager.cancel(PRE_CACHE_NOTIFICATION_ID)
            stopSelfIfIdle()
        }
    }

    private fun cancelPreCacheChapter() {
        preCacheCoordinator.cancel()
        val task = preCacheTask
        preCacheTask = null
        preCacheTouchChapterAccess = false
        task?.cancel()
        preCacheNotificationShown = false
        notificationManager.cancel(PRE_CACHE_NOTIFICATION_ID)
        stopSelfIfIdle()
    }

    private fun upPreCacheNotification(
        state: ChapterPreCacheState,
        force: Boolean = false,
    ) {
        if (state.status != ChapterPreCacheStatus.Running) {
            if (preCacheNotificationShown) {
                preCacheNotificationShown = false
                notificationManager.cancel(PRE_CACHE_NOTIFICATION_ID)
            }
            return
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastPreCacheNotifyMs < 500L) return
        lastPreCacheNotifyMs = now
        preCacheNotificationShown = true
        postForegroundNotification(
            PRE_CACHE_NOTIFICATION_ID,
            buildPreCacheNotification(state),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
    }

    private fun buildPreCacheNotification(state: ChapterPreCacheState): Notification {
        val defaultTitle = getString(R.string.t4_precache_notification_title)
        val title = state.chapterTitle.ifBlank { defaultTitle }
        val total = state.totalCount
        val done = state.cachedCount.coerceIn(0, total.coerceAtLeast(0))
        val contentText = when (state.status) {
            ChapterPreCacheStatus.Running ->
                if (total > 0) {
                    getString(R.string.t4_precache_notification_running, title, done, total)
                } else {
                    getString(R.string.t4_precache_notification_preparing, title)
                }

            ChapterPreCacheStatus.Completed ->
                getString(R.string.t4_precache_notification_completed, title)

            ChapterPreCacheStatus.Cancelled ->
                getString(R.string.t4_precache_notification_cancelled, title)

            ChapterPreCacheStatus.Failed ->
                state.errorMessage?.let {
                    getString(R.string.t4_precache_notification_failed_with_reason, it)
                } ?: getString(R.string.t4_precache_notification_failed, title)

            ChapterPreCacheStatus.Idle -> defaultTitle
        }
        val builder = NotificationCompat.Builder(this, AppConst.channelIdReadAloud)
            .setSmallIcon(R.drawable.ic_volume_up)
            .setOngoing(state.status == ChapterPreCacheStatus.Running)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentTitle(defaultTitle)
            .setContentText(contentText)
        if (state.status == ChapterPreCacheStatus.Running && total > 0) {
            builder.setProgress(total, done, false)
        }
        aloudServicePendingIntent(IntentAction.cancelPreCacheChapter)?.let { pending ->
            builder.addAction(0, getString(android.R.string.cancel), pending)
        }
        return builder.build()
    }

    /**
     * 统一空闲自停：只有无活跃播放、无下载/预下载/预缓存/首句合成任务时才关闭服务，
     * 绝不误杀首句合成或其他正在运行的进程。
     */
    private fun stopSelfIfIdle() {
        execute(context = Main) {
            if (hasPendingPlaybackPreparation()) return@execute
            if (downloadTask?.isActive == true) return@execute
            if (preDownloadJob?.isActive == true) return@execute
            if (audioDownloadTask != null) return@execute
            if (preCacheTask != null) return@execute
            if (paragraphResumeJob?.isActive == true || paragraphIntervalJob?.isActive == true) {
                return@execute
            }
            // 失败后可恢复的暂停会话：等用户点继续时重试当前句，不能被预缓存收尾误停。
            if (synthesisNeedsRestart) return@execute
            if (!isPreCacheOnlyService && (exoPlayer.isPlaying || exoPlayer.mediaItemCount > 0)) {
                return@execute
            }
            stopSelf()
        }
    }

    private fun updateNextPos(naturalCompletion: Boolean = false) {
        if (!playbackQueue.isEmpty) {
            val current = playbackCursor ?: ReadAloudPlaybackCursor(nowSpeak, paragraphStartPos)
            playbackQueue.next(current)?.let(::moveToPlaybackCursor) ?: if (naturalCompletion) {
                completeCurrentChapter()
            } else {
                nextChapter()
            }
            speechWindowSignal.trySend(Unit)
            return
        }
        readAloudNumber += contentList[nowSpeak].length + 1 - paragraphStartPos
        // 页内切段不引入换行符，累加会漂移，用段落绝对位置重算
        readAloudNumber = paragraphChapterPositionAt(nowSpeak + 1) ?: 0
        paragraphStartPos = 0
        if (nowSpeak < contentList.lastIndex) {
            nowSpeak++
        } else {
            if (naturalCompletion) completeCurrentChapter() else nextChapter()
        }
        speechWindowSignal.trySend(Unit)
    }

    /**
     * 同一句的合成互斥：按目标文件名上锁。
     *
     * 实时播放、后续章节预合成、听书下载三条路径都是「先查缓存，没有就向 TTS 发请求」，
     * 而一次合成要几秒、期间 `.part` 和正式文件都还没落盘，另一条路径查缓存必然查不到、
     * 跟着重复请求。上锁排队 + 拿到锁后再查一次缓存，把重复请求压成一次。
     */
    private val speakFileLocks = KeyedMutexRegistry()

    /** tts_cache_index.json 读改写互斥，避免实时/预下载/预缓存并发落盘互相覆盖。 */
    private val textIndexLock = Any()

    /** 流式滑动窗口生产任务会话号：新任务启动后旧任务收尾不再改写完成态。 */
    @Volatile
    private var speechProducerSession = 0L
    /** 播放推进唤醒信号：合成到前瞻水位后等待播放器前进再继续入队。 */
    private val speechWindowSignal = Channel<Unit>(Channel.CONFLATED)
    /** 当前队列里最后一个已真正加入 ExoPlayer 的 contentList 下标。 */
    @Volatile
    private var lastEnqueuedCueIndex = -1
    /** 首次成功入队/起播所属 playbackGeneration；预下载只在其后触发一次。 */
    @Volatile
    private var firstCueStartedGeneration = -1L
    /** 播放计划/队列被 AI 精修替换的代际，旧在途合成结果据此丢弃。 */
    @Volatile
    private var speechQueueRevision = 0L

    private suspend inline fun <T> withSpeakFileLock(
        fileName: String,
        block: suspend () -> T,
    ): T {
        val entry = speakFileLocks.acquire(fileName)
        try {
            return entry.mutex.withLock { block() }
        } finally {
            speakFileLocks.release(fileName, entry)
        }
    }

    private fun downloadAndPlayAudios() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        preDownloadCompletedGeneration = -1L
        val bookUrl = bookSession.book?.bookUrl
        val generation = playbackGeneration
        downloadTaskGeneration = generation
        preReadStoppedGeneration = -1L
        queueEndedWhileProducing = false
        speechQueueRevision++
        val startIndex = nowSpeak
        lastEnqueuedCueIndex = startIndex - 1
        firstCueStartedGeneration = -1L
        val token = ++speechProducerSession
        downloadTask = execute {
            var stoppedEarly = false
            downloadTaskActiveLock.withLock {
                ensureActive()
                stoppedEarly = produceSpeechQueue(bookUrl, generation, startIndex, token)
            }
            if (stoppedEarly) {
                preReadStoppedGeneration = generation
                withContext(Main) { resumeNextCueIfQueueEndedWhileProducing(generation) }
            }
        }.onError {
            if (it !is CancellationException) failSynthesis(generation, it)
        }
    }

    /**
     * 有序滑动窗口生产：并发深度跟随 ttsConcurrency，受共享 synthesisLimiter 限流；
     * 仅向前看 [playbackEnqueueAhead] 个 cue 入队，远处已合成文件先落盘缓存不提前写入
     * enqueuedSegmentIds；播放推进时通过 [speechWindowSignal] 唤醒继续续入队。
     */
    private suspend fun produceSpeechQueue(
        bookUrl: String?,
        generation: Long,
        startIndex: Int,
        token: Long,
    ): Boolean {
        var stoppedEarly = false
        var stopAt = Int.MAX_VALUE
        coroutineScope {
            val pending = ArrayDeque<Triple<Int, Long, Deferred<CueProduction>>>()
            var nextLaunch = startIndex
            var aborted = false

            suspend fun launchWindow() {
                while (!aborted) {
                    val snapshot = withContext(Main) {
                        if (generation != playbackGeneration || token != speechProducerSession) null
                        else Triple(contentList.size, nowSpeak, speechQueueRevision)
                    } ?: run {
                        aborted = true
                        return
                    }
                    val (total, currentSpeak, _) = snapshot
                    val depth = readAloudSettings.ttsConcurrency.coerceAtLeast(1)
                    if (nextLaunch >= total || nextLaunch >= stopAt ||
                        pending.size >= depth || nextLaunch > currentSpeak + synthesisLookahead()
                    ) {
                        break
                    }
                    val index = nextLaunch
                    val capturedWithRevision = withContext(Main) {
                        if (generation != playbackGeneration || token != speechProducerSession) null
                        else captureCueSynthesis(index)?.let { it to speechQueueRevision }
                    }
                    nextLaunch++
                    if (capturedWithRevision == null) continue
                    val (captured, revision) = capturedWithRevision
                    val deferred = async {
                        runCatchingCancellable { produceCue(bookUrl, index, captured) }
                            .getOrElse { error ->
                                CueProduction(captured = captured, synthesis = null, failed = error)
                            }
                    }
                    pending.addLast(Triple(index, revision, deferred))
                }
            }

            while (true) {
                ensureActive()
                launchWindow()
                if (pending.isEmpty()) {
                    if (aborted) break
                    val latestTotal = withContext(Main) {
                        if (generation != playbackGeneration || token != speechProducerSession) -1
                        else contentList.size
                    }
                    if (latestTotal < 0) break
                    if (nextLaunch >= latestTotal || nextLaunch >= stopAt) break
                    // 已合成到前瞻水位，等播放推进（onMediaItemTransition/updateNextPos）再续入队
                    speechWindowSignal.receive()
                    continue
                }
                val head = pending.first()
                val outcome = head.third.await()
                // 代际/token/speechQueueRevision 核验与 ExoPlayer 提交必须在同一主线程块内原子完成
                val result = withContext(Main) {
                    when {
                        generation != playbackGeneration || token != speechProducerSession ->
                            CommitResult.ABORT
                        speechPlanAdoptionInProgress -> CommitResult.DEFER_ADOPTION
                        head.second != speechQueueRevision -> CommitResult.ABORT
                        head.first > nowSpeak + playbackEnqueueAhead() -> CommitResult.DEFER_AHEAD
                        else -> commitProducedCue(head.first, outcome, generation)
                    }
                }
                when (result) {
                    CommitResult.DEFER_ADOPTION -> {
                        delay(20)
                        continue
                    }
                    CommitResult.DEFER_AHEAD -> {
                        // 远处句已合成落盘但尚未到入队水位：等播放推进后再提交，不提前登记 enqueuedSegmentIds
                        speechWindowSignal.receive()
                        continue
                    }
                    CommitResult.CONTINUE -> pending.removeFirst()
                    CommitResult.ABORT -> {
                        pending.removeFirst()
                        aborted = true
                        break
                    }
                    CommitResult.EARLY_STOP -> {
                        pending.removeFirst()
                        stoppedEarly = true
                        stopAt = minOf(stopAt, head.first)
                        break
                    }
                }
            }
            if (aborted || stoppedEarly) {
                pending.forEach { it.third.cancel() }
                pending.clear()
            }
        }
        return stoppedEarly
    }

    /** 入队前瞻水位：只把即将播放的少量句送进 ExoPlayer 并登记 enqueuedSegmentIds，保留 AI 精修裁尾空间。 */
    private fun playbackEnqueueAhead(): Int = 2

    /** 合成前瞻水位：可并发合成更远的句并落盘缓存，但超过入队水位的句不提前提交播放器。 */
    private fun synthesisLookahead(): Int =
        maxOf(playbackEnqueueAhead(), readAloudSettings.ttsConcurrency.coerceAtLeast(1))

    private enum class CommitResult { CONTINUE, EARLY_STOP, ABORT, DEFER_ADOPTION, DEFER_AHEAD }

    private data class CueProduction(
        val captured: CapturedCueSynthesis,
        val synthesis: CueSynthesis?,
        val local: MediaItem? = null,
        val configIssue: ReadAloudConfigurationIssue? = null,
        val failed: Throwable? = null,
    )

    private suspend fun produceCue(
        bookUrl: String?,
        index: Int,
        captured: CapturedCueSynthesis,
    ): CueProduction = synthesisLimiter.withPermit {
        val synthesis = cueSynthesisForSuspend(captured)
        val downloaded = downloadedSpeechItem(bookUrl, synthesis)
        val cached = if (downloaded == null) cachedSpeechItem(bookUrl, synthesis) else null
        val local = downloaded ?: cached
        val routedVoice = synthesis.voice
        val cue = synthesis.cue
        val cueEmotion = synthesis.emotion
        val characterPerformance = cue?.characterPerformance
        val cueRoleType = cue?.roleType ?: SpeechRoleType.Unknown
        val fileName = synthesis.fileName
        val speakText = synthesis.speakText
        val cloudSnapshot = synthesis.cloudSnapshot
        if (local == null &&
            (speakText.isEmpty() || shouldSkipCloudSpeech(cloudSnapshot.engine?.provider, speakText))
        ) {
            AppLog.put("阅读段落内容为空，使用无声音频代替。")
            createSilentSound(fileName)
        } else if (local == null && !hasSpeakFile(fileName)) {
            var configIssue: ReadAloudConfigurationIssue? = null
            var failure: Throwable? = null
            withSpeakFileLock(fileName) {
                if (!hasSpeakFile(fileName)) {
                    runCatching {
                        if (routedVoice.engineType != ReadAloudVoice.ENGINE_CLOUD) {
                            throw NoStackTraceException("朗读仅支持云端 TTS 引擎")
                        }
                        val cloudEngine = requireNotNull(cloudSnapshot.engine) {
                            "云端 TTS 引擎配置快照缺失"
                        }
                        // 有本地已下载/缓存音频时前面已经命中，走到这里才真正需要联网合成。
                        resolveReadAloudSynthesisIssue(cloudEngine)?.let { issue ->
                            configIssue = issue
                            throw NoStackTraceException("网关或 API Key 不可用，无法合成当前句")
                        }
                        val synthesized = synthesizeSpeakFile(fileName) { output ->
                            cloudTtsAudioSynthesizer.synthesize(
                                engine = cloudEngine,
                                voice = routedVoice,
                                text = speakText,
                                output = output,
                                styleOverride = cueEmotion,
                                characterPerformance = characterPerformance,
                                roleType = cueRoleType,
                                enableSpeechEmotion = cloudSnapshot.enableSpeechEmotion,
                            )
                        }
                        if (!synthesized) {
                            throw NoStackTraceException("云端引擎未返回当前句的音频")
                        }
                    }.onFailure {
                        if (it is CancellationException) throw it
                        failure = it
                    }
                }
            }
            if (configIssue != null || failure != null) {
                return@withPermit CueProduction(
                    captured = captured,
                    synthesis = synthesis,
                    local = null,
                    configIssue = configIssue,
                    failed = failure,
                )
            }
        }
        if (local == null && speakText.isNotEmpty() && hasSpeakFile(fileName)) {
            writeTextIndexEntry(fileName, speakText)
        }
        CueProduction(captured = captured, synthesis = synthesis, local = local)
    }

    /** 仅允许在主线程的 withContext(Main) 内调用：按 index 严格递增把已完成音频送入 ExoPlayer。 */
    private fun commitProducedCue(
        index: Int,
        outcome: CueProduction,
        generation: Long,
    ): CommitResult {
        val captured = outcome.captured
        val synthesis = outcome.synthesis
        if (outcome.configIssue != null || outcome.failed != null || synthesis == null) {
            if (index == nowSpeak) {
                outcome.configIssue?.let { ReadAloud.reportConfigurationIssue(it) }
                val error = outcome.failed
                    ?: NoStackTraceException("网关或 API Key 不可用，无法合成当前句")
                failSynthesis(generation, error)
                return CommitResult.ABORT
            }
            // 后续预读句失败同样不能打断已排队/在播的本地音频，
            // 停止向后预读，等播放切到这一句时再重试/暂停并上报。
            return CommitResult.EARLY_STOP
        }
        val mediaItem = outcome.local ?: MediaItem.Builder()
            .setUri(Uri.fromFile(speakFileForPlay(synthesis.fileName)))
            .setTag(synthesis.position)
            .build()
        queueEndedWhileProducing = false
        if (readAloudSettings.ttsParagraphInterval > 0) {
            if (index == nowSpeak && exoPlayer.mediaItemCount == 0 && !paragraphGapPending) {
                exoPlayer.setMediaItem(mediaItem)
                if (!pause) {
                    exoPlayer.prepare()
                }
                recordEnqueuedCue(captured.ticket)
                lastEnqueuedCueIndex = maxOf(lastEnqueuedCueIndex, index)
                onCueEnqueued(generation)
            }
        } else {
            if (exoPlayer.mediaItemCount == 0) {
                exoPlayer.setMediaItem(mediaItem)
                if (!pause) {
                    exoPlayer.prepare()
                }
            } else {
                exoPlayer.addMediaItem(mediaItem)
            }
            recordEnqueuedCue(captured.ticket)
            lastEnqueuedCueIndex = maxOf(lastEnqueuedCueIndex, index)
            onCueEnqueued(generation)
        }
        return CommitResult.CONTINUE
    }

    /** 首句成功入队后立即异步触发后续章节预下载，共享 synthesisLimiter。 */
    private fun onCueEnqueued(generation: Long) {
        if (pause) return
        if (generation != playbackGeneration) return
        if (firstCueStartedGeneration == generation) return
        firstCueStartedGeneration = generation
        launchPreDownload()
    }

    override fun onSpeechPlanContentReplaced(previousContentSize: Int, newContentSize: Int) {
        speechQueueRevision++
        if (pause) return
        val generation = playbackGeneration
        if (downloadTaskGeneration != generation) return
        if (newContentSize <= 0) return
        val startIndex = maxOf(nowSpeak, lastEnqueuedCueIndex + 1)
        if (startIndex >= newContentSize) return
        startTailSpeechProducer(startIndex, generation)
    }

    private fun startTailSpeechProducer(startIndex: Int, generation: Long) {
        val bookUrl = bookSession.book?.bookUrl
        val token = ++speechProducerSession
        downloadTaskGeneration = generation
        preReadStoppedGeneration = -1L
        queueEndedWhileProducing = false
        downloadTask?.cancel()
        downloadTask = execute {
            var stoppedEarly = false
            downloadTaskActiveLock.withLock {
                ensureActive()
                stoppedEarly = produceSpeechQueue(bookUrl, generation, startIndex, token)
            }
            if (stoppedEarly) {
                preReadStoppedGeneration = generation
                withContext(Main) { resumeNextCueIfQueueEndedWhileProducing(generation) }
            }
        }.onError {
            if (it !is CancellationException) failSynthesis(generation, it)
        }
    }

    /**
     * 对称交错：预读提前停止时播放器已处于 STATE_ENDED（由 [onPlaybackStateChanged] 标记），
     * 在主线程单次接管下一句；缺配置会在 [playNextParagraph] 触发 [play] 时按当前句暂停并上报。
     */
    private fun resumeNextCueIfQueueEndedWhileProducing(generation: Long) {
        if (generation != playbackGeneration || pause) return
        if (!queueEndedWhileProducing) return
        if (nowSpeak !in contentList.indices) return
        preReadStoppedGeneration = -1L
        queueEndedWhileProducing = false
        playNextParagraph()
    }

    /**
     * 异步启动后续章节的预合成，与当前章节播放并行。
     * 不持有 downloadTaskActiveLock，不阻塞当前章节的合成和播放。
     */
    private fun launchPreDownload() {
        if (preDownloadCompletedGeneration == playbackGeneration) return
        preDownloadJob?.cancel()
        preDownloadJob = lifecycleScope.launch(IO) {
            preDownloadAudios()
        }
    }

    private suspend fun getPreDownloadChapter(
        book: Book,
        chapter: BookChapter,
    ): PreDownloadChapter? {
        // 预合成必须与实时朗读用同一种划分方式解析，否则预合成好的音频与实际朗读单元对不上
        val contentSplitMode = resolveContentSplitMode(
            ReadAloudContentSplitMode.fromStorage(readAloudSettings.contentSplitMode)
        )
        val splitByPage = false
        val fallbackBookSource = appDb.bookSourceDao.getBookSource(book.origin)
        val request = withContext(Main) {
            val playback = bookSession.state.value.takeIf { it.book?.bookUrl == book.bookUrl }
            val captured = playback?.takeIf {
                it.environment != null || (it.input != null && it.pagination != null)
            } ?: ReadAloudBookSession.captureReader()?.takeIf { it.book?.bookUrl == book.bookUrl }
                ?: playback
            // 下载专用服务仍支持普通段落模式，按页模式必须拿到这本书真实的分页环境。
            val base = captured ?: ReadAloudBookSession.Snapshot(
                book = book.copy(),
                bookSource = fallbackBookSource,
                titleMode = ReadBookConfig.titleMode,
                paragraphIndent = ReadBookConfig.paragraphIndent,
                textFullJustify = ReadBookConfig.textFullJustify,
                styleName = ReadBookConfig.durConfig.name,
            )
            val withSource = attachFallbackBookSource(base, fallbackBookSource)
            withSource.copy(
                chapterIndex = chapter.index,
                chapterPosition = 0,
                input = withSource.input?.takeIf { it.chapter.index == chapter.index },
                pagination = withSource.pagination?.takeIf { it.chapterIndex == chapter.index },
                environment = withSource.environment.takeIf { splitByPage },
            )
        }
        if (splitByPage && request.pagination == null && request.environment == null) {
            throw NoStackTraceException("按页下载需要这本书的分页信息，请先打开这本书再下载听书音频")
        }
        // 不再要求正文已本地缓存：未缓存时由 prepareChapter 按 bookSource 自动拉取正文。
        val prepared = bookSession.prepareChapter(request)
        val input = requireNotNull(prepared.input) { "预下载章节正文为空：chapter=${chapter.index}" }
        val displayTitle = input.displayTitle
        val readAloudChapter = ReaderReadAloudChapter.create(
            chapterIndex = chapter.index,
            title = displayTitle,
            semanticContent = input.source.semanticContent,
            pageStarts = prepared.pagination?.pageStarts.orEmpty(),
            contentSplitMode = contentSplitMode,
        )
        val splitPolicy = contentSplitPolicy(contentSplitMode)
        // 与实时朗读共用同一条标题判定：预合成文件名与播放队列必须逐句对齐，
        // 否则开关关掉后播放端少一条 cue，整章文件下标会错位
        val paragraphs = readAloudChapter.readAloudParagraphs(splitByPage, splitPolicy)
        val speakTitle = shouldSpeakChapterTitle(
            readTitleEnabled = readAloudSettings.readChapterTitle,
            title = displayTitle,
            hasReadableParagraphs = paragraphs.isNotEmpty(),
            startsAtChapterBeginning = true,
        )
        val speechQueue = buildPreCacheSpeechQueue(
            bookUrl = book.bookUrl,
            chapterIndex = chapter.index,
            canonicalParagraphs = readAloudChapter.canonicalSpeechParagraphs(splitByPage, splitPolicy),
            chapterText = input.source.semanticContent,
            splitPolicy = splitPolicy,
            enableSpeechEmotion = readAloudSettings.enableSpeechEmotion,
            displayTitle = displayTitle,
            speakTitle = speakTitle,
            preferredDefaultVoiceId = resolvePreferredDefaultVoiceIdForBook(book.bookUrl),
        )
        return PreDownloadChapter(chapter.index, displayTitle, speechQueue.queue, speechQueue.contentList)
    }

    private suspend fun preDownloadAudios() {
        val book = bookSession.book ?: run {
            AppLog.put("TTS预下载跳过：当前没有活跃书籍会话")
            return
        }
        val generation = playbackGeneration
        val currentIdx = bookSession.chapterIndex
        val limit = readAloudSettings.audioPreDownloadNum
        var consecutiveFailures = 0

        try {
            for (i in 1..limit) {
                currentCoroutineContext().ensureActive()
                if (consecutiveFailures >= 3) {
                    AppLog.put("TTS预合成连续失败${consecutiveFailures}章，已停止预合成")
                    break
                }
                val targetIndex = currentIdx + i
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, targetIndex)
                if (chapter == null) {
                    AppLog.put("TTS预下载停止：第${targetIndex}章不存在")
                    break
                }
                val prepared = try {
                    getPreDownloadChapter(book, chapter)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.put(
                        "TTS预下载第${targetIndex}章正文准备失败（${classifyPreDownloadFailure(e)}）: " +
                            e.localizedMessage,
                    )
                    consecutiveFailures++
                    continue
                }
                if (prepared == null) {
                    AppLog.put("TTS预下载跳过第${targetIndex}章：正文缺失")
                    consecutiveFailures++
                    continue
                }
                if (prepared.contentList.isEmpty()) {
                    AppLog.put("TTS预下载跳过第${targetIndex}章：没有可朗读内容")
                    continue
                }
                when (synthesizeChapterCues(prepared)) {
                    PreDownloadChapterResult.NO_ENGINE -> {
                        AppLog.put("TTS预下载停止：第${targetIndex}章无可用云端 TTS 引擎")
                        break
                    }
                    PreDownloadChapterResult.FAILED -> consecutiveFailures++
                    PreDownloadChapterResult.OK -> consecutiveFailures = 0
                }
            }
            if (generation == playbackGeneration) {
                preDownloadCompletedGeneration = generation
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("听书预下载异常: ${e.localizedMessage}", e)
        }
    }

    private enum class PreDownloadChapterResult { OK, FAILED, NO_ENGINE }

    private fun classifyPreDownloadFailure(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("没有书源") -> "缺少书源"
            message.contains("章节不存在") -> "章节缺失"
            message.contains("正文") || message.contains("content", ignoreCase = true) -> "正文缺失"
            error is IOException || error is SocketTimeoutException || error is ConnectException ->
                "网络失败"
            else -> "正文获取失败"
        }
    }

    /**
     * 以低优先级滑动小窗合成一个章节的所有 cue：预下载最多占 1..2 个低优先级许可，
     * 实时播放请求始终排在高优先级队列前面，绝不被整章预下载饿死。
     * 返回 OK / FAILED / NO_ENGINE。
     */
    private suspend fun synthesizeChapterCues(
        prepared: PreDownloadChapter,
    ): PreDownloadChapterResult = coroutineScope {
        val failedCount = AtomicInteger(0)
        val missingEngineCount = AtomicInteger(0)
        val totalCues = prepared.contentList.size
        val routedVoices = prepared.contentList.indices.map { index ->
            voiceForCue(prepared.queue, index)
        }
        // 预合成的文本与实时那条一致：多角色标记不进合成，也不进文件名
        val contents = prepared.contentList.map(::speechText)
        if (totalCues == 0) return@coroutineScope PreDownloadChapterResult.OK
        if (routedVoices.all { it.engineType != ReadAloudVoice.ENGINE_CLOUD }) {
            AppLog.put("TTS预下载跳过第${prepared.chapterIndex}章：无可用云端 TTS 引擎")
            return@coroutineScope PreDownloadChapterResult.NO_ENGINE
        }
        val concurrency = readAloudSettings.ttsConcurrency.coerceAtLeast(1)
        val windowDepth = (concurrency - 1).coerceIn(1, 2)
        val pending = ArrayDeque<Deferred<Unit>>()
        var nextIndex = 0

        suspend fun launchWindow() {
            while (nextIndex < totalCues && pending.size < windowDepth) {
                val index = nextIndex++
                pending.addLast(async {
                    synthesisLimiter.withLowPriorityPermit {
                        ensureActive()
                        val routedVoice = routedVoices[index]
                        if (routedVoice.engineType != ReadAloudVoice.ENGINE_CLOUD) {
                            missingEngineCount.incrementAndGet()
                            return@withLowPriorityPermit
                        }
                        val content = contents[index]
                        try {
                            val cue = prepared.queue.cues.getOrNull(index)
                            val cloudSnapshot = resolveCloudCueSnapshot(routedVoice, routedVoice)
                            val sourceKey = sourceKeyForCue(routedVoice, cue, cloudSnapshot)
                            val fileName = md5SpeakFileName(
                                content, prepared.chapterTitle, sourceKey = sourceKey,
                            )
                            if (!hasSpeakFile(fileName)) {
                                val success = synthesizeSingleCueWithRetry(
                                    routedVoice, cue, content, prepared.chapterTitle, cloudSnapshot,
                                    bookUrl = bookSession.book?.bookUrl,
                                    chapterIndex = prepared.chapterIndex,
                                    touchChapterAccess = false,
                                )
                                if (!success) {
                                    createSilentSound(
                                        fileName = fileName,
                                        bookUrl = bookSession.book?.bookUrl,
                                        chapterIndex = prepared.chapterIndex,
                                        touchChapterAccess = false,
                                    )
                                    failedCount.incrementAndGet()
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            failedCount.incrementAndGet()
                            AppLog.put(
                                "TTS预下载第${prepared.chapterIndex}章合成失败" +
                                    "（${classifyPreDownloadFailure(e)}）: ${e.localizedMessage}",
                            )
                        }
                    }
                })
            }
        }

        while (nextIndex < totalCues || pending.isNotEmpty()) {
            ensureActive()
            launchWindow()
            if (pending.isNotEmpty()) {
                pending.removeFirst().await()
            }
        }
        if (missingEngineCount.get() > 0 && missingEngineCount.get() == totalCues) {
            AppLog.put("TTS预下载跳过第${prepared.chapterIndex}章：无可用云端 TTS 引擎")
            return@coroutineScope PreDownloadChapterResult.NO_ENGINE
        }
        if (failedCount.get() > totalCues / 2) {
            PreDownloadChapterResult.FAILED
        } else {
            PreDownloadChapterResult.OK
        }
    }

    /**
     * 单个 cue 合成 + 重试 1 次（500ms 延迟）
     */
    private suspend fun synthesizeSingleCueWithRetry(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        chapterTitle: String,
        cloudSnapshot: CloudCueSnapshot,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
        touchChapterAccess: Boolean = true,
    ): Boolean {
        return try {
            when {
                synthesizeSingleCue(
                    routedVoice, cue, content, chapterTitle, cloudSnapshot,
                    bookUrl = bookUrl, chapterIndex = chapterIndex,
                    touchChapterAccess = touchChapterAccess,
                ) -> true
                else -> {
                    delay(500)
                    synthesizeSingleCue(
                        routedVoice, cue, content, chapterTitle, cloudSnapshot,
                        bookUrl = bookUrl, chapterIndex = chapterIndex,
                        touchChapterAccess = touchChapterAccess,
                    )
                }
            }
        } catch (e: FishAudioException) {
            AppLog.put("TTS预合成cue失败: ${e.localizedMessage}")
            false
        }
    }

    /** 单个 cue 合成核心方法 */
    private suspend fun synthesizeSingleCue(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        chapterTitle: String,
        cloudSnapshot: CloudCueSnapshot,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
        touchChapterAccess: Boolean = true,
    ): Boolean {
        val sourceKey = sourceKeyForCue(routedVoice, cue, cloudSnapshot)
        val fileName = md5SpeakFileName(content, chapterTitle, sourceKey = sourceKey)
        val speakText = content.readAloudSpeechText()
        if (speakText.isEmpty() ||
            shouldSkipCloudSpeech(cloudSnapshot.engine?.provider, speakText)
        ) {
            createSilentSound(
                fileName = fileName,
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                touchChapterAccess = touchChapterAccess,
            )
            return true
        }
        val success = withSpeakFileLock(fileName) {
            if (hasSpeakFile(fileName)) {
                true
            } else runCatching {
                if (routedVoice.engineType != ReadAloudVoice.ENGINE_CLOUD) {
                    error("朗读仅支持云端 TTS 引擎")
                }
                val cloudEngine = requireNotNull(cloudSnapshot.engine) {
                    "云端 TTS 引擎配置快照缺失"
                }
                synthesizeSpeakFile(
                    fileName = fileName,
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    touchChapterAccess = touchChapterAccess,
                ) { output ->
                    cloudTtsAudioSynthesizer.synthesize(
                        engine = cloudEngine,
                        voice = routedVoice,
                        text = speakText,
                        output = output,
                        styleOverride = cue?.emotion.orEmpty(),
                        characterPerformance = cue?.characterPerformance,
                        roleType = cue?.roleType ?: SpeechRoleType.Unknown,
                        enableSpeechEmotion = cloudSnapshot.enableSpeechEmotion,
                    )
                }
            }.getOrElse {
                when (it) {
                    is CancellationException -> throw it
                    is FishAudioException -> throw it
                    else -> {
                        AppLog.put("TTS预合成cue失败: ${it.localizedMessage}")
                        false
                    }
                }
            }
        }
        if (success && speakText.isNotEmpty()) {
            writeTextIndexEntry(fileName, speakText)
        }
        return success
    }

    /**
     * 将合成的文件名和对应文字写入索引，供缓存管理界面显示。
     * 读改写全过程持锁，避免实时合成与预下载/预缓存并发写坏 tts_cache_index.json。
     */
    private fun writeTextIndexEntry(fileName: String, text: String) {
        synchronized(textIndexLock) {
            try {
                val baseDir = externalCacheDir ?: cacheDir
                val indexFile = File(baseDir, "httpTTS/tts_cache_index.json")
                val index = mutableMapOf<String, String>()
                if (indexFile.exists()) {
                    val json = indexFile.readText()
                    val regex = Regex("\"([^\"]+)\":\"([^\"]*)\"")
                    regex.findAll(json).forEach { match ->
                        index[match.groupValues[1]] = match.groupValues[2]
                            .replace("\\n", "\n")
                            .replace("\\\"", "\"")
                            .replace("\\\\", "\\")
                    }
                }
                val shortText = if (text.length > 200) text.substring(0, 200) + "…" else text
                index[fileName] = shortText
                // 限制索引大小，最多保留 2000 条
                val json = if (index.size > 2000) {
                    val keys = index.keys.toList().takeLast(2000)
                    val trimmed = linkedMapOf<String, String>()
                    keys.forEach { trimmed[it] = index[it]!! }
                    buildIndexJson(trimmed)
                } else {
                    buildIndexJson(index)
                }
                val parent = indexFile.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val tempFile = File(parent, "${indexFile.name}.${System.nanoTime()}.tmp")
                try {
                    tempFile.writeText(json)
                    if (!tempFile.renameTo(indexFile)) {
                        indexFile.writeText(json)
                    }
                } finally {
                    if (tempFile.exists()) tempFile.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun buildIndexJson(index: Map<String, String>): String = buildString {
        append("{")
        index.entries.forEachIndexed { i, (key, value) ->
            if (i > 0) append(",")
            val escaped = value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
            append("\"$key\":\"$escaped\"")
        }
        append("}")
    }

    private fun failSynthesis(generation: Long, error: Throwable, retryOffset: Int? = null) {
        if (generation != playbackGeneration || !isRun) return
        if (error is FishAudioException &&
            (error.kind == FishAudioErrorKind.InvalidApiKey ||
                error.kind == FishAudioErrorKind.PermissionDenied)
        ) {
            ReadAloud.reportConfigurationIssue(ReadAloudConfigurationIssue.ApiKeyInvalid)
        }
        // 调用方在主线程同步提交失败，再清掉已排队的音频。继续时从保留位置重建整章剩余队列。
        AppLog.put("朗读音频失败，已暂停；继续朗读将重试当前句", error, true)
        pauseReadAloud()
        if (!isChapterTitleAt(nowSpeak)) {
            paragraphStartPos = (retryOffset ?: (currentProgress - readAloudNumber))
                .coerceIn(0, contentList.getOrNull(nowSpeak)?.length ?: 0)
        }
        playStop()
        synthesisNeedsRestart = true
    }

    private fun createDownloader(factory: CacheDataSource.Factory, fileName: String): Downloader {
        val uri = fileName.toUri()
        val request = DownloadRequest.Builder(fileName, uri).build()
        return DefaultDownloaderFactory(factory, okHttpClient.dispatcher.executorService)
            .createDownloader(request)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun createMediaSource(
        factory: DataSource.Factory,
        fileName: String,
        position: HttpReadAloudSpeechPosition,
    ): MediaSource {
        return DefaultMediaSourceFactory(this)
            .setDataSourceFactory(factory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            .createMediaSource(MediaItem.Builder().setUri(fileName).setTag(position).build())
    }

    /**
     * 生成音频文件名
     */
    private fun md5SpeakFileName(
        content: String,
        chapterTitle: String = readerReadAloudChapter?.title.orEmpty(),
        sourceKey: String = "",
    ): String {
        // 云合成结果与全局播放倍速无关：调倍速走本地播放器变速，不重新合成、也不应命中旧缓存。
        return preCacheSpeakFileName(
            content = content,
            chapterTitle = chapterTitle,
            sourceKey = sourceKey,
            speechRate = speechRate,
        )
    }

    private fun Long?.orZero(): Long = this ?: 0L

    /**
     * 当前正在朗读的某一格里，送去合成的文本、用的引擎音色与缓存文件名。
     *
     * 同一份输入的三个消费者：[downloadAndPlayAudios]、[downloadAndPlayAudiosStream] 与 [playNextParagraph]
     * 都从这里取同一份输入——缓存文件名必须与写进缓存时算出的完全一致，
     * 否则段落间隔续播会认不出循环刚合成好的那一句，只能再向 TTS 请求一遍。
     */
    private data class CloudCueSnapshot(
        val engine: CloudTtsEngine?,
        val enableSpeechEmotion: Boolean,
    )

    private class CueSynthesisInput(
        val text: String,
        val fullText: String,
        val position: HttpReadAloudSpeechPosition,
        val voice: ReadAloudVoice,
        val emotion: String,
        val cue: ReadAloudPlaybackCue?,
    )

    private class CapturedCueSynthesis(
        val snapshot: CapturedCueSnapshot,
        val startOffset: Int,
        val ticket: EnqueueCueTicket?,
    )

    private class CueSynthesis(
        val text: String,
        val speakText: String,
        val fileName: String,
        val downloadedFileName: String,
        val position: HttpReadAloudSpeechPosition,
        val voice: ReadAloudVoice,
        val emotion: String,
        val cue: ReadAloudPlaybackCue?,
        val cloudSnapshot: CloudCueSnapshot,
    )

    private suspend fun resolveCloudCueSnapshot(
        downloadVoice: ReadAloudVoice,
        voice: ReadAloudVoice,
    ): CloudCueSnapshot {
        val enableSpeechEmotion = readAloudSettings.enableSpeechEmotion
        val cloudVoice = downloadVoice.takeIf { it.engineType == ReadAloudVoice.ENGINE_CLOUD }
            ?: voice.takeIf { it.engineType == ReadAloudVoice.ENGINE_CLOUD }
        val engine = cloudVoice?.let { selected ->
            cloudTtsEngineGateway.get(selected.engineId)
                ?: throw NoStackTraceException("云端 TTS 引擎不存在：${selected.engineId}")
        }
        return CloudCueSnapshot(engine, enableSpeechEmotion)
    }

    private fun cueSynthesisInputFor(captured: CapturedCueSynthesis): CueSynthesisInput {
        val snapshot = captured.snapshot
        val content = snapshot.text
        val position = HttpReadAloudSpeechPosition(spokenFor(content), captured.startOffset)
        val cue = snapshot.cue
        val voice = voiceForCue(cue, isLivePlayback = true)
        return CueSynthesisInput(
            text = position.remainingText,
            fullText = position.spoken.text,
            position = position,
            voice = voice,
            emotion = cue?.emotion.orEmpty(),
            cue = cue,
        )
    }

    private fun captureCueSynthesis(index: Int): CapturedCueSynthesis? {
        val snapshot = captureCueSnapshot(
            hasSpeechPlaybackQueue = hasSpeechPlaybackQueue,
            speechPlan = speechPlan,
            leadingTitleCueCount = playbackQueue.leadingTitleCueCount,
            cues = playbackQueue.cues,
            contentList = contentList,
            index = index,
            sessionGeneration = liveSessionGeneration,
        ) ?: return null
        val startOffset = if (index == nowSpeak) {
            paragraphStartPos.coerceIn(0, snapshot.text.length)
        } else {
            0
        }
        val ticket = snapshot.segmentId?.let {
            EnqueueCueTicket(snapshot.sessionGeneration, it, snapshot.segmentIds)
        }
        // 只在真正进入 ExoPlayer 队列时登记水位；捕获即登记会把未入队/远端句也标成已入队，
        // 导致后台 AI 精修裁尾失效。
        return CapturedCueSynthesis(snapshot, startOffset, ticket)
    }

    private fun buildCueSynthesis(
        input: CueSynthesisInput,
        cloudSnapshot: CloudCueSnapshot,
    ): CueSynthesis {
        val sourceKey = sourceKeyForCue(input.voice, input.cue, cloudSnapshot)
        return CueSynthesis(
            text = input.text,
            speakText = input.text.readAloudSpeechText(),
            fileName = md5SpeakFileName(input.text, sourceKey = sourceKey),
            downloadedFileName = md5SpeakFileName(input.fullText, sourceKey = sourceKey),
            position = input.position,
            voice = input.voice,
            emotion = input.emotion,
            cue = input.cue,
            cloudSnapshot = cloudSnapshot,
        )
    }

    private suspend fun cueSynthesisForSuspend(
        captured: CapturedCueSynthesis,
    ): CueSynthesis {
        val input = cueSynthesisInputFor(captured)
        val cloudSnapshot = resolveCloudCueSnapshot(input.voice, input.voice)
        return buildCueSynthesis(input, cloudSnapshot)
    }

    private fun recordEnqueuedCue(ticket: EnqueueCueTicket?) {
        val segmentIds = resolveEnqueuedSegmentIds(ticket, liveSessionGeneration)
        if (segmentIds.isEmpty()) return
        recordQueuedSegmentIds(segmentIds)
    }

    private fun downloadedSpeechItem(bookUrl: String?, synthesis: CueSynthesis): MediaItem? {
        val file = ReadAloudAudioStore.downloadedFile(bookUrl, synthesis.downloadedFileName) ?: return null
        return clippedSpeechItem(file, synthesis.position)
    }

    /**
     * 流式播放前先认预缓存/共享缓存里的正式 `.mp3`（下载区 + httpTTS 缓存目录），
     * 命中就直接本地播放，不再向 HTTP 引擎重复请求。
     */
    private fun cachedSpeechItem(bookUrl: String?, synthesis: CueSynthesis): MediaItem? {
        val remainingFile = speakFileForPlay(bookUrl, synthesis.fileName)
        if (isPlayableSpeechFile(remainingFile)) {
            return MediaItem.Builder().setUri(Uri.fromFile(remainingFile))
                .setTag(synthesis.position).build()
        }
        if (synthesis.downloadedFileName != synthesis.fileName) {
            val fullFile = speakFileForPlay(bookUrl, synthesis.downloadedFileName)
            if (isPlayableSpeechFile(fullFile)) {
                return clippedSpeechItem(fullFile, synthesis.position)
            }
        }
        return null
    }

    private fun isPlayableSpeechFile(file: File): Boolean =
        file.isFile && file.length() > 0L && !ReadAloudAudioStore.isSilentPlaceholder(file)

    private fun clippedSpeechItem(file: File, position: HttpReadAloudSpeechPosition): MediaItem? {
        val item = MediaItem.Builder().setUri(Uri.fromFile(file)).setTag(position)
        if (position.startFraction > 0.0) {
            // 文件保存整段。句中续听按正文比例裁去已读部分，进度仍以剩余音频为准。
            val duration = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                } finally {
                    retriever.release()
                }
            }.getOrNull()?.takeIf { it > 0 } ?: return null
            item.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs((duration * position.startFraction).toLong().coerceAtMost(duration - 1))
                    .build()
            )
        }
        return item.build()
    }

    private fun sourceKeyForCue(
        routedVoice: ReadAloudVoice,
        cue: ReadAloudPlaybackCue?,
        cloudSnapshot: CloudCueSnapshot,
    ): String = preCacheSourceKeyForCue(
        routedVoice = routedVoice,
        cue = cue,
        cloudEngine = cloudSnapshot.engine,
        enableSpeechEmotion = cloudSnapshot.enableSpeechEmotion,
    )

    private fun coordinatorDefaultRoute(): SpeechEngineRoute = SpeechEngineRoute(
        engineType = ReadAloud.coordinatorDefaultEngineType,
        engineId = ReadAloud.coordinatorDefaultEngineId,
        speakerId = ReadAloud.coordinatorDefaultSpeakerId,
    )

    private fun voiceForCue(
        queue: ReadAloudPlaybackQueue,
        index: Int,
        isLivePlayback: Boolean = false,
        defaultRoute: SpeechEngineRoute = coordinatorDefaultRoute(),
    ): ReadAloudVoice = voiceForCue(
        cue = queue.cues.getOrNull(index),
        isLivePlayback = isLivePlayback,
        defaultRoute = defaultRoute,
    )

    private fun voiceForCue(
        cue: ReadAloudPlaybackCue?,
        isLivePlayback: Boolean = false,
        defaultRoute: SpeechEngineRoute = coordinatorDefaultRoute(),
    ): ReadAloudVoice {
        val resolvedCue = cue ?: return preCacheVoiceForCue(
            cue = null,
            defaultRoute = defaultRoute,
        )
        val routed = preCacheRouteVoiceForCue(
            cue = resolvedCue,
            defaultRoute = defaultRoute,
        )
        reportRoutedVoiceFallback(
            cue = resolvedCue,
            routed = routed,
            isLivePlayback = isLivePlayback,
            reason = "云端 TTS 音色不可用，已按默认引擎回退",
            expectedGeneration = liveSessionGeneration.takeIf { it >= 0 },
            seenCueKeys = reportedFallbackCueKeys,
        )
        return routed.voice!!
    }

    private suspend fun createSilentSound(
        fileName: String,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
        touchChapterAccess: Boolean = true,
    ) {
        val part = createSpeakPartFile(fileName)
        part.outputStream().use { resources.openRawResource(R.raw.silent_sound).copyTo(it) }
        commitSpeakPart(fileName, part, bookUrl, chapterIndex, touchChapterAccess)
    }

    /**
     * 缓存命中判定：正式名存在且非空，下载区里那份也算命中。
     *
     * 只判存在会认下一半截文件——预合成的并发写就在这儿和播放抢同一个名字。
     * 也不认无声占位：那是合成失败留下的空壳，认了就等于把这一句永久静音。
     */
    private fun hasSpeakFile(name: String): Boolean =
        hasSpeakFileForBook(bookSession.book?.bookUrl, name)

    private fun hasSpeakFileForBook(bookUrl: String?, name: String): Boolean {
        val file = ReadAloudAudioStore.downloadedFile(bookUrl, name) ?: getSpeakFileAsMd5(name)
        return file.length() > 0L && !ReadAloudAudioStore.isSilentPlaceholder(file)
    }

    /**
     * 播放取文件：下载区优先，其次缓存。
     *
     * 下载目录和缓存目录用**同一套文件名**，所以「播下载好的音频」只是换个查找顺序。
     * 写入路径不走这里——清缓存、重新合成永远只落在缓存目录，下载区不会被覆盖。
     */
    private fun speakFileForPlay(name: String): File =
        speakFileForPlay(bookSession.book?.bookUrl, name)

    private fun speakFileForPlay(bookUrl: String?, name: String): File {
        return ReadAloudAudioStore.downloadedFile(bookUrl, name)
            ?: getSpeakFileAsMd5(name)
    }

    private fun getSpeakFileAsMd5(name: String): File {
        return File("${ttsFolderPath}$name.mp3")
    }

    /** 每次合成使用唯一临时名，写完原子改名成正式缓存；失败/取消只删自己的 `.part`。 */
    private fun createSpeakPartFile(name: String): File {
        return createUniqueSpeakPartFile(File(ttsFolderPath), "$name.mp3")
    }

    /**
     * 把合成好的临时文件原子转成正式缓存。
     *
     * 长句合成得久，正好撞上「文件已存在但只写了一半」时 ExoPlayer 认不出容器，
     * 直接报 Source error 把整句跳过（错误类型 UnrecognizedInputFormatException）。
     */
    private suspend fun commitSpeakPart(
        name: String,
        part: File,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
        touchChapterAccess: Boolean = true,
    ): Boolean {
        val target = getSpeakFileAsMd5(name)
        val committed = commitSpeakPartFile(part, target)
        if (committed) {
            val resolvedBookUrl = bookUrl ?: bookSession.book?.bookUrl
            val resolvedChapterIndex = chapterIndex
                ?: readerReadAloudChapter?.chapterIndex
                ?: currentChapterIndex
            val coordinator = chapterCacheCoordinator
            if (coordinator != null &&
                !resolvedBookUrl.isNullOrBlank() &&
                resolvedChapterIndex >= 0
            ) {
                // 直接挂起登记，确保即听即焚随后 removeAudioCacheRecord 时不会与异步写入竞态。
                coordinator.recordAudioCache(
                    fileName = name,
                    bookUrl = resolvedBookUrl,
                    chapterIndex = resolvedChapterIndex,
                    sizeBytes = target.length(),
                    touchChapterAccess = touchChapterAccess,
                )
            }
        }
        return committed
    }

    /**
     * 引擎直接写文件的合成（系统 TTS 文件合成、云端）走同一个临时名。
     */
    private suspend fun synthesizeSpeakFile(
        fileName: String,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
        touchChapterAccess: Boolean = true,
        synthesize: suspend (File) -> Boolean,
    ): Boolean {
        val part = createSpeakPartFile(fileName)
        return try {
            val synthesized = runCatching { synthesize(part) }.getOrElse {
                if (it is CancellationException) throw it
                // Fish Audio 强类型错误必须原样上抛：协同器据此禁止二次重试并保留错误类别
                if (it is FishAudioException) throw it
                false
            }
            currentCoroutineContext().ensureActive()
            synthesized && commitSpeakPart(
                fileName, part, bookUrl, chapterIndex, touchChapterAccess,
            )
        } finally {
            part.delete()
        }
    }

    private suspend fun createSpeakFile(name: String, inputStream: InputStream) {
        inputStream.use { input ->
            val part = createSpeakPartFile(name)
            try {
                part.outputStream().use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                    }
                }
                currentCoroutineContext().ensureActive()
                commitSpeakPart(name, part)
            } finally {
                part.delete()
            }
        }
    }

    /** 保留章节数 = 0：用户要退出即清，下载完成后不保留普通缓存副本。 */
    private val cacheBurnAfterRead: Boolean
        get() = readAloudSettings.audioCacheKeepChapters <= 0


    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        // 暂停时取消在途实时预生成与后台预下载，避免继续占用共享 TTS 并发配额。
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        paragraphIntervalJob?.cancel()
        paragraphResumeJob?.cancel()
        kotlin.runCatching {
            playIndexJob?.cancel()
            exoPlayer.pause()
        }
    }

    override fun resumeReadAloud() {
        if (resumeAfterPreparation()) return
        if (synthesisNeedsRestart) {
            play()
            return
        }
        super.resumeReadAloud()
        val zeroInterval = readAloudSettings.ttsParagraphInterval == 0
        val useTailProducer = !pageChanged &&
            exoPlayer.mediaItemCount == 0 &&
            zeroInterval
        kotlin.runCatching {
            if (pageChanged) {
                play()
            } else if (exoPlayer.mediaItemCount == 0) {
                if (!zeroInterval) {
                    // 段间停顿或等文件时暂停过：没有媒体可供 ExoPlayer.play() 恢复。
                    // 重新接续当前格，保留仍在进行的本章合成。
                    playNextParagraph()
                }
            } else {
                exoPlayer.play()
                upPlayPos()
            }
        }
        if (!BaseReadAloudService.pause) {
            if (firstCueStartedGeneration == playbackGeneration &&
                preDownloadJob?.isActive != true &&
                preDownloadCompletedGeneration != playbackGeneration
            ) {
                launchPreDownload()
            }
            if (useTailProducer) {
                // 零间隔且空播放列表：统一由本章合成器从 nowSpeak 原子入队，
                // 绝不与 playNextParagraph 并发写同一条，避免同句播两遍与高亮错位。
                if (nowSpeak < contentList.size) {
                    startTailSpeechProducer(nowSpeak, playbackGeneration)
                }
            } else if (downloadTask?.isActive != true) {
                val startIndex = maxOf(nowSpeak, lastEnqueuedCueIndex + 1)
                if (startIndex < contentList.size) {
                    startTailSpeechProducer(startIndex, playbackGeneration)
                }
            }
        }
    }

    private fun upPlayPos() {
        playIndexJob?.cancel()
        val index = nowSpeak
        if (readerReadAloudChapter == null || isChapterTitleAt(index)) return
        val paragraphLength = contentList.getOrNull(index)?.length ?: return
        val startOffset = paragraphStartPos
        if (paragraphLength <= startOffset) return
        val position = exoPlayer.currentMediaItem?.localConfiguration?.tag as? HttpReadAloudSpeechPosition
            ?: HttpReadAloudSpeechPosition(spokenFor(contentList[index]), startOffset)
        val chapterStart = readAloudNumber
        val mediaIndex = exoPlayer.currentMediaItemIndex
        playIndexJob = lifecycleScope.launch {
            var lastOffset = -1
            while (isActive && !pause && nowSpeak == index && exoPlayer.currentMediaItemIndex == mediaIndex) {
                // 媒体时间会随语速变化，缓冲时则停住。按实际播放头更新进度。
                if (exoPlayer.isPlaying) {
                    val offset = position.storedOffset(exoPlayer.currentPosition, exoPlayer.duration)
                    if (offset > lastOffset) {
                        val chapterPosition = chapterStart + offset
                        updateReadAloudProgressSnapshot(chapterPosition)
                        val pageChanged = moveToReadAloudPage(chapterPosition)
                        if (lastOffset < 0 || pageChanged) upTtsProgress(chapterPosition)
                        lastOffset = offset
                    }
                }
                delay(40)
            }
        }
    }

    /**
     * 更新朗读速度
     * 全局语速走播放端 (ExoPlayer) 变速, 对已合成音频即时生效, 无需重新下载。
     */
    override fun upSpeechRate(reset: Boolean) {
        applyPlaybackSpeed()
        upMediaMetadata()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        super.onPlaybackStateChanged(playbackState)
        when (playbackState) {
            Player.STATE_IDLE -> {
                // 空闲
            }

            Player.STATE_BUFFERING -> {
                // 缓冲中
            }

            Player.STATE_READY -> {
                // 准备好
                if (pause) return
                exoPlayer.play()
                upPlayPos()
            }

            Player.STATE_ENDED -> {
                // 结束
                playErrorNo = 0
                val interval = readAloudSettings.ttsParagraphInterval.toLong()
                if (interval > 0) {
                    val isLastParagraph = nowSpeak >= contentList.lastIndex
                    updateNextPos(naturalCompletion = true)
                    exoPlayer.stop()
                    exoPlayer.clearMediaItems()
                    if (!pause && !isLastParagraph) {
                        AppLog.putDebug("云端 TTS 段落开始停顿: $interval 毫秒")
                        paragraphIntervalJob?.cancel()
                        // 定时器直接挂在主线程：这一格只有 delay 一次，
                        // 绕到别的线程再起播要多付一次线程派发，而那正是被算进「段落间隔」里的
                        paragraphIntervalJob = execute(context = Main) {
                            delay(interval)
                            if (!pause) {
                                playNextParagraph()
                                AppLog.putDebug("云端 TTS 段落停顿结束，恢复播放")
                            }
                        }
                    }
                } else {
                    val isLastParagraph = nowSpeak >= contentList.lastIndex
                    updateNextPos(naturalCompletion = true)
                    exoPlayer.stop()
                    exoPlayer.clearMediaItems()
                    if (!pause && !isLastParagraph) {
                        // 已写入同代预读停止标志即代表生产者绝不会再入队，优先直接单次接管；
                        // 否则仅在生产任务仍同代活跃时挂起等待其收尾，避免重复入队与提前跨章。
                        if (preReadStoppedGeneration == playbackGeneration) {
                            preReadStoppedGeneration = -1L
                            queueEndedWhileProducing = false
                            playNextParagraph()
                        } else {
                            val producerActive = downloadTask?.isActive == true &&
                                downloadTaskGeneration == playbackGeneration
                            if (producerActive) {
                                queueEndedWhileProducing = true
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        when (reason) {
            Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> {
                if (!timeline.isEmpty && exoPlayer.playbackState == Player.STATE_IDLE) {
                    exoPlayer.prepare()
                }
            }

            else -> {}
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            // 首条不走 AUTO 分支，也要在开播时套上全局语速
            applyPlaybackSpeed()
            return
        }
        val auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        if (auto) {
            playErrorNo = 0
        }
        updateNextPos(naturalCompletion = auto)
        speechWindowSignal.trySend(Unit)
        applyPlaybackSpeed()
        upPlayPos()
        upMediaMetadata(showContent = true)
    }

    override fun onPlayerError(error: PlaybackException) {
        super.onPlayerError(error)
        if (synthesisNeedsRestart) return
        val mediaItem = exoPlayer.currentMediaItem ?: return
        AppLog.put("朗读错误", error)
        deleteCachedSpeakFile(mediaItem)
        playErrorNo++
        if (playErrorNo >= 5) {
            toastOnUi("朗读连续5次错误, 最后一次错误代码(${error.localizedMessage})")
            AppLog.put("朗读连续5次错误, 最后一次错误代码(${error.localizedMessage})", error)
        }
        val position = mediaItem.localConfiguration?.tag as? HttpReadAloudSpeechPosition
        // 转场会先发布段首加一的进度；未出声的媒体应从本次合成的起点重试。
        val retryOffset = position?.let {
            val positionMs = exoPlayer.currentPosition
            val durationMs = exoPlayer.duration
            if (positionMs == 0L || durationMs > 0) {
                it.storedOffset(positionMs, durationMs)
            } else null
        }
        failSynthesis(playbackGeneration, error, retryOffset)
    }

    private fun deleteCachedSpeakFile(mediaItem: MediaItem) {
        val uri = mediaItem.localConfiguration?.uri ?: return
        if (uri.scheme != "file") return
        val filePath = uri.path ?: return
        runCatching {
            val file = File(filePath).canonicalFile
            // 通用播放错误只淘汰临时合成缓存，下载区文件继续按下载记录管理。
            if (file.parentFile == File(ttsFolderPath).canonicalFile && file.isFile) {
                file.delete()
            }
        }
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<HttpReadAloudService>(actionStr)
    }

    class CustomLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(0) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            return C.TIME_UNSET
        }
    }

    companion object {
        private const val PRE_CACHE_NOTIFICATION_ID = 109

        /** 进程内实际成功落盘过的预缓存正式 .mp3 精确文件名（有界容量 + TTL）。 */
        private val preCacheExemptions = PreCacheExemptionStore()

        internal fun rememberPreCachedFileName(fileName: String) {
            preCacheExemptions.remember(fileName)
        }

        internal fun isPreCachedExemptFileName(fileName: String): Boolean =
            preCacheExemptions.isExempt(fileName)
    }

}

internal fun preCacheRouteVoiceForCue(
    cue: ReadAloudPlaybackCue,
    defaultRoute: SpeechEngineRoute,
): RoutedSpeechVoice = SpeechVoiceRouter.route(
    cue = cue,
    isExecutable = { voice -> voice.engineType == ReadAloudVoice.ENGINE_CLOUD },
    supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_CLOUD),
    defaultRoute = defaultRoute,
)

internal fun preCacheVoiceForCue(
    cue: ReadAloudPlaybackCue?,
    defaultRoute: SpeechEngineRoute,
): ReadAloudVoice {
    if (cue != null) {
        return preCacheRouteVoiceForCue(cue, defaultRoute).voice!!
    }
    return ReadAloudVoice(
        id = "runtime-default:${defaultRoute.engineType}:${defaultRoute.engineId}:${defaultRoute.speakerId}",
        engineType = defaultRoute.engineType,
        engineId = defaultRoute.engineId,
        speakerId = defaultRoute.speakerId,
        displayName = "",
        managedBy = ReadAloudVoice.MANAGED_BY_USER,
    )
}

internal fun preCacheSourceKeyForCue(
    routedVoice: ReadAloudVoice,
    cue: ReadAloudPlaybackCue?,
    cloudEngine: CloudTtsEngine?,
    enableSpeechEmotion: Boolean,
): String {
    require(routedVoice.engineType == ReadAloudVoice.ENGINE_CLOUD) {
        "仅支持云端 TTS 引擎"
    }
    val cueEmotion = cue?.emotion.orEmpty()
    val characterPerformance = cue?.characterPerformance
    val cueRoleType = cue?.roleType ?: SpeechRoleType.Unknown
    return cloudTtsAudioCacheSourceKey(
        voice = routedVoice,
        engine = requireNotNull(cloudEngine) {
            "云端 TTS 引擎配置快照缺失"
        },
        emotion = cueEmotion,
        enableSpeechEmotion = enableSpeechEmotion,
        roleType = cueRoleType,
        characterId = characterPerformance?.characterId.orEmpty(),
        characterUpdatedAt = characterPerformance?.updatedAt ?: 0L,
    )
}

internal fun preCacheSpeechText(text: String): String =
    if (ReadConfig.useMultiSpeaker) {
        CastMarkers.stripKeepingOffsets(text, 0).text
    } else {
        CastMarkers.Spoken.passThrough(text, 0).text
    }

internal fun preCacheSpeakFile(name: String): File {
    val baseDir = appCtx.externalCacheDir ?: appCtx.cacheDir
    return File(File(baseDir, "httpTTS"), "$name.mp3")
}

internal fun isPreCacheFileCached(bookUrl: String, fileName: String): Boolean {
    val file = ReadAloudAudioStore.downloadedFile(bookUrl, fileName) ?: preCacheSpeakFile(fileName)
    return file.length() > 0L && !ReadAloudAudioStore.isSilentPlaceholder(file)
}

/**
 * 预缓存计划构建器：服务内预缓存与无服务时的只读探测共用同一份纯计算。
 *
 * 复用与实时朗读相同的 `PrepareChapterSpeechPlanUseCase`（Rule 首播计划）、`CastSpeechOverlay`、
 * `ReadAloudPlaybackQueue.from`、章标题 cue 与音色路由/缓存键算法，不写下载区、不写下载表。
 */
internal object ChapterPreCachePlanLoader {

    suspend fun load(
        bookUrl: String,
        chapterIndex: Int,
        readOnly: Boolean = false,
    ): PreCacheChapterPlan? {
        if (bookUrl.isBlank() || chapterIndex < 0) return null
        val bookRepository = GlobalContext.get().get<BookRepository>()
        val book = bookRepository.getBook(bookUrl) ?: return null
        val chapter = bookRepository.getChapter(bookUrl, chapterIndex) ?: return null
        val settings = GlobalContext.get().get<ReadAloudSettingsGateway>().currentSettings
        val route = resolvePreCacheRoute(book, settings)
        val defaultRoute = route.defaultRoute
        val contentSplitMode = resolveContentSplitMode(
            ReadAloudContentSplitMode.fromStorage(settings.contentSplitMode)
        )
        val splitByPage = false
        val request = withContext(Main) {
            val playback = ReadAloud.bookSession.state.value.takeIf { it.book?.bookUrl == book.bookUrl }
            val captured = playback?.takeIf {
                it.environment != null || (it.input != null && it.pagination != null)
            } ?: ReadAloudBookSession.captureReader()?.takeIf { it.book?.bookUrl == book.bookUrl }
                ?: playback
            val base = captured ?: ReadAloudBookSession.Snapshot(
                book = book.copy(),
                titleMode = ReadBookConfig.titleMode,
                paragraphIndent = ReadBookConfig.paragraphIndent,
                textFullJustify = ReadBookConfig.textFullJustify,
                styleName = ReadBookConfig.durConfig.name,
            )
            base.copy(
                chapterIndex = chapterIndex,
                chapterPosition = 0,
                input = base.input?.takeIf { it.chapter.index == chapterIndex },
                pagination = base.pagination?.takeIf { it.chapterIndex == chapterIndex },
                environment = base.environment.takeIf { splitByPage },
            )
        }
        if (splitByPage && request.pagination == null && request.environment == null) return null
        val content = if (request.input == null) {
            BookHelp.getContent(requireNotNull(request.book), chapter) ?: return null
        } else null
        val prepared = ReadAloud.bookSession.prepareChapter(request, content)
        val input = prepared.input ?: return null
        val displayTitle = input.displayTitle
        val readAloudChapter = ReaderReadAloudChapter.create(
            chapterIndex = chapter.index,
            title = displayTitle,
            semanticContent = input.source.semanticContent,
            pageStarts = prepared.pagination?.pageStarts.orEmpty(),
            contentSplitMode = contentSplitMode,
        )
        val splitPolicy = ContentSplitPolicies.forMode(
            mode = resolveContentSplitMode(contentSplitMode),
            storedSymbols = ReadConfig.contentSplitSymbols,
        )
        val paragraphs = readAloudChapter.readAloudParagraphs(splitByPage, splitPolicy)
        val speakTitle = shouldSpeakChapterTitle(
            readTitleEnabled = settings.readChapterTitle,
            title = displayTitle,
            hasReadableParagraphs = paragraphs.isNotEmpty(),
            startsAtChapterBeginning = true,
        )
        val preferredDefaultVoiceId = runCatchingCancellable {
            val voices = GlobalContext.get().get<ReadAloudVoiceGateway>().getEnabledVoices()
            resolvePreferredDefaultVoiceId(
                settingsTtsEngine = settings.ttsEngine,
                bookTtsEngine = book.getTtsEngine(),
                voices = voices,
            )
        }.getOrNull()
        val speechQueue = buildPreCacheSpeechQueue(
            bookUrl = book.bookUrl,
            chapterIndex = chapter.index,
            canonicalParagraphs = readAloudChapter.canonicalSpeechParagraphs(splitByPage, splitPolicy),
            chapterText = input.source.semanticContent,
            splitPolicy = splitPolicy,
            enableSpeechEmotion = settings.enableSpeechEmotion,
            displayTitle = displayTitle,
            speakTitle = speakTitle,
            readOnly = readOnly,
            preferredDefaultVoiceId = preferredDefaultVoiceId,
        )
        val queue = speechQueue.queue
        val contentList = speechQueue.contentList
        val speechRate = preCacheSynthesisSpeechRate(settings)
        val items = ArrayList<PreCacheCueItem>(contentList.size)
        var cloudGateway: CloudTtsEngineGateway? = null
        val cloudEngines = HashMap<String, CloudTtsEngine?>()
        contentList.forEachIndexed { index, raw ->
            val content = preCacheSpeechText(raw)
            val speakText = content.readAloudSpeechText()
            if (speakText.isEmpty()) return@forEachIndexed
            val cue = queue.cues.getOrNull(index)
            val routedVoice = preCacheVoiceForCue(cue, defaultRoute)
            val cloudEngine = if (routedVoice.engineType == ReadAloudVoice.ENGINE_CLOUD) {
                cloudEngines.getOrPut(routedVoice.engineId) {
                    val gateway = cloudGateway
                        ?: GlobalContext.get().get<CloudTtsEngineGateway>().also { cloudGateway = it }
                    gateway.get(routedVoice.engineId)
                } ?: throw NoStackTraceException("云端 TTS 引擎不存在：${routedVoice.engineId}")
            } else null
            if (shouldSkipCloudSpeech(cloudEngine?.provider, speakText)) return@forEachIndexed
            val sourceKey = preCacheSourceKeyForCue(
                routedVoice = routedVoice,
                cue = cue,
                cloudEngine = cloudEngine,
                enableSpeechEmotion = settings.enableSpeechEmotion,
            )
            val fileName = preCacheSpeakFileName(
                content = content,
                chapterTitle = displayTitle,
                sourceKey = sourceKey,
                speechRate = speechRate,
            )
            items += PreCacheCueItem(
                bookUrl = book.bookUrl,
                chapterIndex = chapter.index,
                chapterTitle = displayTitle,
                cueIndex = index,
                content = content,
                fileName = fileName,
                speakText = speakText,
                sourceKey = sourceKey,
                routedVoice = routedVoice,
                cue = cue,
                cloudEngine = cloudEngine,
                enableSpeechEmotion = settings.enableSpeechEmotion,
            )
        }
        return PreCacheChapterPlan(
            bookUrl = book.bookUrl,
            chapterIndex = chapter.index,
            chapterTitle = displayTitle,
            items = items,
        )
    }

    private data class PreCacheRouteSnapshot(
        val defaultRoute: SpeechEngineRoute,
    )

    /** 按目标书自己的引擎配置解析路由；旧引擎/未配置统一返回 Unconfigured。 */
    private fun resolvePreCacheRoute(
        book: Book,
        settings: ReadAloudSettings,
    ): PreCacheRouteSnapshot {
        val route = ReadAloud.resolveReadAloudRoute(book)
        return PreCacheRouteSnapshot(
            defaultRoute = SpeechEngineRoute(
                engineType = route.defaultEngineType,
                engineId = route.defaultEngineId,
                speakerId = route.defaultSpeakerId,
            )
        )
    }

    suspend fun probe(bookUrl: String, chapterIndex: Int): ChapterPreCacheState {
        val plan = load(bookUrl, chapterIndex, readOnly = true)
            ?: return ChapterPreCacheState(bookUrl = bookUrl, chapterIndex = chapterIndex)
        val cached = plan.items.count { item ->
            runCatching { isPreCacheFileCached(item.bookUrl, item.fileName) }.getOrDefault(false)
        }
        return ChapterPreCacheState(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            chapterTitle = plan.chapterTitle,
            status = ChapterPreCacheStatus.Idle,
            cachedCount = cached,
            totalCount = plan.items.size,
        )
    }

    private fun resolveContentSplitMode(mode: ReadAloudContentSplitMode): ReadAloudContentSplitMode =
        ContentSplitPolicies.resolve(mode, ReadConfig.useMultiSpeaker)

}
/**
 * 预缓存统一的计划/队列构建：计划为空或队列构建失败时按当前 splitMode 回退：
 * - SmartMerge：单旁白合并（~250 字）；
 * - Sentence：保持逐句不合并；
 * 若章节已有 userLocked 锁且回退无法保留，显式抛错；仍无法构建也显式抛错。
 */
internal data class PreCacheSpeechQueue(
    val queue: ReadAloudPlaybackQueue,
    val contentList: List<String>,
)

/** 挂起调用的 runCatching 变体：只捕获业务异常，绝不吞掉协程取消。 */
internal fun attachFallbackBookSource(
    snapshot: ReadAloudBookSession.Snapshot,
    fallbackBookSource: BookSource?,
): ReadAloudBookSession.Snapshot =
    if (snapshot.bookSource == null) snapshot.copy(bookSource = fallbackBookSource) else snapshot

private suspend fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

internal suspend fun buildPreCacheSpeechQueue(
    bookUrl: String,
    chapterIndex: Int,
    canonicalParagraphs: List<CanonicalSpeechParagraph>,
    chapterText: String,
    splitPolicy: ContentSplitPolicy,
    enableSpeechEmotion: Boolean,
    displayTitle: String,
    speakTitle: Boolean,
    readOnly: Boolean = false,
    preferredDefaultVoiceId: String? = null,
): PreCacheSpeechQueue {
    val plan = buildPreCacheSpeechPlan(
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        paragraphs = canonicalParagraphs,
        chapterText = chapterText,
        splitPolicy = splitPolicy,
        enableSpeechEmotion = enableSpeechEmotion,
        readOnly = readOnly,
        preferredDefaultVoiceId = preferredDefaultVoiceId,
    )
    val initialQueue = runCatchingCancellable {
        buildPreCachePlaybackQueue(bookUrl, plan, preferredDefaultVoiceId)
    }.getOrDefault(ReadAloudPlaybackQueue.Empty)
    val queue = if (!initialQueue.isEmpty) {
        initialQueue
    } else {
        val existingLocks = loadExistingUserLocks(
            bookUrl, chapterIndex, canonicalParagraphs, splitPolicy,
        )
        if (existingLocks.isNotEmpty()) {
            throw NoStackTraceException(
                "预缓存回退无法保留既有锁定朗读片段：book=$bookUrl chapter=$chapterIndex"
            )
        }
        val fallbackPlan = buildFallbackNarratorPlan(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            canonicalParagraphs = canonicalParagraphs,
            chapterText = chapterText,
            splitPolicy = splitPolicy,
            preferredDefaultVoiceId = preferredDefaultVoiceId,
        )
        runCatchingCancellable {
            buildPreCachePlaybackQueue(bookUrl, fallbackPlan, preferredDefaultVoiceId)
        }.getOrDefault(ReadAloudPlaybackQueue.Empty)
    }
    if (queue.isEmpty) {
        throw NoStackTraceException("无法构建预缓存朗读队列：book=$bookUrl chapter=$chapterIndex")
    }
    val titledQueue = if (speakTitle) queue.withChapterTitle(displayTitle) else queue
    return PreCacheSpeechQueue(
        queue = titledQueue,
        contentList = titledQueue.cues.map { it.text },
    )
}

private suspend fun buildPreCacheSpeechPlan(
    bookUrl: String,
    chapterIndex: Int,
    paragraphs: List<CanonicalSpeechParagraph>,
    chapterText: String,
    splitPolicy: ContentSplitPolicy,
    enableSpeechEmotion: Boolean,
    readOnly: Boolean = false,
    preferredDefaultVoiceId: String? = null,
): List<SpeechPlanItem> {
    if (bookUrl.isEmpty() || paragraphs.isEmpty()) return emptyList()
    if (!readOnly) {
        runCatchingCancellable { LegacyVoiceBindingBackfill.backfill(bookUrl) }
        // 预缓存保持轻量：仅当旁白与本地音色库均为空且已配置 Fish 网关时，
        // 触发一次匿名旁白兜底（不调用 AI，不改全局 ttsEngine）。
        runCatchingCancellable {
            val autoCast: AutoCastOnlineVoicesUseCase = GlobalContext.get().get()
            autoCast.ensureNarratorFallback(bookUrl)
        }
    }
    val multiSpeakerOn = ReadConfig.useMultiSpeaker
    val configuredMode = SpeechAnalysisMode.fromStorage(ReadConfig.speechAnalysisMode)
    val refineSpeechWithAi: RefineSpeechWithAiUseCase? = try {
        GlobalContext.get().get<RefineSpeechWithAiUseCase>()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
    val aiConfigured = refineSpeechWithAi != null && multiSpeakerOn && runCatchingCancellable {
        refineSpeechWithAi.isAiConfigured()
    }.getOrDefault(false)
    val aiMode = resolveEffectiveSpeechAnalysisMode(
        configuredMode = configuredMode,
        useMultiSpeaker = multiSpeakerOn,
        aiConfigured = aiConfigured,
    )
    val hasCachedAiPlan = refineSpeechWithAi != null &&
        aiMode != SpeechAnalysisMode.Rule && runCatchingCancellable {
            refineSpeechWithAi.hasCachedAiAnalysis(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                mode = aiMode,
                policy = splitPolicy,
                reasoningLevel = null,
            )
        }.getOrDefault(false)
    // 关闭多角色时仍生成统一旁白计划，预缓存与实时播放共用同一份 ~250 字合并队列；
    // 本章已有 AI 缓存时复用同一模式与缓存键（cacheOnly 零新增 AI 请求）。
    val rulePlan = runCatchingCancellable {
        val prepareSpeechPlan: PrepareChapterSpeechPlanUseCase =
            GlobalContext.get().get<PrepareChapterSpeechPlanUseCase>()
        prepareSpeechPlan(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            paragraphs = paragraphs,
            preferredDefaultVoiceId = preferredDefaultVoiceId,
            analysisMode = if (hasCachedAiPlan) aiMode else SpeechAnalysisMode.Rule,
            analysisReasoningLevel = null,
            useMultiSpeaker = multiSpeakerOn,
            policy = splitPolicy,
            enableSpeechEmotion = enableSpeechEmotion,
            cacheOnly = hasCachedAiPlan,
            onDegrade = {},
            onVoiceFallback = {},
        )
    }.onFailure {
        AppLog.put("生成多角色朗读计划失败，使用原朗读方式", it)
    }.getOrDefault(emptyList())
    val overlay = runCatchingCancellable {
        CastSpeechOverlay.apply(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            paragraphs = paragraphs,
            plan = rulePlan,
            onVoiceFallback = {},
        )
    }.onFailure {
        AppLog.put("多角色分配覆盖失败，本章按原计划朗读", it)
    }.getOrDefault(rulePlan)
    return if (splitPolicy.mode == ReadAloudContentSplitMode.SmartMerge) {
        mergeSmartSpeechUnits(overlay, chapterText = chapterText)
    } else {
        overlay
    }
}

private suspend fun buildFallbackNarratorPlan(
    bookUrl: String,
    chapterIndex: Int,
    canonicalParagraphs: List<CanonicalSpeechParagraph>,
    chapterText: String,
    splitPolicy: ContentSplitPolicy,
    preferredDefaultVoiceId: String? = null,
): List<SpeechPlanItem> {
    if (canonicalParagraphs.isEmpty()) return emptyList()
    val narrator = runCatchingCancellable {
        val buildSpeechPlan: BuildSpeechPlanUseCase =
            GlobalContext.get().get<BuildSpeechPlanUseCase>()
        val settings = GlobalContext.get().get<ReadAloudSettingsGateway>().currentSettings
        val voices = runCatchingCancellable {
            GlobalContext.get().get<ReadAloudVoiceGateway>().getEnabledVoices()
        }.getOrDefault(emptyList())
        val bookTtsEngine = appDb.bookDao.getBook(bookUrl)?.getTtsEngine()
        buildSpeechPlan.narrationVoice(
            bookUrl,
            preferredDefaultVoiceId = preferredDefaultVoiceId ?: resolvePreferredDefaultVoiceId(
                settingsTtsEngine = settings.ttsEngine,
                bookTtsEngine = bookTtsEngine,
                voices = voices,
            ),
            useMultiSpeaker = false,
        )
    }.getOrDefault(SpeechVoiceSelection())
    val contentHash = SpeechIdentity.chapterContentHash(canonicalParagraphs)
    val analysisId = SpeechIdentity.analysisId(
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        contentHash = contentHash,
        resolverVersion = "precache-fallback:${splitPolicy.identifier}",
    )
    val splitUnits = ReadAloudContentSplitter.splitParagraphs(
        paragraphs = canonicalParagraphs.map {
            ReadAloudSplitUnit(it.text, it.chapterPosition)
        },
        policy = splitPolicy,
    )
    val items = splitUnits.mapIndexed { index, unit ->
        val segment = ChapterSpeechSegment(
            id = SpeechIdentity.segmentId(
                analysisId = analysisId,
                paragraphIndex = index,
                start = 0,
                end = unit.text.length,
            ),
            analysisId = analysisId,
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            paragraphIndex = index,
            start = 0,
            end = unit.text.length,
            chapterPosition = unit.chapterPosition,
            text = unit.text,
            roleType = SpeechRoleType.Narrator,
            characterId = null,
            characterName = "",
            emotion = SpeechEmotion.Neutral.storageValue,
            confidence = 1f,
            source = SpeechResolutionSource.Rule,
            userLocked = false,
        )
        SpeechPlanItem(
            segment = segment,
            voice = narrator.voice,
            fallbackVoices = narrator.fallbackVoices,
        )
    }
    return if (splitPolicy.mode == ReadAloudContentSplitMode.SmartMerge) {
        mergeSmartSpeechUnits(items, chapterText = chapterText)
    } else {
        items
    }
}

/**
 * 回退路径不能静默丢弃既有 userLocked 锁：按章查询所有锁定段（不猜 resolverVersion）。
 * 网关缺失或查询失败都必须显式失败，不能当成无锁继续合成。
 */
private suspend fun loadExistingUserLocks(
    bookUrl: String,
    chapterIndex: Int,
    canonicalParagraphs: List<CanonicalSpeechParagraph>,
    splitPolicy: ContentSplitPolicy,
): List<ChapterSpeechSegment> {
    val gateway = try {
        GlobalContext.get().get<ChapterSpeechGateway>()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw NoStackTraceException(
            "预缓存回退无法确认锁定朗读片段：book=$bookUrl chapter=$chapterIndex (${e.localizedMessage})",
        )
    }
    return try {
        gateway.getUserLockedSegmentsForChapter(bookUrl, chapterIndex)?.let { locks ->
            return locks.filter { it.userLocked }
        }
        val contentHash = SpeechIdentity.chapterContentHash(canonicalParagraphs)
        val analyses = gateway.getAnalysesForChapter(bookUrl, chapterIndex, contentHash).orEmpty()
            .ifEmpty {
                listOfNotNull(
                    gateway.getAnalysis(
                        bookUrl = bookUrl,
                        chapterIndex = chapterIndex,
                        contentHash = contentHash,
                        resolverVersion = ruleResolverVersion(splitPolicy),
                    )
                )
            }
        analyses
            .flatMap { gateway.getSegments(it.id) }
            .filter { it.userLocked }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw NoStackTraceException(
            "预缓存回退无法确认锁定朗读片段：book=$bookUrl chapter=$chapterIndex (${e.localizedMessage})",
        )
    }
}

private suspend fun buildPreCachePlaybackQueue(
    bookUrl: String,
    plan: List<SpeechPlanItem>,
    preferredDefaultVoiceId: String? = null,
): ReadAloudPlaybackQueue {
    if (plan.isEmpty()) return ReadAloudPlaybackQueue.Empty
    val narration = try {
        val buildSpeechPlan: BuildSpeechPlanUseCase =
            GlobalContext.get().get<BuildSpeechPlanUseCase>()
        val settings = GlobalContext.get().get<ReadAloudSettingsGateway>().currentSettings
        val voices = runCatchingCancellable {
            GlobalContext.get().get<ReadAloudVoiceGateway>().getEnabledVoices()
        }.getOrDefault(emptyList())
        val bookTtsEngine = appDb.bookDao.getBook(bookUrl)?.getTtsEngine()
        buildSpeechPlan.narrationVoice(
            bookUrl,
            preferredDefaultVoiceId = preferredDefaultVoiceId ?: resolvePreferredDefaultVoiceId(
                settingsTtsEngine = settings.ttsEngine,
                bookTtsEngine = bookTtsEngine,
                voices = voices,
            ),
            useMultiSpeaker = ReadConfig.useMultiSpeaker,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.put("读取章标题音色失败，标题使用默认引擎\n${e.localizedMessage}", e)
        SpeechVoiceSelection()
    }
    return runCatchingCancellable {
        ReadAloudPlaybackQueue.from(plan, narration)
    }.onFailure {
        AppLog.put("创建多角色播放队列失败，使用原朗读方式\n${it.localizedMessage}", it)
    }.getOrDefault(ReadAloudPlaybackQueue.Empty)
}

/** 音频仅合成定位点后的文字，其时间轴须映射到裁剪后的段落范围。 */
internal fun httpReadAloudParagraphOffset(
    paragraphLength: Int,
    startOffset: Int,
    positionMs: Long,
    durationMs: Long,
): Int {
    val offset = startOffset.coerceIn(0, paragraphLength.coerceAtLeast(0))
    if (durationMs <= 0) return offset
    val remaining = (paragraphLength - offset).coerceAtLeast(0)
    return offset + (remaining * (positionMs.coerceIn(0, durationMs).toDouble() / durationMs)).toInt()
}

/** 源级语速默认值, 对应 1 倍速, 与全局语速共用 0..80 的刻度 */
private const val DEFAULT_TTS_SPEED = 5

/** 段落间隔续播时查一次缓存文件的间隔。 */
private const val SPEAK_FILE_POLL_MILLIS = 20L

/**
 * 听书下载里单句合成的上限。
 *
 * 正常情况下 TTS 一句是秒级，这里给到两分钟是给「慢服务器 + 长句」留余量；
 * 真正要防的是引擎不回调、连接卡在读取上——那种情况没有上限就会让整章
 * （乃至整本）的下载永远停在这一句。
 */
private const val AUDIO_DOWNLOAD_SENTENCE_TIMEOUT_MS = 250_000L

/**
 * 段落间隔续播最多等这一句合成完。超过它就是合成任务已经不在这一句上了，
 * 回退到 [HttpReadAloudService.play] 完整重播，不能让朗读停死在这里。
 */
private const val SPEAK_FILE_WAIT_MILLIS = 180_000L

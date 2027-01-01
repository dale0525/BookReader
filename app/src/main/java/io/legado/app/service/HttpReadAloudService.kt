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
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.VoiceEffectPreset
import io.legado.app.data.repository.BookRepository
import io.legado.app.data.repository.HttpTtsRepository
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCursor
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackQueue
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.RoutedSpeechVoice
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechEngineRoute
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechVoiceRouter
import io.legado.app.domain.model.readaloud.SpeechVoiceSelection
import io.legado.app.domain.model.readaloud.SystemTtsVoiceConfig
import io.legado.app.domain.model.readaloud.shouldSpeakChapterTitle
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.exception.NoStackTraceException
import io.legado.app.feature.reader.core.cast.CastMarkers
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.feature.reader.core.readaloud.readAloudSpeechText
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.exoplayer.InputStreamDataSource
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.readaloud.cast.CastAssignmentStore
import io.legado.app.help.readaloud.cast.CastSpeechOverlay
import io.legado.app.help.readaloud.cast.RegexCastRuleStore
import io.legado.app.help.readaloud.effect.VoiceEffectAudio
import io.legado.app.help.readaloud.effect.VoiceEffectStore
import io.legado.app.help.readaloud.playback.ChapterAudioPreCacheCoordinator
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.help.readaloud.playback.CloudTtsAudioSynthesizer
import io.legado.app.help.readaloud.playback.DynamicConcurrencyLimiter
import io.legado.app.help.readaloud.playback.FishAudioCloudTtsProvider
import io.legado.app.help.readaloud.playback.FishAudioException
import io.legado.app.help.readaloud.playback.HttpTtsAudioSynthesizer
import io.legado.app.help.readaloud.playback.HttpTtsEmotionMapper
import io.legado.app.help.readaloud.playback.PlaybackSpeedLimits
import io.legado.app.help.readaloud.playback.KeyedMutexRegistry
import io.legado.app.help.readaloud.playback.PreCacheChapterPlan
import io.legado.app.help.readaloud.playback.PreCacheCueItem
import io.legado.app.help.readaloud.playback.PreCacheExemptionStore
import io.legado.app.help.readaloud.playback.ReadAloudAudioStore
import io.legado.app.help.readaloud.playback.SystemTtsFileSynthesizer
import io.legado.app.help.readaloud.playback.cloudTtsAudioCacheSourceKey
import io.legado.app.help.readaloud.playback.commitSpeakPartFile
import io.legado.app.help.readaloud.playback.createUniqueSpeakPartFile
import io.legado.app.help.readaloud.playback.httpTtsAudioCacheSourceKey
import io.legado.app.help.readaloud.playback.preCacheSpeakFileName
import io.legado.app.help.readaloud.playback.preCacheSynthesisSpeechRate
import io.legado.app.help.readaloud.playback.shouldSkipCloudSpeech
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.service.readaloud.ReadAloudBookSession
import io.legado.app.lib.dialogs.SelectItem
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
    val segmentId = speechPlan.getOrNull(index - leadingTitleCueCount)?.segment?.id ?: return null
    return EnqueueCueTicket(sessionGeneration, segmentId)
}

/** 主线程原子捕获的片段快照：cue、合成文本与预留 segmentId 必须来自同一份队列/计划。 */
internal data class CapturedCueSnapshot(
    val sessionGeneration: Long,
    val segmentId: String?,
    val cue: ReadAloudPlaybackCue?,
    val text: String,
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
    )
}

/** 仅当捕获代际仍为当前会话代际时返回要登记的真实片段 id。 */
internal fun resolveEnqueuedSegmentId(
    ticket: EnqueueCueTicket?,
    currentSessionGeneration: Long,
): String? = ticket
    ?.takeIf { it.sessionGeneration == currentSessionGeneration }
    ?.segmentId

/**
 * 在线朗读
 */
@SuppressLint("UnsafeOptInUsageError")
class HttpReadAloudService : BaseReadAloudService(),
    Player.Listener {
    override val useSpeechPlaybackQueue: Boolean = true

    protected override val currentSpeechRate: Float
        get() = synthesisSpeed(ReadAloud.httpTTS) * globalPlaybackSpeed

    private val httpAudioSynthesizer = HttpTtsAudioSynthesizer(GlobalContext.get().get<HttpTtsRepository>())
    private val readAloudSettingsGateway = GlobalContext.get().get<ReadAloudSettingsGateway>()
    private var readAloudSettings: ReadAloudSettings = readAloudSettingsGateway.currentSettings

    private val speechRatePlay: Int
        get() = if (readAloudSettings.ttsFollowSys) 5 else readAloudSettings.ttsSpeechRate

    /**
     * 全局语速倍率, 由设置里的朗读语速换算而来, 在播放端 (ExoPlayer) 变速,
     * 对所有来源的音频 (http/系统/云端合成) 统一生效。
     */
    private val globalPlaybackSpeed: Float
        get() = ((speechRatePlay + 5) / 10f).coerceIn(0.5f, PlaybackSpeedLimits.EXOPLAYER_MAX)

    /**
     * 源级合成语速倍率, 仅当源接口支持语速参数 ({{speakSpeed}}) 时影响返回的音频。
     * 全局语速不参与合成, 避免与播放端变速叠加。
     */
    private fun synthesisSpeed(httpTts: HttpTTS?): Float =
        ((httpTts?.speed ?: DEFAULT_TTS_SPEED) + 5) / 10f

    /** 全局任务上限；实际源的配额在共用合成器中约束。 */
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
        val chapterTitle: String,
        val queue: ReadAloudPlaybackQueue,
        val contentList: List<String>,
    )

    private val exoPlayer: ExoPlayer by lazy {
        ExoPlayer.Builder(this).build()
    }

    /** 变声器的会话级效果（混响 / 带通）挂在朗读播放器上，随当前条切换。 */
    private val voiceEffectAudio by lazy { VoiceEffectAudio() }

    /** 只是用来把「读时长排音效位置」推到下一帧，不是计时器（计时交给媒体时钟）。 */
    private val soundHandler = Handler(Looper.getMainLooper())

    private fun cueEffect(index: Int): VoiceEffectPreset? =
        playbackQueue.cues.getOrNull(index)
            ?.let { VoiceEffectStore.ofSpeech(it.voiceEffect, it.characterId) }

    /**
     * 把这一单元身上的音效排到**媒体时钟**的命中位置上。
     *
     * 音效串来自 [takeCueSounds]（格式契约在 RegexCastSplitter 底部），落到
     * [io.legado.app.help.readaloud.playback.ReadAloudEffectPlayer] 的 prime + play。
     * 起播时刻用 `PlayerMessage.setPosition` 投递——它按真正播出的位置触发；换句回调比
     * 出声位置提前一整段管线缓冲，不能做基准。时长要等下一循环帧再读（见 [soundHandler]），
     * 文件则现在就 [io.legado.app.help.readaloud.playback.ReadAloudEffectPlayer.prime] 读完，
     * 到点只剩 `start()`。
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun scheduleCueSounds(index: Int) {
        val sounds = takeCueSounds(index)
        if (sounds.isEmpty()) return
        sounds.forEach { (path, permille) ->
            readAloudEffect.prime(path)
            if (permille <= 0) {
                readAloudEffect.play(path)
                return@forEach
            }
            // 转场那一刻 `duration` 可能还是上一条的，下一帧再读时长算位置
            soundHandler.post {
                val durationMs = exoPlayer.duration
                if (durationMs == C.TIME_UNSET || durationMs <= 0L) {
                    readAloudEffect.play(path)
                    return@post
                }
                val target = (exoPlayer.currentPosition + durationMs * permille / 1000L)
                    .coerceAtMost(durationMs)
                val sent = runCatching {
                    exoPlayer.createMessage { _, _ -> readAloudEffect.play(path) }
                        .setType(SOUND_MESSAGE_TYPE)
                        .setLooper(Looper.getMainLooper())
                        .setPosition(exoPlayer.currentMediaItemIndex, target)
                        .setDeleteAfterDelivery(true)
                        .send()
                    true
                }.getOrDefault(false)
                if (!sent) readAloudEffect.play(path)
            }
        }
    }

    /** 某一句应该有的播放参数：这一句的音高/语速 × 全局语速。 */
    private fun playbackParametersFor(index: Int) =
        VoiceEffectAudio.parameters(
            cueEffect(index),
            globalPlaybackSpeed,
            maxSpeed = PlaybackSpeedLimits.EXOPLAYER_MAX,
        )

    /**
     * 换句时把这一句的音高/语速设到播放器上。
     *
     * 句边界串音没有干净的解：`playbackParameters` 在解码链当前位置生效，与出声位置隔着
     * 管线缓冲；本仓库锁的 media3 1.11 没有「参数绑到单条 MediaItem」的 API，只能按
     * [EFFECT_PITCH_SWITCH_LEAD_MS] 打一点提前量逼近。要根除只能把音高烘进合成文件本身
     * （云端引擎请求里有 pitch 字段，本地 TTS Server 只收文本+语速，做不到）。
     */
    private fun applyCuePitch(index: Int) {
        exoPlayer.playbackParameters = playbackParametersFor(index)
    }

    /** 只切会话级效果（混响 / 带通）：这一层挂在音频会话上，播出那一刻才听得到。 */
    private fun applyCueSessionEffect(index: Int) {
        voiceEffectAudio.attach(exoPlayer.audioSessionId)
        voiceEffectAudio.apply(cueEffect(index))
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun applyCueVoiceEffect(index: Int) {
        val preset = cueEffect(index)
        applyCuePitch(index)
        // 混响/金属感挂在音频会话上，是播出那一刻生效的，切在句边界正好
        applyCueSessionEffect(index)
        // 只在预设真的换了时留一行，逐句都写会把日志刷满
        if (preset?.name != effectLogName) {
            effectLogName = preset?.name
            AppLog.putDebug(
                "变声器→句 $index 预设=${preset?.name ?: "无"} 会话=${exoPlayer.audioSessionId}"
            )
        }
        scheduleNextCueEffect(index)
    }

    /** 上一次记日志时生效的预设名。 */
    private var effectLogName: String? = null

    /**
     * 排期消息的载荷：句下标 + 队列代次 + 这一条只管哪一层。
     *
     * 两层各一条消息，因为它们生效的位置不同：音高/语速在解码链上生效，比出声位置早
     * 一整段管线缓冲，要提前 [EFFECT_PITCH_SWITCH_LEAD_MS] 才落在句边界；混响/带通挂在
     * 输出会话上，作用在正在出声的信号上，只提前 [EFFECT_SESSION_LEAD_MS]。
     */
    private class CuePitchTick(val index: Int, val generation: Int, val pitch: Boolean)

    /** 排下去还没投递的两条消息；换队列时要收回，不然旧句的参数会扣在新句上。 */
    private var pendingPitchMessage: PlayerMessage? = null
    private var pendingSessionMessage: PlayerMessage? = null

    /** 队列代次：播放器一重置就 +1，之前的排期全部作废。 */
    private var pitchGeneration = 0

    /** 播放器重置（重新开播、停止、销毁）：作废所有还没投递的排期。 */
    private fun resetPitchSchedule() {
        pitchGeneration++
        pendingPitchMessage?.cancel()
        pendingPitchMessage = null
        pendingSessionMessage?.cancel()
        pendingSessionMessage = null
    }

    /**
     * 把下一句的变声器（音高/语速 + 混响/带通）排在**本句结束前一点**投递。
     *
     * `PlayerMessage` 由媒体时钟（真正播出的位置）投递，但两层的生效点不一样：
     * `playbackParameters` 在解码链当前位置生效，比出声位置早一整段还没出声的管线缓冲，
     * 所以要提前那么多才落在句边界——等换句回调再设，这一句开头就还带着上一句的音色。
     * 音频会话上的效果作用在**正在出声**的信号上，只能贴边换。提前量落在合成音频自带的
     * 句尾静音里；句子很短时按 duration 的三分之一收窄，不啃真正的说话内容。
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun scheduleNextCueEffect(index: Int) {
        val next = index + 1
        if (next > playbackQueue.cues.lastIndex) return
        val durationMs = exoPlayer.duration
        if (durationMs == C.TIME_UNSET || durationMs <= 0) return
        val sessionLead = minOf(EFFECT_SESSION_LEAD_MS, durationMs / 3)
        val pitchLead = minOf(EFFECT_PITCH_SWITCH_LEAD_MS, durationMs / 3)
        pendingPitchMessage?.cancel()
        pendingSessionMessage?.cancel()
        runCatching {
            // 音高层提前得多（补解码链那段缓冲），会话层贴边换（它作用在正在出声的信号上）
            pendingSessionMessage = exoPlayer
                .createMessage { _, payload ->
                    val tick = payload as? CuePitchTick
                    if (tick != null && !tick.pitch && tick.generation == pitchGeneration) {
                        applyCueSessionEffect(tick.index)
                    }
                }
                .setType(PITCH_MESSAGE_TYPE)
                .setPayload(CuePitchTick(next, pitchGeneration, pitch = false))
                .setLooper(Looper.getMainLooper())
                .setPosition(exoPlayer.currentMediaItemIndex, durationMs - sessionLead)
                .setDeleteAfterDelivery(true)
                .send()
            pendingPitchMessage = exoPlayer
                .createMessage { _, payload ->
                    val tick = payload as? CuePitchTick
                    if (tick != null && tick.pitch && tick.generation == pitchGeneration) {
                        applyCuePitch(tick.index)
                    }
                }
                .setType(PITCH_MESSAGE_TYPE)
                .setPayload(CuePitchTick(next, pitchGeneration, pitch = true))
                .setLooper(Looper.getMainLooper())
                .setPosition(exoPlayer.currentMediaItemIndex, durationMs - pitchLead)
                .setDeleteAfterDelivery(true)
                .send()
        }.onFailure {
            AppLog.putDebug("变声器提前排期失败(句 $next): ${it.message}")
        }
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
    private var preCacheTask: Coroutine<*>? = null
    private lateinit var preCacheCoordinator: ChapterAudioPreCacheCoordinator
    private var preCacheNotificationShown = false
    private var lastPreCacheNotifyMs = 0L
    private var playIndexJob: Job? = null
    private var playbackGeneration = 0L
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
    private val systemTtsFileSynthesizer by lazy { SystemTtsFileSynthesizer(this) }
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
            applyCueVoiceEffect(nowSpeak)
        }
        // 上一次会话没走到 onDestroy 留下的缓存音频在这里清掉，理由见 [sweepBurnAfterReadLeftovers]。
        Coroutine.async { sweepBurnAfterReadLeftovers() }
        lifecycleScope.launch {
            readAloudSettingsGateway.settings.collectLatest {
                readAloudSettings = it
                applyTtsConcurrency(it.ttsConcurrency)
                // 全局语速为播放端变速, 设置变化即时生效, 无需重新合成
                if (!isPreCacheOnlyService) applyCueVoiceEffect(nowSpeak)
            }
        }
    }

    override fun onPlaybackModeActivated() {
        exoPlayer.addListener(this)
        applyCueVoiceEffect(nowSpeak)
    }

    override fun onPlaybackStateReplaced() {
        super.onPlaybackStateReplaced()
        reportedFallbackCueKeys.clear()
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
            resetPitchSchedule()
            // 会话效果挂在播放器持有的音频会话上，服务销毁前不放手就留在一条死会话里
            voiceEffectAudio.release()
            exoPlayer.release()
            cache.release()
        }
        Coroutine.async {
            systemTtsFileSynthesizer.close()
            removeCacheFile()
        }
        ReadAloud.consumePendingSystemPlayRequest(this)
    }

    override fun play() {
        playbackGeneration++
        liveSessionGeneration = bookSession.currentGeneration()
        pageChanged = false
        exoPlayer.stop()
        resetPitchSchedule()
        paragraphIntervalJob?.cancel()
        paragraphResumeJob?.cancel()
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            preparePlayback()
        } else {
            synthesisNeedsRestart = false
            super.play()
            if (useStreamPlayback()) {
                downloadAndPlayAudiosStream()
            } else {
                downloadAndPlayAudios()
            }
        }
    }

    /**
     * 直读（流式）还是文件合成由这一个判断决定；段落间隔续播 [playNextParagraph] 必须走同一支，
     * 否则两条路算出的缓存文件名不是同一个。
     */
    private fun useStreamPlayback(): Boolean =
        readAloudSettings.streamReadAloudAudio && !hasFileSynthesisCue()

    /**
     * 段落间隔到点后的续播：只把「现在该播的这一格」交给播放器，不重建本章的合成任务。
     *
     * 约束：不能改用 [play]。它会 cancel 本章的合成循环，而 [createSpeakFile] 每读一块就 ensureActive，
     * 于是正在途的那一句连同服务端已回全的响应一起被丢掉，下一轮再向 TTS 请求同一句，
     * 段间静音就成了「一次完整重合成的耗时」，与 [ReadAloudSettings.ttsParagraphInterval] 无关。
     * 这一格的音频正由 [downloadAndPlayAudios] 那条还在跑的循环写进缓存，这里等它出现即可。
     */
    private fun playNextParagraph() {
        pageChanged = false
        resetPitchSchedule()
        if (!requestFocus()) return
        if (contentList.isEmpty()) return
        super.play()
        liveSessionGeneration = bookSession.currentGeneration()
        val httpTts = ReadAloud.httpTTS ?: return
        val index = nowSpeak
        val stream = useStreamPlayback()
        paragraphResumeJob?.cancel()
        // 在本线程（这里是主线程）捕获这一格的不可变输入：contentList / nowSpeak / playbackQueue 都归主线程。
        // 云端引擎配置快照在下面的 IO 协程里 suspend 读取一次，再统一用于缓存键/续播判定。
        val captured = captureCueSynthesis(index) ?: return
        val bookUrl = bookSession.book?.bookUrl
        val generation = playbackGeneration
        val enqueueTicket = captured.ticket
        paragraphResumeJob = execute(executeContext = IO) {
            val cueInput = cueSynthesisInputFor(captured, httpTts, stream)
            val cloudSnapshot = resolveCloudCueSnapshot(cueInput.downloadVoice, cueInput.voice)
            val synthesis = buildCueSynthesis(cueInput, cloudSnapshot)
            val downloaded = downloadedSpeechItem(bookUrl, synthesis)
            val cached = if (downloaded == null) cachedSpeechItem(bookUrl, synthesis) else null
            val local = downloaded ?: cached
            if (local == null && !stream && !awaitSpeakFile(synthesis.fileName)) {
                // 合成任务已经不在这句话上了（本章循环跑完或出错）：退回完整重播，不能让朗读停死
                launch(Main) { if (index == nowSpeak && !pause) play() }
                return@execute
            }
            launch(Main) {
                if (generation != playbackGeneration || index != nowSpeak || pause ||
                    exoPlayer.mediaItemCount != 0
                ) return@launch
                if (local != null) {
                    exoPlayer.setMediaItem(local)
                } else if (stream) {
                    val factory = createDataSourceFactory(
                        synthesis.httpTts, synthesis.speakText, synthesis.voice, synthesis.emotion,
                    )
                    exoPlayer.setMediaSource(createMediaSource(factory, synthesis.fileName, synthesis.position))
                } else {
                    exoPlayer.setMediaItem(
                        MediaItem.Builder().setUri(Uri.fromFile(speakFileForPlay(synthesis.fileName)))
                            .setTag(synthesis.position).build()
                    )
                }
                exoPlayer.prepare()
                recordEnqueuedCue(enqueueTicket)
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
        resetPitchSchedule()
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
            // 合成源不能用 ReadAloud.httpTTS 直读：进程刚起、还没进过朗读时它是 null，
            // 那样第一次点下载就会被判成「没有引擎」，既不开始也不收尾
            val httpTts = ReadAloud.resolveHttpTts() ?: run {
                toastOnUi("听书下载要用文件合成引擎：请选 HTTP/云端引擎，或打开多角色朗读")
                return@execute
            }
            var chapterDone = 0
            var consecutiveFailures = 0
            for (index in start..last) {
                ensureActive()
                val chapter = appDb.bookChapterDao.getChapter(bookUrl, index) ?: break
                val prepared = getPreDownloadChapter(book, chapter)
                chapterDone++
                if (prepared == null) {
                    consecutiveFailures++
                    if (consecutiveFailures >= 5) break
                    continue
                }
                consecutiveFailures = 0
                downloadChapterAudio(book, chapter.index, prepared, httpTts, chapterDone)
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
        httpTts: HttpTTS,
        chapterDone: Int,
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
                        fileName = downloadAudioSentence(bookUrl, prepared, index, raw, httpTts)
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
        httpTts: HttpTTS,
    ): String? {
        val content = speechText(raw)
        val routedVoice = voiceForCue(prepared.queue, index, httpTts)
        val cue = prepared.queue.cues.getOrNull(index)
        val cloudSnapshot = resolveCloudCueSnapshot(routedVoice, routedVoice)
        val fileName = md5SpeakFileName(
            content, prepared.chapterTitle,
            sourceKey = sourceKeyForCue(routedVoice, cue, httpTts, cloudSnapshot),
        )
        if (ReadAloudAudioStore.downloadedFile(bookUrl, fileName) != null) {
            return finishAudioDownloadSentence(bookUrl, fileName)
        }
        if (synthesizeCueWithSystemFile(
                routedVoice, cue, content, prepared.chapterTitle, httpTts, fileName, cloudSnapshot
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
        }
        val done = audioDownloadSentences.incrementAndGet()
        ReadAloudAudioStore.updateProgress {
            it.copy(sentenceDone = maxOf(it.sentenceDone, done))
        }
        if (done % 8 == 0) upAudioDownloadNotification()
        return fileName
    }

    /**
     * 预合成那份分派不认系统引擎（系统音色是直读的），下载必须认，否则用系统音色的书一句都下不来。
     */
    private suspend fun synthesizeCueWithSystemFile(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        chapterTitle: String,
        httpTts: HttpTTS,
        fileName: String,
        cloudSnapshot: CloudCueSnapshot,
    ): Boolean {
        if (routedVoice.engineType != ReadAloudVoice.ENGINE_SYSTEM) {
            return try {
                synthesizeSingleCue(routedVoice, cue, content, chapterTitle, httpTts, cloudSnapshot)
            } catch (e: FishAudioException) {
                AppLog.put("TTS预合成cue失败: ${e.localizedMessage}")
                false
            }
        }
        val speakText = content.readAloudSpeechText()
        if (speakText.isEmpty()) {
            createSilentSound(fileName)
            return true
        }
        val config = runCatching {
            GSON.fromJson(routedVoice.traitsJson, SystemTtsVoiceConfig::class.java)
        }.getOrNull() ?: SystemTtsVoiceConfig()
        val synthesized = synthesizeSpeakFile(fileName) { output ->
            systemTtsFileSynthesizer.synthesize(
                routedVoice.engineId,
                routedVoice.speakerId,
                speakText,
                output,
                config.speechRate ?: 1f,
                config.pitch ?: 1f,
            )
        }
        if (synthesized) writeTextIndexEntry(fileName, speakText)
        return synthesized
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
                intent.getBooleanExtra("includeNextChapter", false),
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
            onItemCached = { item -> rememberPreCachedFileName("${item.fileName}.mp3") },
            onStateChanged = { state ->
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
        val httpTts = item.httpTts ?: ReadAloud.resolveHttpTts()
            ?: return Result.failure(NoStackTraceException("TTS 引擎不存在"))
        if (hasSpeakFileForBook(item.bookUrl, item.fileName)) return Result.success(Unit)
        return withSpeakFileLock(item.fileName) {
            if (hasSpeakFileForBook(item.bookUrl, item.fileName)) {
                return@withSpeakFileLock Result.success(Unit)
            }
            try {
                when (routedVoice.engineType) {
                    ReadAloudVoice.ENGINE_SYSTEM -> {
                        val config = runCatching {
                            GSON.fromJson(routedVoice.traitsJson, SystemTtsVoiceConfig::class.java)
                        }.getOrNull() ?: SystemTtsVoiceConfig()
                        val synthesized = synthesizeSpeakFile(item.fileName) { output ->
                            systemTtsFileSynthesizer.synthesize(
                                routedVoice.engineId,
                                routedVoice.speakerId,
                                item.speakText,
                                output,
                                config.speechRate ?: 1f,
                                config.pitch ?: 1f,
                            )
                        }
                        if (synthesized) {
                            if (item.speakText.isNotEmpty()) {
                                writeTextIndexEntry(item.fileName, item.speakText)
                            }
                            Result.success(Unit)
                        } else {
                            Result.failure(NoStackTraceException("系统引擎未返回当前句的音频"))
                        }
                    }

                    ReadAloudVoice.ENGINE_CLOUD -> {
                        val cloudEngine = item.cloudEngine
                            ?: return@withSpeakFileLock Result.failure(
                                NoStackTraceException("云端 TTS 引擎配置快照缺失")
                            )
                        val synthesized = synthesizeSpeakFile(item.fileName) { output ->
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
                    }

                    else -> {
                        val itemHttpTts = httpSourceForVoice(routedVoice, httpTts)
                        val inputStream = getSpeakStream(
                            itemHttpTts,
                            item.speakText,
                            routedVoice,
                            item.cue?.emotion.orEmpty(),
                            reportErrors = false,
                        ) ?: return@withSpeakFileLock Result.failure(
                            NoStackTraceException("HTTP 引擎未返回当前句的音频")
                        )
                        createSpeakFile(item.fileName, inputStream)
                        if (hasSpeakFileForBook(item.bookUrl, item.fileName)) {
                            writeTextIndexEntry(item.fileName, item.speakText)
                            Result.success(Unit)
                        } else {
                            Result.failure(NoStackTraceException("HTTP 引擎返回空音频"))
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    private fun startPreCacheChapter(
        bookUrl: String,
        chapterIndex: Int,
        includeNextChapter: Boolean,
    ) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        val previous = preCacheTask
        preCacheTask = null
        previous?.cancel()
        val generation = preCacheCoordinator.prepareStart(
            bookUrl, chapterIndex, includeNextChapter,
        )
        upPreCacheNotification(preCacheCoordinator.state.value, force = true)
        val task = execute(executeContext = IO) {
            preCacheCoordinator.run(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                includeNextChapter = includeNextChapter,
                preparedGeneration = generation,
            )
        }
        preCacheTask = task
        task.invokeOnCompletion {
            if (preCacheTask !== task) return@invokeOnCompletion
            preCacheTask = null
            preCacheNotificationShown = false
            notificationManager.cancel(PRE_CACHE_NOTIFICATION_ID)
            stopSelfIfIdle()
        }
    }

    private fun cancelPreCacheChapter() {
        preCacheCoordinator.cancel()
        val task = preCacheTask
        preCacheTask = null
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
    }

    /**
     * 同一句的合成互斥：按目标文件名上锁。
     *
     * 实时播放、后续章节预合成、听书下载三条路径都是「先查缓存，没有就向 TTS 发请求」，
     * 而一次合成要几秒、期间 `.part` 和正式文件都还没落盘，另一条路径查缓存必然查不到、
     * 跟着重复请求。上锁排队 + 拿到锁后再查一次缓存，把重复请求压成一次。
     */
    private val speakFileLocks = KeyedMutexRegistry()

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
        val bookUrl = bookSession.book?.bookUrl
        val generation = playbackGeneration
        downloadTask = execute {
            downloadTaskActiveLock.withLock {
                ensureActive()
                val httpTts = ReadAloud.httpTTS ?: throw NoStackTraceException("tts is null")

                contentList.forEachIndexed { index, _ ->
                    ensureActive()
                    if (index < nowSpeak) return@forEachIndexed
                    val captured = withContext(Main) {
                        captureCueSynthesis(index)
                    } ?: return@forEachIndexed
                    val synthesis = cueSynthesisForSuspend(captured, httpTts, stream = false)
                    val downloaded = downloadedSpeechItem(bookUrl, synthesis)
                    val cached = if (downloaded == null) cachedSpeechItem(bookUrl, synthesis) else null
                    val local = downloaded ?: cached
                    val routedVoice = synthesis.voice
                    val cue = synthesis.cue
                    val cueEmotion = synthesis.emotion
                    val characterPerformance = cue?.characterPerformance
                    val cueRoleType = cue?.roleType ?: SpeechRoleType.Unknown
                    val itemHttpTts = synthesis.httpTts
                    val fileName = synthesis.fileName
                    val speakText = synthesis.speakText
                    val cloudSnapshot = synthesis.cloudSnapshot
                    if (local == null &&
                        (speakText.isEmpty() || shouldSkipCloudSpeech(cloudSnapshot.engine?.provider, speakText))
                    ) {
                        AppLog.put("阅读段落内容为空，使用无声音频代替。")
                        createSilentSound(fileName)
                    } else if (local == null && !hasSpeakFile(fileName)) {
                        withSpeakFileLock(fileName) {
                        // 等锁期间另一条路径可能已经把这句合成好了
                        if (!hasSpeakFile(fileName)) {
                        runCatching {
                            when (routedVoice.engineType) {
                                ReadAloudVoice.ENGINE_SYSTEM -> {
                                    val config = runCatching {
                                        GSON.fromJson(
                                            routedVoice.traitsJson,
                                            SystemTtsVoiceConfig::class.java,
                                        )
                                    }.getOrNull() ?: SystemTtsVoiceConfig()
                                    // 全局语速走播放端变速, 系统合成只用音色自带语速, 避免叠加
                                    val synthesized = synthesizeSpeakFile(fileName) { output ->
                                        systemTtsFileSynthesizer.synthesize(
                                            routedVoice.engineId,
                                            routedVoice.speakerId,
                                            speakText,
                                            output,
                                            config.speechRate ?: 1f,
                                            config.pitch ?: 1f,
                                        )
                                    }
                                    if (!synthesized) {
                                        throw NoStackTraceException("系统引擎未返回当前句的音频")
                                    }
                                }

                                ReadAloudVoice.ENGINE_CLOUD -> {
                                    val cloudEngine = requireNotNull(cloudSnapshot.engine) {
                                        "云端 TTS 引擎配置快照缺失"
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
                                }

                                else -> {
                                    val inputStream = getSpeakStream(
                                        itemHttpTts, speakText, routedVoice, cueEmotion
                                    )
                                    createSpeakFile(
                                        fileName, inputStream ?: throw NoStackTraceException("HTTP 引擎未返回当前句的音频")
                                    )
                                }
                            }
                        }.onFailure {
                            if (it is CancellationException) throw it
                            withContext(Main) { failSynthesis(generation, it) }
                            return@execute
                        }
                        }
                        }
                    }
                    if (local == null && speakText.isNotEmpty() && hasSpeakFile(fileName)) {
                        writeTextIndexEntry(fileName, speakText)
                    }
                    val mediaItem = local ?: MediaItem.Builder()
                        .setUri(Uri.fromFile(speakFileForPlay(fileName))).setTag(synthesis.position).build()
                    launch(Main) {
                        if (generation != playbackGeneration) return@launch
                        if (readAloudSettings.ttsParagraphInterval > 0) {
                            if (index == nowSpeak && exoPlayer.mediaItemCount == 0 && !paragraphGapPending) {
                                exoPlayer.setMediaItem(mediaItem)
                                if (!pause) {
                                    exoPlayer.prepare()
                                }
                                recordEnqueuedCue(captured.ticket)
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
                        }
                    }
                }
                // 当前章所有段落均已合成完成（间隔模式仅当前段入队），才启动后续章节的预合成，避免抢占当前章的 TTS 配额与带宽
                ensureActive()
                launch(Main) {
                    launchPreDownload(httpTts)
                }
            }
        }.onError {
            if (it !is CancellationException) failSynthesis(generation, it)
        }
    }

    /**
     * 异步启动后续章节的预合成，与当前章节播放并行。
     * 不持有 downloadTaskActiveLock，不阻塞当前章节的合成和播放。
     */
    private fun launchPreDownload(httpTts: HttpTTS) {
        preDownloadJob?.cancel()
        preDownloadJob = lifecycleScope.launch {
            preDownloadAudios(httpTts)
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
        val splitByPage = contentSplitMode == ReadAloudContentSplitMode.Page
        val request = withContext(Main) {
            val playback = bookSession.state.value.takeIf { it.book?.bookUrl == book.bookUrl }
            val captured = playback?.takeIf {
                it.environment != null || (it.input != null && it.pagination != null)
            } ?: ReadAloudBookSession.captureReader()?.takeIf { it.book?.bookUrl == book.bookUrl }
                ?: playback
            // 下载专用服务仍支持普通段落模式，按页模式必须拿到这本书真实的分页环境。
            val base = captured ?: ReadAloudBookSession.Snapshot(
                book = book.copy(),
                titleMode = ReadBookConfig.titleMode,
                paragraphIndent = ReadBookConfig.paragraphIndent,
                textFullJustify = ReadBookConfig.textFullJustify,
                styleName = ReadBookConfig.durConfig.name,
            )
            base.copy(
                chapterIndex = chapter.index,
                chapterPosition = 0,
                input = base.input?.takeIf { it.chapter.index == chapter.index },
                pagination = base.pagination?.takeIf { it.chapterIndex == chapter.index },
                environment = base.environment.takeIf { splitByPage },
            )
        }
        if (splitByPage && request.pagination == null && request.environment == null) {
            throw NoStackTraceException("按页下载需要这本书的分页信息，请先打开这本书再下载听书音频")
        }
        val content = if (request.input == null) BookHelp.getContent(requireNotNull(request.book), chapter) ?: return null else null
        val prepared = bookSession.prepareChapter(request, content)
        val input = requireNotNull(prepared.input)
        val displayTitle = input.displayTitle
        val readAloudChapter = ReaderReadAloudChapter.create(
            chapterIndex = chapter.index,
            title = displayTitle,
            semanticContent = input.source.semanticContent,
            pageStarts = prepared.pagination?.pageStarts.orEmpty(),
            contentSplitMode = contentSplitMode,
        )
        val splitPolicy = contentSplitPolicy(contentSplitMode)
        val plan = buildSpeechPlan(
            bookUrl = book.bookUrl,
            chapterIndex = chapter.index,
            paragraphs = readAloudChapter.canonicalSpeechParagraphs(splitByPage, splitPolicy),
            splitPolicy = splitPolicy,
        )
        // 与实时朗读共用同一条标题判定：预合成文件名与播放队列必须逐句对齐，
        // 否则开关关掉后播放端少一条 cue，整章文件下标会错位
        val paragraphs = readAloudChapter.readAloudParagraphs(splitByPage, splitPolicy)
        val speakTitle = shouldSpeakChapterTitle(
            readTitleEnabled = readAloudSettings.readChapterTitle,
            title = displayTitle,
            hasReadableParagraphs = paragraphs.isNotEmpty(),
            startsAtChapterBeginning = true,
        )
        val queue = runCatching {
            buildPlaybackQueue(book.bookUrl, plan)
                .let { if (speakTitle) it.withChapterTitle(displayTitle) else it }
        }.getOrDefault(ReadAloudPlaybackQueue.Empty)
        val contentList = if (!queue.isEmpty) {
            queue.cues.map { it.text }
        } else {
            // 与实时朗读同一份单元集合：不发声段不进列表，预合成文件名才会与播放时对上
            val titleUnits = if (speakTitle) listOf(displayTitle.trim()).filter { it.isNotEmpty() } else emptyList()
            titleUnits + paragraphs.map { it.text }
        }
        return PreDownloadChapter(displayTitle, queue, contentList)
    }

    private suspend fun preDownloadAudios(httpTts: HttpTTS) {
        val book = bookSession.book ?: return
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
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, targetIndex) ?: break
                val prepared = getPreDownloadChapter(book, chapter) ?: continue
                val chapterFailed = synthesizeChapterCues(prepared, httpTts)
                consecutiveFailures = if (chapterFailed) consecutiveFailures + 1 else 0
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("听书预下载异常: ${e.localizedMessage}", e)
        }
    }

    /**
     * 并行合成一个章节的所有 cue，通过动态限流器控制并发。
     * 返回 true 表示该章节合成失败（超过半数 cue 失败）。
     */
    private suspend fun synthesizeChapterCues(
        prepared: PreDownloadChapter,
        httpTts: HttpTTS,
    ): Boolean = coroutineScope {
        var failedCount = 0
        val totalCues = prepared.contentList.size

        // 预合成的文本与实时那条一致：标记不进合成，也不进文件名
        prepared.contentList.map(::speechText).mapIndexed { index, content ->
            async {
                synthesisLimiter.withPermit {
                    val routedVoice = voiceForCue(prepared.queue, index, httpTts)
                    if (routedVoice.engineType != ReadAloudVoice.ENGINE_SYSTEM) {
                        val cue = prepared.queue.cues.getOrNull(index)
                        val cloudSnapshot = resolveCloudCueSnapshot(routedVoice, routedVoice)
                        val sourceKey = sourceKeyForCue(routedVoice, cue, httpTts, cloudSnapshot)
                        val fileName = md5SpeakFileName(
                            content, prepared.chapterTitle, sourceKey = sourceKey,
                        )
                        if (!hasSpeakFile(fileName)) {
                            val success = synthesizeSingleCueWithRetry(
                                routedVoice, cue, content, prepared.chapterTitle, httpTts, cloudSnapshot,
                            )
                            if (!success) {
                                createSilentSound(fileName)
                                failedCount++
                            }
                        }
                    }
                }
            }
        }.awaitAll()

        failedCount > totalCues / 2
    }

    /**
     * 单个 cue 合成 + 重试 1 次（500ms 延迟）
     */
    private suspend fun synthesizeSingleCueWithRetry(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        chapterTitle: String,
        httpTts: HttpTTS,
        cloudSnapshot: CloudCueSnapshot,
    ): Boolean {
        return try {
            when {
                synthesizeSingleCue(routedVoice, cue, content, chapterTitle, httpTts, cloudSnapshot) -> true
                else -> {
                    delay(500)
                    synthesizeSingleCue(routedVoice, cue, content, chapterTitle, httpTts, cloudSnapshot)
                }
            }
        } catch (e: FishAudioException) {
            // Fish provider 内部已按错误类型自行重试，这里禁止任何二次重试。
            AppLog.put("TTS预合成cue失败: ${e.localizedMessage}")
            false
        }
    }

    /**
     * 单个 cue 合成核心方法
     */
    private suspend fun synthesizeSingleCue(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        chapterTitle: String,
        httpTts: HttpTTS,
        cloudSnapshot: CloudCueSnapshot,
    ): Boolean {
        val sourceKey = sourceKeyForCue(routedVoice, cue, httpTts, cloudSnapshot)
        val fileName = md5SpeakFileName(content, chapterTitle, sourceKey = sourceKey)
        val speakText = content.readAloudSpeechText()
        if (speakText.isEmpty() ||
            shouldSkipCloudSpeech(cloudSnapshot.engine?.provider, speakText)
        ) {
            createSilentSound(fileName)
            return true
        }
        val success = withSpeakFileLock(fileName) {
            if (hasSpeakFile(fileName)) {
                // 实时播放那条路径正在合成这一句：等它，别再向 TTS 发第二次请求
                true
            } else runCatching {
            when (routedVoice.engineType) {
                ReadAloudVoice.ENGINE_CLOUD -> {
                    val cloudEngine = requireNotNull(cloudSnapshot.engine) {
                        "云端 TTS 引擎配置快照缺失"
                    }
                    synthesizeSpeakFile(fileName) { output ->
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
                }

                ReadAloudVoice.ENGINE_HTTP -> {
                    val itemHttpTts = httpSourceForVoice(routedVoice, httpTts)
                    val inputStream = getSpeakStream(
                        itemHttpTts, speakText, routedVoice, cue?.emotion.orEmpty()
                    )
                    if (inputStream != null) {
                        createSpeakFile(fileName, inputStream)
                        true
                    } else {
                        false
                    }
                }

                else -> false
            }
        }.getOrElse {
            when (it) {
                is CancellationException -> throw it
                // Fish Audio 强类型错误必须原样上抛，禁止转成 false 后被外层再重试。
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
     */
    private fun writeTextIndexEntry(fileName: String, text: String) {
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
            if (index.size > 2000) {
                val keys = index.keys.toList().takeLast(2000)
                val trimmed = linkedMapOf<String, String>()
                keys.forEach { trimmed[it] = index[it]!! }
                indexFile.writeText(buildIndexJson(trimmed))
            } else {
                indexFile.writeText(buildIndexJson(index))
            }
        } catch (_: Exception) {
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

    private fun downloadAndPlayAudiosStream() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        val bookUrl = bookSession.book?.bookUrl
        val generation = playbackGeneration
        downloadTask = execute {
            downloadTaskActiveLock.withLock {
                ensureActive()
                val httpTts = ReadAloud.httpTTS ?: throw NoStackTraceException("tts is null")
                val downloaderChannel = Channel<Downloader>()
                launch {
                    for (downloader in downloaderChannel) {
                        try {
                            downloader.download(null)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            AppLog.put("流式朗读音频下载失败", error)
                        }
                    }
                }
                contentList.forEachIndexed { index, _ ->
                    ensureActive()
                    if (index < nowSpeak) return@forEachIndexed
                    val captured = withContext(Main) {
                        captureCueSynthesis(index)
                    } ?: return@forEachIndexed
                    val synthesis = cueSynthesisForSuspend(captured, httpTts, stream = true)
                    val downloaded = downloadedSpeechItem(bookUrl, synthesis)
                    val cached = if (downloaded == null) cachedSpeechItem(bookUrl, synthesis) else null
                    val local = downloaded ?: cached
                    val mediaSource = if (local != null) {
                        DefaultMediaSourceFactory(this@HttpReadAloudService).createMediaSource(local)
                    } else {
                        val speakText = synthesis.speakText
                        if (speakText.isEmpty()) {
                            AppLog.put("阅读段落内容为空，使用无声音频代替。")
                        }
                        val fileName = synthesis.fileName
                        val dataSourceFactory = createDataSourceFactory(
                            synthesis.httpTts, speakText, synthesis.voice, synthesis.emotion,
                        )
                        downloaderChannel.send(createDownloader(dataSourceFactory, fileName))
                        createMediaSource(dataSourceFactory, fileName, synthesis.position)
                    }
                    launch(Main) {
                        if (generation != playbackGeneration) return@launch
                        if (readAloudSettings.ttsParagraphInterval > 0) {
                            if (index == nowSpeak && exoPlayer.mediaItemCount == 0 && !paragraphGapPending) {
                                exoPlayer.setMediaSource(mediaSource)
                                if (!pause) {
                                    exoPlayer.prepare()
                                }
                                recordEnqueuedCue(captured.ticket)
                            }
                        } else {
                            if (exoPlayer.mediaItemCount == 0) {
                                exoPlayer.setMediaSource(mediaSource)
                                if (!pause) {
                                    exoPlayer.prepare()
                                }
                            } else {
                                exoPlayer.addMediaSource(mediaSource)
                            }
                            recordEnqueuedCue(captured.ticket)
                        }
                    }
                }
                // 当前章所有段落均已送入下载/媒体通道后，才启动后续章节的流式预合成
                ensureActive()
                launch(Main) {
                    launchPreDownloadStream(httpTts, downloaderChannel)
                }
            }
        }.onError {
            if (it !is CancellationException) failSynthesis(generation, it)
        }
    }

    private fun launchPreDownloadStream(httpTts: HttpTTS, downloaderChannel: Channel<Downloader>) {
        preDownloadJob?.cancel()
        preDownloadJob = lifecycleScope.launch {
            preDownloadAudiosStream(httpTts, downloaderChannel)
        }
    }

    private suspend fun preDownloadAudiosStream(
        httpTts: HttpTTS,
        downloaderChannel: Channel<Downloader>
    ) {
        val book = bookSession.book ?: return
        val currentIdx = bookSession.chapterIndex
        val limit = readAloudSettings.audioPreDownloadNum
        var consecutiveFailures = 0

        try {
            for (i in 1..limit) {
                currentCoroutineContext().ensureActive()
                if (consecutiveFailures >= 3) {
                    AppLog.put("TTS流式预合成连续失败${consecutiveFailures}章，已停止")
                    break
                }
                val targetIndex = currentIdx + i
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, targetIndex) ?: break
                val prepared = getPreDownloadChapter(book, chapter) ?: continue
                val chapterFailed = synthesizeChapterCuesStream(
                    prepared, httpTts, downloaderChannel,
                )
                consecutiveFailures = if (chapterFailed) consecutiveFailures + 1 else 0
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("听书流式预下载异常: ${e.localizedMessage}", e)
        }
    }

    /**
     * 流式模式下并行预合成一个章节的 cue
     */
    private suspend fun synthesizeChapterCuesStream(
        prepared: PreDownloadChapter,
        httpTts: HttpTTS,
        downloaderChannel: Channel<Downloader>,
    ): Boolean = coroutineScope {
        var failedCount = 0
        val totalCues = prepared.contentList.size

        // 预合成的文本与实时那条一致：标记不进合成，也不进文件名
        prepared.contentList.map(::speechText).mapIndexed { index, content ->
            async {
                synthesisLimiter.withPermit {
                    val routedVoice = voiceForCue(prepared.queue, index, httpTts)
                    if (routedVoice.engineType != ReadAloudVoice.ENGINE_SYSTEM) {
                        val cue = prepared.queue.cues.getOrNull(index)
                        val cloudSnapshot = resolveCloudCueSnapshot(routedVoice, routedVoice)
                        if (routedVoice.engineType == ReadAloudVoice.ENGINE_CLOUD) {
                            val sourceKey = sourceKeyForCue(routedVoice, cue, httpTts, cloudSnapshot)
                            val fileName = md5SpeakFileName(
                                content, prepared.chapterTitle, sourceKey = sourceKey,
                            )
                            if (!hasSpeakFile(fileName)) {
                                val success = synthesizeSingleCueWithRetry(
                                    routedVoice, cue, content, prepared.chapterTitle, httpTts, cloudSnapshot,
                                )
                                if (!success) {
                                    createSilentSound(fileName)
                                    failedCount++
                                }
                            }
                        } else {
                            val speakText = content.readAloudSpeechText()
                            val sourceKey = sourceKeyForCue(routedVoice, cue, httpTts, cloudSnapshot)
                            val fileName = md5SpeakFileName(
                                content, prepared.chapterTitle, sourceKey = sourceKey,
                            )
                            // 路由出来的引擎才是这句该用的源，直接用 httpTts 会拿默认源
                            // 去配这条路由的音色 id
                            val itemHttpTts = httpSourceForVoice(routedVoice, httpTts)
                            val dataSourceFactory = createDataSourceFactory(
                                itemHttpTts, speakText, routedVoice, cue?.emotion.orEmpty()
                            )
                            val downloader = createDownloader(dataSourceFactory, fileName)
                            downloaderChannel.send(downloader)
                        }
                    }
                }
            }
        }.awaitAll()

        failedCount > totalCues / 2
    }

    private fun createDataSourceFactory(
        httpTts: HttpTTS,
        speakText: String,
        voice: ReadAloudVoice? = null,
        emotionTag: String = "",
    ): CacheDataSource.Factory {
        val upstreamFactory = DataSource.Factory {
            InputStreamDataSource {
                if (speakText.isEmpty()) {
                    resources.openRawResource(R.raw.silent_sound)
                } else {
                    val streamOwner = lifecycleScope.coroutineContext[Job]!!
                    runBlocking(streamOwner) {
                        // 预取和播放器共用缓存。只有播放器推进到失败的媒体时才处理停播。
                        getSpeakStream(httpTts, speakText, voice, emotionTag, streamOwner, reportErrors = false)
                            ?: throw IOException("HTTP 引擎未返回当前句的音频")
                    }
                }
            }
        }
        val factory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(cacheDataSinkFactory)
        return factory
    }

    private fun failSynthesis(generation: Long, error: Throwable, retryOffset: Int? = null) {
        if (generation != playbackGeneration || !isRun) return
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

    private suspend fun getSpeakStream(
        httpTts: HttpTTS,
        speakText: String,
        voice: ReadAloudVoice? = null,
        emotionTag: String = "",
        streamOwner: Job? = null,
        reportErrors: Boolean = true,
    ): InputStream? {
        var streamRetries = 0
        while (true) {
            try {
                return httpAudioSynthesizer.openStream(
                    httpTts, speakText, voice, emotionTag, streamOwner ?: currentCoroutineContext()[Job]
                ).also {
                    if (reportErrors) downloadErrorNo = 0
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is CancellationException) throw e
                if (!reportErrors) {
                    val retryable = e is SocketTimeoutException || e is ConnectException
                    if (retryable && streamRetries < 5) {
                        streamRetries++
                        continue
                    }
                    throw if (e is IOException) e else IOException(e.localizedMessage, e)
                }
                when (e) {
                    is ScriptException, is WrappedException -> {
                        AppLog.put("js错误\n${e.localizedMessage}", e, true)
                        e.printOnDebug()
                        throw e
                    }

                    is SocketTimeoutException, is ConnectException -> {
                        downloadErrorNo++
                        if (downloadErrorNo > 5) {
                            val msg = "tts超时或连接错误超过5次\n${e.localizedMessage}"
                            AppLog.put(msg, e, true)
                            throw e
                        }
                    }

                    else -> {
                        downloadErrorNo++
                        val msg = "tts下载错误\n${e.localizedMessage}"
                        AppLog.put(msg, e)
                        e.printOnDebug()
                        if (downloadErrorNo > 5) {
                            val msg1 = "TTS服务器连续5次错误，已暂停阅读。"
                            AppLog.put(msg1, e, true)
                            throw e
                        } else {
                            AppLog.put("TTS下载音频出错，本次合成失败。")
                            break
                        }
                    }
                }
            }
        }
        return null
    }

    /**
     * 生成音频文件名
     */
    private fun md5SpeakFileName(
        content: String,
        chapterTitle: String = readerReadAloudChapter?.title.orEmpty(),
        httpTts: HttpTTS? = ReadAloud.httpTTS,
        sourceKey: String = httpTts?.url.orEmpty(),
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

    private fun hasFileSynthesisCue(): Boolean {
        val default = ReadAloud.httpTTS ?: return false
        // play() 在主线程决定播放模式，只读取一次引擎 ID，避免每个 cue 都查整行源。
        val engineIds = appDb.httpTTSDao.getIds().mapTo(mutableSetOf()) { it.toString() }
        val fileEngines = setOf(ReadAloudVoice.ENGINE_SYSTEM, ReadAloudVoice.ENGINE_CLOUD)
        if (playbackQueue.cues.isEmpty()) {
            return voiceForCue(cue = null, default = default, engineIds = engineIds).engineType in fileEngines
        }
        return playbackQueue.cues.indices.any { index ->
            voiceForCue(playbackQueue, index, default, engineIds).engineType in fileEngines
        }
    }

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
        val defaultHttpTts: HttpTTS,
        val downloadVoice: ReadAloudVoice,
        val voice: ReadAloudVoice,
        val itemHttpTts: HttpTTS,
        val emotion: String,
        val cue: ReadAloudPlaybackCue?,
    )

    /** 主线程一次捕获的内存快照与水位票，挂起后不再按旧下标回读可变队列/计划。 */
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
        val httpTts: HttpTTS,
        val voice: ReadAloudVoice,
        val emotion: String,
        val cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        val cloudSnapshot: CloudCueSnapshot,
    )

    /**
     * 每条 cue 的权威云端配置快照读取点：只读一次网关与情绪开关；
     * 读取失败/引擎缺失显式抛出，不做静默 null 降级。
     */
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

    /**
     * 在非主线程路径用已捕获的内存快照补全音色路由与 HTTP 源查询，
     * 避免把同步 DAO 查询带回主线程阻塞 UI。
     */
    private fun cueSynthesisInputFor(
        captured: CapturedCueSynthesis,
        default: HttpTTS,
        stream: Boolean,
    ): CueSynthesisInput {
        val snapshot = captured.snapshot
        val content = snapshot.text
        val position = HttpReadAloudSpeechPosition(spokenFor(content), captured.startOffset)
        val cue = snapshot.cue
        val downloadVoice = voiceForCue(cue, default, isLivePlayback = true)
        // 流式通常已经是 HTTP 路由，复用本次结果，避免在主线程重复查询音色和源表。
        val voice = if (stream && downloadVoice.engineType != ReadAloudVoice.ENGINE_HTTP) {
            httpVoiceForCue(cue, default, isLivePlayback = true)
        } else downloadVoice
        val itemHttpTts = httpSourceForVoice(voice, default)
        return CueSynthesisInput(
            text = position.remainingText,
            fullText = position.spoken.text,
            position = position,
            defaultHttpTts = default,
            downloadVoice = downloadVoice,
            voice = voice,
            itemHttpTts = itemHttpTts,
            emotion = cue?.emotion.orEmpty(),
            cue = cue,
        )
    }

    /**
     * 主线程原子捕获：同一份队列/计划的 cue、合成文本、会话代际与 segmentId 水位一次性定型，
     * 并在同一个 Main 步骤内立即预留该 segmentId 水位后再返回快照，避免挂起读取云配置期间
     * 同代际尾部替换造成错位；后续跨挂起只消费这份不可变快照，绝不重新按下标去读可变队列/计划。
     */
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
            EnqueueCueTicket(snapshot.sessionGeneration, it)
        }
        recordEnqueuedCue(ticket)
        return CapturedCueSynthesis(snapshot, startOffset, ticket)
    }

    private fun buildCueSynthesis(
        input: CueSynthesisInput,
        cloudSnapshot: CloudCueSnapshot,
    ): CueSynthesis {
        val downloadSourceKey = sourceKeyForCue(
            input.downloadVoice, input.cue, input.defaultHttpTts, cloudSnapshot,
        )
        val sourceKey = if (input.voice === input.downloadVoice) {
            downloadSourceKey
        } else {
            httpSourceKey(input.voice, input.emotion, input.defaultHttpTts)
        }
        return CueSynthesis(
            text = input.text,
            speakText = input.text.readAloudSpeechText(),
            fileName = md5SpeakFileName(input.text, httpTts = input.itemHttpTts, sourceKey = sourceKey),
            downloadedFileName = md5SpeakFileName(input.fullText, sourceKey = downloadSourceKey),
            position = input.position,
            httpTts = input.itemHttpTts,
            voice = input.voice,
            emotion = input.emotion,
            cue = input.cue,
            cloudSnapshot = cloudSnapshot,
        )
    }

    private suspend fun cueSynthesisForSuspend(
        captured: CapturedCueSynthesis,
        default: HttpTTS,
        stream: Boolean,
    ): CueSynthesis {
        val input = cueSynthesisInputFor(captured, default, stream)
        val cloudSnapshot = resolveCloudCueSnapshot(input.downloadVoice, input.voice)
        return buildCueSynthesis(input, cloudSnapshot)
    }

    /** 发起合成或送进 ExoPlayer 队列时同步真实已入队片段水位（主线程调用）。 */
    private fun recordEnqueuedCue(ticket: EnqueueCueTicket?) {
        val segmentId = resolveEnqueuedSegmentId(ticket, liveSessionGeneration) ?: return
        recordQueuedSegmentIds(setOf(segmentId))
    }

    /**
     * 兼容非云同步调用（段落续播单测）；生产路径统一走 [cueSynthesisForSuspend]，
     * 由 suspend 边界一次性读取权威云端引擎快照。
     */
    private fun cueSynthesisFor(index: Int, default: HttpTTS, stream: Boolean): CueSynthesis? {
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
        val input = cueSynthesisInputFor(
            CapturedCueSynthesis(snapshot, startOffset, ticket = null),
            default,
            stream,
        )
        check(
            input.downloadVoice.engineType != ReadAloudVoice.ENGINE_CLOUD &&
                input.voice.engineType != ReadAloudVoice.ENGINE_CLOUD,
        ) { "云端 TTS cue 需要 suspend 快照路径" }
        return buildCueSynthesis(
            input,
            CloudCueSnapshot(
                engine = null,
                enableSpeechEmotion = readAloudSettings.enableSpeechEmotion,
            ),
        )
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

    /**
     * 根据引擎类型生成用于文件名和缓存的 sourceKey
     */
    private fun sourceKeyForCue(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        httpTts: HttpTTS,
        cloudSnapshot: CloudCueSnapshot,
    ): String = preCacheSourceKeyForCue(
        routedVoice = routedVoice,
        cue = cue,
        httpTts = httpTts,
        cloudEngine = cloudSnapshot.engine,
        enableSpeechEmotion = cloudSnapshot.enableSpeechEmotion,
    )

    /**
     * HTTP 源的缓存键。
     *
     * 必须带上音色与情绪：`currentToneID` 这些变量会拼进 URL，只认 URL 的话
     * 同一句换角色会命中上一句用别的音色合成好的缓存。
     */
    private fun httpSourceKey(
        routedVoice: ReadAloudVoice,
        cueEmotion: String,
        httpTts: HttpTTS,
    ): String = preCacheHttpSourceKey(routedVoice, cueEmotion, httpTts)

    private fun httpSourceForVoice(voice: ReadAloudVoice, default: HttpTTS): HttpTTS =
        preCacheHttpSourceForVoice(voice, default)

    private fun isVoiceExecutable(voice: ReadAloudVoice): Boolean =
        preCacheIsVoiceExecutable(voice)

    private fun coordinatorDefaultRoute(
        default: HttpTTS,
        engineIds: Set<String>? = null,
    ): SpeechEngineRoute = preCacheCoordinatorDefaultRoute(default, engineIds)

    private fun voiceForCue(
        queue: ReadAloudPlaybackQueue,
        index: Int,
        default: HttpTTS,
        engineIds: Set<String>? = null,
        isLivePlayback: Boolean = false,
    ): ReadAloudVoice = voiceForCue(
        cue = queue.cues.getOrNull(index),
        default = default,
        engineIds = engineIds,
        isLivePlayback = isLivePlayback,
    )

    private fun voiceForCue(
        cue: ReadAloudPlaybackCue?,
        default: HttpTTS,
        engineIds: Set<String>? = null,
        isLivePlayback: Boolean = false,
    ): ReadAloudVoice {
        // 空队列/无 cue 时与预缓存共用同一套默认路由回退，保证引擎、sourceKey 与文件名一致。
        val resolvedCue = cue ?: return preCacheVoiceForCue(
            cue = null,
            default = default,
            engineIds = engineIds,
        )
        val routed = preCacheRouteVoiceForCue(resolvedCue, default, engineIds)
        reportRoutedVoiceFallback(
            cue = resolvedCue,
            routed = routed,
            isLivePlayback = isLivePlayback,
            reason = "HTTP 引擎音色不可用，已按可用音色回退",
            expectedGeneration = liveSessionGeneration.takeIf { it >= 0 },
            seenCueKeys = reportedFallbackCueKeys,
        )
        return routed.voice!!
    }

    /** 流式路径用的角色路由结果：带音色 id，合成时要传给源脚本。 */
    private fun httpVoiceForCue(
        index: Int,
        default: HttpTTS,
        isLivePlayback: Boolean = false,
    ): ReadAloudVoice = httpVoiceForCue(playbackQueue, index, default, isLivePlayback)

    private fun httpVoiceForCue(
        queue: ReadAloudPlaybackQueue,
        index: Int,
        default: HttpTTS,
        isLivePlayback: Boolean = false,
    ): ReadAloudVoice = httpVoiceForCue(queue.cues.getOrNull(index), default, isLivePlayback)

    private fun httpVoiceForCue(
        cue: ReadAloudPlaybackCue?,
        default: HttpTTS,
        isLivePlayback: Boolean = false,
    ): ReadAloudVoice {
        val fallback = ReadAloudVoice(
            id = "runtime-http:${default.id}",
            engineType = ReadAloudVoice.ENGINE_HTTP,
            engineId = default.id.toString(),
            speakerId = "",
            displayName = default.name,
        )
        val resolvedCue = cue ?: return fallback
        val routed = SpeechVoiceRouter.route(
            cue = resolvedCue,
            isExecutable = ::isVoiceExecutable,
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(
                engineType = ReadAloudVoice.ENGINE_HTTP,
                engineId = default.id.toString(),
            ),
        )
        reportRoutedVoiceFallback(
            cue = resolvedCue,
            routed = routed,
            isLivePlayback = isLivePlayback,
            reason = "HTTP 流式引擎音色不可用，已按可用音色回退",
            expectedGeneration = liveSessionGeneration.takeIf { it >= 0 },
            seenCueKeys = reportedFallbackCueKeys,
        )
        return routed.voice ?: fallback
    }

    private fun createSilentSound(fileName: String) {
        val part = createSpeakPartFile(fileName)
        part.outputStream().use { resources.openRawResource(R.raw.silent_sound).copyTo(it) }
        commitSpeakPart(fileName, part)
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
    private fun commitSpeakPart(name: String, part: File): Boolean {
        return commitSpeakPartFile(part, getSpeakFileAsMd5(name))
    }

    /**
     * 引擎直接写文件的合成（系统 TTS 文件合成、云端）走同一个临时名。
     */
    private suspend fun synthesizeSpeakFile(
        fileName: String,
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
            synthesized && commitSpeakPart(fileName, part)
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

    /** 「音频缓存保留时间」= 0：用户要即听即焚，缓存目录里不该长期留下任何一份音频。 */
    private val cacheBurnAfterRead: Boolean
        get() = readAloudSettings.audioCacheCleanTime <= 0

    /**
     * 即听即焚的残留清扫，只在服务起手时跑。
     *
     * 跨文件依赖：[removeCacheFile] 唯一的调用点在 [onDestroy]，进程被杀、划掉最近任务、崩溃都到不了
     * 那里，上一次会话留在 `httpTTS` 里的音频就没人管。这个语义下没有需要保护的正文，起手删干净即可；
     * 保留一段时间的模式不在这里动手，否则当前章的缓存会在开播前删掉，逼出整章重复合成。
     */
    private fun sweepBurnAfterReadLeftovers() {
        if (!cacheBurnAfterRead) return
        FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach { file ->
            if (isPreCachedExemptFileName(file.name)) return@forEach
            FileUtils.delete(file.absolutePath)
        }
    }

    /**
     * 移除缓存文件
     * 如果时间设置为0，则不再保护当前章节，退出即全删。
     */
    private fun removeCacheFile() {
        val keepTime = readAloudSettings.audioCacheCleanTime * 60 * 1000L
        // 只有当时间大于0时，才需要保护当前章节。如果为0，说明用户想彻底不留缓存。
        val protectCurrentChapter = keepTime > 0
        val titleMd5 = if (protectCurrentChapter) MD5Utils.md5Encode16(readerReadAloudChapter?.title.orEmpty()) else ""

        FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach {
            // 无声占位文件不算缓存，任何时候都可以删
            val isSilentSound = ReadAloudAudioStore.isSilentPlaceholder(it)
            // 用户主动预缓存的章节：即听即焚模式下也要保留，不能被退出清扫误删
            val isPreCacheKept = !isSilentSound && isPreCachedExemptFileName(it.name)

            // 保留时间为 0 即听即焚；否则保护当前章节，只删过期的
            val shouldDelete = when {
                isSilentSound -> true
                // 预缓存豁免只针对即听即焚；有保留期时预缓存音频和普通缓存一样按过期清理
                keepTime == 0L -> !isPreCacheKept
                else -> !it.name.startsWith(titleMd5) &&
                    (System.currentTimeMillis() - it.lastModified() > keepTime)
            }

            if (shouldDelete) {
                FileUtils.delete(it.absolutePath)
            }
        }
    }


    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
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
        kotlin.runCatching {
            if (pageChanged) {
                play()
            } else if (exoPlayer.mediaItemCount == 0) {
                // 段间停顿或等文件时暂停过：没有媒体可供 ExoPlayer.play() 恢复。
                // 重新接续当前格，保留仍在进行的本章合成。
                playNextParagraph()
            } else {
                exoPlayer.play()
                upPlayPos()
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
        applyCueVoiceEffect(nowSpeak)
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
                // 会话号是 Media3 在播放线程异步生成的：切条时可能还是 0，效果会静默丢掉，
                // 开播这一刻一定有了，所以在这里补挂一次（VoiceEffectAudio 记着当前预设）
                voiceEffectAudio.attach(exoPlayer.audioSessionId)
                // 这一刻才拿到本条音频的时长，提前排下一句的变声（换句回调那次可能还是未知）
                scheduleNextCueEffect(nowSpeak)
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
                        AppLog.putDebug("HttpTTS段落开始停顿: $interval 毫秒")
                        paragraphIntervalJob?.cancel()
                        // 定时器直接挂在主线程：这一格只有 delay 一次，
                        // 绕到别的线程再起播要多付一次线程派发，而那正是被算进「段落间隔」里的
                        paragraphIntervalJob = execute(context = Main) {
                            delay(interval)
                            if (!pause) {
                                playNextParagraph()
                                AppLog.putDebug("HttpTTS段落停顿结束，恢复播放")
                            }
                        }
                    }
                } else {
                    updateNextPos(naturalCompletion = true)
                    exoPlayer.stop()
                    exoPlayer.clearMediaItems()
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
            // 首条不走 AUTO 分支，也要在开播时套上角色的变声
            applyCueVoiceEffect(nowSpeak)
            scheduleCueSounds(nowSpeak)
            return
        }
        val auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        if (auto) {
            playErrorNo = 0
        }
        updateNextPos(naturalCompletion = auto)
        applyCueVoiceEffect(nowSpeak)
        // 音效按「刚开始播的这一格」排：nowSpeak 要等 updateNextPos 才是这一格。
        // 排在它前面用的是刚播完那一格的索引 + 新一格的时间轴，听感就是音效晚了一整句。
        scheduleCueSounds(nowSpeak)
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

internal fun preCacheRuntimeHttpVoice(default: HttpTTS): ReadAloudVoice =
    ReadAloudVoice(
        id = "runtime-http:${default.id}",
        engineType = ReadAloudVoice.ENGINE_HTTP,
        engineId = default.id.toString(),
        speakerId = "",
        displayName = default.name,
    )

private fun preCacheHttpSourcesSync(): List<HttpTTS>? =
    runCatching { GlobalContext.get().get<HttpTtsRepository>().getAllSync() }.getOrNull()

private fun preCacheHttpSourceById(id: Long): HttpTTS? =
    preCacheHttpSourcesSync()?.firstOrNull { it.id == id }

internal fun preCacheRouteVoiceForCue(
    cue: ReadAloudPlaybackCue,
    default: HttpTTS,
    engineIds: Set<String>? = null,
    defaultRoute: SpeechEngineRoute? = null,
): RoutedSpeechVoice = SpeechVoiceRouter.route(
    cue = cue,
    isExecutable = { voice ->
        voice.engineType != ReadAloudVoice.ENGINE_HTTP ||
            (engineIds?.contains(voice.engineId) ?: preCacheIsVoiceExecutable(voice))
    },
    supportedEngineTypes = setOf(
        ReadAloudVoice.ENGINE_HTTP,
        ReadAloudVoice.ENGINE_SYSTEM,
        ReadAloudVoice.ENGINE_CLOUD,
    ),
    defaultRoute = preCacheCoordinatorDefaultRoute(default, engineIds, defaultRoute),
)

internal fun preCacheVoiceForCue(
    cue: ReadAloudPlaybackCue?,
    default: HttpTTS,
    engineIds: Set<String>? = null,
    defaultRoute: SpeechEngineRoute? = null,
): ReadAloudVoice {
    if (cue != null) {
        return preCacheRouteVoiceForCue(cue, default, engineIds, defaultRoute).voice
            ?: preCacheRuntimeHttpVoice(default)
    }
    val route = preCacheCoordinatorDefaultRoute(default, engineIds, defaultRoute)
    if (route.engineType == ReadAloudVoice.ENGINE_HTTP) return preCacheRuntimeHttpVoice(default)
    return ReadAloudVoice(
        id = "runtime-default:${route.engineType}:${route.engineId}:${route.speakerId}",
        engineType = route.engineType,
        engineId = route.engineId,
        speakerId = route.speakerId,
        displayName = "",
        managedBy = ReadAloudVoice.MANAGED_BY_USER,
    )
}

internal fun preCacheHttpSourceForVoice(
    voice: ReadAloudVoice,
    default: HttpTTS,
    httpSources: List<HttpTTS>? = null,
): HttpTTS {
    if (voice.engineType != ReadAloudVoice.ENGINE_HTTP) return default
    if (voice.engineId == default.id.toString()) return default
    val id = voice.engineId.toLongOrNull()
    val source = (httpSources ?: preCacheHttpSourcesSync())?.firstOrNull { it.id == id }
    return source ?: throw NoStackTraceException("HTTP TTS 引擎不存在：${voice.engineId}")
}

internal fun preCacheIsVoiceExecutable(
    voice: ReadAloudVoice,
    engineIds: Set<String>? = null,
): Boolean = voice.engineType != ReadAloudVoice.ENGINE_HTTP ||
    (engineIds?.contains(voice.engineId)
        ?: (voice.engineId.toLongOrNull()?.let(::preCacheHttpSourceById) != null))

internal fun preCacheCoordinatorDefaultRoute(
    default: HttpTTS,
    engineIds: Set<String>? = null,
    defaultRoute: SpeechEngineRoute? = null,
): SpeechEngineRoute {
    val type = defaultRoute?.engineType ?: ReadAloud.coordinatorDefaultEngineType
    val id = defaultRoute?.engineId ?: ReadAloud.coordinatorDefaultEngineId
    val speakerId = defaultRoute?.speakerId ?: ReadAloud.coordinatorDefaultSpeakerId
    val httpExists = engineIds?.contains(id) ?: (id.toLongOrNull()?.let(::preCacheHttpSourceById) != null)
    if (type == ReadAloudVoice.ENGINE_HTTP && !httpExists) {
        // 整体回落，不能携带已删除引擎的 toneID。
        return SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, default.id.toString())
    }
    return SpeechEngineRoute(type, id, speakerId)
}

internal fun preCacheHttpSourceKey(
    routedVoice: ReadAloudVoice,
    cueEmotion: String,
    httpTts: HttpTTS,
    httpSources: List<HttpTTS>? = null,
): String {
    val itemHttpTts = preCacheHttpSourceForVoice(routedVoice, httpTts, httpSources)
    val effectiveVoice = if (HttpTtsEmotionMapper.parseCatalog(routedVoice.emotionCatalogJson).isEmpty()) {
        val catalog = runCatching {
            runBlocking {
                GlobalContext.get().get<HttpTtsRepository>().getEmotionCatalog(routedVoice.engineId)
            }
        }.getOrNull() ?: "[]"
        routedVoice.copy(emotionCatalogJson = catalog)
    } else routedVoice
    return httpTtsAudioCacheSourceKey(itemHttpTts, effectiveVoice, cueEmotion)
}

internal fun preCacheSourceKeyForCue(
    routedVoice: ReadAloudVoice,
    cue: ReadAloudPlaybackCue?,
    httpTts: HttpTTS,
    cloudEngine: CloudTtsEngine?,
    enableSpeechEmotion: Boolean,
    httpSources: List<HttpTTS>? = null,
): String {
    val cueEmotion = cue?.emotion.orEmpty()
    val characterPerformance = cue?.characterPerformance
    val cueRoleType = cue?.roleType ?: SpeechRoleType.Unknown
    return when (routedVoice.engineType) {
        ReadAloudVoice.ENGINE_SYSTEM ->
            "system:${routedVoice.id}:${routedVoice.revision}:${routedVoice.engineId}:${routedVoice.speakerId}"

        ReadAloudVoice.ENGINE_CLOUD ->
            cloudTtsAudioCacheSourceKey(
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

        else -> preCacheHttpSourceKey(routedVoice, cueEmotion, httpTts, httpSources)
    }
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
        val httpTts = route.httpTts
        val contentSplitMode = resolveContentSplitMode(
            ReadAloudContentSplitMode.fromStorage(settings.contentSplitMode)
        )
        val splitByPage = contentSplitMode == ReadAloudContentSplitMode.Page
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
        val plan = buildPreCacheSpeechPlan(
            bookUrl = book.bookUrl,
            chapterIndex = chapter.index,
            paragraphs = readAloudChapter.canonicalSpeechParagraphs(splitByPage, splitPolicy),
            splitPolicy = splitPolicy,
            enableSpeechEmotion = settings.enableSpeechEmotion,
            readOnly = readOnly,
        )
        val paragraphs = readAloudChapter.readAloudParagraphs(splitByPage, splitPolicy)
        val speakTitle = shouldSpeakChapterTitle(
            readTitleEnabled = settings.readChapterTitle,
            title = displayTitle,
            hasReadableParagraphs = paragraphs.isNotEmpty(),
            startsAtChapterBeginning = true,
        )
        val queue = runCatching {
            buildPreCachePlaybackQueue(book.bookUrl, plan)
                .let { if (speakTitle) it.withChapterTitle(displayTitle) else it }
        }.getOrDefault(ReadAloudPlaybackQueue.Empty)
        val contentList = if (!queue.isEmpty) {
            queue.cues.map { it.text }
        } else {
            val titleUnits = if (speakTitle) {
                listOf(displayTitle.trim()).filter { it.isNotEmpty() }
            } else emptyList()
            titleUnits + paragraphs.map { it.text }
        }
        val speechRate = preCacheSynthesisSpeechRate(settings)
        val engineIds = route.httpEngineIds
        val items = ArrayList<PreCacheCueItem>(contentList.size)
        var cloudGateway: CloudTtsEngineGateway? = null
        val cloudEngines = HashMap<String, CloudTtsEngine?>()
        contentList.forEachIndexed { index, raw ->
            val content = preCacheSpeechText(raw)
            val speakText = content.readAloudSpeechText()
            if (speakText.isEmpty()) return@forEachIndexed
            val cue = queue.cues.getOrNull(index)
            val routedVoice = preCacheVoiceForCue(cue, httpTts, engineIds, route.defaultRoute)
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
                httpTts = httpTts,
                cloudEngine = cloudEngine,
                enableSpeechEmotion = settings.enableSpeechEmotion,
                httpSources = route.httpSources,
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
                httpTts = httpTts,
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
        val httpTts: HttpTTS,
        val defaultRoute: SpeechEngineRoute,
        val httpEngineIds: Set<String>,
        val httpSources: List<HttpTTS>,
    )

    /** 按目标书自己的引擎配置解析路由快照，绝不复用全局当前播放书的引擎状态。 */
    private fun resolvePreCacheRoute(
        book: Book,
        settings: ReadAloudSettings,
    ): PreCacheRouteSnapshot {
        val httpSources = runCatching {
            GlobalContext.get().get<HttpTtsRepository>().getAllSync()
        }.getOrDefault(emptyList())
        val engineIds = httpSources.mapTo(mutableSetOf()) { it.id.toString() }
        val rawEngine = book.getTtsEngine() ?: settings.ttsEngine
        val selection = GSON.fromJsonObject<ReadAloudEngineSelection>(rawEngine).getOrNull()
        if (selection?.engineType == ReadAloudVoice.ENGINE_CLOUD) {
            return PreCacheRouteSnapshot(
                httpTts = HttpTTS(
                    id = Long.MIN_VALUE,
                    name = selection.displayName.ifBlank { "Cloud TTS" },
                ),
                defaultRoute = SpeechEngineRoute(
                    selection.engineType,
                    selection.engineId,
                    selection.speakerId,
                ),
                httpEngineIds = engineIds,
                httpSources = httpSources,
            )
        }
        if (!rawEngine.isNullOrBlank() && StringUtils.isNumeric(rawEngine)) {
            val source = httpSources.firstOrNull { it.id.toString() == rawEngine }
            if (source != null) {
                return PreCacheRouteSnapshot(
                    httpTts = source,
                    defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, rawEngine, ""),
                    httpEngineIds = engineIds,
                    httpSources = httpSources,
                )
            }
        }
        val systemId = GSON.fromJsonObject<SelectItem<String>>(rawEngine).getOrNull()?.value.orEmpty()
        val fallbackHttp = httpSources.firstOrNull()
            ?: HttpTTS(id = Long.MIN_VALUE, name = "TTS coordinator")
        return PreCacheRouteSnapshot(
            httpTts = fallbackHttp,
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_SYSTEM, systemId, ""),
            httpEngineIds = engineIds,
            httpSources = httpSources,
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

    private suspend fun buildPreCacheSpeechPlan(
        bookUrl: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        splitPolicy: ContentSplitPolicy,
        enableSpeechEmotion: Boolean,
        readOnly: Boolean = false,
    ): List<SpeechPlanItem> {
        if (bookUrl.isEmpty()) return emptyList()
        if (!readOnly) {
            runCatching { CastAssignmentStore.backfillVoiceBindings(bookUrl) }
        }
        val multiSpeakerOn = ReadConfig.useMultiSpeaker
        val regexOn = runCatching { RegexCastRuleStore.hasRulesFor(bookUrl) }.getOrDefault(false)
        if (!multiSpeakerOn && !regexOn) return emptyList()
        val prepareSpeechPlan: PrepareChapterSpeechPlanUseCase =
            GlobalContext.get().get<PrepareChapterSpeechPlanUseCase>()
        val rulePlan = runCatching {
            prepareSpeechPlan(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                analysisMode = SpeechAnalysisMode.Rule,
                analysisReasoningLevel = AiReasoningLevel.OFF,
                useMultiSpeaker = multiSpeakerOn,
                policy = splitPolicy,
                enableSpeechEmotion = enableSpeechEmotion,
                onDegrade = {},
                onVoiceFallback = {},
            )
        }.onFailure {
            AppLog.put("生成多角色朗读计划失败，使用原朗读方式", it)
        }.getOrDefault(emptyList())
        return runCatching {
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
    }

    private suspend fun buildPreCachePlaybackQueue(
        bookUrl: String,
        plan: List<SpeechPlanItem>,
    ): ReadAloudPlaybackQueue {
        if (plan.isEmpty()) return ReadAloudPlaybackQueue.Empty
        val narration = try {
            val buildSpeechPlan: BuildSpeechPlanUseCase =
                GlobalContext.get().get<BuildSpeechPlanUseCase>()
            buildSpeechPlan.narrationVoice(bookUrl, useMultiSpeaker = ReadConfig.useMultiSpeaker)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("读取章标题音色失败，标题使用默认引擎\n${e.localizedMessage}", e)
            SpeechVoiceSelection()
        }
        return runCatching {
            ReadAloudPlaybackQueue.from(plan, narration)
        }.onFailure {
            AppLog.put("创建多角色播放队列失败，使用原朗读方式\n${it.localizedMessage}", it)
        }.getOrDefault(ReadAloudPlaybackQueue.Empty)
    }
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

/**
 * 会话级效果（混响/带通）提前换句的量：这一层挂在**输出音频会话**上，设下去就作用在
 * 正在出声的那段信号上，所以提前量只能盖过一帧设置耗时。给大了等于把上一句尾巴上的
 * 金属感/混响提前摘掉（听感：句尾突然变声）。
 */
private const val EFFECT_SESSION_LEAD_MS = 150L

/**
 * 音高/语速提前换句的量：这一层是 Sonic 在**解码链**上生效，比出声位置提前一整段
 * AudioTrack 缓冲（几百毫秒到一秒），所以必须给足，否则上一句的音高会拖进下一句开头。
 * 调参方向：大了串到上一句，小了串到下一句。
 */
private const val EFFECT_PITCH_SWITCH_LEAD_MS = 900L

/** 只是转发给自家 Target 的标记，播放器不解释它。 */
private const val PITCH_MESSAGE_TYPE = 0x4C470001

/** 音效排期消息：由媒体时钟在单元里真正播到那个位置时投递。 */
private const val SOUND_MESSAGE_TYPE = 0x4C470002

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

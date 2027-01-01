package io.legado.app.model

import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.HttpTTS
import io.legado.app.domain.model.PlaybackTimer
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.help.readaloud.effect.VoiceEffectStore
import io.legado.app.R
import io.legado.app.help.readaloud.playback.ChapterAudioPreCacheCoordinator
import io.legado.app.help.readaloud.playback.ChapterPreCacheKey
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.help.readaloud.playback.ReadAloudAudioStore
import io.legado.app.model.ReadAloud.getReadAloudClass
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.ChapterPreCachePlanLoader
import io.legado.app.service.HttpReadAloudService
import io.legado.app.service.readaloud.ReadAloudBookSession
import io.legado.app.utils.GSON
import io.legado.app.utils.LogUtils
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.postEvent
import io.legado.app.utils.startForegroundServiceCompat
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import splitties.init.appCtx

object ReadAloud {
    val bookSession = ReadAloudBookSession()
    private val requests = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _preCacheState = MutableStateFlow(ChapterPreCacheState())
    val preCacheState: StateFlow<ChapterPreCacheState> = _preCacheState.asStateFlow()

    /** 当前活跃的 HttpReadAloudService 预缓存协同器；服务未启动时为 null。 */
    @Volatile
    internal var preCacheCoordinator: ChapterAudioPreCacheCoordinator? = null

    internal fun updatePreCacheState(state: ChapterPreCacheState) {
        synchronized(preCacheProbeLock) {
            // 服务侧任务状态更新后，之前发起但尚未返回的探测不得覆盖当前任务状态。
            preCacheProbeGeneration++
            _preCacheState.value = state
        }
    }
    private val preCacheProbeLock = Any()
    private var preCacheProbeGeneration = 0L
    private val preCacheProbeLatestByChapter = object : LinkedHashMap<ChapterPreCacheKey, Long>(
        16,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<ChapterPreCacheKey, Long>?,
        ): Boolean = size > MAX_PROBED_CHAPTERS
    }
    private val preCacheProbeStates = object : LinkedHashMap<ChapterPreCacheKey, ChapterPreCacheState>(
        16,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<ChapterPreCacheKey, ChapterPreCacheState>?,
        ): Boolean = size > MAX_PROBED_CHAPTERS
    }
    private const val MAX_PROBED_CHAPTERS = 64
    private var requestId = 0L
    private val aloudSettingsGateway get() = org.koin.core.context.GlobalContext.get().get<io.legado.app.domain.gateway.ReadAloudSettingsGateway>()
    private var selectedAloudClass: Class<*>? = null
    private var aloudClass: Class<*>
        get() = selectedAloudClass
            ?: getReadAloudClass()?.also { selectedAloudClass = it }
            ?: HttpReadAloudService::class.java
        set(value) { selectedAloudClass = value }
    val ttsEngine get() = (bookSession.book ?: ReadBook.book)?.getTtsEngine() ?: aloudSettingsGateway.currentSettings.ttsEngine
    /** 纯云服务内部使用的合成源描述符；不再代表 HTTP 脚本 TTS 引擎。 */
    var httpTTS: HttpTTS? = null
    var coordinatorDefaultEngineType: String = ReadAloudVoice.ENGINE_UNCONFIGURED
        private set
    var coordinatorDefaultEngineId: String = ""
        private set
    var coordinatorDefaultSpeakerId: String = ""
        private set

    /**
     * 变声器的混响 / 金属感这一层现在能不能生效。
     *
     * 它们是挂在朗读播放器**自己的音频会话**上的平台 AudioEffect：只有走文件合成 +
     * ExoPlayer 的网络/云端路径才有我们持有的播放器。系统 TTS 直读时音频是引擎自己开的
     * AudioTrack，平台不把会话号给外部应用，那一层只能整个丢掉（音高/语速照旧有效）。
     * 管理页拿它来标「当前引擎不生效」，免得用户以为预设坏了。
     */
    val supportsSessionAudioEffect: Boolean
        get() = true

    internal data class ReadAloudRoute(
        val aloudClass: Class<*>?,
        val httpTts: HttpTTS?,
        val defaultEngineType: String,
        val defaultEngineId: String,
        val defaultSpeakerId: String,
    ) {
        val isUnconfigured: Boolean get() = aloudClass == null

        companion object {
            val Unconfigured = ReadAloudRoute(
                aloudClass = null,
                httpTts = null,
                defaultEngineType = ReadAloudVoice.ENGINE_UNCONFIGURED,
                defaultEngineId = "",
                defaultSpeakerId = "",
            )
        }
    }

    private fun commitReadAloudRoute(route: ReadAloudRoute) {
        selectedAloudClass = route.aloudClass
        httpTTS = route.httpTts
        coordinatorDefaultEngineType = route.defaultEngineType
        coordinatorDefaultEngineId = route.defaultEngineId
        coordinatorDefaultSpeakerId = route.defaultSpeakerId
    }

    /**
     * 无副作用解析目标书将走的服务类与路由，不改 bookSession/httpTTS/全局默认路由。
     *
     * 同步签名供现有调用方兼容；[playRequest] 已切到 IO 解析，[upReadAloudClass] /
     * [refreshReadAloudClass] 等同步入口仍会等待 IO 上的引擎查询，后续异步化再收口。
     */
    internal fun resolveReadAloudRoute(book: Book?): ReadAloudRoute {
        val settings = runCatching { aloudSettingsGateway.currentSettings }.getOrNull()
            ?: return ReadAloudRoute.Unconfigured
        val ttsEngine = book?.getTtsEngine() ?: settings.ttsEngine
        if (ttsEngine.isNullOrBlank()) return ReadAloudRoute.Unconfigured
        val selection = runCatching {
            GSON.fromJsonObject<ReadAloudEngineSelection>(ttsEngine).getOrNull()
        }.getOrNull() ?: return ReadAloudRoute.Unconfigured
        val engineType = selection.engineType.orEmpty()
        val engineId = selection.engineId.orEmpty()
        if (engineType != ReadAloudVoice.ENGINE_CLOUD || engineId.isBlank()) {
            return ReadAloudRoute.Unconfigured
        }
        val engine = runCatching {
            runBlocking(Dispatchers.IO) { appDb.cloudTtsEngineDao.get(engineId) }
        }.getOrNull() ?: return ReadAloudRoute.Unconfigured
        if (!engine.enabled || CloudTtsProviderType.fromStorage(engine.provider) != CloudTtsProviderType.FishAudio) {
            return ReadAloudRoute.Unconfigured
        }
        return ReadAloudRoute(
            aloudClass = HttpReadAloudService::class.java,
            httpTts = HttpTTS(
                id = Long.MIN_VALUE,
                name = selection.displayName.orEmpty().ifBlank {
                    engine.name.ifBlank { "Cloud TTS" }
                },
            ),
            defaultEngineType = engineType,
            defaultEngineId = engineId,
            defaultSpeakerId = selection.speakerId.orEmpty(),
        )
    }

    private fun getReadAloudClass(): Class<*>? {
        val route = resolveReadAloudRoute(bookSession.book ?: ReadBook.book)
        commitReadAloudRoute(route)
        return route.aloudClass
    }

    /** 这本书里有没有哪条音色预设需要会话级效果（角色全局、正文胶囊那一段、或正则角色那条规则自己设的）。 */
    private fun hasSessionLayerEffect(bookUrl: String): Boolean = runBlocking {
        val wanted = appDb.voiceEffectDao.getAll()
            .filter { it.enabled }
            .filter { VoiceEffectStore.needsSessionEffect(it) }
            .mapTo(hashSetOf()) { it.name }
        if (wanted.isEmpty()) return@runBlocking false
        if (appDb.castCharacterDao.getByBook(bookUrl).any { it.voiceEffect in wanted }) {
            return@runBlocking true
        }
        if (appDb.chapterRoleAssignmentDao.getForBook(bookUrl).any { it.voiceEffect in wanted }) {
            return@runBlocking true
        }
        // 正则角色那一列（regex_cast_rules.voiceEffect）的产出方是 RegexCastRuleScreen 的变声器那行，
        // 消费方是 CastSpeechOverlay → 朗读单元；混响/金属感同样只有文件合成那条路挂得上。
        appDb.regexCastRuleDao.all().any { it.enabled && it.voiceEffect in wanted }
    }

    fun upReadAloudClass() {
        stop(appCtx)
        aloudClass = getReadAloudClass() ?: HttpReadAloudService::class.java
    }

    /** Re-evaluates the configured engine after the current service has stopped. */
    fun refreshReadAloudClass() {
        aloudClass = getReadAloudClass() ?: HttpReadAloudService::class.java
    }

    fun play(
        context: Context,
        play: Boolean = true,
        pageIndex: Int = ReadBook.durPageIndex,
        startPos: Int = 0,
        /** Absolute position in the processed chapter; preferred by the Canvas reader. */
        chapterPosition: Int? = null,
        fromReader: Boolean = true,
    ) {
        val request = if (fromReader) ReadAloudBookSession.captureReader() else bookSession.state.value
        if (request?.book == null) return
        playRequest(context, request, play, pageIndex, startPos, chapterPosition)
    }

    internal fun playRequest(context: Context, request: ReadAloudBookSession.Snapshot,
        play: Boolean = true, pageIndex: Int = 0, startPos: Int = 0, chapterPosition: Int? = null): Job {
        val requestedBook = request.book ?: return Job().apply { cancel() }
        val id = ++requestId
        val application = context.applicationContext
        return requests.launch {
            // 解析路由要读引擎表，放到 IO 上避免主线程阻塞；后续服务启动仍回到 Main。
            val route = withContext(Dispatchers.IO) { resolveReadAloudRoute(requestedBook) }
            // 慢请求 A 解析期间可能已有新请求 B 起播：先确认仍是最新代次，再碰服务/状态。
            if (id != requestId) return@launch
            val targetClass = route.aloudClass
            if (route.isUnconfigured || targetClass == null) {
                application.toastOnUi(R.string.no_available_voices)
                return@launch
            }
            if (BaseReadAloudService.isAlive &&
                (BaseReadAloudService.isPreCacheOnly || ReadAloudAudioStore.progress.value.running)
            ) {
                if (id != requestId) return@launch
                if (targetClass == HttpReadAloudService::class.java) {
                    // 纯预缓存/下载服务本身就能播放：原地切为播放会话，不 stopService，
                    // 避免误杀同实例内独立持有的听书下载/预缓存任务。
                    bookSession.adopt(request)
                    commitReadAloudRoute(route)
                    startPlayback(
                        application, targetClass, play, pageIndex, startPos, chapterPosition,
                    )
                    return@launch
                }
            }
            if (BaseReadAloudService.isAlive &&
                (!BaseReadAloudService.isRun || !bookSession.owns(requestedBook.bookUrl))
            ) {
                stopRunning(application)
                val stopped = withTimeoutOrNull(2_000L) {
                    while (BaseReadAloudService.isAlive) delay(20)
                    true
                }
                if (stopped == null || id != requestId) return@launch
            }
            if (id != requestId) return@launch
            bookSession.adopt(request)
            commitReadAloudRoute(route)
            startPlayback(application, targetClass, play, pageIndex, startPos, chapterPosition)
        }
    }

    private fun hasActivePreCacheBackgroundWork(): Boolean =
        preCacheCoordinator?.state?.value?.status == ChapterPreCacheStatus.Running ||
            ReadAloudAudioStore.progress.value.running

    private fun startPlayback(context: Context, targetClass: Class<*>, play: Boolean, pageIndex: Int,
        startPos: Int, chapterPosition: Int?) {
        aloudClass = targetClass
        BaseReadAloudService.clearPreCacheOnlyStartPending()
        run {
            val settings = aloudSettingsGateway.currentSettings
            AppLog.put(
                "多角色朗读: 走${targetClass.simpleName} 多角色朗读=${settings.useMultiSpeaker} " +
                    "多角色分配=${settings.multiRoleCast} 合成服务=${httpTTS?.name ?: "无"}",
            )
        }
        val intent = Intent(context, targetClass)
        intent.action = IntentAction.play
        intent.putExtra("play", play)
        intent.putExtra("pageIndex", pageIndex)
        intent.putExtra("startPos", startPos)
        intent.putExtra("sessionGeneration", bookSession.state.value.generation)
        chapterPosition?.let { intent.putExtra("chapterPosition", it) }
        LogUtils.d("ReadAloud", intent.toString())
        try {
            if (BaseReadAloudService.isRun || BaseReadAloudService.isPreCacheOnly) {
                context.startService(intent)
            } else {
                context.startForegroundServiceCompat(intent)
            }
        } catch (e: Exception) {
            val msg = "启动朗读服务出错\n${e.localizedMessage}"
            AppLog.put(msg, e)
            context.toastOnUi(msg)
        }
    }

    fun playByEventBus(
        play: Boolean = true,
        pageIndex: Int = ReadBook.durPageIndex,
        startPos: Int = 0,
        chapterPosition: Int? = null,
    ) {
        val bundle = Bundle().apply {
            putBoolean("play", play)
            putInt("pageIndex", pageIndex)
            putInt("startPos", startPos)
            chapterPosition?.let { putInt("chapterPosition", it) }
        }
        postEvent(EventBus.READ_ALOUD_PLAY, bundle)
    }

    fun pause(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.pause
            startServiceIntent(context, intent, "暂停朗读")
        }
    }

    fun resume(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.resume
            startServiceIntent(context, intent, "恢复朗读")
        }
    }

    fun stop(context: Context) {
        ++requestId
        stopRunning(context)
    }

    private fun stopRunning(context: Context) {
        if (BaseReadAloudService.requestStop()) {
            // Stopping an already-running service must not issue a new foreground-start request.
            // If its last start is still pending, the stop action could otherwise finish the
            // service without ever calling startForeground(), crashing the process on timeout.
            context.stopService(Intent(context, aloudClass))
        }
    }

    fun prevParagraph(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.prevParagraph
            startServiceIntent(context, intent, "上一段")
        }
    }

    fun nextParagraph(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.nextParagraph
            startServiceIntent(context, intent, "下一段")
        }
    }

    fun upTtsSpeechRate(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.upTtsSpeechRate
            startServiceIntent(context, intent, "更新语速")
        }
    }

    fun syncLayout(context: Context = appCtx) {
        if (ReadBook.isCurrentBookReadAloud) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.syncReadAloudLayout
            startServiceIntent(context, intent, "同步朗读排版")
        }
    }

    /**
     * 分配/变声器改动后让朗读听见：只重排队列，不重开服务。
     *
     * 只发一种 action：这里绝不能顺手 `refreshReadAloudClass()`——那会把 aloudClass 换成
     * 当前设置对应的服务类，而停止旧服务时用的正是 aloudClass。一旦这两者不同，
     * stop 意图发给一个根本没在跑的类，朗读就永远停不下来（配乐清掉的正是这条链路）。
     */
    fun refreshCastQueue(context: Context = appCtx) {
        if (!ReadBook.isCurrentBookReadAloud) return
        val intent = Intent(context, aloudClass)
        intent.action = IntentAction.refreshReadAloudCast
        startServiceIntent(context, intent, "刷新角色队列")
    }

    /** 用户手动重试当前章节的 AI 朗读分析；不重启服务、不打断当前播放。 */
    fun retryAiAnalysis(context: Context = appCtx) {
        // 以活跃播放会话为准：用户可能在听书播放页听书 A 时同时翻看另一本书，
        // 不能按阅读页当前书（ReadBook.isCurrentBookReadAloud）判定，否则重试会被直接拦掉。
        if (!BaseReadAloudService.isRun || bookSession.book == null) return
        val intent = Intent(context, aloudClass)
        intent.action = IntentAction.retryReadAloudAiAnalysis
        startServiceIntent(context, intent, "重试 AI 朗读分析")
    }

    fun selectChapter(context: Context, index: Int) {
        if (!BaseReadAloudService.isRun) return
        val intent = Intent(context, aloudClass).apply {
            action = IntentAction.play
            putExtra("chapterIndex", index)
            putExtra("play", !BaseReadAloudService.pause)
            putExtra("chapterPosition", 0)
        }
        startServiceIntent(context, intent, "切换朗读章节")
    }

    fun previousChapter(context: Context) = selectChapter(context, bookSession.chapterIndex - 1)
    fun nextChapter(context: Context) = selectChapter(context, bookSession.chapterIndex + 1)

    /** 听书音频下载：纯云引擎服务逐句合成到下载区。 */
    fun downloadAudio(context: Context, bookUrl: String, startChapter: Int, endChapter: Int) {
        val intent = Intent(context, HttpReadAloudService::class.java)
        intent.action = IntentAction.downloadReadAloudAudio
        intent.putExtra("bookUrl", bookUrl)
        intent.putExtra("startChapter", startChapter)
        intent.putExtra("endChapter", endChapter)
        startServiceIntent(context, intent, "启动听书下载")
    }

    /**
     * 下载前解析当前设置对应的合成源。
     *
     * [httpTTS] 只是 [getReadAloudClass] 的副产物：进程刚起、还没进过朗读时它是 null，
     * 直接读会把「第一次就点下载」判成没有可用引擎，于是下载既不开始、也不收尾。
     * 解析里带数据库查询，必须在后台线程调用。
     */
    fun resolveHttpTts(): HttpTTS? {
        httpTTS?.let { return it }
        getReadAloudClass()
        return httpTTS
    }

    fun cancelDownloadAudio(context: Context) {
        // 服务已经不在（被杀、任务被划掉、下载协程随服务销毁）时意图发不出去，
        // 但界面上的「下载中」必须收尾，否则按钮永远禁用、取消也没反应。
        if (!BaseReadAloudService.isRun && !BaseReadAloudService.isPreCacheOnly) {
            ReadAloudAudioStore.finishProgress()
            return
        }
        val intent = Intent(context, HttpReadAloudService::class.java)
        intent.action = IntentAction.cancelDownloadReadAloudAudio
        startServiceIntent(context, intent, "取消听书下载")
    }

    /**
     * 整章预缓存：只走文件合成的 HttpReadAloudService，不写下载区、不打断活跃播放。
     * 启动时挂独立轻量前台通知；完成后若没有活跃朗读则自动停止服务。
     */
    fun preCacheChapter(
        context: Context,
        bookUrl: String,
        chapterIndex: Int,
        includeNextChapter: Boolean = false,
    ) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        val alive = BaseReadAloudService.isAlive
        val intent = Intent(context, HttpReadAloudService::class.java).apply {
            action = IntentAction.preCacheChapter
            putExtra("bookUrl", bookUrl)
            putExtra("chapterIndex", chapterIndex)
            putExtra("includeNextChapter", includeNextChapter)
        }
        val label = context.getString(R.string.t4_precache_start_label)
        try {
            if (alive) {
                context.startService(intent)
            } else {
                BaseReadAloudService.markPreCacheOnlyStartPending()
                context.startForegroundServiceCompat(intent)
            }
        } catch (e: Exception) {
            if (!alive) BaseReadAloudService.clearPreCacheOnlyStartPending()
            val msg = context.getString(
                R.string.t4_precache_service_start_error,
                label,
                e.localizedMessage,
            )
            AppLog.put(msg, e)
            context.toastOnUi(msg)
        }
    }

    fun cancelPreCacheChapter(context: Context) {
        val current = _preCacheState.value
        if (!BaseReadAloudService.isAlive || preCacheCoordinator == null) {
            if (current.status == ChapterPreCacheStatus.Running) {
                _preCacheState.value = current.copy(status = ChapterPreCacheStatus.Cancelled)
            }
            return
        }
        val intent = Intent(context, HttpReadAloudService::class.java).apply {
            action = IntentAction.cancelPreCacheChapter
        }
        val label = context.getString(R.string.t4_precache_cancel_label)
        try {
            context.startService(intent)
        } catch (e: Exception) {
            val msg = context.getString(
                R.string.t4_precache_service_start_error,
                label,
                e.localizedMessage,
            )
            AppLog.put(msg, e)
            context.toastOnUi(msg)
        }
    }

    /**
     * 只读探测某章已缓存句数/总句数，不启动合成、不拉起前台通知。
     *
     * 服务在跑时交给其协同器（保留正在运行的预缓存任务）；服务未启动时直接用同一份
     * 纯计算 helper 探测并刷新 [preCacheState]。
     */
    fun probeChapterCache(context: Context, bookUrl: String, chapterIndex: Int) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        val coordinator = preCacheCoordinator
        if (coordinator != null) {
            requests.launch {
                withContext(Dispatchers.IO) {
                    try {
                        coordinator.probeChapter(bookUrl, chapterIndex)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
            return
        }
        val key = ChapterPreCacheKey(bookUrl, chapterIndex)
        val probeGen = synchronized(preCacheProbeLock) {
            val gen = ++preCacheProbeGeneration
            preCacheProbeLatestByChapter[key] = gen
            gen
        }
        requests.launch {
            val snapshot = withContext(Dispatchers.IO) {
                try {
                    ChapterPreCachePlanLoader.probe(bookUrl, chapterIndex)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    ChapterPreCacheState(bookUrl = bookUrl, chapterIndex = chapterIndex)
                }
            }
            synchronized(preCacheProbeLock) {
                if (preCacheCoordinator != null) return@launch
                if (preCacheProbeLatestByChapter[key] != probeGen) return@launch
                val normalized = snapshot.copy(probedChapters = emptyMap())
                preCacheProbeStates[key] = normalized
                val current = _preCacheState.value
                val latest = probeGen == preCacheProbeGeneration
                // 允许刷新同章 Completed；正在 Running 的同章任务仍不可被探测覆盖。
                val canReplace = latest &&
                    current.status != ChapterPreCacheStatus.Running
                val base = if (canReplace) normalized else current
                _preCacheState.value = base.copy(probedChapters = preCacheProbeStates.toMap())
            }
        }
    }

    private fun startServiceIntent(context: Context, intent: Intent, label: String) {
        try {
            if (BaseReadAloudService.isRun || BaseReadAloudService.isPreCacheOnly) {
                context.startService(intent)
            } else {
                context.startForegroundServiceCompat(intent)
            }
        } catch (e: Exception) {
            val msg = "${label}出错\n${e.localizedMessage}"
            AppLog.put(msg, e)
            context.toastOnUi(msg)
        }
    }

    fun setTimer(context: Context, minute: Int) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.setTimer
            intent.putExtra("minute", PlaybackTimer.normalize(minute))
            startServiceIntent(context, intent, "设置朗读定时")
        }
    }

    /** 章节定时剩余章数；0 关闭。走独立 action，避免清掉分钟倒计时。 */
    fun setTimerChapters(context: Context, chapters: Int) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.setTimerChapters
            intent.putExtra("chapters", PlaybackTimer.normalizeChapters(chapters))
            startServiceIntent(context, intent, "设置章节定时")
        }
    }

}

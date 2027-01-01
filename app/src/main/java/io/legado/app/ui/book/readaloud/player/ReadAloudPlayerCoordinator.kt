package io.legado.app.ui.book.readaloud.player

import android.app.Application
import androidx.lifecycle.Observer
import com.jeremyliao.liveeventbus.LiveEventBus
import io.legado.app.R
import io.legado.app.constant.EventBus
import io.legado.app.data.entities.Book
import io.legado.app.data.repository.BookRepository
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.PlaybackTimer
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudSessionStatus
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudTimerMode
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudSessionStore
import io.legado.app.model.ReadBook
import io.legado.app.model.reader.ReaderChapterInput
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.book.read.ReadConfigUpdateBus
import io.legado.app.utils.GSON
import io.legado.app.utils.TTSCacheUtils
import io.legado.app.utils.fromJsonObject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 章节预缓存只读桥接：Coordinator 订阅预缓存流与当前 Fish 模型后写这里，
 * 听书页宿主将其投影到 [ReadAloudPlayerUiState]，避免在页面内直连业务流。
 */
internal object ReadAloudPlayerPreCacheBridge {
    val preCache = MutableStateFlow(ChapterPreCacheState())
    val slowFreeFishModel = MutableStateFlow(false)

    fun update(preCacheState: ChapterPreCacheState, slowFree: Boolean) {
        preCache.value = preCacheState
        slowFreeFishModel.value = slowFree
    }
}

/** Compatibility boundary between the Compose player and the legacy reader/service state. */
class ReadAloudPlayerCoordinator(
    private val application: Application,
    private val sessionStore: ReadAloudSessionStore,
    private val readAloudSettingsGateway: ReadAloudSettingsGateway,
    private val bookRepository: BookRepository,
    private val voiceGateway: ReadAloudVoiceGateway,
    private val cloudTtsEngineGateway: CloudTtsEngineGateway,
) {
    private val refreshRequests = MutableSharedFlow<Unit>(replay = 1)
    private val voiceSelectionMutex = Mutex()
    private val bookChanges = callbackFlow {
        val observer = Observer<Any> { trySend(Unit) }
        EVENT_KEYS.forEach { LiveEventBus.get<Any>(it).observeForever(observer) }
        trySend(Unit)
        awaitClose {
            EVENT_KEYS.forEach { LiveEventBus.get<Any>(it).removeObserver(observer) }
        }
    }
    private val configChanges = ReadConfigUpdateBus.events.map { }

    /**
     * `TTS_PROGRESS` 会按词回调（见 `BaseReadAloudService.upTtsProgress`），但绝大多数事件并不会
     * 改变快照内容。这里去重，避免每次进度事件都让下游 `flatMapLatest` 重新订阅 Room 章节流、
     * 重建目录列表实例（对照 `AudioPlayCoordinator.chapters` 的同名处理）。
     */
    private val bookState = merge(bookChanges, refreshRequests, configChanges,
        ReadAloud.bookSession.state.map { })
        .map { snapshotBook() }
        .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val bookWithChapters = bookState.flatMapLatest { book ->
        if (book.bookUrl.isBlank()) {
            flowOf(
                Triple(
                    book,
                    persistentListOf<ReadAloudChapterSourceState>(),
                    emptyList<BookVoiceBinding>()
                )
            )
        } else {
            combine(
                bookRepository.flowChapters(book.bookUrl),
                voiceGateway.observeBindings(book.bookUrl),
            ) { chapters, bindings ->
                val sourceChapters = chapters.map { chapter ->
                    ReadAloudChapterSourceState(
                        index = chapter.index,
                        title = chapter.title,
                        isVolume = chapter.isVolume,
                        tocLevel = chapter.tocLevel,
                    )
                }.toImmutableList()
                Triple(book, sourceChapters, bindings)
            }
        }
    }

    private val baseState: Flow<ReadAloudPlayerSourceState> = combine(
        sessionStore.state,
        bookWithChapters,
        readAloudSettingsGateway.settings,
        voiceGateway.observeVoices(),
        ReadAloud.bookSession.degradeState,
    ) { session, (book, chapters, bindings), settings, voicesList, degrade ->
        val playback = session.playback
        val currentEngine = (ReadAloud.bookSession.book ?: ReadBook.book)?.getTtsEngine()
            ?: settings.ttsEngine
        val voiceItems = mapVoiceItems(voicesList, bindings, currentEngine)
        ReadAloudPlayerSourceState(
            bookUrl = book.bookUrl,
            bookName = book.bookName,
            author = book.author,
            coverPath = book.coverPath,
            sourceOrigin = book.sourceOrigin,
            chapterIndex = book.chapterIndex,
            chapterTitle = book.chapterTitle,
            chapters = chapters,
            chapterText = book.chapterText,
            textLines = book.textLines,
            chapterPosition = playback.chapterPosition,
            chapterLength = playback.chapterLength.coerceAtLeast(1),
            playbackText = playback.text,
            engineName = playback.engineName,
            speakerName = playback.characterName.ifBlank { playback.roleType.storageValue },
            isPaused = session.status != ReadAloudSessionStatus.Playing,
            speed = readAloudSettingsGateway.currentSettings.ttsSpeechRate,
            timerMinutes = session.timerMinutes,
            timerMode = settings.timerMode,
            timerChapters = if (session.timerChapters > 0 || session.status != ReadAloudSessionStatus.Idle) {
                session.timerChapters
            } else {
                settings.timerChapters
            },
            finishCurrentChapterAfterTimer = settings.finishCurrentChapterAfterTimer,
            voices = voiceItems,
            degrade = degradeToUi(degrade),
            currentVoiceName = if (settings.useMultiSpeaker) {
                playback.voiceName.ifBlank { playback.engineName }
            } else {
                ""
            },
            currentEmotion = if (settings.enableSpeechEmotion) playback.emotion else "",
            currentSegmentId = playback.segmentId,
            currentParagraphIndex = playback.paragraphIndex,
            enableSpeechEmotion = settings.enableSpeechEmotion,
            activeEngine = currentEngine,
        )
    }

    val state: Flow<ReadAloudPlayerSourceState> = combine(
        baseState,
        ReadAloud.preCacheState,
        cloudTtsEngineGateway.observeAll(),
    ) { source, preCacheState, engines ->
        val preCache = preCacheState.stateFor(source.bookUrl, source.chapterIndex)
        val fishModel = activeFishAudioModel(source.activeEngine, engines)
        val slowFree = CloudTtsFishAudio.isSlowFreeModel(fishModel)
        ReadAloudPlayerPreCacheBridge.update(preCache, slowFree)
        source.copy(preCache = preCache, isSlowFreeFishModel = slowFree)
    }

    fun snapshot(): ReadAloudPlayerSourceState {
        val book = snapshotBook()
        val session = sessionStore.state.value
        val playback = session.playback
        return ReadAloudPlayerSourceState(
            bookUrl = book.bookUrl,
            bookName = book.bookName,
            author = book.author,
            coverPath = book.coverPath,
            sourceOrigin = book.sourceOrigin,
            chapterIndex = book.chapterIndex,
            chapterTitle = book.chapterTitle,
            chapters = persistentListOf(),
            chapterText = book.chapterText,
            textLines = book.textLines,
            chapterPosition = playback.chapterPosition,
            chapterLength = playback.chapterLength.coerceAtLeast(1),
            playbackText = playback.text,
            engineName = playback.engineName,
            speakerName = playback.characterName.ifBlank { playback.roleType.storageValue },
            isPaused = session.status != ReadAloudSessionStatus.Playing,
            speed = readAloudSettingsGateway.currentSettings.ttsSpeechRate,
            timerMinutes = session.timerMinutes,
            timerMode = readAloudSettingsGateway.currentSettings.timerMode,
            timerChapters = if (session.timerChapters > 0 || session.status != ReadAloudSessionStatus.Idle) {
                session.timerChapters
            } else {
                readAloudSettingsGateway.currentSettings.timerChapters
            },
            finishCurrentChapterAfterTimer =
                readAloudSettingsGateway.currentSettings.finishCurrentChapterAfterTimer,
            voices = persistentListOf(),
            degrade = degradeToUi(ReadAloud.bookSession.degradeState.value),
            currentVoiceName = if (readAloudSettingsGateway.currentSettings.useMultiSpeaker) {
                playback.voiceName.ifBlank { playback.engineName }
            } else {
                ""
            },
            currentEmotion = if (readAloudSettingsGateway.currentSettings.enableSpeechEmotion) {
                playback.emotion
            } else {
                ""
            },
            currentSegmentId = playback.segmentId,
            currentParagraphIndex = playback.paragraphIndex,
            enableSpeechEmotion = readAloudSettingsGateway.currentSettings.enableSpeechEmotion,
            activeEngine = (ReadAloud.bookSession.book ?: ReadBook.book)?.getTtsEngine()
                ?: readAloudSettingsGateway.currentSettings.ttsEngine,
            preCache = ReadAloud.preCacheState.value.stateFor(book.bookUrl, book.chapterIndex),
            isSlowFreeFishModel = ReadAloudPlayerPreCacheBridge.slowFreeFishModel.value,
        )
    }

    fun refresh() {
        refreshRequests.tryEmit(Unit)
    }

    private var chapterSnapshotKey: ChapterSnapshotKey? = null
    private var chapterSnapshotCache: ChapterSnapshot? = null

    private fun snapshotBook(): BookState {
        val book = ReadAloud.bookSession.book ?: ReadBook.book
        val input = if (ReadAloud.bookSession.book != null) ReadAloud.bookSession.input
            else ReadBook.readerChapterInputWindow.current
        val chapter = input?.let(::chapterSnapshot)
        return BookState(
            bookUrl = book?.bookUrl.orEmpty(),
            bookName = book?.name.orEmpty(),
            author = book?.author.orEmpty(),
            coverPath = book?.getDisplayCover(),
            sourceOrigin = book?.origin,
            chapterIndex = chapter?.chapterIndex ?: -1,
            chapterTitle = chapter?.title.orEmpty(),
            chapterText = input?.source?.semanticContent.orEmpty(),
            textLines = chapter?.textLines ?: persistentListOf(),
        )
    }

    /**
     * 章节切分与文本行派生。
     *
     * 整章切分（[ReaderReadAloudChapter.create]）和随后的逐段字符清洗都跑在主线程上，而
     * `snapshotBook()` 会被每个 TTS 进度事件（逐词回调）触发，所以这里按真正影响结果的输入
     * 记忆化：只有章节内容、标题、分页或划分方式变化时才重建。
     */
    private fun chapterSnapshot(input: ReaderChapterInput): ChapterSnapshot {
        val settings = readAloudSettingsGateway.currentSettings
        val key = ChapterSnapshotKey(
            chapterIndex = input.chapter.index,
            title = input.displayTitle,
            semanticContent = input.source.semanticContent,
            pageStarts = if (ReadAloud.bookSession.owns(input.book.bookUrl)) {
                ReadAloud.bookSession.pagination?.pageStarts.orEmpty()
            } else ReadBook.readerPagination(input.chapter.index)?.pageStarts.orEmpty(),
            // 与朗读服务同口径：「默认」在多角色关闭时落到整段，否则听书页展示的
            // 文本行会与服务实际播放的单元粒度不一致。划分只认「多角色朗读」这一个开关，
            // 「多角色分配」是正文胶囊的显示开关，不改朗读单元粒度。
            contentSplitMode = ContentSplitPolicies.resolve(
                mode = ReadAloudContentSplitMode.fromStorage(settings.contentSplitMode),
                useMultiSpeaker = settings.useMultiSpeaker,
            ),
        )
        val cached = chapterSnapshotCache
        if (cached != null && chapterSnapshotKey == key) return cached
        val chapter = ReaderReadAloudChapter.create(
            chapterIndex = key.chapterIndex,
            title = key.title,
            semanticContent = key.semanticContent,
            pageStarts = key.pageStarts,
            contentSplitMode = key.contentSplitMode,
        )
        val snapshot = ChapterSnapshot(
            chapterIndex = chapter.chapterIndex,
            title = chapter.title,
            textLines = chapter.paragraphs.mapNotNull { paragraph ->
                paragraph.text.replace(Regex("[袮祢꧁\uFFFC]"), " ").trim()
                    .takeIf(String::isNotEmpty)?.let {
                    ReadAloudTextLineUi(it, paragraph.chapterPosition)
                }
            }.toImmutableList(),
        )
        chapterSnapshotKey = key
        chapterSnapshotCache = snapshot
        return snapshot
    }

    fun togglePause() {
        when {
            !BaseReadAloudService.isRun -> if (ReadAloud.bookSession.book != null) {
                ReadAloud.play(application, chapterPosition = ReadAloud.bookSession.state.value.chapterPosition,
                    fromReader = false)
            } else ReadBook.readAloud()
            BaseReadAloudService.pause -> ReadAloud.resume(application)
            else -> ReadAloud.pause(application)
        }
    }

    /** 悬浮胶囊与播放界面的停止入口共用。 */
    fun stop() = ReadAloud.stop(application)

    fun previousParagraph() = ReadAloud.prevParagraph(application)
    fun nextParagraph() = ReadAloud.nextParagraph(application)
    fun previousChapter() = ReadAloud.previousChapter(application)
    fun nextChapter() = ReadAloud.nextChapter(application)
    fun selectChapter(index: Int) = ReadAloud.selectChapter(application, index)

    suspend fun clearTtsCache() = withContext(Dispatchers.IO) {
        TTSCacheUtils.clearTtsCache()
    }

    suspend fun setSpeed(value: Int) {
        readAloudSettingsGateway.update { it.copy(ttsSpeechRate = coerceReadAloudSpeed(value)) }
        ReadAloud.upTtsSpeechRate(application)
    }

    suspend fun setTimer(minutes: Int) {
        val timer = PlaybackTimer.normalize(minutes)
        readAloudSettingsGateway.update {
            it.copy(
                ttsTimer = timer,
                timerMode = ReadAloudTimerMode.Minute.storageValue,
                // 两种模式互斥：切到分钟模式时清掉章节配额，避免两个倒计时同时生效
                timerChapters = 0,
            )
        }
        ReadAloud.setTimer(application, timer)
    }

    /** 切换定时模式；切过去的模式若没设过值，等于关闭定时。 */
    suspend fun setTimerMode(mode: ReadAloudTimerMode) {
        readAloudSettingsGateway.update {
            it.copy(
                timerMode = mode.storageValue,
                ttsTimer = if (mode == ReadAloudTimerMode.Chapter) 0 else it.ttsTimer,
                timerChapters = if (mode == ReadAloudTimerMode.Minute) 0 else it.timerChapters,
            )
        }
        val settings = readAloudSettingsGateway.currentSettings
        ReadAloud.setTimer(
            application,
            if (mode == ReadAloudTimerMode.Minute) settings.ttsTimer else 0,
        )
        ReadAloud.setTimerChapters(
            application,
            if (mode == ReadAloudTimerMode.Chapter) settings.timerChapters else 0,
        )
    }

    /** 章节定时剩余章数；0 关闭。 */
    suspend fun setTimerChapters(chapters: Int) {
        val quota = PlaybackTimer.normalizeChapters(chapters)
        readAloudSettingsGateway.update {
            it.copy(
                timerChapters = quota,
                timerMode = ReadAloudTimerMode.Chapter.storageValue,
                ttsTimer = 0,
            )
        }
        ReadAloud.setTimerChapters(application, quota)
    }

    /** 分钟定时到点后是否读完本章再停。 */
    suspend fun setFinishCurrentChapterAfterTimer(value: Boolean) {
        readAloudSettingsGateway.update { it.copy(finishCurrentChapterAfterTimer = value) }
    }

    fun seekTo(chapterPosition: Int, chapterLength: Int) {
        val position = chapterPosition.coerceIn(0, chapterLength)
        ReadAloud.play(application, play = true, chapterPosition = position, fromReader = false)
    }

    suspend fun selectVoice(voiceId: String): Result<Unit> = voiceSelectionMutex.withLock {
        runVoiceSelection {
            val voice = voiceGateway.getVoice(voiceId) ?: error("voice not found")
            if (voice.engineType != ReadAloudVoice.ENGINE_CLOUD) error("unsupported voice engine")
            val engineValue = voice.engineSelectionJson()
            val bookUrl = currentReadingBook()?.bookUrl.orEmpty()
            if (bookUrl.isNotBlank()) {
                persistBookNarratorSelectionInTransaction(
                    bookRepository = bookRepository,
                    voiceGateway = voiceGateway,
                    bookUrl = bookUrl,
                    voiceId = voice.id,
                    engineValue = engineValue,
                )
                syncMemoryBookEngine(bookUrl, engineValue)
            }
            readAloudSettingsGateway.update { it.copy(ttsEngine = engineValue) }
        }
    }

    /**
     * 全局朗读设置页：只改全局默认旁白，不写任何单书覆盖或绑定。
     */
    suspend fun selectGlobalDefaultVoice(voiceId: String): Result<Unit> = voiceSelectionMutex.withLock {
        runVoiceSelection {
            val voice = voiceGateway.getVoice(voiceId) ?: error("voice not found")
            if (voice.engineType != ReadAloudVoice.ENGINE_CLOUD) error("unsupported voice engine")
            readAloudSettingsGateway.update {
                it.copy(ttsEngine = voice.engineSelectionJson())
            }
        }
    }

    suspend fun persistAndSelectGlobalFishVoice(
        engineId: String,
        descriptor: CloudTtsVoiceDescriptor,
    ): Result<Unit> = voiceSelectionMutex.withLock {
        runVoiceSelection {
            val voice = voiceGateway.withTransaction {
                persistFishAudioVoice(voiceGateway, engineId, descriptor)
                    ?: error("invalid fish voice")
            }
            readAloudSettingsGateway.update {
                it.copy(ttsEngine = voice.engineSelectionJson())
            }
        }
    }

    /**
     * 单书旁白音色：null/空串 = 跟随全局，清掉单书覆盖与旁白绑定；否则写入锁定绑定并同步单书引擎覆盖。
     */
    suspend fun selectBookNarratorVoice(bookUrl: String, voiceId: String?): Result<Unit> =
        voiceSelectionMutex.withLock {
            runVoiceSelection {
                if (bookUrl.isBlank()) error("blank book url")
                if (voiceId.isNullOrBlank()) {
                    persistBookFollowGlobalInTransaction(
                        bookRepository = bookRepository,
                        voiceGateway = voiceGateway,
                        bookUrl = bookUrl,
                    )
                    syncMemoryBookEngine(bookUrl, null)
                } else {
                    val voice = voiceGateway.getVoice(voiceId) ?: error("voice not found")
                    if (voice.engineType != ReadAloudVoice.ENGINE_CLOUD) {
                        error("unsupported voice engine")
                    }
                    val engineValue = voice.engineSelectionJson()
                    persistBookNarratorSelectionInTransaction(
                        bookRepository = bookRepository,
                        voiceGateway = voiceGateway,
                        bookUrl = bookUrl,
                        voiceId = voice.id,
                        engineValue = engineValue,
                    )
                    syncMemoryBookEngine(bookUrl, engineValue)
                }
            }
        }

    suspend fun persistAndSelectBookNarratorFishVoice(
        bookUrl: String,
        engineId: String,
        descriptor: CloudTtsVoiceDescriptor,
    ): Result<Unit> = voiceSelectionMutex.withLock {
        runVoiceSelection {
            if (bookUrl.isBlank()) error("blank book url")
            val voice = persistAndSelectBookFishVoiceInTransaction(
                bookRepository = bookRepository,
                voiceGateway = voiceGateway,
                bookUrl = bookUrl,
                engineId = engineId,
                descriptor = descriptor,
            )
            syncMemoryBookEngine(bookUrl, voice.engineSelectionJson())
        }
    }

    private suspend fun runVoiceSelection(block: suspend () -> Unit): Result<Unit> {
        val snapshot = captureResumeSnapshot()
        return try {
            block()
            restartPlaybackIfSourceChanged(snapshot)
            refresh()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            refresh()
            Result.failure(e)
        }
    }

    private fun currentReadingBook(): Book? = ReadAloud.bookSession.book ?: ReadBook.book

    private fun effectiveSourceKey(book: Book?): String? {
        val raw = book?.getTtsEngine()?.takeIf { it.isNotBlank() }
            ?: readAloudSettingsGateway.currentSettings.ttsEngine
        if (raw.isNullOrBlank()) return null
        val selection = GSON.fromJsonObject<ReadAloudEngineSelection>(raw).getOrNull()
            ?: return "raw:$raw"
        return "${selection.engineType.orEmpty()}:${selection.engineId.orEmpty()}:${selection.speakerId.orEmpty()}"
    }

    private fun captureResumeSnapshot(): ReadAloudResumeSnapshot {
        val session = ReadAloud.bookSession.state.value
        val book = currentReadingBook()
        val hasSession = session.book != null
        return ReadAloudResumeSnapshot(
            bookUrl = book?.bookUrl.orEmpty(),
            sessionBookUrl = session.book?.bookUrl.orEmpty(),
            sessionGeneration = session.generation,
            chapterIndex = session.chapterIndex,
            chapterPosition = resolveReadAloudResumePosition(
                sessionPosition = if (hasSession) session.chapterPosition else null,
                readerPosition = ReadBook.durChapterPos,
            ),
            wasRunning = BaseReadAloudService.isRun && !BaseReadAloudService.pause,
            sourceKey = effectiveSourceKey(book),
        )
    }

    private suspend fun restartPlaybackIfSourceChanged(snapshot: ReadAloudResumeSnapshot) {
        val afterBook = currentReadingBook() ?: return
        val afterSession = ReadAloud.bookSession.state.value
        val afterBookUrl = afterBook.bookUrl
        val afterKey = effectiveSourceKey(afterBook)
        val shouldRestart = shouldRestartReadAloudPlayback(
            snapshot = snapshot,
            afterWasRunning = BaseReadAloudService.isRun && !BaseReadAloudService.pause,
            afterBookUrl = afterBookUrl,
            afterSessionBookUrl = afterSession.book?.bookUrl.orEmpty(),
            afterSessionGeneration = afterSession.generation,
            afterChapterIndex = afterSession.chapterIndex,
            afterSourceKey = afterKey,
        )
        if (shouldRestart) {
            ReadAloud.upReadAloudClass()
            ReadAloud.play(
                application,
                play = true,
                chapterPosition = snapshot.chapterPosition,
                fromReader = false,
            )
        } else if (snapshot.sourceKey != afterKey) {
            // 暂停态/已切书或切章：不 stop 当前服务，只刷新下次起播使用的类。
            ReadAloud.refreshReadAloudClass()
        }
    }

    private fun syncMemoryBookEngine(bookUrl: String, engineValue: String?) {
        ReadAloud.bookSession.book?.takeIf { it.bookUrl == bookUrl }?.setTtsEngine(engineValue)
        ReadBook.book?.takeIf { it.bookUrl == bookUrl }?.setTtsEngine(engineValue)
    }

    private fun mapVoiceItems(
        voicesList: List<ReadAloudVoice>,
        bindings: List<BookVoiceBinding>,
        currentEngine: String?,
    ): ImmutableList<ReadAloudVoiceItemUi> {
        val narratorBinding = bindings.firstOrNull {
            it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
                    it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
        }
        // 引擎级条目（speakerId 为空）保存了引擎自己的显示名：HTTP 源导入的音色行只有
        // 类型标签，用它才能在音色列表和引擎分组里显示源名称。
        val engineDisplayNames = voicesList
            .filter { it.speakerId.isBlank() && it.displayName.isNotBlank() }
            .associate { voice -> (voice.engineType to voice.engineId) to voice.displayName }
        return voicesList.filter { it.enabled && it.available && !it.excluded }.map { voice ->
            ReadAloudVoiceItemUi(
                id = voice.id,
                name = voice.displayName.ifBlank { voice.speakerId },
                engineType = voice.engineType,
                engineId = voice.engineId,
                engineName = engineDisplayNames[voice.engineType to voice.engineId]
                    ?: engineTypeLabel(voice.engineType),
                isSelected = isReadAloudVoiceSelected(
                    voice = voice,
                    narratorVoiceId = narratorBinding?.voiceId,
                    currentEngine = currentEngine,
                ),
                isEngineDefault = voice.speakerId.isBlank(),
            )
        }.toImmutableList()
    }

    private fun degradeToUi(state: ReadAloudDegradeState): ReadAloudDegradeUi =
        ReadAloudDegradeUi(
            hasAiDegrade = state.hasAiDegrade,
            aiReason = if (state.hasAiDegrade) state.aiReason.storageValue else "",
            aiDetail = state.aiDetail,
            aiChapterIndex = state.aiChapterIndex,
            hasVoiceFallback = state.hasVoiceFallback,
            voiceFallbackNames = state.voiceFallbacks
                .mapNotNull { notice ->
                    notice.fallbackName.takeIf { it.isNotBlank() } ?: notice.characterId
                }
                .distinct()
                .toImmutableList(),
        )

    private fun engineTypeLabel(engineType: String): String = when (engineType) {
        ReadAloudVoice.ENGINE_CLOUD -> "云端 TTS"
        else -> engineType
    }

    private companion object {
        val EVENT_KEYS = listOf(
            EventBus.UPDATE_READ_ACTION_BAR,
            EventBus.SOURCE_CHANGED,
            EventBus.ALOUD_STATE,
            EventBus.TTS_PROGRESS,
        )
    }

    private data class BookState(
        val bookUrl: String,
        val bookName: String,
        val author: String,
        val coverPath: String?,
        val sourceOrigin: String?,
        val chapterIndex: Int,
        val chapterTitle: String,
        val chapterText: String,
        val textLines: ImmutableList<ReadAloudTextLineUi>,
    )

    /** 影响章节切分结果的输入；任一项变化都需要重建 [ChapterSnapshot]。 */
    private data class ChapterSnapshotKey(
        val chapterIndex: Int,
        val title: String,
        val semanticContent: String,
        val pageStarts: List<Int>,
        val contentSplitMode: ReadAloudContentSplitMode,
    )

    /** 听书页展示需要的章节派生结果。 */
    private data class ChapterSnapshot(
        val chapterIndex: Int,
        val title: String,
        val textLines: ImmutableList<ReadAloudTextLineUi>,
    )
}

data class ReadAloudChapterSourceState(
    val index: Int,
    val title: String,
    val isVolume: Boolean,
    val tocLevel: Int,
)

data class ReadAloudPlayerSourceState(
    val bookUrl: String,
    val bookName: String,
    val author: String,
    val coverPath: String?,
    val sourceOrigin: String?,
    val chapterIndex: Int,
    val chapterTitle: String,
    val chapters: ImmutableList<ReadAloudChapterSourceState>,
    val chapterText: String,
    val textLines: ImmutableList<ReadAloudTextLineUi>,
    val chapterPosition: Int,
    val chapterLength: Int,
    val playbackText: String,
    val engineName: String,
    val speakerName: String,
    val isPaused: Boolean,
    val speed: Int,
    val timerMinutes: Int,
    val timerMode: String,
    val timerChapters: Int,
    val finishCurrentChapterAfterTimer: Boolean,
    val voices: ImmutableList<ReadAloudVoiceItemUi> = persistentListOf(),
    val degrade: ReadAloudDegradeUi = ReadAloudDegradeUi(),
    val currentVoiceName: String = "",
    val currentEmotion: String = "",
    val currentSegmentId: String = "",
    val currentParagraphIndex: Int = -1,
    val enableSpeechEmotion: Boolean = true,
    /** 当前朗读声源配置（与 `ReadAloud.ttsEngine` / 书籍覆盖同口径）。 */
    val activeEngine: String? = null,
    val preCache: ChapterPreCacheState = ChapterPreCacheState(),
    val isSlowFreeFishModel: Boolean = false,
)

/** 语速调节范围，与经典朗读控制（ReadAloudScreen 的 valueRange = 0f..80f）保持一致。 */
internal const val READ_ALOUD_SPEED_MIN = 0
internal const val READ_ALOUD_SPEED_MAX = 80

internal fun coerceReadAloudSpeed(value: Int): Int =
    value.coerceIn(READ_ALOUD_SPEED_MIN, READ_ALOUD_SPEED_MAX)

/** 语速显示文本，如 5 -> "1.0"、10 -> "1.5"、15 -> "2.0"，与 TTS 实际播放倍率 (speed + 5) / 10 一致。 */
internal fun formatReadAloudSpeedLabel(speed: Int): String {
    val display = (speed + 5) / 10f
    return if (display == display.roundToInt().toFloat()) {
        "${display.roundToInt()}.0"
    } else {
        String.format(java.util.Locale.ROOT, "%.1f", display)
    }
}

/**
 * 一条音色是否代表当前选择。
 *
 * - [narratorVoiceId] 非空时以人物绑定为准，这是唯一能精确到 speaker 的信息。
 * - 云端音色按 speaker 精确匹配；引擎级条目（speaker 为空）不再连带命中全部音色。
 */
internal fun isReadAloudVoiceSelected(
    voice: ReadAloudVoice,
    narratorVoiceId: String?,
    currentEngine: String?,
): Boolean = when {
    narratorVoiceId != null -> narratorVoiceId == voice.id
    voice.engineType == ReadAloudVoice.ENGINE_CLOUD ->
        GSON.fromJsonObject<ReadAloudEngineSelection>(currentEngine).getOrNull()?.let {
            it.engineType == voice.engineType && it.engineId == voice.engineId &&
                    it.speakerId == voice.speakerId
        } == true
    else -> false
}

/**
 * 当前朗读声源实际使用的 Fish 模型；声源不是 Fish Audio 云端引擎时不返回模型。
 *
 * 以前取引擎表里首个 Fish 引擎，用户在系统 TTS / HTTP 源 / 其他云引擎时也会被误弹
 * 「Fish 慢速免费模型」提示条，或建了多个 Fish 引擎时按错误那个的模型判断。
 */
internal fun activeFishAudioModel(
    activeEngine: String?,
    engines: List<CloudTtsEngine>,
): String {
    val selection = GSON.fromJsonObject<ReadAloudEngineSelection>(activeEngine).getOrNull()
        ?.takeIf { it.engineType == ReadAloudVoice.ENGINE_CLOUD }
        ?: return ""
    val engine = engines.firstOrNull { it.id == selection.engineId } ?: return ""
    if (engine.provider != CloudTtsProviderType.FishAudio) return ""
    return engine.model.trim()
}

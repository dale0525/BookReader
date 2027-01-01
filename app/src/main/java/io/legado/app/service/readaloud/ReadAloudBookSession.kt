package io.legado.app.service.readaloud

import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.readRecord.ReadRecordSession
import io.legado.app.data.repository.ReadRecordRepository
import io.legado.app.data.repository.HighlightRuleRepository
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.ui.config.readConfig.ReadConfig
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.feature.reader.core.navigation.ReaderChapterPaginationSnapshot
import io.legado.app.feature.reader.core.navigation.ReaderPageNavigator
import io.legado.app.feature.reader.core.source.ReaderChapterSourceParser
import io.legado.app.feature.reader.legacy.LegacyReaderChapterPaginationResult
import io.legado.app.feature.reader.legacy.LegacyReaderChapterPaginator
import io.legado.app.feature.reader.legacy.LegacyReaderPageDecorationFactory
import io.legado.app.feature.reader.platform.AndroidReaderHtmlSemanticTextResolver
import io.legado.app.help.AppWebDav
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isLocalManga
import io.legado.app.help.globalExecutor
import io.legado.app.model.ReadBook
import io.legado.app.model.SourceCallBack
import io.legado.app.model.ReaderPaginationEnvironment
import io.legado.app.model.cache.CacheDownloadRepository
import io.legado.app.model.reader.ReaderChapterInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import splitties.init.appCtx

/** Android playback owns its book and chapter even while the reader displays another book. */
class ReadAloudBookSession : KoinComponent {
    data class Snapshot(
        val book: Book? = null,
        val bookSource: BookSource? = null,
        val chapterIndex: Int = -1,
        val chapterPosition: Int = 0,
        val input: ReaderChapterInput? = null,
        val pagination: ReaderChapterPaginationSnapshot? = null,
        val environment: ReaderPaginationEnvironment? = null,
        val generation: Long = 0,
        val titleMode: Int = 0,
        val paragraphIndent: String = "",
        val textFullJustify: Boolean = false,
        val styleName: String = "",
        val headerExtentPx: Float = 0f,
        val footerExtentPx: Float = 0f,
    )

    private val _state = MutableStateFlow(Snapshot())
    val state = _state.asStateFlow()
    val book get() = _state.value.book
    val chapterIndex get() = _state.value.chapterIndex
    val input get() = _state.value.input
    val pagination get() = _state.value.pagination
    private val readSettings: ReadSettingsGateway by inject()
    private val otherSettings: OtherSettingsGateway by inject()
    private val readRecords: ReadRecordRepository by inject()
    private val readAloudSettings: ReadAloudSettingsGateway by inject()
    private val prepareSpeechPlanUseCase: PrepareChapterSpeechPlanUseCase by inject()
    private var lastSavedAt = 0L
    private var lastSavedChapterIndex = -1
    private var readRecord: ReadRecordSession? = null
    private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 只读降级状态通道：服务写入，播放器 UI 只读（零视图渲染）。 */
    private val _degradeState = MutableStateFlow(ReadAloudDegradeState())
    val degradeState = _degradeState.asStateFlow()

    /** 下一章异步限流预分析：串行一张许可，切书/切章时取消。 */
    private val preAnalysisScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preAnalysisSemaphore = Semaphore(1)
    private var preAnalysisJob: Job? = null
    private var preAnalysisKey: String? = null

    init {
        // 关闭多角色朗读时必须立即取消在途/过期的下一章 AI 预分析，避免继续消耗 AI 配额。
        preAnalysisScope.launch {
            try {
                readAloudSettings.settings.collect { settings ->
                    if (!settings.useMultiSpeaker) cancelPreAnalysis()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("监听朗读设置失败", e)
            }
        }
    }

    fun owns(bookUrl: String?): Boolean = bookUrl != null && bookUrl == book?.bookUrl

    @Synchronized
    fun adopt(request: Snapshot) {
        finishReadTime()
        cancelPreAnalysis()
        _state.value = request.copy(book = request.book?.copy(), generation = _state.value.generation + 1)
        _degradeState.value = ReadAloudDegradeState()
        lastSavedAt = 0L
        lastSavedChapterIndex = request.book?.durChapterIndex ?: -1
    }

    @Synchronized
    fun selectChapter(index: Int) {
        cancelPreAnalysis()
        val current = _state.value
        _state.value = current.copy(
            chapterIndex = index, chapterPosition = 0,
            input = current.input?.takeIf { it.chapter.index == index },
            pagination = current.pagination?.takeIf { it.chapterIndex == index },
            generation = current.generation + 1,
        )
        _degradeState.value = ReadAloudDegradeState()
    }

    /** 停止播放：递增代际使在途预分析/准备全部过期，并取消协程、清理降级状态。 */
    @Synchronized
    fun invalidatePlayback() {
        cancelPreAnalysis()
        _state.value = _state.value.copy(generation = _state.value.generation + 1)
        _degradeState.value = ReadAloudDegradeState()
    }

    fun isLiveChapter(bookUrl: String, chapterIndex: Int): Boolean {
        val current = _state.value
        return bookUrl.isNotBlank() && current.book?.bookUrl == bookUrl &&
            current.chapterIndex == chapterIndex
    }

    fun currentGeneration(): Long = _state.value.generation

    private fun isExpectationLive(
        expectedGeneration: Long?,
        bookUrl: String?,
        chapterIndex: Int?,
    ): Boolean {
        val current = _state.value
        if (expectedGeneration != null && current.generation != expectedGeneration) return false
        if (bookUrl != null && current.book?.bookUrl != bookUrl) return false
        if (chapterIndex != null && current.chapterIndex != chapterIndex) return false
        return true
    }

    /** 开始准备新一章时重置降级状态（保留 [chapterIndex] 便于提示定位）；过期代际忽略。 */
    @Synchronized
    fun resetDegrade(
        chapterIndex: Int = -1,
        expectedGeneration: Long? = null,
        bookUrl: String? = null,
    ) {
        if (!isExpectationLive(expectedGeneration, bookUrl, null)) return
        _degradeState.value = ReadAloudDegradeState(aiChapterIndex = chapterIndex)
    }

    /** AI 分析降级/恢复（未配置/失败/超时/None）：过期代际或非活跃章节忽略。 */
    @Synchronized
    fun reportAiDegrade(
        state: ReadAloudDegradeState,
        expectedGeneration: Long? = null,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
    ) {
        if (!isExpectationLive(expectedGeneration, bookUrl, chapterIndex)) return
        _degradeState.value = _degradeState.value.withAi(
            reason = state.aiReason,
            detail = state.aiDetail,
            chapterIndex = state.aiChapterIndex,
        )
    }

    /** 音色回退（角色绑定音色失效/禁用后的固定降级链结果）：去重后写入只读通道。 */
    @Synchronized
    fun reportVoiceFallback(
        notice: ReadAloudDegradeState.VoiceFallbackNotice,
        expectedGeneration: Long? = null,
        bookUrl: String? = null,
        chapterIndex: Int? = null,
    ) {
        if (!isExpectationLive(expectedGeneration, bookUrl, chapterIndex)) return
        val current = _degradeState.value
        val merged = (current.voiceFallbacks + notice)
            .distinctBy { it.characterId to it.fallbackVoiceId }
        _degradeState.value = current.copy(voiceFallbacks = merged)
    }

    @Synchronized
    fun clearVoiceFallbacks() {
        _degradeState.value = _degradeState.value.copy(voiceFallbacks = emptyList())
    }

    /** 切书/切章/停止时取消尚未完成的下一章预分析并丢弃过期结果。 */
    @Synchronized
    fun cancelPreAnalysis() {
        preAnalysisJob?.cancel()
        preAnalysisJob = null
        preAnalysisKey = null
    }

    /** Reuse visible pagination only when both book and chapter belong to playback. */
    @Synchronized
    fun syncReaderInput() {
        val current = _state.value
        if (!owns(ReadBook.book?.bookUrl) || current.chapterIndex != ReadBook.durChapterIndex) return
        val input = ReadBook.readerChapterInputFor(current.chapterIndex) ?: return
        if (input.book.bookUrl != current.book?.bookUrl) return
        val pagination = ReadBook.readerPagination(current.chapterIndex) ?: return
        _state.value = current.copy(input = input, pagination = pagination,
            environment = ReadBook.paginationEnvironment ?: current.environment,
            titleMode = ReadBookConfig.titleMode, paragraphIndent = ReadBookConfig.paragraphIndent,
            textFullJustify = ReadBookConfig.textFullJustify, styleName = ReadBookConfig.durConfig.name,
            headerExtentPx = LegacyReaderPageDecorationFactory.headerExtentPx(),
            footerExtentPx = LegacyReaderPageDecorationFactory.footerExtentPx())
    }

    suspend fun prepareChapter(): Snapshot = withContext(Dispatchers.IO) {
        val request = _state.value
        val prepared = prepareChapter(request)
        requireNotNull(prepared.pagination) { "朗读分页环境未就绪" }
        currentCoroutineContext().ensureActive()
        synchronized(this@ReadAloudBookSession) {
            if (_state.value.generation != request.generation) throw CancellationException("朗读请求已替换")
            _state.value = _state.value.copy(input = prepared.input, pagination = prepared.pagination)
            _state.value
        }
    }

    /** 按捕获的输入独立准备章节，离线下载其他章节时不改变正在播放的会话。 */
    suspend fun prepareChapter(request: Snapshot, cachedContent: String? = null): Snapshot = withContext(Dispatchers.IO) {
        if (request.input != null && request.pagination != null) return@withContext request
        val book = requireNotNull(request.book) { "没有朗读书籍" }
        if (book.isLocalManga) {
            throw NoStackTraceException(appCtx.getString(R.string.local_manga_requires_reader))
        }
        val chapter = request.input?.chapter ?: requireNotNull(appDb.bookChapterDao.getChapter(book.bookUrl, request.chapterIndex)) {
            "朗读章节不存在"
        }
        val input = request.input ?: run {
            val content = cachedContent ?: BookHelp.getContent(book, chapter)
                ?: CacheDownloadRepository().downloadContentAwait(
                    requireNotNull(request.bookSource) { "没有书源" }, book, chapter,
                )
            val processor = ContentProcessor.get(book.name, book.origin)
            val displayTitle = chapter.getDisplayTitle(
                processor.getTitleReplaceRules(),
                book.getUseReplaceRule(otherSettings.currentSettings.replaceEnableDefault),
                chineseConverterType = readSettings.currentSettings.chineseConverterType,
            )
            val processed = processor.getContent(book, chapter, content, includeTitle = false,
                paragraphIndent = request.paragraphIndent, includePresentation = true)
            val source = ReaderChapterSourceParser.parse(
                chapterIndex = chapter.index, title = displayTitle, paragraphs = processed.textList,
                localPresentation = processed.presentation,
                includeTitle = false, adaptSpecialStyle = readSettings.currentSettings.adaptSpecialStyle,
                htmlSemanticTextResolver = AndroidReaderHtmlSemanticTextResolver,
            )
            ReaderChapterInput(
                book, request.bookSource, chapter, displayTitle, processed, source,
                processed.hashCode(), processed.effectiveContentProcesses.hashCode(), source.hashCode(),
                request.bookSource.hashCode(), 0,
            )
        }
        val environment = request.environment ?: return@withContext request.copy(input = input)
        val result = LegacyReaderChapterPaginator.paginate(
            book = book, bookSource = request.bookSource, chapter = chapter, displayTitle = input.displayTitle,
            content = input.content, source = input.source, revision = request.generation,
            viewportWidthPx = environment.widthPx, viewportHeightPx = environment.heightPx,
            contentPaddingLeftPx = environment.contentPaddingLeftPx,
            contentPaddingTopPx = environment.contentPaddingTopPx,
            contentPaddingRightPx = environment.contentPaddingRightPx,
            contentPaddingBottomPx = environment.contentPaddingBottomPx,
            paginationStyle = environment.style,
            highlightRules = HighlightRuleRepository().loadEnabled(request.styleName),
            titleMode = request.titleMode, paragraphIndent = request.paragraphIndent,
            textFullJustify = request.textFullJustify,
            headerExtentPx = request.headerExtentPx, footerExtentPx = request.footerExtentPx,
        )
        val pages = when (result) {
            is LegacyReaderChapterPaginationResult.Success -> result.pages
            is LegacyReaderChapterPaginationResult.Unsupported -> error("朗读分页失败: ${result.reason}")
        }
        check(pages.isNotEmpty()) { "朗读分页为空" }
        val pagination = ReaderChapterPaginationSnapshot(
            chapter.index, pages.map(ReaderPageNavigator::pageStart), input.source.semanticContent.length,
            request.generation,
        )
        currentCoroutineContext().ensureActive()
        request.copy(input = input, pagination = pagination)
    }

    /**
     * 下一章异步、限流、去重预分析。
     *
     * 只在配置了 AI 分析（[analysisMode] != Rule）时触发；不阻塞当前章首播；
     * 同一章节/同一配置只跑一次，切书/切章/停止时 [cancelPreAnalysis] 会取消并丢弃过期结果。
     * 只读**已落盘**正文，不为了预分析触发下载。
     */
    fun scheduleNextChapterPreAnalysis(
        book: Book,
        currentChapterIndex: Int,
        analysisMode: SpeechAnalysisMode,
        reasoningLevel: AiReasoningLevel?,
        policy: ContentSplitPolicy,
        enableSpeechEmotion: Boolean,
        expectedGeneration: Long? = null,
        bookUrl: String? = null,
    ) {
        if (analysisMode == SpeechAnalysisMode.Rule) return
        if (!isMultiSpeakerEnabled()) {
            cancelPreAnalysis()
            return
        }
        if (book.bookUrl.isBlank()) return
        // 只在当前活跃代际/书籍/章节确实是这本书这一章时触发，离线预下载等非播放场景不污染播放状态
        val generation = _state.value.generation
        if (expectedGeneration != null && expectedGeneration != generation) return
        if (!isExpectationLive(expectedGeneration, bookUrl ?: book.bookUrl, currentChapterIndex)) return
        val nextIndex = currentChapterIndex + 1
        val key = listOf(
            book.bookUrl, nextIndex, analysisMode.storageValue,
            reasoningLevel?.name ?: "preset", policy.identifier, enableSpeechEmotion, generation,
        ).joinToString(":")
        synchronized(this) {
            if (!isExpectationLive(expectedGeneration, bookUrl ?: book.bookUrl, currentChapterIndex)) return
            if (preAnalysisKey == key && preAnalysisJob?.isActive == true) return
            preAnalysisJob?.cancel()
            preAnalysisKey = key
            val request = _state.value.copy(
                chapterIndex = nextIndex,
                chapterPosition = 0,
                input = null,
                pagination = null,
            )
            preAnalysisJob = preAnalysisScope.launch {
                preAnalysisSemaphore.withPermit {
                    runCatching {
                        runPreAnalysis(
                            request, nextIndex, analysisMode, reasoningLevel, policy,
                            enableSpeechEmotion, generation, book.bookUrl,
                        )
                    }.onFailure {
                        if (it is CancellationException) throw it
                        // 不再直接打印原始异常/正文，避免日志泄漏正文或鉴权信息
                        AppLog.put("下一章朗读预分析失败")
                    }
                }
            }
        }
    }

    private suspend fun runPreAnalysis(
        request: Snapshot,
        nextIndex: Int,
        analysisMode: SpeechAnalysisMode,
        reasoningLevel: AiReasoningLevel?,
        policy: ContentSplitPolicy,
        enableSpeechEmotion: Boolean,
        generation: Long,
        bookUrl: String,
    ) {
        if (!isExpectationLive(generation, bookUrl, null)) return
        if (!isMultiSpeakerEnabled()) return
        val book = request.book ?: return
        val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, nextIndex) ?: return
        // 仅读已落盘正文；没下载就放弃这次预分析，绝不触发下载
        val cached = BookHelp.getContent(book, chapter) ?: return
        val prepared = prepareChapter(request, cachedContent = cached)
        val input = prepared.input ?: return
        val pagination = prepared.pagination ?: return
        currentCoroutineContext().ensureActive()
        if (!isExpectationLive(generation, bookUrl, null)) return
        val splitMode = resolvePreAnalysisSplitMode()
        val chapterReadAloud = ReaderReadAloudChapter.create(
            chapterIndex = input.chapter.index,
            title = input.displayTitle,
            semanticContent = input.source.semanticContent,
            pageStarts = pagination.pageStarts,
            contentSplitMode = splitMode,
        )
        val paragraphs: List<CanonicalSpeechParagraph> = chapterReadAloud.canonicalSpeechParagraphs(
            splitByPage = false,
            policy = policy,
        )
        if (paragraphs.isEmpty()) return
        if (!isExpectationLive(generation, bookUrl, null)) return
        if (!isMultiSpeakerEnabled()) return
        prepareSpeechPlanUseCase.preAnalyzeChapter(
            bookUrl = book.bookUrl,
            chapterIndex = nextIndex,
            paragraphs = paragraphs,
            analysisMode = analysisMode,
            analysisReasoningLevel = reasoningLevel,
            policy = policy,
            enableSpeechEmotion = enableSpeechEmotion,
        )
    }

    private fun isMultiSpeakerEnabled(): Boolean =
        runCatching { readAloudSettings.currentSettings.useMultiSpeaker }
            .getOrElse { ReadConfig.useMultiSpeaker }

    private fun resolvePreAnalysisSplitMode(): ReadAloudContentSplitMode =
        ContentSplitPolicies.resolve(
            ReadAloudContentSplitMode.fromStorage(ReadConfig.contentSplitMode),
            ReadConfig.useMultiSpeaker,
        )

    @Synchronized
    fun updateProgress(position: Int, forceSave: Boolean = false, expectedChapterIndex: Int = chapterIndex) {
        val current = _state.value
        if (current.chapterIndex != expectedChapterIndex) return
        val book = current.book ?: return
        val now = System.currentTimeMillis()
        val updated = book.copy(
            durChapterIndex = current.chapterIndex, durChapterPos = position.coerceAtLeast(0),
            durChapterTitle = current.input?.displayTitle ?: book.durChapterTitle,
            durChapterTime = now,
        )
        _state.value = current.copy(book = updated, chapterPosition = updated.durChapterPos)
        if (owns(ReadBook.book?.bookUrl) && ReadBook.isUiActive) {
            lastSavedChapterIndex = current.chapterIndex
            return
        }
        if (!forceSave && now - lastSavedAt < 1000L) return
        lastSavedAt = now
        val chapterChanged = lastSavedChapterIndex != current.chapterIndex
        lastSavedChapterIndex = current.chapterIndex
        // Narrow update: playback must not overwrite book settings changed in another screen.
        globalExecutor.execute {
            runCatching {
                appDb.bookDao.upReadAloudProgress(updated.bookUrl, updated.durChapterIndex,
                    updated.durChapterPos, updated.durChapterTitle, updated.durChapterTime)
                if (chapterChanged) {
                    current.input?.chapter?.let { chapter ->
                        SourceCallBack.callBackBook(SourceCallBack.SAVE_READ, current.bookSource, updated, chapter)
                    }
                }
            }.onFailure { AppLog.put("保存朗读进度失败", it) }
        }
    }

    fun uploadProgress() {
        val book = book ?: return
        persistenceScope.launch {
            AppWebDav.uploadBookProgress(book) { ReadBook.onProgressUploaded(book) }
        }
    }

    @Synchronized
    fun upReadTime() {
        val book = book ?: return
        if (owns(ReadBook.book?.bookUrl) && ReadBook.isUiActive) {
            finishReadTime()
            ReadBook.upReadTime()
            return
        }
        val now = System.currentTimeMillis()
        val record = readRecord ?: ReadRecordSession(
            bookUrl = book.bookUrl, bookName = book.name, bookAuthor = book.author,
            startTime = now, endTime = now, words = chapterIndex.toLong(),
        )
        readRecord = record.copy(endTime = now, words = chapterIndex.toLong())
        if (now - record.startTime >= 120_000L) finishReadTime()
    }

    @Synchronized
    fun finishReadTime() {
        val record = readRecord ?: return
        readRecord = null
        if (record.endTime - record.startTime < 10_000L) return
        persistenceScope.launch {
            runCatching { readRecords.saveReadSession(record) }
                .onFailure { AppLog.put("保存朗读时长失败", it) }
        }
    }

    companion object {
        fun captureReader(): Snapshot? {
            val book = ReadBook.book?.copy() ?: return null
            val index = ReadBook.durChapterIndex
            return Snapshot(
                book = book, bookSource = ReadBook.bookSource, chapterIndex = index,
                chapterPosition = ReadBook.durChapterPos,
                input = ReadBook.readerChapterInputFor(index),
                pagination = ReadBook.readerPagination(index),
                environment = ReadBook.paginationEnvironment,
                titleMode = ReadBookConfig.titleMode,
                paragraphIndent = ReadBookConfig.paragraphIndent,
                textFullJustify = ReadBookConfig.textFullJustify,
                styleName = ReadBookConfig.durConfig.name,
                headerExtentPx = LegacyReaderPageDecorationFactory.headerExtentPx(),
                footerExtentPx = LegacyReaderPageDecorationFactory.footerExtentPx(),
            )
        }
    }
}

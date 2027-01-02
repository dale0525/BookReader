package io.legado.app.ui.book.readaloud.preview

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.repository.BookRepository
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechAiDegradeReason
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.usecase.resolveEffectiveSpeechAnalysisMode
import io.legado.app.domain.model.readaloud.mergeSmartSpeechUnits
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.domain.usecase.RefineSpeechWithAiUseCase
import io.legado.app.domain.usecase.SaveLockedSpeechSegmentUseCase
import io.legado.app.domain.usecase.ruleResolverVersion
import io.legado.app.feature.reader.core.cast.CastMarkers
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.feature.reader.core.source.ReaderChapterSourceParser
import io.legado.app.feature.reader.platform.AndroidReaderHtmlSemanticTextResolver
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.readaloud.cast.VoiceAudition
import io.legado.app.help.readaloud.playback.CloudTtsAudioSynthesizer
import io.legado.app.help.readaloud.playback.PreviewAudioPlayer
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private data class LoadedChapter(
    val displayTitle: String,
    val paragraphs: List<CanonicalSpeechParagraph>,
    val policy: ContentSplitPolicy,
    val settings: ReadAloudSettings,
    val chapterText: String = "",
)

private data class SegmentRangeKey(
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
)

private data class PreparedChapter(
    val loaded: LoadedChapter,
    val segments: List<SpeechPreviewSegmentUi>,
    val mergeGroups: ImmutableList<SpeechPreviewMergeGroupUi>,
    val characters: ImmutableList<SpeechPreviewCharacterUi>,
    val bindings: Map<Pair<String, String>, BookVoiceBinding>,
    val voices: Map<String, ReadAloudVoice>,
    val degrade: ReadAloudDegradeState?,
    val aiResolverVersion: String?,
)

internal fun buildPreviewMergeGroupsForMode(
    mode: ReadAloudContentSplitMode,
    plan: List<SpeechPlanItem>,
    chapterText: String?,
): ImmutableList<SpeechPreviewMergeGroupUi> {
    if (mode != ReadAloudContentSplitMode.SmartMerge) return persistentListOf()
    return mergeSmartSpeechUnits(items = plan, chapterText = chapterText).map { item ->
        SpeechPreviewMergeGroupUi(
            id = item.segment.id,
            segmentIds = item.sourceSegmentIds.toImmutableList(),
            text = CastMarkers.strip(item.segment.text),
        )
    }.toImmutableList()
}

internal fun shouldAnalyzeInitialSpeechPreview(
    mode: SpeechAnalysisMode,
    hasCachedAiAnalysis: Boolean,
): Boolean = mode != SpeechAnalysisMode.Rule && !hasCachedAiAnalysis

class ChapterSpeechPreviewViewModel(
    private val bookUrl: String,
    private val chapterIndex: Int,
    initialSegmentId: String? = null,
    initialParagraphIndex: Int? = null,
    private val application: Application,
    private val bookRepository: BookRepository,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
    private val chapterSpeechGateway: ChapterSpeechGateway,
    private val prepareChapterSpeechPlan: PrepareChapterSpeechPlanUseCase,
    private val refineSpeechWithAi: RefineSpeechWithAiUseCase,
    private val saveLockedSpeechSegment: SaveLockedSpeechSegmentUseCase,
    private val readAloudSettingsGateway: ReadAloudSettingsGateway,
    private val readAloudVoiceGateway: ReadAloudVoiceGateway,
    private val readSettingsGateway: ReadSettingsGateway,
    private val otherSettingsGateway: OtherSettingsGateway,
    private val cloudTtsEngineGateway: CloudTtsEngineGateway,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ChapterSpeechPreviewUiState(
            initialSegmentId = initialSegmentId,
            initialParagraphIndex = initialParagraphIndex,
        )
    )
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<ChapterSpeechPreviewEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private var loadedChapter: LoadedChapter? = null
    private var activeAiResolverVersion: String? = null
    private var activeBindings: Map<Pair<String, String>, BookVoiceBinding> = emptyMap()
    private var activeVoices: Map<String, ReadAloudVoice> = emptyMap()

    private var loadJob: Job? = null
    private var analysisJob: Job? = null
    private var auditionJob: Job? = null
    private var lastAuditionFile: File? = null
    private var previewPlayer: PreviewAudioPlayer? = null
    private val cloudTtsAudioSynthesizer by lazy {
        CloudTtsAudioSynthesizer(cloudTtsEngineGateway)
    }

    init {
        startInitialLoad()
        viewModelScope.launch {
            readAloudSettingsGateway.settings.collect { settings ->
                _uiState.update { it.copy(enableSpeechEmotion = settings.enableSpeechEmotion) }
            }
        }
        viewModelScope.launch {
            // 自动发现新角色与自动选角写入后，即时刷新当前预览的角色/音色快照。
            combine(
                bookKnowledgeGateway.observeCharacterProfiles(bookUrl),
                readAloudVoiceGateway.observeVoices(),
                readAloudVoiceGateway.observeBindings(bookUrl),
            ) { _, _, _ -> Unit }
                .drop(1)
                .collect {
                    val loaded = loadedChapter ?: return@collect
                    withContext(Dispatchers.IO) { refreshSegmentsFromCache(loaded) }
                }
        }
        viewModelScope.launch {
            ReadAloud.preCacheState.collect { state ->
                _uiState.update {
                    it.copy(preCache = state.stateFor(bookUrl, chapterIndex))
                }
            }
        }
        viewModelScope.launch {
            ReadAloud.probeChapterCache(application, bookUrl, chapterIndex)
        }
    }

    fun onIntent(intent: ChapterSpeechPreviewIntent) {
        when (intent) {
            ChapterSpeechPreviewIntent.RetryLoad -> startInitialLoad()
            ChapterSpeechPreviewIntent.ReanalyzeWithAi,
            ChapterSpeechPreviewIntent.RetryAiAnalysis -> onReanalyzeWithAi()

            ChapterSpeechPreviewIntent.OpenSettings ->
                _effects.tryEmit(ChapterSpeechPreviewEffect.OpenSettings)

            is ChapterSpeechPreviewIntent.SelectFilter ->
                _uiState.update { it.copy(filter = intent.filter) }

            is ChapterSpeechPreviewIntent.OpenSegmentEditor -> onOpenSegmentEditor(intent.segmentId)
            ChapterSpeechPreviewIntent.DismissSegmentEditor ->
                _uiState.update { it.copy(editing = null) }

            is ChapterSpeechPreviewIntent.SelectSpeaker -> selectSpeaker(intent)
            is ChapterSpeechPreviewIntent.SelectEmotion -> selectEmotion(intent.emotion)
            is ChapterSpeechPreviewIntent.CreateCharacter -> createCharacter(intent.name)
            ChapterSpeechPreviewIntent.SaveSegmentEdit -> onSaveSegmentEdit()
            is ChapterSpeechPreviewIntent.ToggleAudition -> onToggleAudition(intent.segmentId)
            is ChapterSpeechPreviewIntent.ReadFromSegment -> {
                val segment = _uiState.value.segments.firstOrNull { it.id == intent.segmentId }
                    ?: return
                stopAuditionInternal()
                _effects.tryEmit(
                    ChapterSpeechPreviewEffect.StartReadAloud(
                        chapterIndex = chapterIndex,
                        chapterPosition = segment.chapterPosition,
                    )
                )
            }
            ChapterSpeechPreviewIntent.PreCacheChapter ->
                ReadAloud.preCacheChapter(
                    application,
                    bookUrl,
                    chapterIndex,
                    touchChapterAccess = true,
                )
            ChapterSpeechPreviewIntent.CancelPreCacheChapter ->
                ReadAloud.cancelPreCacheChapter(application)
            ChapterSpeechPreviewIntent.ClearChapterCache ->
                ReadAloud.clearChapterCache(application, bookUrl, chapterIndex)
        }
    }

    private fun startInitialLoad() {
        loadJob?.cancel()
        analysisJob?.cancel()
        stopAuditionInternal()
        loadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isAnalyzing = false,
                    loadFailed = false,
                    segments = persistentListOf(),
                    characters = persistentListOf(),
                    editing = null,
                    degrade = null,
                    filter = SpeechPreviewFilter.All,
                )
            }
            try {
                val loaded = withContext(Dispatchers.IO) { loadChapter() }
                val configuredMode = SpeechAnalysisMode.fromStorage(loaded.settings.speechAnalysisMode)
                val aiConfigured = if (loaded.settings.useMultiSpeaker) {
                    withContext(Dispatchers.IO) {
                        runCatching { refineSpeechWithAi.isAiConfigured() }.getOrDefault(false)
                    }
                } else {
                    false
                }
                val requestedMode = resolveEffectiveSpeechAnalysisMode(
                    configuredMode = configuredMode,
                    useMultiSpeaker = loaded.settings.useMultiSpeaker,
                    aiConfigured = aiConfigured,
                )
                val hasCachedAiAnalysis = if (requestedMode == SpeechAnalysisMode.Rule) {
                    false
                } else {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            refineSpeechWithAi.hasCachedAiAnalysis(
                                bookUrl = bookUrl,
                                chapterIndex = chapterIndex,
                                paragraphs = loaded.paragraphs,
                                mode = requestedMode,
                                policy = loaded.policy,
                            )
                        }.getOrDefault(false)
                    }
                }
                _uiState.update {
                    it.copy(
                        chapterTitle = loaded.displayTitle,
                        enableSpeechEmotion = loaded.settings.enableSpeechEmotion,
                        isAnalyzing = shouldAnalyzeInitialSpeechPreview(
                            requestedMode,
                            hasCachedAiAnalysis,
                        ),
                    )
                }
                val prepared = prepareChapter(loaded, requestedMode)
                loadedChapter = loaded
                applyPrepared(prepared)
                _uiState.update {
                    it.copy(isLoading = false, isAnalyzing = false, loadFailed = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                _uiState.update {
                    it.copy(isLoading = false, isAnalyzing = false, loadFailed = true)
                }
                emitToast(R.string.speech_preview_load_failed)
            }
        }
    }

    private fun onReanalyzeWithAi() {
        val existingLoaded = loadedChapter
        if (existingLoaded == null) {
            startInitialLoad()
            return
        }
        analysisJob?.cancel()
        stopAuditionInternal()
        _uiState.update { it.copy(isAnalyzing = true) }
        analysisJob = viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { loadChapter() }
                val configuredMode = SpeechAnalysisMode.fromStorage(loaded.settings.speechAnalysisMode)
                val requestedMode = if (configuredMode == SpeechAnalysisMode.Rule) {
                    SpeechAnalysisMode.RuleWithAi
                } else {
                    configuredMode
                }
                val prepared = prepareChapter(loaded, requestedMode, forceRefresh = true)
                if (prepared.degrade != null) {
                    // 失败保留原列表与当前编辑状态，只展示温和降级横幅，绝不半残替换。
                    _uiState.update {
                        it.copy(
                            isAnalyzing = false,
                            enableSpeechEmotion = loaded.settings.enableSpeechEmotion,
                            degrade = prepared.degrade?.let { state ->
                                SpeechPreviewDegradeUi(state.aiReason)
                            },
                        )
                    }
                } else {
                    loadedChapter = loaded
                    applyPrepared(prepared)
                    _uiState.update { it.copy(isAnalyzing = false) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                _uiState.update {
                    it.copy(
                        isAnalyzing = false,
                        degrade = SpeechPreviewDegradeUi(SpeechAiDegradeReason.Failed),
                    )
                }
            }
        }
    }

    private fun onOpenSegmentEditor(segmentId: String) {
        val segment = _uiState.value.segments.firstOrNull { it.id == segmentId } ?: return
        stopAuditionInternal()
        _uiState.update {
            it.copy(
                editing = ChapterSpeechEditUi(
                    segmentId = segment.id,
                    text = segment.text,
                    roleType = segment.roleType,
                    characterId = segment.characterId,
                    characterName = segment.characterName,
                    emotion = SpeechEmotion.fromStorage(segment.emotion).storageValue,
                )
            )
        }
    }

    private fun selectSpeaker(intent: ChapterSpeechPreviewIntent.SelectSpeaker) {
        _uiState.update { state ->
            val editing = state.editing ?: return@update state
            val updated = when (intent.roleType) {
                SpeechRoleType.Narrator, SpeechRoleType.Unknown -> editing.copy(
                    roleType = intent.roleType,
                    characterId = null,
                    characterName = "",
                )

                SpeechRoleType.Character, SpeechRoleType.Thought -> editing.copy(
                    roleType = intent.roleType,
                    characterId = intent.characterId?.takeIf { it.isNotBlank() },
                    characterName = intent.characterName,
                )
            }
            state.copy(editing = updated)
        }
    }

    private fun selectEmotion(rawEmotion: String) {
        if (!_uiState.value.enableSpeechEmotion) return
        val normalized = SpeechEmotion.fromStorage(rawEmotion).storageValue
        _uiState.update { state ->
            val editing = state.editing ?: return@update state
            state.copy(editing = editing.copy(emotion = normalized))
        }
    }

    private fun createCharacter(rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) {
            emitToast(R.string.speech_preview_character_name_required)
            return
        }
        viewModelScope.launch {
            try {
                val profile = withContext(Dispatchers.IO) {
                    saveLockedSpeechSegment.createCharacter(bookUrl, name)
                }
                val character = SpeechPreviewCharacterUi(
                    id = profile.id,
                    name = profile.name,
                )
                _uiState.update { state ->
                    val characters = (
                        state.characters.filterNot { it.id == profile.id } + character
                        ).sortedBy { it.name }.toImmutableList()
                    val editing = state.editing?.let { current ->
                        current.copy(
                            roleType = if (current.roleType == SpeechRoleType.Thought) {
                                SpeechRoleType.Thought
                            } else {
                                SpeechRoleType.Character
                            },
                            characterId = profile.id,
                            characterName = profile.name,
                        )
                    }
                    state.copy(characters = characters, editing = editing)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emitToast(R.string.speech_preview_character_create_failed)
            }
        }
    }

    private fun onSaveSegmentEdit() {
        val state = _uiState.value
        val editing = state.editing ?: return
        val segment = state.segments.firstOrNull { it.id == editing.segmentId }
        if (segment == null) {
            _uiState.update { it.copy(editing = null) }
            return
        }
        val loaded = loadedChapter
        if (loaded == null) {
            emitToast(R.string.speech_preview_save_failed)
            return
        }
        stopAuditionInternal()
        viewModelScope.launch {
            try {
                val ruleVersion = ruleResolverVersion(loaded.policy)
                val configuredMode = SpeechAnalysisMode.fromStorage(loaded.settings.speechAnalysisMode)
                val configuredVersion = if (configuredMode != SpeechAnalysisMode.Rule) {
                    runCatching {
                        refineSpeechWithAi.resolverVersion(bookUrl, configuredMode, loaded.policy)
                    }.getOrNull()
                } else {
                    null
                }
                val mirrorVersions = listOfNotNull(activeAiResolverVersion, configuredVersion)
                    .filter { it != ruleVersion }
                    .distinct()
                val saveResult = withContext(Dispatchers.IO) {
                    saveLockedSpeechSegment(
                        SaveLockedSpeechSegmentUseCase.Request(
                            bookUrl = bookUrl,
                            chapterIndex = chapterIndex,
                            paragraphs = loaded.paragraphs,
                            policy = loaded.policy,
                            edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                                paragraphIndex = segment.paragraphIndex,
                                start = segment.start,
                                end = segment.end,
                                roleType = editing.roleType,
                                characterId = editing.characterId,
                                characterName = editing.characterName,
                                emotion = resolveEmotionForLock(
                                    enableSpeechEmotion = state.enableSpeechEmotion,
                                    editedEmotion = editing.emotion,
                                    originalEmotion = segment.emotion,
                                ),
                            ),
                            mirrorResolverVersions = mirrorVersions,
                        )
                    )
                }
                refreshSegmentsFromCache(loaded)
                _uiState.update { it.copy(editing = null) }
                if (saveResult.failedMirrorResolverVersions.isNotEmpty()) {
                    emitToast(R.string.speech_preview_saved_mirror_failed)
                } else {
                    emitToast(R.string.speech_preview_saved)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emitToast(R.string.speech_preview_save_failed)
            }
        }
    }

    private fun onToggleAudition(segmentId: String) {
        val state = _uiState.value
        val wasActive = state.loadingSegmentId == segmentId || state.playingSegmentId == segmentId
        stopAuditionInternal()
        if (wasActive) return
        val segment = state.segments.firstOrNull { it.id == segmentId } ?: return
        _uiState.update { it.copy(loadingSegmentId = segmentId, playingSegmentId = null) }
        auditionJob = viewModelScope.launch {
            try {
                val text = CastMarkers.strip(segment.text).trim()
                if (text.isEmpty()) {
                    stopAuditionInternal()
                    emitToast(R.string.speech_preview_synth_failed)
                    return@launch
                }
                val voice = resolveVoiceFor(segment)
                if (voice == null) {
                    stopAuditionInternal()
                    emitToast(R.string.speech_preview_no_voice)
                    return@launch
                }
                val file = synthesize(voice, segment, text)
                if (file == null) {
                    stopAuditionInternal()
                    emitToast(R.string.speech_preview_synth_failed)
                    return@launch
                }
                if (_uiState.value.loadingSegmentId != segmentId) {
                    file.delete()
                    return@launch
                }
                lastAuditionFile = file
                ensurePreviewPlayer().play(file.absolutePath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                stopAuditionInternal()
                emitToast(R.string.speech_preview_synth_failed)
            }
        }
    }

    private fun stopAuditionInternal() {
        auditionJob?.cancel()
        auditionJob = null
        previewPlayer?.stop()
        deleteLastAuditionFile()
        _uiState.update { state ->
            if (state.loadingSegmentId == null && state.playingSegmentId == null) {
                state
            } else {
                state.copy(loadingSegmentId = null, playingSegmentId = null)
            }
        }
    }

    private fun ensurePreviewPlayer(): PreviewAudioPlayer {
        val existing = previewPlayer
        if (existing != null) return existing
        val player = PreviewAudioPlayer(application.cacheDir)
        player.onStarted = {
            val segmentId = _uiState.value.loadingSegmentId ?: _uiState.value.playingSegmentId
            if (segmentId != null) {
                _uiState.update {
                    it.copy(loadingSegmentId = null, playingSegmentId = segmentId)
                }
            }
        }
        player.onCompleted = {
            _uiState.update { it.copy(playingSegmentId = null) }
        }
        player.onError = {
            _uiState.update { it.copy(loadingSegmentId = null, playingSegmentId = null) }
            emitToast(R.string.speech_preview_playback_failed)
        }
        previewPlayer = player
        return player
    }

    private fun resolveVoiceFor(segment: SpeechPreviewSegmentUi): ReadAloudVoice? =
        resolveAuditionVoice(
            segment = segment,
            bindings = activeBindings,
            voices = activeVoices,
            globalDefaultTtsEngine = readAloudSettingsGateway.currentSettings.ttsEngine,
        )

    private suspend fun synthesize(
        voice: ReadAloudVoice,
        segment: SpeechPreviewSegmentUi,
        text: String,
    ): File? = withContext(Dispatchers.IO) {
        when (voice.engineType) {
            ReadAloudVoice.ENGINE_CLOUD -> {
                val dir = File(application.cacheDir, "speech_preview_audition").apply { mkdirs() }
                val output = File(
                    dir,
                    "preview_${System.currentTimeMillis()}_${voice.id.hashCode()}.audio",
                )
                val ok = cloudTtsAudioSynthesizer.synthesize(
                    voice = voice,
                    text = text,
                    output = output,
                    styleOverride = segment.emotion,
                    roleType = segment.roleType,
                    enableSpeechEmotion = _uiState.value.enableSpeechEmotion,
                )
                output.takeIf { ok && it.exists() && it.length() > 0 }
            }

            else -> VoiceAudition.synthesize(application, voice.id, text)
                ?.takeIf { it.exists() && it.length() > 0 }
        }
    }

    private fun deleteLastAuditionFile() {
        val file = lastAuditionFile ?: return
        lastAuditionFile = null
        if (file.parentFile?.name == "speech_preview_audition") {
            runCatching { file.delete() }
        }
    }

    private fun emitToast(messageRes: Int) {
        _effects.tryEmit(
            ChapterSpeechPreviewEffect.ShowToast(application.getString(messageRes))
        )
    }

    private suspend fun loadChapter(): LoadedChapter {
        val book = bookRepository.getBook(bookUrl) ?: error("书籍不存在")
        val chapter = bookRepository.getChapter(bookUrl, chapterIndex) ?: error("章节不存在")
        val content = BookHelp.getContent(book, chapter) ?: error("章节正文未加载")
        val processor = ContentProcessor.get(book.name, book.origin)
        val readSettings = readSettingsGateway.currentSettings
        val otherSettings = otherSettingsGateway.currentSettings
        val settings = readAloudSettingsGateway.currentSettings
        val displayTitle = chapter.getDisplayTitle(
            processor.getTitleReplaceRules(),
            book.getUseReplaceRule(otherSettings.replaceEnableDefault),
            chineseConverterType = readSettings.chineseConverterType,
        )
        val processed = processor.getContent(
            book = book,
            chapter = chapter,
            content = content,
            includeTitle = false,
            paragraphIndent = null,
            includePresentation = true,
        )
        val source = ReaderChapterSourceParser.parse(
            chapterIndex = chapter.index,
            title = displayTitle,
            paragraphs = processed.textList,
            localPresentation = processed.presentation,
            includeTitle = false,
            adaptSpecialStyle = readSettings.adaptSpecialStyle,
            htmlSemanticTextResolver = AndroidReaderHtmlSemanticTextResolver,
        )
        val splitMode = ContentSplitPolicies.resolve(
            mode = ReadAloudContentSplitMode.fromStorage(settings.contentSplitMode),
            useMultiSpeaker = settings.useMultiSpeaker,
        )
        val policy = ContentSplitPolicies.forMode(splitMode, settings.contentSplitSymbols)
        val splitByPage = false
        val pageStarts = listOf(0)
        val chapterReadAloud = ReaderReadAloudChapter.create(
            chapterIndex = chapter.index,
            title = displayTitle,
            semanticContent = source.semanticContent,
            pageStarts = pageStarts,
            contentSplitMode = splitMode,
        )
        val paragraphs = chapterReadAloud.canonicalSpeechParagraphs(
            splitByPage = splitByPage,
            policy = policy,
        )
        return LoadedChapter(
            displayTitle = displayTitle,
            paragraphs = paragraphs,
            policy = policy,
            settings = settings,
            chapterText = source.semanticContent,
        )
    }

    private suspend fun prepareChapter(
        loaded: LoadedChapter,
        mode: SpeechAnalysisMode,
        forceRefresh: Boolean = false,
    ): PreparedChapter = withContext(Dispatchers.IO) {
        var degrade: ReadAloudDegradeState? = null
        val plan = prepareChapterSpeechPlan(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            paragraphs = loaded.paragraphs,
            analysisMode = mode,
            useMultiSpeaker = loaded.settings.useMultiSpeaker,
            policy = loaded.policy,
            enableSpeechEmotion = loaded.settings.enableSpeechEmotion,
            onDegrade = { state -> degrade = state.takeIf { it.hasAiDegrade } },
            forceRefresh = forceRefresh,
        )
        val aiResolverVersion = if (mode != SpeechAnalysisMode.Rule && degrade?.hasAiDegrade != true) {
            runCatching {
                refineSpeechWithAi.resolverVersion(bookUrl, mode, loaded.policy)
            }.getOrNull()
        } else {
            null
        }
        val profiles = bookKnowledgeGateway.getCharacterProfiles(bookUrl, 500)
            .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
        val voices = readAloudVoiceGateway.getVoices().associateBy { it.id }
        val bindings = readAloudVoiceGateway.getBindings(bookUrl)
            .associateBy { it.subjectType to it.subjectId }
        // 计划里的情绪在 enableSpeechEmotion=false 时已被投影为 neutral；
        // 界面展示与后续保存必须拿库里原始权威段（Rule/AI 行）的未投影情绪，
        // 不能用投影后的 neutral 当原始值盖掉已有情绪。
        val rawEmotions = loadRawEmotions(loaded, aiResolverVersion)
        val segments = plan.map { item -> mapPlanItem(item, voices, bindings, rawEmotions) }
        // 预览分组与播放计划共用同一套智能合并口径；按句切分模式不合并，保持逐句视图。
        val mergeGroups = buildPreviewMergeGroupsForMode(
            mode = loaded.policy.mode,
            plan = plan,
            chapterText = loaded.chapterText,
        )
        val characters = buildCharacters(profiles, segments, bindings, voices)
        PreparedChapter(
            loaded = loaded,
            segments = segments,
            mergeGroups = mergeGroups,
            characters = characters,
            bindings = bindings,
            voices = voices,
            degrade = degrade,
            aiResolverVersion = aiResolverVersion,
        )
    }

    /**
     * 读取当前展示的权威分析行原始未投影情绪（优先 AI 行，否则 Rule 行）。
     * 仅用于把计划里被投影为 neutral 的段恢复为库里原始情绪，不改变已落库数据。
     */
    private suspend fun loadRawEmotions(
        loaded: LoadedChapter,
        aiResolverVersion: String?,
    ): Map<SegmentRangeKey, String> {
        val contentHash = SpeechIdentity.chapterContentHash(loaded.paragraphs)
        val versions = listOfNotNull(aiResolverVersion, ruleResolverVersion(loaded.policy)).distinct()
        for (version in versions) {
            val analysis = chapterSpeechGateway.getAnalysis(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                contentHash = contentHash,
                resolverVersion = version,
            ) ?: continue
            val segments = chapterSpeechGateway.getSegments(analysis.id)
            if (segments.isNotEmpty()) {
                return segments.associate {
                    SegmentRangeKey(it.paragraphIndex, it.start, it.end) to it.emotion
                }
            }
        }
        return emptyMap()
    }

    private fun applyPrepared(prepared: PreparedChapter) {
        activeAiResolverVersion = prepared.aiResolverVersion
        activeBindings = prepared.bindings
        activeVoices = prepared.voices
        _uiState.update { state ->
            state.copy(
                chapterTitle = prepared.loaded.displayTitle,
                enableSpeechEmotion = prepared.loaded.settings.enableSpeechEmotion,
                segments = prepared.segments.toImmutableList(),
                mergeGroups = prepared.mergeGroups,
                characters = prepared.characters,
                editing = null,
                degrade = prepared.degrade?.let { SpeechPreviewDegradeUi(it.aiReason) },
            )
        }
    }

    private fun mapPlanItem(
        item: SpeechPlanItem,
        voices: Map<String, ReadAloudVoice>,
        bindings: Map<Pair<String, String>, BookVoiceBinding>,
        rawEmotions: Map<SegmentRangeKey, String>,
    ): SpeechPreviewSegmentUi {
        val segment = item.segment
        val voice = item.voice ?: bindingVoiceFor(segment, bindings)?.let(voices::get)
        return SpeechPreviewSegmentUi(
            id = segment.id,
            paragraphIndex = segment.paragraphIndex,
            start = segment.start,
            end = segment.end,
            chapterPosition = segment.chapterPosition,
            text = CastMarkers.strip(segment.text),
            roleType = segment.roleType,
            characterId = segment.characterId,
            characterName = segment.characterName,
            emotion = rawEmotions[
                SegmentRangeKey(segment.paragraphIndex, segment.start, segment.end)
            ] ?: segment.emotion,
            source = segment.source,
            userLocked = segment.userLocked,
            voiceId = voice?.id.orEmpty(),
            voiceName = voice?.displayName.orEmpty(),
        )
    }

    private fun mapSegment(
        segment: ChapterSpeechSegment,
        voices: Map<String, ReadAloudVoice>,
        bindings: Map<Pair<String, String>, BookVoiceBinding>,
    ): SpeechPreviewSegmentUi {
        val voice = bindingVoiceFor(segment, bindings)?.let(voices::get)
        return SpeechPreviewSegmentUi(
            id = segment.id,
            paragraphIndex = segment.paragraphIndex,
            start = segment.start,
            end = segment.end,
            chapterPosition = segment.chapterPosition,
            text = CastMarkers.strip(segment.text),
            roleType = segment.roleType,
            characterId = segment.characterId,
            characterName = segment.characterName,
            emotion = segment.emotion,
            source = segment.source,
            userLocked = segment.userLocked,
            voiceId = voice?.id.orEmpty(),
            voiceName = voice?.displayName.orEmpty(),
        )
    }

    private fun bindingVoiceFor(
        segment: ChapterSpeechSegment,
        bindings: Map<Pair<String, String>, BookVoiceBinding>,
    ): String? = when (segment.roleType) {
        SpeechRoleType.Narrator, SpeechRoleType.Unknown ->
            bindings[BookVoiceBinding.SUBJECT_NARRATOR to BookVoiceBinding.SUBJECT_NARRATOR]?.voiceId

        SpeechRoleType.Character, SpeechRoleType.Thought ->
            segment.characterId?.let {
                bindings[BookVoiceBinding.SUBJECT_CHARACTER to it]?.voiceId
            }
    }

    private fun buildPreviewMergeGroups(
        segments: List<SpeechPreviewSegmentUi>,
        mode: ReadAloudContentSplitMode,
        chapterText: String?,
        voices: Map<String, ReadAloudVoice>,
    ): ImmutableList<SpeechPreviewMergeGroupUi> {
        if (mode != ReadAloudContentSplitMode.SmartMerge) return persistentListOf()
        val plan = segments.map { segment ->
            val voice = segment.voiceId.takeIf { it.isNotBlank() }?.let { id ->
                voices[id] ?: ReadAloudVoice(
                    id = id,
                    engineType = ReadAloudVoice.ENGINE_CLOUD,
                    engineId = "",
                    speakerId = "",
                    displayName = segment.voiceName,
                )
            }
            SpeechPlanItem(
                segment = ChapterSpeechSegment(
                    id = segment.id,
                    analysisId = "preview",
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    paragraphIndex = segment.paragraphIndex,
                    start = segment.start,
                    end = segment.end,
                    chapterPosition = segment.chapterPosition,
                    text = segment.text,
                    roleType = segment.roleType,
                    characterId = segment.characterId,
                    characterName = segment.characterName,
                    emotion = segment.emotion,
                    source = segment.source,
                    userLocked = segment.userLocked,
                ),
                voice = voice,
                fallbackVoices = emptyList(),
            )
        }
        return buildPreviewMergeGroupsForMode(
            mode = mode,
            plan = plan,
            chapterText = chapterText,
        )
    }

    private suspend fun refreshSegmentsFromCache(loaded: LoadedChapter) = withContext(Dispatchers.IO) {
        val contentHash = SpeechIdentity.chapterContentHash(loaded.paragraphs)
        val ruleVersion = ruleResolverVersion(loaded.policy)
        val ruleAnalysis = chapterSpeechGateway.getAnalysis(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = ruleVersion,
        )
        val ruleSegments = ruleAnalysis?.let { chapterSpeechGateway.getSegments(it.id) }.orEmpty()
        // 后台精修可能已把本章从 V0 升级到 V1（自动建档/自动选角）：每次刷新都先重算最新版本，
        // 命中最新版本时同步收回 activeAiResolverVersion，避免停留在旧 V0 分段。
        val latestAiVersion = if (loaded.settings.useMultiSpeaker) {
            val configuredMode = SpeechAnalysisMode.fromStorage(loaded.settings.speechAnalysisMode)
            if (configuredMode != SpeechAnalysisMode.Rule) {
                runCatching {
                    refineSpeechWithAi.resolverVersion(bookUrl, configuredMode, loaded.policy)
                }.getOrNull()
            } else {
                null
            }
        } else {
            null
        }
        val candidateAiVersions = listOfNotNull(latestAiVersion, activeAiResolverVersion).distinct()
        var displayedSegments = ruleSegments
        var matchedAiVersion: String? = null
        for (version in candidateAiVersions) {
            val aiAnalysis = chapterSpeechGateway.getAnalysis(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                contentHash = contentHash,
                resolverVersion = version,
            )
            val aiSegments = aiAnalysis?.let { chapterSpeechGateway.getSegments(it.id) }.orEmpty()
            if (aiSegments.isNotEmpty()) {
                displayedSegments = aiSegments
                matchedAiVersion = version
                break
            }
        }
        if (matchedAiVersion != null && matchedAiVersion == latestAiVersion) {
            activeAiResolverVersion = matchedAiVersion
        }
        // Rule 分析行上的 userLocked=true 永远是权威锁：即使 AI 行镜像写入失败，
        // 也必须把刚锁定的片段叠加回显示结果，绝不回弹成旧 AI 归属。
        val lockedRuleSegments = if (matchedAiVersion != null) {
            ruleSegments.filter { it.userLocked }
        } else {
            emptyList()
        }
        val mergedSegments = overlayRuleLocks(displayedSegments, lockedRuleSegments)
        val profiles = bookKnowledgeGateway.getCharacterProfiles(bookUrl, 500)
            .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
        val voices = readAloudVoiceGateway.getVoices().associateBy { it.id }
        val bindings = readAloudVoiceGateway.getBindings(bookUrl)
            .associateBy { it.subjectType to it.subjectId }
        activeVoices = voices
        activeBindings = bindings
        val segments = mergedSegments.map { mapSegment(it, voices, bindings) }
        val mergeGroups = buildPreviewMergeGroups(
            segments = segments,
            mode = loaded.policy.mode,
            chapterText = loaded.chapterText,
            voices = voices,
        )
        val characters = buildCharacters(
            profiles = profiles,
            segments = segments,
            bindings = bindings,
            voices = voices,
        )
        _uiState.update {
            it.copy(
                segments = segments.toImmutableList(),
                mergeGroups = mergeGroups,
                characters = characters,
            )
        }
    }

    /**
     * 把 Rule 权威锁按正文范围叠加到当前展示（可能来自旧 AI 缓存）的分段上：
     * 完整落入锁定范围的旧段被替换，部分重叠的旧段按边界切分，锁定段重算为展示分析的 id。
     */
    private fun overlayRuleLocks(
        displayed: List<ChapterSpeechSegment>,
        ruleLocks: List<ChapterSpeechSegment>,
    ): List<ChapterSpeechSegment> {
        if (ruleLocks.isEmpty() || displayed.isEmpty()) return displayed
        val targetAnalysisId = displayed.first().analysisId
        var result = displayed
        for (lock in ruleLocks.sortedWith(compareBy({ it.paragraphIndex }, { it.start }))) {
            val rekeyed = lock.copy(
                id = SpeechIdentity.segmentId(
                    analysisId = targetAnalysisId,
                    paragraphIndex = lock.paragraphIndex,
                    start = lock.start,
                    end = lock.end,
                ),
                analysisId = targetAnalysisId,
            )
            result = applyLockOverDisplayed(result, rekeyed)
        }
        return result
    }

    private fun applyLockOverDisplayed(
        segments: List<ChapterSpeechSegment>,
        locked: ChapterSpeechSegment,
    ): List<ChapterSpeechSegment> {
        val result = ArrayList<ChapterSpeechSegment>(segments.size + 1)
        for (segment in segments) {
            if (segment.paragraphIndex != locked.paragraphIndex ||
                segment.end <= locked.start || segment.start >= locked.end
            ) {
                result += segment
            } else {
                if (segment.start < locked.start) {
                    result += sliceDisplayedSegment(segment, segment.start, locked.start)
                }
                if (segment.end > locked.end) {
                    result += sliceDisplayedSegment(segment, locked.end, segment.end)
                }
            }
        }
        result += locked
        return result.sortedWith(
            compareBy(ChapterSpeechSegment::paragraphIndex, ChapterSpeechSegment::start),
        )
    }

    private fun sliceDisplayedSegment(
        segment: ChapterSpeechSegment,
        newStart: Int,
        newEnd: Int,
    ): ChapterSpeechSegment {
        val offsetStart = newStart - segment.start
        val offsetEnd = newEnd - segment.start
        if (offsetStart == 0 && offsetEnd == segment.text.length) return segment
        return segment.copy(
            id = SpeechIdentity.segmentId(
                analysisId = segment.analysisId,
                paragraphIndex = segment.paragraphIndex,
                start = newStart,
                end = newEnd,
            ),
            start = newStart,
            end = newEnd,
            chapterPosition = segment.chapterPosition + offsetStart,
            text = segment.text.substring(offsetStart, offsetEnd),
        )
    }

    private fun buildCharacters(
        profiles: List<BookCharacterProfile>,
        segments: List<SpeechPreviewSegmentUi>,
        bindings: Map<Pair<String, String>, BookVoiceBinding>,
        voices: Map<String, ReadAloudVoice>,
    ): ImmutableList<SpeechPreviewCharacterUi> {
        val byId = LinkedHashMap<String, SpeechPreviewCharacterUi>()
        for (profile in profiles) {
            val voice = bindings[BookVoiceBinding.SUBJECT_CHARACTER to profile.id]
                ?.voiceId
                ?.let(voices::get)
            byId[profile.id] = SpeechPreviewCharacterUi(
                id = profile.id,
                name = profile.name,
                voiceId = voice?.id.orEmpty(),
                voiceName = voice?.displayName.orEmpty(),
            )
        }
        for (segment in segments) {
            val id = segment.characterId ?: continue
            val existing = byId[id]
            if (existing == null) {
                byId[id] = SpeechPreviewCharacterUi(
                    id = id,
                    name = segment.characterName,
                    voiceId = segment.voiceId,
                    voiceName = segment.voiceName,
                )
            } else if (existing.name.isBlank() && segment.characterName.isNotBlank()) {
                byId[id] = existing.copy(name = segment.characterName)
            }
        }
        return byId.values.sortedBy { it.name }.toImmutableList()
    }

    private fun mergeCharacters(
        current: ImmutableList<SpeechPreviewCharacterUi>,
        segments: List<SpeechPreviewSegmentUi>,
        bindings: Map<Pair<String, String>, BookVoiceBinding>,
        voices: Map<String, ReadAloudVoice>,
    ): ImmutableList<SpeechPreviewCharacterUi> {
        val byId = LinkedHashMap<String, SpeechPreviewCharacterUi>()
        current.forEach { byId[it.id] = it }
        for (segment in segments) {
            val id = segment.characterId ?: continue
            val existing = byId[id]
            if (existing == null) {
                byId[id] = SpeechPreviewCharacterUi(
                    id = id,
                    name = segment.characterName.ifBlank { id },
                    voiceId = segment.voiceId,
                    voiceName = segment.voiceName,
                )
            } else if (existing.name.isBlank() && segment.characterName.isNotBlank()) {
                byId[id] = existing.copy(name = segment.characterName)
            }
        }
        for ((key, binding) in bindings) {
            if (key.first != BookVoiceBinding.SUBJECT_CHARACTER) continue
            val existing = byId[key.second] ?: continue
            val voice = voices[binding.voiceId]
            byId[key.second] = existing.copy(
                voiceId = binding.voiceId,
                voiceName = voice?.displayName.orEmpty(),
            )
        }
        return byId.values.sortedBy { it.name }.toImmutableList()
    }

    override fun onCleared() {
        auditionJob?.cancel()
        auditionJob = null
        deleteLastAuditionFile()
        previewPlayer?.release()
        previewPlayer = null
        super.onCleared()
    }
}

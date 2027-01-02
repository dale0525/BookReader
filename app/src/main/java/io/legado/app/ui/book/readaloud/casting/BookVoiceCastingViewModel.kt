package io.legado.app.ui.book.readaloud.casting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.data.repository.BookRepository
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.usecase.MergeBookCharactersResult
import io.legado.app.help.readaloud.cast.BookCastStore
import io.legado.app.help.readaloud.cast.CastVoicePicker
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.readaloud.player.engineSelectionJson
import io.legado.app.ui.book.readaloud.player.persistAndSelectBookFishVoiceInTransaction
import io.legado.app.ui.book.readaloud.player.persistBookFollowGlobalInTransaction
import io.legado.app.ui.book.readaloud.player.persistBookNarratorSelectionInTransaction
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.ui.book.knowledge.deleteCharacterAvatar
import io.legado.app.ui.book.readaloud.cloudtts.buildFishAudioReadAloudVoice
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.init.appCtx

class BookVoiceCastingViewModel(
    private val bookUrl: String,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
    private val voiceGateway: ReadAloudVoiceGateway,
    private val bookRepository: BookRepository,
    private val mergeCharacters: suspend (
        bookUrl: String,
        sourceCharacterId: String,
        targetCharacterId: String,
    ) -> MergeBookCharactersResult = { _, _, _ ->
        MergeBookCharactersResult.Failed(IllegalStateException("merge use case unavailable"))
    },
) : ViewModel() {

    private val _uiState = MutableStateFlow(BookVoiceCastingUiState(bookUrl = bookUrl))
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<BookVoiceCastingEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private var profiles: List<BookCharacterProfile> = emptyList()
    private var castRows: Map<String, BookCastStore.BookCharacterRow> = emptyMap()
    /** 只有角色行、没有可用档案的那批：见 [castingSources]。 */
    private var orphanRows: List<BookCastStore.BookCharacterRow> = emptyList()
    private var voices: List<ReadAloudVoice> = emptyList()
    private var bindings: List<BookVoiceBinding> = emptyList()
    private var globalBindings: List<GlobalVoiceBinding> = emptyList()
    private var bookTtsEngine: String? = null
    private var mergeInFlight: Boolean = false

    private var loadJob: Job? = null

    init {
        load()
        // 自动建档/自动选角写入新角色后，无需离开页面即可刷新档案与音色快照。
        viewModelScope.launch {
            bookKnowledgeGateway.observeCharacterProfiles(bookUrl)
                .drop(1)
                .collect { load() }
        }
    }

    fun onIntent(intent: BookVoiceCastingIntent) {
        when (intent) {
            BookVoiceCastingIntent.Refresh -> load()
            is BookVoiceCastingIntent.SetNarratorVoice -> setSlotVoice(
                BookVoiceBinding.SUBJECT_NARRATOR,
                intent.voiceId,
            )
            is BookVoiceCastingIntent.SetSlotVoice -> setSlotVoice(intent.subjectType, intent.voiceId)
            is BookVoiceCastingIntent.RestoreFollowGlobal -> {
                restoreFollowGlobal(intent.subjectType, intent.subjectId)
            }
            BookVoiceCastingIntent.OpenMergeCharacters -> openMergeDialog()
            BookVoiceCastingIntent.DismissMergeCharacters -> {
                if (_uiState.value.mergeFlow?.isMerging != true) {
                    _uiState.update { it.copy(mergeFlow = null) }
                }
            }
            is BookVoiceCastingIntent.SelectMergeSource -> selectMergeSource(intent.characterId)
            is BookVoiceCastingIntent.SelectMergeTarget -> selectMergeTarget(intent.characterId)
            BookVoiceCastingIntent.ProceedToMergeConfirm -> proceedToMergeConfirm()
            BookVoiceCastingIntent.ConfirmMergeCharacters -> {
                val flow = _uiState.value.mergeFlow
                if (flow != null && !flow.isMerging && !mergeInFlight) {
                    viewModelScope.launch {
                        executeCharacterMerge(flow.sourceId, flow.targetId)
                    }
                }
            }
            is BookVoiceCastingIntent.SaveCharacterOrder -> saveCharacterOrder(intent.characterIds)
            is BookVoiceCastingIntent.SetAvatar -> setAvatar(intent.characterId, intent.avatarUri)
            is BookVoiceCastingIntent.AddAndLockFishAudioVoice -> addAndLockFishAudioVoice(intent)
            is BookVoiceCastingIntent.LockSavedVoice -> lockSavedVoice(intent)
        }
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                refreshCastSources()
                combine(
                    voiceGateway.observeVoices(),
                    voiceGateway.observeBindings(bookUrl),
                    voiceGateway.observeGlobalBindings(),
                    bookRepository.flowBook(bookUrl),
                ) { latestVoices, latestBindings, latestGlobalBindings, book ->
                    BookCastingFlowSnapshot(
                        voices = latestVoices,
                        bindings = latestBindings,
                        globalBindings = latestGlobalBindings,
                        bookTtsEngine = book?.getTtsEngine(),
                    )
                }
                    .collect { snapshot ->
                        voices = snapshot.voices
                        bindings = snapshot.bindings
                        globalBindings = snapshot.globalBindings
                        bookTtsEngine = snapshot.bookTtsEngine
                        publishState()
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _uiState.update { it.copy(isLoading = false) }
                _effects.tryEmit(
                    BookVoiceCastingEffect.ShowToast(
                        e.localizedMessage ?: appCtx.getString(R.string.load_failed)
                    )
                )
            }
        }
    }

    private fun publishState() {
        val voicesById = voices.associateBy(ReadAloudVoice::id)
        val bindingsBySubject = bindings.associateBy { it.subjectType to it.subjectId }
        val specialItems = listOf(
            specialItem(BookVoiceBinding.SUBJECT_NARRATOR, CastingSubjectKind.Narrator),
            specialItem(BookVoiceBinding.SUBJECT_UNKNOWN_MALE, CastingSubjectKind.UnknownMale),
            specialItem(BookVoiceBinding.SUBJECT_UNKNOWN_FEMALE, CastingSubjectKind.UnknownFemale),
            specialItem(BookVoiceBinding.SUBJECT_UNKNOWN, CastingSubjectKind.Unknown),
        )
        val activeProfileIds = profiles.mapTo(HashSet()) { it.id }
        val globalBySubject = globalBindings.associateBy { it.subjectType to it.subjectId }
        val characterItems = (
            profiles.map { profile -> castingItem(profile, castRows[profile.id]) } +
                orphanRows.map { row -> castingItem(null, row) }
            ).map { item ->
            item.copy(
                canMerge = item.subjectId in activeProfileIds && item.name.isNotBlank(),
            )
        }.sortedWith(
            // 拖过排序的（sortOrder > 0）就按用户排的那份走；没排过的排在后面，
            // 其中男女主 / 男女配默认置顶（角色档次 ordinal 小的在前），再按台词数、名字。
            compareBy<VoiceCastingItemUi> { if (it.sortOrder > 0) it.sortOrder else Int.MAX_VALUE }
                .thenBy { castRoleTierOf(it.role).ordinal }
                .thenByDescending { it.lineCount }
                .thenBy { it.name }
        )
        val narratorSelection = bookTtsEngine?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { GSON.fromJsonObject<ReadAloudEngineSelection>(raw).getOrNull() }.getOrNull()
        }
        val items = (specialItems + characterItems).map { item ->
            val binding = bindingsBySubject[item.subjectType to item.subjectId]
            val voice = binding?.voiceId?.let(voicesById::get)
            val globalVoice = globalBySubject[item.subjectType to item.subjectId]
                ?.voiceId?.let(voicesById::get)
            val isNarrator = item.kind == CastingSubjectKind.Narrator
            val hasBookEngineOverride = isNarrator && !bookTtsEngine.isNullOrBlank()
            val overrideVoice = if (isNarrator) {
                voice ?: narratorSelection?.let { sel ->
                    voices.firstOrNull { v ->
                        v.engineType == sel.engineType &&
                            v.engineId == sel.engineId &&
                            v.speakerId == sel.speakerId
                    }
                }
            } else {
                voice
            }
            val resolvedVoice = if (isNarrator) (voice ?: overrideVoice) else voice
            item.copy(
                hasBinding = binding != null || hasBookEngineOverride,
                voiceId = if (isNarrator) {
                    binding?.voiceId ?: overrideVoice?.id.orEmpty()
                } else {
                    binding?.voiceId.orEmpty()
                },
                voiceName = if (isNarrator) {
                    voice?.displayName?.takeIf(String::isNotBlank)
                        ?: overrideVoice?.displayName?.takeIf(String::isNotBlank)
                        ?: narratorSelection?.displayName.orEmpty()
                } else {
                    voice?.displayName.orEmpty()
                },
                voiceAvailable = resolvedVoice?.let { it.available && it.enabled } == true,
                globalVoiceName = globalVoice?.displayName.orEmpty(),
            )
        }
        val canMerge = items.count {
            it.kind == CastingSubjectKind.Character && it.canMerge
        } >= 2
        val voiceOptions = voices.map { voice ->
            VoiceOptionUi(
                id = voice.id,
                name = voice.displayName,
                engineType = voice.engineType,
                engineName = voice.engineId,
                engineId = voice.engineId,
                selectable = voice.available && voice.enabled,
                sampleAudioUrl = runCatching {
                    GSON.fromJsonObject<CloudTtsVoiceConfig>(voice.traitsJson)
                        .getOrNull()?.sampleAudioUrl
                }.getOrNull(),
            )
        }.sortedWith(
            compareByDescending<VoiceOptionUi> { it.selectable }
                .thenBy { it.engineType }
                .thenBy { it.name.lowercase() }
        )
        _uiState.update { state ->
            state.copy(
                isLoading = false,
                items = items.toImmutableList(),
                voices = voiceOptions.toImmutableList(),
                canMergeCharacters = canMerge,
                mergeFlow = state.mergeFlow?.takeIf {
                    it.isMerging || (canMerge &&
                        (it.sourceId.isBlank() || items.any { item -> item.subjectId == it.sourceId && item.canMerge }) &&
                        (it.targetId.isBlank() || items.any { item -> item.subjectId == it.targetId && item.canMerge }))
                },
            )
        }
    }

    private fun specialItem(subject: String, kind: CastingSubjectKind) = VoiceCastingItemUi(
        subjectType = subject,
        subjectId = subject,
        kind = kind,
        name = "",
    )

    /**
     * 一张角色卡。[profile] 为空 = 这个人只有配音角色行（档案被停用/删掉，或两套 id 对不上），
     * 音色、绑定都以角色行为准——那本来就是配音侧的权威值。
     */
    private fun castingItem(
        profile: BookCharacterProfile?,
        row: BookCastStore.BookCharacterRow?,
    ): VoiceCastingItemUi {
        val role = profile?.role.orEmpty()
        return VoiceCastingItemUi(
            subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
            subjectId = profile?.id ?: row?.id.orEmpty(),
            kind = CastingSubjectKind.Character,
            name = row?.name ?: profile?.name.orEmpty(),
            // 档案的 role 存的是 male_lead 这类英文键，直接显示就成了英文；
            // 这里翻成中文名，未知值原样保留以便暴露新增取值
            description = castRoleLabelRes(role)?.let(appCtx::getString) ?: role,
            role = role,
            avatarUri = profile?.avatarUri,
            chapterCount = row?.chapterCount ?: 0,
            lineCount = row?.lineCount ?: 0,
            sortOrder = row?.sortOrder ?: 0,
        )
    }

    private suspend fun refreshCastSources() {
        val snapshot = withContext(Dispatchers.IO) {
            // 人物档案与配音角色是同一批人：rowsForBook 会双向补齐缺的那一边，先跑它再读列表。
            val rows = BookCastStore.rowsForBook(bookUrl).associateBy { it.id }
            // 取满 500（与 prune/ensure 同一口径），避免被 DAO limit 截掉最久没动的角色。
            val live = bookKnowledgeGateway.getCharacterProfiles(bookUrl, 500)
                .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
            Triple(live, rows, castingSources(live, rows).second)
        }
        profiles = snapshot.first
        castRows = snapshot.second
        orphanRows = snapshot.third
    }

    /**
     * 旁白与通用槽位的单书音色覆盖；空 voiceId 恢复跟随全局。
     * 旁白同时同步 `book.ttsEngine`（经 BookRepository + T3 事务函数，不直连 DAO），
     * 通用槽位只写 `book_voice_bindings`。
     */
    private fun setSlotVoice(subject: String, voiceId: String) {
        if (subject !in BookVoiceCastingSpecialSubjects) return
        if (subject == BookVoiceBinding.SUBJECT_NARRATOR) {
            if (voiceId.isBlank()) {
                restoreNarratorFollowGlobal()
            } else {
                val voice = voices.firstOrNull { it.id == voiceId && it.available && it.enabled }
                    ?: return
                overrideNarratorVoice(voice)
            }
            return
        }
        val binding = bindings.firstOrNull {
            it.subjectType == subject && it.subjectId == subject
        }
        if (voiceId.isBlank()) {
            val doomed = binding ?: return
            viewModelScope.launch {
                try {
                    voiceGateway.deleteBinding(doomed)
                    bindings = bindings.filterNot { it == doomed }
                    publishState()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    showSaveError(e)
                }
            }
            return
        }
        val voice = voices.firstOrNull { it.id == voiceId && it.available && it.enabled } ?: return
        viewModelScope.launch {
            try {
                val next = BookVoiceBinding(
                    bookUrl = bookUrl,
                    subjectType = subject,
                    subjectId = subject,
                    voiceId = voice.id,
                    locked = true,
                    source = BookVoiceBinding.SOURCE_USER,
                    confidence = 1f,
                    createdAt = binding?.createdAt ?: System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis(),
                )
                voiceGateway.upsertBinding(next)
                bindings = listOf(next) + bindings.filterNot {
                    it.subjectType == subject && it.subjectId == subject
                }
                publishState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    private fun overrideNarratorVoice(voice: ReadAloudVoice) {
        viewModelScope.launch {
            try {
                val engineValue = voice.engineSelectionJson()
                withContext(Dispatchers.IO) {
                    persistBookNarratorSelectionInTransaction(
                        bookRepository = bookRepository,
                        voiceGateway = voiceGateway,
                        bookUrl = bookUrl,
                        voiceId = voice.id,
                        engineValue = engineValue,
                    )
                }
                syncMemoryBookEngine(bookUrl, engineValue)
                bookTtsEngine = engineValue
                voiceGateway.getBinding(
                    bookUrl,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                )?.let { saved ->
                    bindings = listOf(saved) + bindings.filterNot {
                        it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
                            it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
                    }
                }
                publishState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    private fun restoreFollowGlobal(subjectType: String, subjectId: String) {
        if (subjectType !in BookVoiceCastingSpecialSubjects || subjectId.isBlank()) return
        if (subjectType == BookVoiceBinding.SUBJECT_NARRATOR) {
            restoreNarratorFollowGlobal()
            return
        }
        val doomed = bindings.firstOrNull {
            it.subjectType == subjectType && it.subjectId == subjectId
        } ?: return
        viewModelScope.launch {
            try {
                voiceGateway.deleteBinding(doomed)
                bindings = bindings.filterNot { it.subjectType == subjectType && it.subjectId == subjectId }
                publishState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    private fun restoreNarratorFollowGlobal() {
        val hasNarratorBinding = bindings.any {
            it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
                it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
        }
        if (!hasNarratorBinding && bookTtsEngine.isNullOrBlank()) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    persistBookFollowGlobalInTransaction(
                        bookRepository = bookRepository,
                        voiceGateway = voiceGateway,
                        bookUrl = bookUrl,
                    )
                }
                syncMemoryBookEngine(bookUrl, null)
                bookTtsEngine = null
                bindings = bindings.filterNot {
                    it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
                        it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
                }
                publishState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    private fun syncMemoryBookEngine(targetBookUrl: String, engineValue: String?) {
        ReadAloud.bookSession.book
            ?.takeIf { it.bookUrl == targetBookUrl }
            ?.setTtsEngine(engineValue)
        ReadBook.book
            ?.takeIf { it.bookUrl == targetBookUrl }
            ?.setTtsEngine(engineValue)
    }

    private fun mergeCandidateIds(): Set<String> = _uiState.value.items
        .filter { it.kind == CastingSubjectKind.Character && it.canMerge && it.name.isNotBlank() }
        .mapTo(HashSet()) { it.subjectId }

    private fun openMergeDialog() {
        if (!_uiState.value.canMergeCharacters) {
            emitToast(appCtx.getString(R.string.merge_characters_unavailable_hint))
            return
        }
        _uiState.update { it.copy(mergeFlow = MergeCharactersFlowUi()) }
    }

    private fun selectMergeSource(characterId: String) {
        val flow = _uiState.value.mergeFlow ?: return
        if (flow.isMerging || characterId !in mergeCandidateIds()) return
        _uiState.update { state ->
            state.copy(
                mergeFlow = flow.copy(
                    sourceId = characterId,
                    targetId = flow.targetId.takeIf { it != characterId }.orEmpty(),
                    confirming = false,
                ),
            )
        }
    }

    private fun selectMergeTarget(characterId: String) {
        val flow = _uiState.value.mergeFlow ?: return
        if (flow.isMerging) return
        if (characterId.isBlank() || characterId == flow.sourceId) {
            if (characterId == flow.sourceId) {
                emitToast(appCtx.getString(R.string.merge_characters_rejected_self))
            }
            return
        }
        if (characterId !in mergeCandidateIds()) return
        _uiState.update { state -> state.copy(mergeFlow = flow.copy(targetId = characterId)) }
    }

    private fun proceedToMergeConfirm() {
        val flow = _uiState.value.mergeFlow ?: return
        if (flow.isMerging) return
        if (!isValidMergePair(flow.sourceId, flow.targetId)) {
            emitToast(
                appCtx.getString(
                    if (flow.sourceId == flow.targetId && flow.sourceId.isNotBlank()) {
                        R.string.merge_characters_rejected_self
                    } else {
                        R.string.merge_characters_invalid_selection
                    }
                )
            )
            return
        }
        _uiState.update { state ->
            state.copy(mergeFlow = flow.copy(confirming = true))
        }
    }

    private fun isValidMergePair(sourceId: String, targetId: String): Boolean {
        if (sourceId.isBlank() || targetId.isBlank() || sourceId == targetId) return false
        val candidates = mergeCandidateIds()
        return sourceId in candidates && targetId in candidates
    }

    /** 执行角色合并；供 [BookVoiceCastingIntent.ConfirmMergeCharacters] 调用，自合并与重入在 VM 层防御。 */
    internal suspend fun executeCharacterMerge(sourceId: String, targetId: String) {
        if (mergeInFlight) return
        if (!isValidMergePair(sourceId, targetId)) {
            emitToast(
                appCtx.getString(
                    if (sourceId.isNotBlank() && sourceId == targetId) {
                        R.string.merge_characters_rejected_self
                    } else {
                        R.string.merge_characters_invalid_selection
                    }
                )
            )
            return
        }
        mergeInFlight = true
        setMergeLoading(true)
        try {
            val result = withContext(Dispatchers.IO) {
                mergeCharacters(bookUrl, sourceId, targetId)
            }
            when (result) {
                MergeBookCharactersResult.Success -> {
                    refreshAfterMerge()
                    _effects.tryEmit(
                        BookVoiceCastingEffect.ShowToast(
                            appCtx.getString(R.string.merge_characters_success)
                        )
                    )
                }
                is MergeBookCharactersResult.Rejected -> {
                    setMergeLoading(false)
                    _effects.tryEmit(
                        BookVoiceCastingEffect.ShowToast(rejectionMessage(result.reason))
                    )
                }
                is MergeBookCharactersResult.Failed -> {
                    setMergeLoading(false)
                    showSaveError(result.error)
                }
            }
        } catch (e: CancellationException) {
            setMergeLoading(false)
            throw e
        } catch (e: Throwable) {
            setMergeLoading(false)
            showSaveError(e)
        } finally {
            mergeInFlight = false
        }
    }

    private suspend fun refreshAfterMerge() {
        refreshCastSources()
        val latestBindings = withContext(Dispatchers.IO) { voiceGateway.getBindings(bookUrl) }
        bindings = latestBindings
        _uiState.update { it.copy(mergeFlow = null) }
        publishState()
        withContext(Dispatchers.IO) { BookCastStore.reloadReaderChapter(bookUrl) }
    }

    private fun setMergeLoading(loading: Boolean) {
        _uiState.update { state ->
            val flow = state.mergeFlow ?: return@update state
            state.copy(mergeFlow = flow.copy(isMerging = loading))
        }
    }

    private fun rejectionMessage(reason: MergeBookCharactersResult.Rejection): String = appCtx.getString(
        when (reason) {
            MergeBookCharactersResult.Rejection.SelfMerge ->
                R.string.merge_characters_rejected_self
            MergeBookCharactersResult.Rejection.SourceNotFound,
            MergeBookCharactersResult.Rejection.TargetNotFound,
            -> R.string.merge_characters_rejected_missing
            MergeBookCharactersResult.Rejection.TargetNotActive ->
                R.string.merge_characters_rejected_target_inactive
            MergeBookCharactersResult.Rejection.CrossBook ->
                R.string.merge_characters_rejected_cross_book
        }
    )

    private fun emitToast(message: String) {
        _effects.tryEmit(BookVoiceCastingEffect.ShowToast(message))
    }

    private fun saveCharacterOrder(characterIds: List<String>) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    BookCastStore.saveCharacterOrder(bookUrl, characterIds)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    /**
     * 卡片菜单里换头像：只改档案上那一列，其余字段原样写回。
     *
     * 换下来的那份是本地图就删掉（已经没人引用它了）；正文胶囊上那张图是分页时
     * 定下来的地址，不重排一次就还是旧头像。
     */
    private fun setAvatar(characterId: String, avatarUri: String) {
        val profile = profiles.firstOrNull { it.id == characterId } ?: return
        val updated = profile.copy(avatarUri = avatarUri.trim().takeIf { it.isNotBlank() })
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    bookKnowledgeGateway.upsertCharacterProfile(updated)
                    if (profile.avatarUri != updated.avatarUri) {
                        deleteCharacterAvatar(appCtx, profile.avatarUri)
                    }
                    BookCastStore.reloadReaderChapter(bookUrl)
                }
                profiles = profiles.map { if (it.id == updated.id) updated else it }
                publishState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    /**
     * 选用 Fish 在线音色：先落库音色池（按 [buildFishAudioReadAloudVoice] 完整合并 traitsJson 与
     * sampleAudioUrl），再为目标角色/旁白写入 locked=true、source=user 的绑定。
     */
    private fun addAndLockFishAudioVoice(intent: BookVoiceCastingIntent.AddAndLockFishAudioVoice) {
        val engineId = intent.engineId.takeIf(String::isNotBlank) ?: return
        val subjectId = intent.subjectId.takeIf(String::isNotBlank) ?: return
        val descriptor: CloudTtsVoiceDescriptor = intent.descriptor
        if (descriptor.id.isBlank()) return
        val currentProfiles = profiles
        val currentRows = castRows
        if (intent.subjectType == BookVoiceBinding.SUBJECT_NARRATOR) {
            viewModelScope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        persistAndSelectBookFishVoiceInTransaction(
                            bookRepository = bookRepository,
                            voiceGateway = voiceGateway,
                            bookUrl = bookUrl,
                            engineId = engineId,
                            descriptor = descriptor,
                        )
                    }
                    val engineValue = saved.engineSelectionJson()
                    syncMemoryBookEngine(bookUrl, engineValue)
                    bookTtsEngine = engineValue
                    voices = listOf(saved) + voices.filterNot { it.id == saved.id }
                    voiceGateway.getBinding(
                        bookUrl,
                        BookVoiceBinding.SUBJECT_NARRATOR,
                        BookVoiceBinding.SUBJECT_NARRATOR,
                    )?.let { savedBinding ->
                        bindings = listOf(savedBinding) + bindings.filterNot {
                            it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
                                it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
                        }
                    }
                    publishState()
                    _effects.tryEmit(
                        BookVoiceCastingEffect.ShowToast(
                            appCtx.getString(R.string.fish_tts_voice_locked_toast)
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    showSaveError(e)
                }
            }
            return
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    persistFishAudioVoiceAndLock(
                        voiceGateway = voiceGateway,
                        bookUrl = bookUrl,
                        subjectType = intent.subjectType,
                        subjectId = subjectId,
                        engineId = engineId,
                        descriptor = descriptor,
                        profiles = currentProfiles,
                        rowsById = currentRows,
                    )
                }
                _effects.tryEmit(
                    BookVoiceCastingEffect.ShowToast(
                        appCtx.getString(R.string.fish_tts_voice_locked_toast)
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    private fun lockSavedVoice(intent: BookVoiceCastingIntent.LockSavedVoice) {
        val voiceId = intent.voiceId.takeIf(String::isNotBlank) ?: return
        val subjectId = intent.subjectId.takeIf(String::isNotBlank) ?: return
        if (intent.subjectType in BookVoiceCastingSpecialSubjects) {
            setSlotVoice(intent.subjectType, voiceId)
            return
        }
        val voice = voices.firstOrNull { it.id == voiceId && it.available && it.enabled } ?: return
        val currentProfiles = profiles
        val currentRows = castRows
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    voiceGateway.withTransaction {
                        val now = System.currentTimeMillis()
                        fishAudioLockSubjectIds(
                            subjectType = intent.subjectType,
                            subjectId = subjectId,
                            profiles = currentProfiles,
                            rowsById = currentRows,
                        ).forEach { id ->
                            val existing = voiceGateway.getBinding(
                                bookUrl,
                                intent.subjectType,
                                id,
                            )
                            voiceGateway.upsertBinding(
                                BookVoiceBinding(
                                    bookUrl = bookUrl,
                                    subjectType = intent.subjectType,
                                    subjectId = id,
                                    voiceId = voice.id,
                                    locked = true,
                                    source = BookVoiceBinding.SOURCE_USER,
                                    confidence = 1f,
                                    createdAt = existing?.createdAt ?: now,
                                    updatedAt = now,
                                )
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
    }

    private fun showSaveError(error: Throwable) {
        _effects.tryEmit(
            BookVoiceCastingEffect.ShowToast(
                error.localizedMessage ?: appCtx.getString(R.string.save_error)
            )
        )
    }
}

private data class BookCastingFlowSnapshot(
    val voices: List<ReadAloudVoice>,
    val bindings: List<BookVoiceBinding>,
    val globalBindings: List<GlobalVoiceBinding>,
    val bookTtsEngine: String?,
)

/**
 * 选用 Fish 在线音色时把「写音色池」与「写绑定锁」放进同一个事务原子提交：
 * 绑定失败就回滚音色，避免留下没人引用的孤儿音色。
 */
internal suspend fun persistFishAudioVoiceAndLock(
    voiceGateway: ReadAloudVoiceGateway,
    bookUrl: String,
    subjectType: String,
    subjectId: String,
    engineId: String,
    descriptor: CloudTtsVoiceDescriptor,
    profiles: List<BookCharacterProfile>,
    rowsById: Map<String, BookCastStore.BookCharacterRow>,
    now: Long = System.currentTimeMillis(),
): String = voiceGateway.withTransaction {
    val voiceId = SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, engineId, descriptor.id)
    val existing = voiceGateway.getVoice(voiceId)
    val voice = buildFishAudioReadAloudVoice(engineId, descriptor, existing, now)
    voiceGateway.upsertVoice(voice)
    fishAudioLockSubjectIds(subjectType, subjectId, profiles, rowsById).forEach { id ->
        val existingBinding = voiceGateway.getBinding(bookUrl, subjectType, id)
        voiceGateway.upsertBinding(
            BookVoiceBinding(
                bookUrl = bookUrl,
                subjectType = subjectType,
                subjectId = id,
                voiceId = voice.id,
                locked = true,
                source = BookVoiceBinding.SOURCE_USER,
                confidence = 1f,
                createdAt = existingBinding?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }
    voice.id
}

/**
 * 一次锁定要写哪些主体：角色卡拿到的 id 可能是配音角色行 id，也可能是人物档案 id，
 * 两者不一致时按 [CastVoicePicker.resolveCanonicalProfile] 对齐并都写锁，绝不只查自己。
 */
internal fun fishAudioLockSubjectIds(
    subjectType: String,
    subjectId: String,
    profiles: List<BookCharacterProfile>,
    rowsById: Map<String, BookCastStore.BookCharacterRow>,
): List<String> {
    if (subjectType != BookVoiceBinding.SUBJECT_CHARACTER) {
        return listOfNotNull(subjectId.takeIf(String::isNotBlank))
    }
    val row = rowsById[subjectId]
    val profile = profiles.firstOrNull { it.id == subjectId }
    val name = row?.name?.takeIf(String::isNotBlank) ?: profile?.name.orEmpty()
    val canonical = CastVoicePicker.resolveCanonicalProfile(name, subjectId, profiles)
    val ids = linkedSetOf(subjectId)
    canonical?.id?.takeIf(String::isNotBlank)?.let(ids::add)
    // 卡片主体是档案 id、角色行 id 又不同时，也把同名的唯一角色行一并锁住
    if (name.isNotBlank()) {
        val namedRows = rowsById.values.filter { it.name == name }
        if (namedRows.size == 1) {
            namedRows.single().id.takeIf(String::isNotBlank)?.let(ids::add)
        }
    }
    row?.id?.takeIf(String::isNotBlank)?.let(ids::add)
    return ids.filter(String::isNotBlank)
}

/**
 * 这一页列的是谁：档案与配音角色是同一批人，但列表**只按档案**长出来的话，
 * 角色行还活着、档案却不在（被自动清理停用、被删、两套 id 对不上、读档案被条数截断）
 * 就会让人从配音页凭空消失，而正文胶囊列表照旧找他得到。
 * 所以补一遍只有角色行的那批：以角色行为准列出来，池与音色本来就存在那一侧。
 */
internal val BookVoiceCastingSpecialSubjects: Set<String> = setOf(
    BookVoiceBinding.SUBJECT_NARRATOR,
    BookVoiceBinding.SUBJECT_UNKNOWN_MALE,
    BookVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
    BookVoiceBinding.SUBJECT_UNKNOWN,
)

internal fun castingSources(
    activeProfiles: List<BookCharacterProfile>,
    rowsById: Map<String, BookCastStore.BookCharacterRow>,
): Pair<List<BookCharacterProfile>, List<BookCastStore.BookCharacterRow>> {
    val profileIds = activeProfiles.mapTo(HashSet()) { it.id }
    return activeProfiles to rowsById.values.filterNot { it.id in profileIds }
}

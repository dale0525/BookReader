package io.legado.app.ui.book.readaloud.casting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.cast.BookCastStore
import io.legado.app.help.readaloud.cast.CastVoicePicker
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
) : ViewModel() {

    private val _uiState = MutableStateFlow(BookVoiceCastingUiState(bookUrl = bookUrl))
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<BookVoiceCastingEffect>(extraBufferCapacity = 8)
    val effects = _effects.asSharedFlow()

    private var profiles: List<BookCharacterProfile> = emptyList()
    private var castRows: Map<String, BookCastStore.BookCharacterRow> = emptyMap()
    /** 只有角色行、没有可用档案的那批：见 [castingSources]。 */
    private var orphanRows: List<BookCastStore.BookCharacterRow> = emptyList()
    private var voices: List<ReadAloudVoice> = emptyList()
    private var bindings: List<BookVoiceBinding> = emptyList()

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
            is BookVoiceCastingIntent.SetNarratorVoice -> setNarratorVoice(intent.voiceId)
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
                val (liveProfiles, castRowsById) = withContext(Dispatchers.IO) {
                    // 人物档案与配音角色是同一批人：rowsForBook 会双向补齐缺的那一边
                    // （只有档案的补成角色、只有角色的补出档案），所以先跑它再读列表，
                    // 否则老角色会在这页显示成「还没有人物档案」。
                    val rows = BookCastStore.rowsForBook(bookUrl).associateBy { it.id }
                    // 取满 500（与 prune/ensure 那几处同一口径）：DAO 是 `order by updatedAt desc
                    // limit :limit`，要的少了就把最久没动过的角色静默截掉，而每分配一章都可能多建几条。
                    bookKnowledgeGateway.getCharacterProfiles(bookUrl, 500)
                        .filter { it.status == BookCharacterProfile.STATUS_ACTIVE } to rows
                }
                profiles = liveProfiles
                castRows = castRowsById
                orphanRows = castingSources(liveProfiles, castRowsById).second
                combine(
                    voiceGateway.observeVoices(),
                    voiceGateway.observeBindings(bookUrl),
                ) { latestVoices, latestBindings -> latestVoices to latestBindings }
                    .collect { (latestVoices, latestBindings) ->
                        voices = latestVoices
                        bindings = latestBindings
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
        // 只列旁白：不列「未知男/未知女/未知」三条兜底行——旁白这里只需要选一个音色
        val specialItems = listOf(
            specialItem(BookVoiceBinding.SUBJECT_NARRATOR, CastingSubjectKind.Narrator),
        )
        val characterItems = (
            profiles.map { profile -> castingItem(profile, castRows[profile.id]) } +
                orphanRows.map { row -> castingItem(null, row) }
            ).sortedWith(
            // 拖过排序的（sortOrder > 0）就按用户排的那份走；没排过的排在后面，
            // 其中男女主 / 男女配默认置顶（角色档次 ordinal 小的在前），再按台词数、名字。
            compareBy<VoiceCastingItemUi> { if (it.sortOrder > 0) it.sortOrder else Int.MAX_VALUE }
                .thenBy { castRoleTierOf(it.role).ordinal }
                .thenByDescending { it.lineCount }
                .thenBy { it.name }
        )
        val items = (specialItems + characterItems).map { item ->
            val binding = bindingsBySubject[item.subjectType to item.subjectId]
            val voice = binding?.voiceId?.let(voicesById::get)
            item.copy(
                hasBinding = binding != null,
                voiceId = binding?.voiceId.orEmpty(),
                voiceName = voice?.displayName.orEmpty(),
                voiceAvailable = voice?.let { it.available && it.enabled } == true,
            )
        }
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
        _uiState.update {
            it.copy(
                isLoading = false,
                items = items.toImmutableList(),
                voices = voiceOptions.toImmutableList(),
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

    /**
     * 旁白的音色绑定。旁白不是角色，没有名字/声音池可存，只有这一条绑定：
     * 空 voiceId 就是删掉绑定，朗读侧回落到朗读引擎自己的默认发音人。
     */
    private fun setNarratorVoice(voiceId: String) {
        val subject = BookVoiceBinding.SUBJECT_NARRATOR
        val binding = bindings.firstOrNull {
            it.subjectType == subject && it.subjectId == subject
        }
        if (voiceId.isBlank()) {
            val doomed = binding ?: return
            viewModelScope.launch {
                try {
                    voiceGateway.deleteBinding(doomed)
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
                voiceGateway.upsertBinding(
                    BookVoiceBinding(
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
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showSaveError(e)
            }
        }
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
        if (intent.subjectType == BookVoiceBinding.SUBJECT_NARRATOR) {
            setNarratorVoice(voiceId)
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
internal fun castingSources(
    activeProfiles: List<BookCharacterProfile>,
    rowsById: Map<String, BookCastStore.BookCharacterRow>,
): Pair<List<BookCharacterProfile>, List<BookCastStore.BookCharacterRow>> {
    val profileIds = activeProfiles.mapTo(HashSet()) { it.id }
    return activeProfiles to rowsById.values.filterNot { it.id in profileIds }
}

package io.legado.app.domain.usecase

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiMessage
import io.legado.app.domain.model.AiMessageRole
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.cast.CastVoicePicker
import io.legado.app.help.readaloud.playback.FishAudioVoicePage
import io.legado.app.help.readaloud.playback.FishAudioVoiceQuery
import io.legado.app.help.readaloud.playback.FishAudioVoiceSearch
import io.legado.app.help.readaloud.playback.ReadAloudCommitLocks
import io.legado.app.help.readaloud.playback.buildFishAudioReadAloudVoice
import io.legado.app.help.readaloud.playback.isReadAloudGatewayConfigured
import io.legado.app.help.readaloud.playback.resolveReadAloudEngineSelection
import io.legado.app.help.readaloud.playback.resolveSelectableReadAloudGateway
import io.legado.app.utils.GSON
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 从 Fish Audio 公共在线音色库为本章角色/旁白自动选角。
 *
 * 两阶段：
 * 1. 匿名召回：复用 [FishAudioVoiceSearch.search]，占位引擎 `apiKey`/`baseUrl` 均为空，
 *    绝不经网关携带 API Key；8s 超时，剔除本书已占用 speakerId，每角色收敛 Top 12–20。
 * 2. 批量 AI 精排：单次请求，20s 超时；严格校验 `voiceId` 必须在对应角色候选白名单内，
 *    跨角色撞声先到先得，其余回落本地 [CastVoicePicker] 打分。
 *
 * 写入只在 per-book 提交锁 + 事务内进行，绝不覆盖 `locked = true` 或已有有效绑定；
 * 未配置有效 Fish 网关时不写任何孤儿音色/绑定；旁白兜底不修改全局 `ttsEngine`。
 */
class AutoCastOnlineVoicesUseCase(
    private val aiProfileGateway: AiProfileGateway,
    private val aiTextGateway: AiTextGateway,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
    private val readAloudVoiceGateway: ReadAloudVoiceGateway,
    private val cloudTtsEngineGateway: CloudTtsEngineGateway,
    private val readAloudSettingsGateway: ReadAloudSettingsGateway,
    /** 单书 `ttsEngine` 覆盖读取入口；默认 IO 线程查 Room，测试可注入。 */
    private val bookTtsEngineProvider: suspend (String) -> String? = { url ->
        withContext(Dispatchers.IO) { appDb.bookDao.getBook(url)?.getTtsEngine() }
    },
) {

    /** 测试可替换的检索入口，默认走匿名公共 Fish 音色检索。 */
    internal var searchVoices: suspend (CloudTtsEngine, FishAudioVoiceQuery) -> FishAudioVoicePage =
        FishAudioVoiceSearch.search

    /** 测试可替换的时钟。 */
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }

    /** 阶段 1 在线召回总预算（毫秒）；测试可调短以验证总超时收敛。 */
    internal var recallTimeoutMillis: Long = RECALL_TIMEOUT_MS

    /** 自动选角：角色优先，旁白兜底。任何异常都不向上抛出，交给本地打分/旁白兜底。 */
    suspend fun invoke(
        bookUrl: String,
        chapterIndex: Int,
        segments: List<ChapterSpeechSegment>,
        voiceSearchKeywords: Map<String, List<String>> = emptyMap(),
        reasoningLevel: AiReasoningLevel = AiReasoningLevel.OFF,
    ) {
        if (bookUrl.isBlank() || segments.isEmpty()) return
        try {
            val settings = readAloudSettingsGateway.currentSettings
            val engines = cloudTtsEngineGateway.getAll()
            val bookTtsEngine = runCatching { bookTtsEngineProvider(bookUrl) }.getOrNull()
            val gateway = resolveSelectableReadAloudGateway(
                engines = engines,
                settingsTtsEngine = settings.ttsEngine,
                bookTtsEngine = bookTtsEngine,
            )
            if (!isReadAloudGatewayConfigured(gateway)) return
            val engineId = gateway!!.id

            val voices = readAloudVoiceGateway.getVoices()
            val bindings = readAloudVoiceGateway.getBindings(bookUrl)
            val profiles = bookKnowledgeGateway.getCharacterProfiles(bookUrl, 500)
                .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
            val profilesById = profiles.associateBy(BookCharacterProfile::id)
            val voicesById = voices.associateBy(ReadAloudVoice::id)

            val narratorBinding = bindings.firstOrNull {
                it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
                    it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
            } ?: bindings.firstOrNull { it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR }
            val narratorVoiceId = narratorBinding?.voiceId?.takeIf { it.isNotBlank() }
            val narratorSpeakerId = narratorVoiceId
                ?.let(voicesById::get)
                ?.usableSpeakerId()
            val occupiedSpeakerIds = HashSet<String>()
            bindings.forEach { binding ->
                if (binding.voiceId.isNotBlank()) {
                    voicesById[binding.voiceId]?.speakerId
                        ?.takeIf(String::isNotBlank)
                        ?.let(occupiedSpeakerIds::add)
                }
            }
            // 全局/单书默认旁白（ReadAloudEngineSelection.speakerId 非空）存在时：
            // 1) 无单书旁白绑定则占用其 speakerId，避免角色与默认旁白撞声；
            // 2) 绝不触发在线旁白兜底写入单书绑定，避免静默覆盖用户默认旁白。
            val defaultNarratorSpeakerId = resolveReadAloudEngineSelection(
                settings.ttsEngine,
                bookTtsEngine,
            )?.speakerId?.takeIf(String::isNotBlank)
            val hasGlobalDefaultNarrator = defaultNarratorSpeakerId != null
            val effectiveNarratorSpeakerId = narratorSpeakerId ?: defaultNarratorSpeakerId
            if (narratorSpeakerId == null && defaultNarratorSpeakerId != null) {
                occupiedSpeakerIds += defaultNarratorSpeakerId
            }
            val narratorNeedsCasting = if (narratorBinding == null) {
                !hasGlobalDefaultNarrator
            } else {
                !narratorBinding.locked && narratorBinding.voiceId.isBlank()
            }
            val localUsableFishVoices = voices.filter { voice ->
                voice.engineType == ReadAloudVoice.ENGINE_CLOUD &&
                    voice.engineId == engineId &&
                    voice.enabled && voice.available && !voice.excluded &&
                    voice.speakerId.isNotBlank() && voice.speakerId !in occupiedSpeakerIds
            }
            val narratorNeedsOnline =
                narratorNeedsCasting && !hasGlobalDefaultNarrator && localUsableFishVoices.isEmpty()

            val chapterCharacterIds = segments.mapNotNull { it.characterId }.distinct()
            val pendingCharacters = chapterCharacterIds.mapNotNull { id ->
                val profile = profilesById[id] ?: return@mapNotNull null
                val binding = bindings.firstOrNull {
                    it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER && it.subjectId == id
                }
                val recastAutoCollision = binding != null &&
                    !binding.locked &&
                    binding.source == BookVoiceBinding.SOURCE_AUTO &&
                    bindingCollidesWithNarrator(
                        binding = binding,
                        narratorVoiceId = narratorVoiceId,
                        narratorSpeakerId = effectiveNarratorSpeakerId,
                        voicesById = voicesById,
                    )
                val needsCasting = binding == null ||
                    (!binding.locked && binding.voiceId.isBlank()) ||
                    recastAutoCollision
                if (!needsCasting) return@mapNotNull null
                val keywords = voiceSearchKeywords[id].orEmpty()
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .distinct()
                CharacterTarget(
                    profile = profile,
                    keywords = keywords,
                    frequency = segments.count { it.characterId == id },
                )
            }.sortedWith(
                compareByDescending<CharacterTarget> { it.frequency }
                    .thenBy { if (it.keywords.isEmpty()) 1 else 0 }
                    .thenBy { it.profile.id },
            )

            if (pendingCharacters.isEmpty() && !narratorNeedsOnline) return

            val localBySpeakerId = localUsableFishVoices
                .associateBy(ReadAloudVoice::speakerId)
            val localCandidates = localBySpeakerId.values.mapIndexed { index, voice ->
                voice.toLocalCandidate(index)
            }

            val placeholderEngine = CloudTtsEngine(
                id = PUBLIC_ENGINE_ID,
                name = "Fish Audio",
                provider = CloudTtsProviderType.FishAudio,
                baseUrl = "",
                apiKey = "",
            )
            val onlineTargets = pendingCharacters.take(MAX_ONLINE_CHARACTERS)
            // 阶段 1 总预算：并行跑角色召回与旁白召回，统一 deadline + 外層 8s 平仓，
            // 避免单个 8s 超时叠加到 6 批 + 旁白（最坏 56s）。
            val budgetMillis = recallTimeoutMillis.coerceAtLeast(1L)
            val deadlineNanos = System.nanoTime() + budgetMillis * 1_000_000L
            val circuitOpen = AtomicBoolean(false)
            val recalledByCharacter = ConcurrentHashMap<String, List<Candidate>>()
            var narratorCandidates: List<Candidate> = emptyList()
            val recallSemaphore = Semaphore(MAX_CONCURRENT_RECALLS)
            withTimeoutOrNull(budgetMillis) {
                coroutineScope {
                    val characterJobs = onlineTargets.map { target ->
                        async {
                            recallSemaphore.withPermit {
                                val (characterId, candidates) = recallForCharacter(
                                    bookUrl = bookUrl,
                                    target = target,
                                    engine = placeholderEngine,
                                    engineId = engineId,
                                    occupiedSpeakerIds = occupiedSpeakerIds,
                                    localBySpeakerId = localBySpeakerId,
                                    localCandidates = localCandidates,
                                    deadlineNanos = deadlineNanos,
                                    circuitOpen = circuitOpen,
                                )
                                recalledByCharacter[characterId] = candidates
                            }
                        }
                    }
                    val narratorJob = if (narratorNeedsOnline) {
                        async {
                            narratorCandidates = recallSemaphore.withPermit {
                                recallNarrator(
                                    engine = placeholderEngine,
                                    engineId = engineId,
                                    occupiedSpeakerIds = occupiedSpeakerIds,
                                    localBySpeakerId = localBySpeakerId,
                                    deadlineNanos = deadlineNanos,
                                    circuitOpen = circuitOpen,
                                )
                            }
                        }
                    } else {
                        null
                    }
                    characterJobs.awaitAll()
                    narratorJob?.await()
                }
            }

            val candidatesByCharacter = LinkedHashMap<String, List<Candidate>>()
            for (target in pendingCharacters) {
                val candidates = recalledByCharacter[target.profile.id]
                    ?: rankCandidates(
                        bookUrl = bookUrl,
                        profile = target.profile,
                        keywords = target.keywords,
                        candidates = localCandidates,
                        isNarrator = false,
                    )
                candidatesByCharacter[target.profile.id] = candidates
            }

            val aiSelections = if (pendingCharacters.any {
                    candidatesByCharacter[it.profile.id].orEmpty().isNotEmpty()
                }
            ) {
                requestAiSelections(
                    bookUrl = bookUrl,
                    targets = pendingCharacters,
                    candidatesByCharacter = candidatesByCharacter,
                    reasoningLevel = reasoningLevel,
                )
            } else {
                emptyMap()
            }

            val selections = mutableListOf<PendingSelection>()
            val usedSpeakerIds = HashSet(occupiedSpeakerIds)
            val usedVoiceIds = HashSet<String>()
            val usage = bindings
                .filter { it.voiceId.isNotBlank() }
                .groupingBy { it.voiceId }
                .eachCount()
                .toMutableMap()

            for (target in pendingCharacters) {
                val available = candidatesByCharacter[target.profile.id].orEmpty().filter {
                    it.speakerId !in usedSpeakerIds && it.voiceId !in usedVoiceIds
                }
                if (available.isEmpty()) continue
                val aiVoiceId = aiSelections[target.profile.id]
                val aiCandidate = aiVoiceId?.let { id -> available.firstOrNull { it.voiceId == id } }
                val chosen = aiCandidate ?: run {
                    val pickedId = CastVoicePicker.chooseVoiceId(
                        candidates = available.map {
                            CastVoicePicker.VoiceCandidate(it.voiceId, it.traits)
                        },
                        character = CastVoicePicker.CharacterVoiceProfile(
                            voiceGender = target.profile.voiceGender,
                            ageBand = target.profile.voiceAgeBand,
                            timbreTags = characterTimbreTags(target.profile),
                        ),
                        isNarrator = false,
                        usage = usage,
                        bookUrl = bookUrl,
                        canonicalName = target.profile.name,
                    )
                    pickedId?.let { id -> available.firstOrNull { it.voiceId == id } }
                } ?: continue
                selections += PendingSelection(
                    subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                    subjectId = target.profile.id,
                    candidate = chosen,
                    confidence = if (aiCandidate != null) 0.9f else 0.7f,
                )
                usedSpeakerIds += chosen.speakerId
                usedVoiceIds += chosen.voiceId
                usage[chosen.voiceId] = (usage[chosen.voiceId] ?: 0) + 1
            }

            if (narratorNeedsCasting) {
                val narratorPick = narratorCandidates
                    .filter { it.speakerId !in usedSpeakerIds && it.voiceId !in usedVoiceIds }
                    .sortedWith(
                        compareByDescending<Candidate> { it.traits.narratorScore }
                            .thenBy { it.order }
                            .thenBy { it.voiceId },
                    )
                    .firstOrNull()
                if (narratorPick != null) {
                    selections += PendingSelection(
                        subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                        subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                        candidate = narratorPick,
                        confidence = 0.85f,
                    )
                }
            }

            if (selections.isNotEmpty()) {
                persistSelections(bookUrl, engineId, selections, effectiveNarratorSpeakerId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // 全链路异常/断网/超时：保持静默，BuildSpeechPlan 继续本地 CastVoicePicker → 旁白。
        }
    }

    /**
     * 轻量旁白兜底：仅当本书没有任何 `read_aloud_voices`、没有旁白绑定且已配置 Fish 网关时，
     * 匿名从 `tag=narration` 按 narratorScore 选一个保存并绑定（不调用 AI，不改全局 ttsEngine）。
     */
    suspend fun ensureNarratorFallback(bookUrl: String) {
        if (bookUrl.isBlank()) return
        try {
            val settings = readAloudSettingsGateway.currentSettings
            val engines = cloudTtsEngineGateway.getAll()
            val bookTtsEngine = runCatching { bookTtsEngineProvider(bookUrl) }.getOrNull()
            val gateway = resolveSelectableReadAloudGateway(
                engines = engines,
                settingsTtsEngine = settings.ttsEngine,
                bookTtsEngine = bookTtsEngine,
            )
            if (!isReadAloudGatewayConfigured(gateway)) return
            val engineId = gateway!!.id
            // 全局/单书默认旁白已配置时不写单书旁白绑定，避免静默覆盖用户默认选择。
            val defaultSpeakerId = resolveReadAloudEngineSelection(
                settings.ttsEngine,
                bookTtsEngine,
            )?.speakerId?.takeIf(String::isNotBlank)
            if (defaultSpeakerId != null) return
            val voices = readAloudVoiceGateway.getVoices()
            val bindings = readAloudVoiceGateway.getBindings(bookUrl)
            val narratorBinding = bindings.firstOrNull {
                it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR
            }
            val narratorUnset = narratorBinding == null ||
                (!narratorBinding.locked && narratorBinding.voiceId.isBlank())
            if (!narratorUnset) return
            val voicesById = voices.associateBy(ReadAloudVoice::id)
            val occupiedSpeakerIds = HashSet<String>()
            bindings.forEach { binding ->
                if (binding.voiceId.isNotBlank()) {
                    voicesById[binding.voiceId]?.speakerId
                        ?.takeIf(String::isNotBlank)
                        ?.let(occupiedSpeakerIds::add)
                }
            }
            // 只用当前生效网关下可用且未占用的 Fish 音色判空：残留禁用/排除/旧 engineId 音色不再阻塞兵底。
            val localUsableFishVoices = voices.filter { voice ->
                voice.engineType == ReadAloudVoice.ENGINE_CLOUD &&
                    voice.engineId == engineId &&
                    voice.enabled && voice.available && !voice.excluded &&
                    voice.speakerId.isNotBlank() && voice.speakerId !in occupiedSpeakerIds
            }
            if (localUsableFishVoices.isNotEmpty()) return

            val placeholderEngine = CloudTtsEngine(
                id = PUBLIC_ENGINE_ID,
                name = "Fish Audio",
                provider = CloudTtsProviderType.FishAudio,
                baseUrl = "",
                apiKey = "",
            )
            val budgetMillis = recallTimeoutMillis.coerceAtLeast(1L)
            val deadlineNanos = System.nanoTime() + budgetMillis * 1_000_000L
            val circuitOpen = AtomicBoolean(false)
            val candidates = withTimeoutOrNull(budgetMillis) {
                recallNarrator(
                    engine = placeholderEngine,
                    engineId = engineId,
                    occupiedSpeakerIds = occupiedSpeakerIds,
                    localBySpeakerId = emptyMap(),
                    deadlineNanos = deadlineNanos,
                    circuitOpen = circuitOpen,
                )
            }.orEmpty()
            val picked = candidates
                .sortedWith(
                    compareByDescending<Candidate> { it.traits.narratorScore }
                        .thenBy { it.order }
                        .thenBy { it.voiceId },
                )
                .firstOrNull() ?: return
            persistSelections(
                bookUrl = bookUrl,
                engineId = engineId,
                selections = listOf(
                    PendingSelection(
                        subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                        subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                        candidate = picked,
                        confidence = 0.85f,
                    ),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // 旁白兜底失败静默，播放链路继续使用默认路由。
        }
    }

    private suspend fun recallForCharacter(
        bookUrl: String,
        target: CharacterTarget,
        engine: CloudTtsEngine,
        engineId: String,
        occupiedSpeakerIds: Set<String>,
        localBySpeakerId: Map<String, ReadAloudVoice>,
        localCandidates: List<Candidate>,
        deadlineNanos: Long,
        circuitOpen: AtomicBoolean,
    ): Pair<String, List<Candidate>> {
        val derivedKeyword = fallbackKeyword(target.profile)
        val keywordTitles = if (target.keywords.isEmpty()) {
            listOf(derivedKeyword)
        } else {
            target.keywords.distinct().take(2)
        }
        val bySpeakerId = LinkedHashMap<String, Candidate>()
        var order = 0
        val queriedTitles = LinkedHashSet<String>()
        fun collect(page: FishAudioVoicePage) {
            for (descriptor in page.voices) {
                if (descriptor.id.isBlank()) continue
                if (descriptor.id in occupiedSpeakerIds) continue
                if (bySpeakerId.containsKey(descriptor.id)) continue
                bySpeakerId[descriptor.id] = descriptor.toOnlineCandidate(
                    engineId = engineId,
                    existing = localBySpeakerId[descriptor.id],
                    order = order++,
                )
            }
        }
        for (title in keywordTitles) {
            if (!queriedTitles.add(title)) continue
            val page = fetchVoices(
                engine = engine,
                query = characterQuery(title),
                deadlineNanos = deadlineNanos,
                circuitOpen = circuitOpen,
            ) ?: break
            collect(page)
        }
        // 关键词检索 0 条且预算未耗尽：补 1 次宽泛查询（性别/年龄词或空标题）。
        if (bySpeakerId.isEmpty() && !circuitOpen.get() && remainingMillis(deadlineNanos) > 0L) {
            val broadTitle = buildList {
                if (derivedKeyword.isNotEmpty() && derivedKeyword !in queriedTitles) {
                    add(derivedKeyword)
                }
                if ("" !in queriedTitles) add("")
            }.firstOrNull()
            if (broadTitle != null && queriedTitles.add(broadTitle)) {
                fetchVoices(
                    engine = engine,
                    query = characterQuery(broadTitle),
                    deadlineNanos = deadlineNanos,
                    circuitOpen = circuitOpen,
                )?.let(::collect)
            }
        }
        for (local in localCandidates) {
            bySpeakerId.putIfAbsent(local.speakerId, local)
        }
        val ranked = rankCandidates(
            bookUrl = bookUrl,
            profile = target.profile,
            keywords = target.keywords,
            candidates = bySpeakerId.values.toList(),
            isNarrator = false,
        )
        return target.profile.id to ranked
    }

    private suspend fun recallNarrator(
        engine: CloudTtsEngine,
        engineId: String,
        occupiedSpeakerIds: Set<String>,
        localBySpeakerId: Map<String, ReadAloudVoice>,
        deadlineNanos: Long,
        circuitOpen: AtomicBoolean,
    ): List<Candidate> {
        val query = FishAudioVoiceQuery(
            pageSize = PAGE_SIZE,
            pageNumber = 1,
            title = "",
            language = "zh",
            tag = NARRATION_TAG,
            sortBy = SORT_BY_TASK_COUNT,
        )
        val page = fetchVoices(
            engine = engine,
            query = query,
            deadlineNanos = deadlineNanos,
            circuitOpen = circuitOpen,
        ) ?: return emptyList()
        val bySpeakerId = LinkedHashMap<String, Candidate>()
        var order = 0
        for (descriptor in page.voices) {
            if (descriptor.id.isBlank()) continue
            if (descriptor.id in occupiedSpeakerIds) continue
            if (bySpeakerId.containsKey(descriptor.id)) continue
            bySpeakerId[descriptor.id] = descriptor.toOnlineCandidate(
                engineId = engineId,
                existing = localBySpeakerId[descriptor.id],
                order = order++,
            )
        }
        return bySpeakerId.values.toList()
    }

    /** 阶段 1 统一拉取：受总 deadline 约束；超时/网络错误熔断同轮后续查询；外部取消原样传播。 */
    private suspend fun fetchVoices(
        engine: CloudTtsEngine,
        query: FishAudioVoiceQuery,
        deadlineNanos: Long,
        circuitOpen: AtomicBoolean,
    ): FishAudioVoicePage? {
        if (circuitOpen.get()) return null
        val remaining = remainingMillis(deadlineNanos)
        if (remaining <= 0L) return null
        val page = try {
            withTimeoutOrNull(remaining) { searchVoices(engine, query) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            circuitOpen.set(true)
            return null
        }
        if (page == null) circuitOpen.set(true)
        return page
    }

    private fun remainingMillis(deadlineNanos: Long): Long =
        ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)

    private fun characterQuery(title: String) = FishAudioVoiceQuery(
        pageSize = PAGE_SIZE,
        pageNumber = 1,
        title = title,
        language = "zh",
        tag = CHARACTER_VOICE_TAG,
        sortBy = SORT_BY_TASK_COUNT,
    )

    /** 无 AI 检索词时按性别/年龄推导 1 个中文宽泛检索词（如 "青年男声" / "老年女声"）。 */
    private fun fallbackKeyword(profile: BookCharacterProfile): String {
        val gender = when (profile.voiceGender) {
            BookCharacterProfile.VOICE_GENDER_MALE -> "男声"
            BookCharacterProfile.VOICE_GENDER_FEMALE -> "女声"
            else -> ""
        }
        val age = when (profile.voiceAgeBand) {
            BookCharacterProfile.VOICE_AGE_CHILD -> "童声"
            BookCharacterProfile.VOICE_AGE_TEEN -> "少年"
            BookCharacterProfile.VOICE_AGE_YOUNG_ADULT -> "青年"
            BookCharacterProfile.VOICE_AGE_ADULT -> "中年"
            BookCharacterProfile.VOICE_AGE_ELDERLY -> "老年"
            else -> ""
        }
        return when {
            age == "童声" -> "童声"
            age == "少年" && profile.voiceGender == BookCharacterProfile.VOICE_GENDER_FEMALE -> "少女"
            age.isNotEmpty() && gender.isNotEmpty() -> "$age$gender"
            age.isNotEmpty() -> age
            else -> gender
        }
    }

    /** 与 BuildSpeechPlan 同口径：合并 tagsJson 与 personality 分词，AI 建档的性格也能参与本地打分。 */
    private fun characterTimbreTags(profile: BookCharacterProfile): List<String> {
        val tagWords = CastVoicePicker.parseTags(profile.tagsJson)
        val personalityWords = profile.personality
            .split('、', '，', ',', ' ', '/', '；', ';')
            .map(String::trim)
            .filter(String::isNotEmpty)
        return (tagWords + personalityWords).distinct()
    }

    private suspend fun requestAiSelections(
        bookUrl: String,
        targets: List<CharacterTarget>,
        candidatesByCharacter: Map<String, List<Candidate>>,
        reasoningLevel: AiReasoningLevel,
    ): Map<String, String> {
        val preset = try {
            aiProfileGateway.getTaskPreset(AiTaskType.ANALYZE_SPEECH)
                ?: aiProfileGateway.getTaskPreset(AiTaskType.CHAT)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        } ?: return emptyMap()

        val payload = mapOf(
            "characters" to targets.mapNotNull { target ->
                val candidates = candidatesByCharacter[target.profile.id].orEmpty()
                if (candidates.isEmpty()) return@mapNotNull null
                mapOf(
                    "characterId" to target.profile.id,
                    "name" to target.profile.name,
                    "aliases" to CastVoicePicker.parseTags(target.profile.aliasesJson),
                    "voiceGender" to target.profile.voiceGender,
                    "voiceAgeBand" to target.profile.voiceAgeBand,
                    "personality" to target.profile.personality,
                    "candidates" to candidates.map { candidate ->
                        mapOf(
                            "voiceId" to candidate.voiceId,
                            "title" to candidate.title,
                            "tags" to candidate.tags,
                            "voiceGender" to candidate.traits.voiceGender,
                            "ageBand" to candidate.traits.ageBand,
                            "narratorScore" to candidate.traits.narratorScore,
                        )
                    },
                )
            },
        )
        val params = aiCastSelectionParams(preset, reasoningLevel)
        val request = AiGenerateRequest(
            model = preset.model,
            messages = listOf(
                AiMessage(AiMessageRole.SYSTEM, AI_SYSTEM_PROMPT),
                AiMessage(AiMessageRole.USER, GSON.toJson(payload)),
            ),
            params = params,
            timeoutMillis = AI_TIMEOUT_MS,
        )
        val text = try {
            withTimeout(AI_TIMEOUT_MS) { aiTextGateway.generate(request).getOrThrow().text }
        } catch (timeout: TimeoutCancellationException) {
            return emptyMap()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return emptyMap()
        }
        return parseSelections(text, targets, candidatesByCharacter)
    }

    private fun parseSelections(
        text: String,
        targets: List<CharacterTarget>,
        candidatesByCharacter: Map<String, List<Candidate>>,
    ): Map<String, String> {
        val root = runCatching { parseRootObject(text) }.getOrNull() ?: return emptyMap()
        val array = root.get("selections")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray ?: return emptyMap()
        val targetIds = targets.mapTo(HashSet()) { it.profile.id }
        val result = LinkedHashMap<String, String>()
        val selectedSpeakerIds = HashSet<String>()
        for (element in array) {
            val item = runCatching { element.asJsonObject }.getOrNull() ?: continue
            val characterId = item.optionalString("characterId")?.trim().orEmpty()
            val voiceId = item.optionalString("voiceId")?.trim().orEmpty()
            if (characterId.isEmpty() || voiceId.isEmpty()) continue
            if (characterId !in targetIds) continue
            if (result.containsKey(characterId)) continue
            val candidate = candidatesByCharacter[characterId].orEmpty()
                .firstOrNull { it.voiceId == voiceId } ?: continue
            if (candidate.speakerId in selectedSpeakerIds) continue
            result[characterId] = voiceId
            selectedSpeakerIds += candidate.speakerId
        }
        return result
    }

    private fun parseRootObject(text: String): JsonObject {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        require(start >= 0 && end > start) { "AI response is not a JSON object" }
        val parsed = JsonParser.parseString(text.substring(start, end + 1))
        require(parsed.isJsonObject) { "AI response root is not a JSON object" }
        return parsed.asJsonObject
    }

    private fun JsonObject.optionalString(name: String): String? =
        get(name)?.takeUnless { it.isJsonNull }?.asString

    private fun rankCandidates(
        bookUrl: String,
        profile: BookCharacterProfile,
        keywords: List<String>,
        candidates: List<Candidate>,
        isNarrator: Boolean,
    ): List<Candidate> {
        if (candidates.isEmpty()) return emptyList()
        val voiceProfile = CastVoicePicker.CharacterVoiceProfile(
            voiceGender = profile.voiceGender,
            ageBand = profile.voiceAgeBand,
            timbreTags = characterTimbreTags(profile),
        )
        return candidates.sortedWith(
            compareByDescending<Candidate> { candidate ->
                CastVoicePicker.scoreVoice(voiceProfile, candidate.traits, isNarrator) +
                    keywordMatchBonus(candidate, keywords)
            }.thenBy { it.order }
                .thenBy { CastVoicePicker.stableHash(bookUrl, profile.name, it.voiceId) },
        ).take(MAX_CANDIDATES_PER_CHARACTER)
    }

    private fun keywordMatchBonus(candidate: Candidate, keywords: List<String>): Int {
        if (keywords.isEmpty()) return 0
        val haystack = (listOf(candidate.title) + candidate.tags)
            .joinToString(" ")
            .lowercase()
        return if (keywords.any { haystack.contains(it.lowercase()) }) KEYWORD_MATCH_BONUS else 0
    }

    private fun CloudTtsVoiceDescriptor.toOnlineCandidate(
        engineId: String,
        existing: ReadAloudVoice?,
        order: Int,
    ): Candidate {
        val traitsJson = traitsJson.takeIf(String::isNotBlank)
            ?: existing?.traitsJson.orEmpty()
        val traits = CastVoicePicker.parseTraits(traitsJson)
        return Candidate(
            voiceId = SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, engineId, id),
            speakerId = id,
            title = displayName.ifBlank { id },
            tags = traits.timbreTags,
            traits = traits,
            descriptor = this,
            existing = existing,
            order = order,
        )
    }

    private fun ReadAloudVoice.toLocalCandidate(order: Int): Candidate {
        val traits = CastVoicePicker.parseTraits(traitsJson)
        return Candidate(
            voiceId = id,
            speakerId = speakerId,
            title = displayName.ifBlank { speakerId },
            tags = traits.timbreTags,
            traits = traits,
            descriptor = null,
            existing = this,
            order = order,
        )
    }

    private suspend fun persistSelections(
        bookUrl: String,
        engineId: String,
        selections: List<PendingSelection>,
        defaultNarratorSpeakerId: String? = null,
    ) {
        ReadAloudCommitLocks.withLock(bookUrl) {
            readAloudVoiceGateway.withTransaction {
                val now = nowProvider()
                val bindings = readAloudVoiceGateway.getBindings(bookUrl).toMutableList()
                val voicesById = readAloudVoiceGateway.getVoices()
                    .associateBy(ReadAloudVoice::id)
                    .toMutableMap()
                for (selection in selections) {
                    val current = bindings.firstOrNull {
                        it.subjectType == selection.subjectType &&
                            it.subjectId == selection.subjectId
                    }
                    val freshNarratorBinding = bindings.firstOrNull {
                        it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
                            it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
                    } ?: bindings.firstOrNull {
                        it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR
                    }
                    val freshNarratorVoiceId =
                        freshNarratorBinding?.voiceId?.takeIf { it.isNotBlank() }
                    val freshNarratorSpeakerId = freshNarratorVoiceId
                        ?.let(voicesById::get)
                        ?.usableSpeakerId()
                        ?: defaultNarratorSpeakerId
                    // 绝不覆盖 locked=true 或已有有效绑定；仅允许无绑定、未锁定空 voiceId，
                    // 或未锁定且与旁白撞声的历史自动绑定重新在线选角。
                    val blankUnlocked = current != null &&
                        !current.locked && current.voiceId.isBlank()
                    val recastAutoCollision = current != null &&
                        !current.locked &&
                        current.source == BookVoiceBinding.SOURCE_AUTO &&
                        current.voiceId.isNotBlank() &&
                        bindingCollidesWithNarrator(
                            binding = current,
                            narratorVoiceId = freshNarratorVoiceId,
                            narratorSpeakerId = freshNarratorSpeakerId,
                            voicesById = voicesById,
                        )
                    if (current != null && !blankUnlocked && !recastAutoCollision) {
                        continue
                    }
                    val occupiedByOthers = bindings
                        .filter {
                            it !== current && it.voiceId.isNotBlank() &&
                                !(it.subjectType == selection.subjectType &&
                                    it.subjectId == selection.subjectId)
                        }
                        .mapNotNull { binding ->
                            voicesById[binding.voiceId]?.speakerId
                                ?.takeIf(String::isNotBlank)
                        }
                        .toSet()
                    if (selection.candidate.speakerId in occupiedByOthers ||
                        selection.candidate.voiceId in bindings
                            .filter { it !== current }
                            .map { it.voiceId }
                            .toSet()
                    ) {
                        continue
                    }
                    val descriptor = selection.candidate.descriptor
                    if (descriptor != null) {
                        val existing = readAloudVoiceGateway.getVoice(selection.candidate.voiceId)
                            ?: selection.candidate.existing
                        val voice = buildFishAudioReadAloudVoice(
                            engineId = engineId,
                            descriptor = descriptor,
                            existing = existing,
                            now = now,
                        )
                        readAloudVoiceGateway.upsertVoice(voice)
                        voicesById[voice.id] = voice
                    } else {
                        val existing = selection.candidate.existing ?: continue
                        if (voicesById[existing.id] == null) {
                            readAloudVoiceGateway.upsertVoice(existing)
                            voicesById[existing.id] = existing
                        }
                    }
                    val binding = BookVoiceBinding(
                        bookUrl = bookUrl,
                        subjectType = selection.subjectType,
                        subjectId = selection.subjectId,
                        voiceId = selection.candidate.voiceId,
                        locked = false,
                        source = BookVoiceBinding.SOURCE_AUTO,
                        confidence = selection.confidence,
                        createdAt = current?.createdAt ?: now,
                        updatedAt = now,
                    )
                    readAloudVoiceGateway.upsertBinding(binding)
                    bindings.removeAll {
                        it.subjectType == selection.subjectType &&
                            it.subjectId == selection.subjectId
                    }
                    bindings += binding
                }
            }
        }
    }

    private fun ReadAloudVoice.usableSpeakerId(): String? =
        speakerId.takeIf { it.isNotBlank() && enabled && available && !excluded }

    private fun bindingCollidesWithNarrator(
        binding: BookVoiceBinding,
        narratorVoiceId: String?,
        narratorSpeakerId: String?,
        voicesById: Map<String, ReadAloudVoice>,
    ): Boolean {
        if (binding.voiceId.isBlank()) return false
        if (!narratorVoiceId.isNullOrBlank() && binding.voiceId == narratorVoiceId) return true
        val speakerId = voicesById[binding.voiceId]?.speakerId?.takeIf(String::isNotBlank)
            ?: return false
        return !narratorSpeakerId.isNullOrBlank() && speakerId == narratorSpeakerId
    }

    private data class CharacterTarget(
        val profile: BookCharacterProfile,
        val keywords: List<String>,
        val frequency: Int,
    )

    private data class Candidate(
        val voiceId: String,
        val speakerId: String,
        val title: String,
        val tags: List<String>,
        val traits: CastVoicePicker.VoiceTraits,
        val descriptor: CloudTtsVoiceDescriptor?,
        val existing: ReadAloudVoice?,
        val order: Int,
    )

    private data class PendingSelection(
        val subjectType: String,
        val subjectId: String,
        val candidate: Candidate,
        val confidence: Float,
    )

    companion object {
        internal const val RECALL_TIMEOUT_MS = 8_000L
        internal const val AI_TIMEOUT_MS = 20_000L
        internal const val PAGE_SIZE = 20
        internal const val MAX_ONLINE_CHARACTERS = 12
        internal const val MAX_CANDIDATES_PER_CHARACTER = 20
        internal const val MAX_CONCURRENT_RECALLS = 4
        internal const val CHARACTER_VOICE_TAG = "character-voice"
        internal const val NARRATION_TAG = "narration"
        internal const val SORT_BY_TASK_COUNT = "task_count"
        private const val PUBLIC_ENGINE_ID = "fish-public-model"
        private const val KEYWORD_MATCH_BONUS = 20
        private const val AI_SYSTEM_PROMPT =
            "You are a voice casting director for Fish Audio Chinese voice models. " +
                "For each character, pick the single best matching voiceId from that character's " +
                "own candidates list. Match gender, age band and personality; never invent voiceId " +
                "values outside the candidate list and never assign the same voice to two characters " +
                "unless unavoidable. Return only one JSON object: " +
                "{\"selections\":[{\"characterId\":string,\"voiceId\":string}]}."
    }
}

/** 与 `AiCastAssignUseCase` 同口径：沿用预设参数，只收敛 temperature 与推理档位。 */
internal fun aiCastSelectionParams(
    preset: AiTaskPresetConfig,
    reasoningLevel: AiReasoningLevel = AiReasoningLevel.OFF,
): AiGenerationParams = preset.params.copy(
    temperature = 0f,
    reasoningLevel = reasoningLevel
        .takeUnless { it == AiReasoningLevel.AUTO }
        ?: preset.params.reasoningLevel,
)

package io.legado.app.domain.usecase

import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.CharacterPerformanceProfile
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechVoiceSelection
import io.legado.app.help.readaloud.cast.LegacyVoiceBindingBackfill
import io.legado.app.help.readaloud.cast.CastVoicePicker

/**
 * 生成章节朗读计划：音色解析严格遵循「角色权威绑定 → 同性别未占用备用音色 → 书籍旁白 → 全局默认」。
 *
 * 首次出现且无权威绑定的角色与旁白会走 [CastVoicePicker] 的人设打分选音（写 `locked = false` 的
 * 自动绑定），已有 `locked = true` 手动锁定永远不会被覆盖。任何实际发生的降级都会通过
 * [onVoiceFallback] 上报，供播放器降级状态通道消费。
 *
 * 两阶段执行：
 * 1. 先一次性回填旧镜像绑定并确定整章所有角色的权威/自动绑定；
 * 2. 再基于整章最终已占用绑定集合为失效角色构建降级链，避免备用音色被后续自动绑定抢走。
 */
class BuildSpeechPlanUseCase(
    private val voiceGateway: ReadAloudVoiceGateway,
) {

    private data class CharacterResolution(
        val boundVoice: ReadAloudVoice? = null,
        val fallbackRequestedId: String? = null,
        val fallbackReason: String? = null,
        val noBinding: Boolean = false,
    )

    /** 标题不经过正文的正则角色覆盖，也不要求正文中必须存在旁白片段。 */
    suspend fun narrationVoice(
        bookUrl: String,
        preferredDefaultVoiceId: String? = null,
        useMultiSpeaker: Boolean = true,
        /** 建计划前的一次性老用户回填；测试等无 DB 环境失败时容错不阻断纯内存规划。 */
        backfillLegacyBindings: suspend (String) -> Unit = { target ->
            LegacyVoiceBindingBackfill.backfill(target)
        },
    ): SpeechVoiceSelection {
        val voices = voiceGateway.getEnabledVoices()
        val voicesById = voices.associateBy(ReadAloudVoice::id)
        val globalBindings = globalBindingMap()
        val defaultVoice = preferredDefaultVoiceId?.let(voicesById::get)
            ?: globalBindings.narratorVoice(voicesById)
        // 关闭多角色时严禁执行旁白自动选音写库
        if (!useMultiSpeaker) return narrationVoice(null, defaultVoice, false)
        runCatching { backfillLegacyBindings(bookUrl) }
        val bindings = voiceGateway.getBindings(bookUrl)
            .associateBy { it.subjectType to it.subjectId }
            .toMutableMap()
        val usage = characterUsage(bindings.values)
        val traitsById = voices.associate { it.id to CastVoicePicker.parseTraits(it.traitsJson) }
        val narrator = resolveNarrator(
            bookUrl, bindings, voices, voicesById, usage, onVoiceFallback = {},
            defaultVoice = defaultVoice, traitsById = traitsById,
        )
        return narrationVoice(narrator, defaultVoice, true)
    }

    private fun narrationVoice(
        narrator: ReadAloudVoice?,
        defaultVoice: ReadAloudVoice?,
        useMultiSpeaker: Boolean,
    ): SpeechVoiceSelection {
        val primary = if (useMultiSpeaker) narrator ?: defaultVoice else defaultVoice
        val fallback = if (useMultiSpeaker) {
            listOfNotNull(narrator, defaultVoice).distinctBy(ReadAloudVoice::id)
                .filterNot { it.id == primary?.id }
        } else {
            emptyList()
        }
        return SpeechVoiceSelection(primary, fallback)
    }

    suspend operator fun invoke(
        bookUrl: String,
        segments: List<ChapterSpeechSegment>,
        preferredDefaultVoiceId: String? = null,
        characterPerformances: Map<String, CharacterPerformanceProfile> = emptyMap(),
        useMultiSpeaker: Boolean = true,
        /** 角色绑定音色不可用/禁用/缺失、按固定降级链回退时的只读通知（供降级状态通道消费）。 */
        onVoiceFallback: (ReadAloudDegradeState.VoiceFallbackNotice) -> Unit = {},
        /** 建计划前的一次性老用户回填；默认实现走 CastAssignmentStore，失败不阻断纯内存规划。 */
        backfillLegacyBindings: suspend (String) -> Unit = { target ->
            LegacyVoiceBindingBackfill.backfill(target)
        },
    ): List<SpeechPlanItem> {
        val voices = voiceGateway.getEnabledVoices()
        val voicesById = voices.associateBy(ReadAloudVoice::id)
        val globalBindings = globalBindingMap()
        val defaultVoice = preferredDefaultVoiceId?.let(voicesById::get)
            ?: globalBindings.narratorVoice(voicesById)
        if (!useMultiSpeaker) {
            // 关闭多角色：不解析/不自动写旁白或角色绑定，整章回到默认音色。
            // 同时把角色归属/情绪投影成统一旁白，让 SmartMerge 能把整章贪心合并到 ~250 字。
            return segments.map { segment ->
                SpeechPlanItem(
                    segment = segment.copy(
                        roleType = SpeechRoleType.Narrator,
                        characterId = null,
                        characterName = "",
                        emotion = SpeechEmotion.Neutral.storageValue,
                    ),
                    voice = defaultVoice,
                    fallbackVoices = emptyList(),
                    characterPerformance = null,
                )
            }
        }
        // 建计划前先做一次性 legacy 回填，再接权威绑定，防止旧绑定 A 被自动选音 B 抢占
        runCatching { backfillLegacyBindings(bookUrl) }
        val bindings = voiceGateway.getBindings(bookUrl)
            .associateBy { it.subjectType to it.subjectId }
            .toMutableMap()
        val traitsById = voices.associate { it.id to CastVoicePicker.parseTraits(it.traitsJson) }
        val narrator = resolveNarrator(
            bookUrl, bindings, voices, voicesById, characterUsage(bindings.values),
            onVoiceFallback, defaultVoice = defaultVoice, traitsById = traitsById,
        )
        fun presentableView(roleType: SpeechRoleType): Pair<ReadAloudVoice?, List<ReadAloudVoice>> =
            when (roleType) {
                SpeechRoleType.Narrator -> {
                    val primary = narrator ?: defaultVoice
                    primary to listOfNotNull(defaultVoice)
                        .filterNot { it.id == primary?.id }
                }

                SpeechRoleType.Unknown -> {
                    val unknownBinding = bindings[BookVoiceBinding.SUBJECT_UNKNOWN to BookVoiceBinding.SUBJECT_UNKNOWN]
                        ?: bindings["role" to BookVoiceBinding.SUBJECT_UNKNOWN]
                    val globalUnknownBinding =
                        globalBindings[BookVoiceBinding.SUBJECT_UNKNOWN to BookVoiceBinding.SUBJECT_UNKNOWN]
                            ?: globalBindings["role" to BookVoiceBinding.SUBJECT_UNKNOWN]
                    val boundVoice = sequenceOf(
                        unknownBinding?.voiceId,
                        globalUnknownBinding?.voiceId,
                    ).filterNotNull()
                        .filter { it.isNotBlank() }
                        .mapNotNull { voicesById[it] }
                        .firstOrNull()
                    val primary = boundVoice ?: narrator ?: defaultVoice
                    primary to listOfNotNull(boundVoice, narrator, defaultVoice)
                        .distinctBy(ReadAloudVoice::id)
                        .filterNot { it.id == primary?.id }
                }

                else -> defaultVoice to emptyList()
            }

        // 角色主名索引：同角色可能跨段出现，取任意一段的非空主名（绝不回落角色 id）
        val canonicalNames = HashMap<String, String>()
        for (segment in segments) {
            val characterId = segment.characterId?.takeIf { it.isNotBlank() } ?: continue
            if (segment.characterName.isNotBlank() && !canonicalNames.containsKey(characterId)) {
                canonicalNames[characterId] = segment.characterName
            }
        }
        // Phase 1：一次性确定整章所有角色（Character/Thought）的权威或自动绑定
        val resolutions = LinkedHashMap<String, CharacterResolution>()
        for (segment in segments) {
            if (segment.roleType !in setOf(SpeechRoleType.Character, SpeechRoleType.Thought)) continue
            val characterId = segment.characterId?.takeIf { it.isNotBlank() } ?: continue
            if (resolutions.containsKey(characterId)) continue
            val performance = characterPerformances[characterId]
            val canonicalName = canonicalNames[characterId]
                ?: segment.characterName.takeIf { it.isNotBlank() }
                ?: ""
            resolutions[characterId] = resolveCharacterVoice(
                bookUrl = bookUrl,
                characterId = characterId,
                canonicalName = canonicalName,
                performance = performance,
                bindings = bindings,
                globalBindings = globalBindings,
                voices = voices,
                voicesById = voicesById,
                traitsById = traitsById,
                narrator = narrator,
            )
        }
        // Phase 2：基于整章最终已占用绑定集合构建计划与固定降级链
        val usageFinal = characterUsage(bindings.values)
        return segments.map { segment ->
            val performance = segment.characterId?.let(characterPerformances::get)
            var primary: ReadAloudVoice?
            var fallbackVoices: List<ReadAloudVoice>
            var notice: ReadAloudDegradeState.VoiceFallbackNotice? = null
            when (segment.roleType) {
                SpeechRoleType.Narrator,
                SpeechRoleType.Unknown -> {
                    val resolved = presentableView(segment.roleType)
                    primary = resolved.first
                    fallbackVoices = resolved.second
                }

                SpeechRoleType.Character,
                SpeechRoleType.Thought -> {
                    val characterId = segment.characterId?.takeIf { it.isNotBlank() }
                    if (characterId == null) {
                        // 未归属台词/心声（characterId == null）命中单书/全局 SUBJECT_UNKNOWN 默认音色，
                        // 缺失时静默回落 narrator/defaultVoice，绝不触发 VoiceFallbackNotice。
                        val resolved = presentableView(SpeechRoleType.Unknown)
                        primary = resolved.first
                        fallbackVoices = resolved.second
                    } else {
                        val resolution = resolutions[characterId]
                        val gender = performance?.resolvedGender()
                        val canonicalName = segment.characterName
                            .takeIf { it.isNotBlank() }
                            ?: canonicalNames[characterId]
                            ?: ""
                        if (resolution?.boundVoice != null) {
                            primary = resolution.boundVoice
                            fallbackVoices = fixedFallbackChain(
                                characterId = characterId,
                                gender = gender,
                                bindings = bindings,
                                voices = voices,
                                traitsById = traitsById,
                                narrator = narrator,
                                defaultVoice = defaultVoice,
                                usage = usageFinal,
                                bookUrl = bookUrl,
                                canonicalName = canonicalName,
                                excludeId = primary?.id,
                            )
                        } else {
                            val chain = fixedFallbackChain(
                                characterId = characterId,
                                gender = gender,
                                bindings = bindings,
                                voices = voices,
                                traitsById = traitsById,
                                narrator = narrator,
                                defaultVoice = defaultVoice,
                                usage = usageFinal,
                                bookUrl = bookUrl,
                                canonicalName = canonicalName,
                                excludeId = null,
                            )
                            primary = chain.firstOrNull()
                            fallbackVoices = chain.drop(1)
                            val requestedId = resolution?.fallbackRequestedId
                            when {
                                requestedId != null -> {
                                    notice = ReadAloudDegradeState.VoiceFallbackNotice(
                                        characterId = characterId,
                                        requestedVoiceId = requestedId,
                                        requestedName = requestedId,
                                        fallbackVoiceId = primary?.id.orEmpty(),
                                        fallbackName = primary?.displayName.orEmpty(),
                                        reason = resolution.fallbackReason
                                            ?: "角色绑定音色不可用，按固定降级链回退",
                                    )
                                }

                                primary != null -> {
                                    notice = ReadAloudDegradeState.VoiceFallbackNotice(
                                        characterId = characterId,
                                        requestedVoiceId = "",
                                        requestedName = "",
                                        fallbackVoiceId = primary.id,
                                        fallbackName = primary.displayName,
                                        reason = "角色无可用权威绑定，按固定降级链回退",
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (notice != null) onVoiceFallback(notice)
            SpeechPlanItem(
                segment = segment,
                voice = primary,
                fallbackVoices = fallbackVoices.distinctBy(ReadAloudVoice::id)
                    .filterNot { it.id == primary?.id },
                characterPerformance = performance,
            )
        }
    }

    /**
     * Phase 1 单角色解析：权威角色绑定 → 角色定位绑定（仅当无角色专属绑定时）→ 首次自动选音。
     * 角色专属绑定失效/禁用时绝不退回 roleVoice，直接按失效绑定的固定降级链处理。
     */
    private suspend fun resolveCharacterVoice(
        bookUrl: String,
        characterId: String,
        canonicalName: String,
        performance: CharacterPerformanceProfile?,
        bindings: MutableMap<Pair<String, String>, BookVoiceBinding>,
        globalBindings: Map<Pair<String, String>, GlobalVoiceBinding>,
        voices: List<ReadAloudVoice>,
        voicesById: Map<String, ReadAloudVoice>,
        traitsById: Map<String, CastVoicePicker.VoiceTraits>,
        narrator: ReadAloudVoice?,
    ): CharacterResolution {
        val charBinding = bindings[BookVoiceBinding.SUBJECT_CHARACTER to characterId]
        val requestedChar = charBinding?.voiceId?.takeIf { it.isNotBlank() }
        if (charBinding != null && requestedChar != null) {
            val usable = voicesById[requestedChar]
            return if (usable != null) {
                CharacterResolution(boundVoice = usable)
            } else {
                CharacterResolution(
                    fallbackRequestedId = requestedChar,
                    fallbackReason = "角色绑定音色不可用，按固定降级链回退",
                )
            }
        }
        val roleBinding = bookRoleBindingFor(performance, bindings)
        val requestedRole = roleBinding?.voiceId?.takeIf { it.isNotBlank() }
        if (roleBinding != null && requestedRole != null) {
            val usable = voicesById[requestedRole]
            return if (usable != null) {
                CharacterResolution(boundVoice = usable)
            } else {
                CharacterResolution(
                    fallbackRequestedId = requestedRole,
                    fallbackReason = "角色定位音色不可用，按固定降级链回退",
                )
            }
        }
        val globalRoleBinding = globalRoleBindingFor(performance, globalBindings)
        val requestedGlobalRole = globalRoleBinding?.voiceId?.takeIf { it.isNotBlank() }
        if (globalRoleBinding != null && requestedGlobalRole != null) {
            val usable = voicesById[requestedGlobalRole]
            return if (usable != null) {
                CharacterResolution(boundVoice = usable)
            } else {
                CharacterResolution(
                    fallbackRequestedId = requestedGlobalRole,
                    fallbackReason = "全局默认角色定位音色不可用，按固定降级链回退",
                )
            }
        }
        val profile = CastVoicePicker.CharacterVoiceProfile(
            voiceGender = performance?.resolvedGender() ?: "unknown",
            ageBand = performance?.voiceAgeBand ?: "unknown",
            timbreTags = performance?.personality.orEmpty()
                .split('、', '，', ',', ' ', '/', '；', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() },
        )
        // 本地没有可与旁白区分的空闲可用音色时，只在内存用旁白兜底播放，
        // 绝不把旁白（或他人已占用音色）持久化成角色自动绑定，避免后续在线选角被历史绑定锁死。
        val usedVoiceIds = bindings.values
            .mapNotNull { binding -> binding.voiceId.takeIf { it.isNotBlank() } }
            .toSet()
        val distinguishable = voices.filter {
            it.id != narrator?.id && it.id !in usedVoiceIds
        }
        if (distinguishable.isEmpty()) {
            val memoryFallback = narrator ?: voices.firstOrNull()
            return CharacterResolution(boundVoice = memoryFallback, noBinding = true)
        }
        // 首次自动选音：先按人设分排序，同分才用同书最少使用/未占用决胜，
        // 再用 stableHash(bookUrl, canonicalName 主名) 确定性收口。
        val pickedId = CastVoicePicker.chooseVoiceId(
            candidates = distinguishable.map { voice ->
                CastVoicePicker.VoiceCandidate(
                    voice.id,
                    traitsById[voice.id] ?: CastVoicePicker.VoiceTraits(),
                )
            },
            character = profile,
            isNarrator = false,
            usage = characterUsage(bindings.values),
            bookUrl = bookUrl,
            canonicalName = canonicalName,
        ) ?: return CharacterResolution(boundVoice = narrator, noBinding = true)
        val winner = upsertAutoBindingIfAbsent(
            bookUrl = bookUrl,
            subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
            subjectId = characterId,
            voiceId = pickedId,
        )
        bindings[BookVoiceBinding.SUBJECT_CHARACTER to characterId] = winner
        val winnerVoice = voicesById[winner.voiceId]
        return if (winnerVoice != null) {
            CharacterResolution(boundVoice = winnerVoice)
        } else {
            CharacterResolution(
                fallbackRequestedId = winner.voiceId,
                fallbackReason = "角色绑定音色不可用，按固定降级链回退",
            )
        }
    }

    /**
     * 解析书籍旁白：已有权威绑定且可用则直接用；缺失时按 `narratorScore` 打分自动选音
     * （事务内复核写 locked = false）；绑定音色失效/禁用时显式上报降级并回落到全局默认。
     */
    private suspend fun resolveNarrator(
        bookUrl: String,
        bindings: MutableMap<Pair<String, String>, BookVoiceBinding>,
        voices: List<ReadAloudVoice>,
        voicesById: Map<String, ReadAloudVoice>,
        usage: Map<String, Int>,
        onVoiceFallback: (ReadAloudDegradeState.VoiceFallbackNotice) -> Unit,
        defaultVoice: ReadAloudVoice?,
        traitsById: Map<String, CastVoicePicker.VoiceTraits>,
    ): ReadAloudVoice? {
        val key = BookVoiceBinding.SUBJECT_NARRATOR to BookVoiceBinding.SUBJECT_NARRATOR
        val binding = bindings[key]
        val requested = binding?.voiceId?.takeIf { it.isNotBlank() }
        if (binding != null && requested != null) {
            voicesById[requested]?.let { return it }
            if (binding.locked) {
                onVoiceFallback(
                    ReadAloudDegradeState.VoiceFallbackNotice(
                        characterId = null,
                        requestedVoiceId = requested,
                        requestedName = requested,
                        fallbackVoiceId = defaultVoice?.id.orEmpty(),
                        fallbackName = defaultVoice?.displayName.orEmpty(),
                        reason = "旁白绑定音色不可用，按固定降级链回退",
                    )
                )
                return null
            }
            // 未手工锁定的旧单书旁白绑定失效时静默回落跟随当前全局默认旁白，
            // 不误报失效，也不写入额外失效提示。
        }
        if (defaultVoice != null) return defaultVoice
        // 旁白无可用绑定：按 narratorScore 打分选音，排除已被角色/其他主体占用的音色
        val reserved = bindings.values
            .filter { it.voiceId.isNotBlank() && it.subjectType != BookVoiceBinding.SUBJECT_NARRATOR }
            .map { it.voiceId }
            .toSet()
        val candidates = voices.filter { it.id !in reserved }
        val picked = CastVoicePicker.chooseVoiceId(
            candidates = candidates.map { voice ->
                CastVoicePicker.VoiceCandidate(
                    voice.id,
                    traitsById[voice.id] ?: CastVoicePicker.VoiceTraits(),
                )
            },
            character = CastVoicePicker.CharacterVoiceProfile(),
            isNarrator = true,
            usage = usage,
            bookUrl = bookUrl,
            canonicalName = "旁白",
        )?.let(voicesById::get)
        if (picked != null) {
            val winner = upsertAutoBindingIfAbsent(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                voiceId = picked.id,
            )
            bindings[key] = winner
            val winnerVoice = voicesById[winner.voiceId]
            if (winnerVoice != null) {
                if (requested != null) {
                    onVoiceFallback(
                        ReadAloudDegradeState.VoiceFallbackNotice(
                            characterId = null,
                            requestedVoiceId = requested,
                            requestedName = requested,
                            fallbackVoiceId = winnerVoice.id,
                            fallbackName = winnerVoice.displayName,
                            reason = "旁白绑定音色不可用，已自动重选",
                        )
                    )
                }
                return winnerVoice
            }
            if (winner.locked) {
                onVoiceFallback(
                    ReadAloudDegradeState.VoiceFallbackNotice(
                        characterId = null,
                        requestedVoiceId = winner.voiceId,
                        requestedName = winner.voiceId,
                        fallbackVoiceId = defaultVoice?.id.orEmpty(),
                        fallbackName = defaultVoice?.displayName.orEmpty(),
                        reason = "旁白绑定音色不可用，按固定降级链回退",
                    )
                )
                return null
            }
        }
        if (requested != null) {
            onVoiceFallback(
                ReadAloudDegradeState.VoiceFallbackNotice(
                    characterId = null,
                    requestedVoiceId = requested,
                    requestedName = requested,
                    fallbackVoiceId = defaultVoice?.id.orEmpty(),
                    fallbackName = defaultVoice?.displayName.orEmpty(),
                    reason = "旁白绑定音色不可用，按固定降级链回退",
                )
            )
        }
        return null
    }

    /**
     * 事务内复核写自动绑定（locked = false）：先重读当前权威绑定；
     * 已有绑定（尤其并发手锁 locked=true）绝不覆盖，直接返回 DB 胜出值。
     */
    private suspend fun upsertAutoBindingIfAbsent(
        bookUrl: String,
        subjectType: String,
        subjectId: String,
        voiceId: String,
    ): BookVoiceBinding = voiceGateway.withTransaction {
        val current = voiceGateway.getBinding(bookUrl, subjectType, subjectId)
        if (current != null && current.voiceId.isNotBlank()) {
            current
        } else {
            val auto = BookVoiceBinding(
                bookUrl = bookUrl,
                subjectType = subjectType,
                subjectId = subjectId,
                voiceId = voiceId,
                locked = false,
                source = BookVoiceBinding.SOURCE_AUTO,
            )
            voiceGateway.upsertBinding(auto)
            auto
        }
    }

    private suspend fun globalBindingMap(): Map<Pair<String, String>, GlobalVoiceBinding> =
        voiceGateway.getGlobalBindings().associateBy { it.subjectType to it.subjectId }

    private fun Map<Pair<String, String>, GlobalVoiceBinding>.narratorVoice(
        voicesById: Map<String, ReadAloudVoice>,
    ): ReadAloudVoice? {
        val binding = this[GlobalVoiceBinding.SUBJECT_NARRATOR to GlobalVoiceBinding.SUBJECT_NARRATOR]
            ?: return null
        return voicesById[binding.voiceId]
    }

    private fun bookRoleBindingFor(
        performance: CharacterPerformanceProfile?,
        bindings: Map<Pair<String, String>, BookVoiceBinding>,
    ): BookVoiceBinding? {
        val roleSubject = performance?.roleSubject()
        val specific = roleSubject?.let { bindings[it to it] ?: bindings["role" to it] }
        if (specific != null) return specific
        val generic = genericRoleSubject(performance)
        return bindings[generic to generic] ?: bindings["role" to generic]
    }

    private fun globalRoleBindingFor(
        performance: CharacterPerformanceProfile?,
        globalBindings: Map<Pair<String, String>, GlobalVoiceBinding>,
    ): GlobalVoiceBinding? {
        val roleSubject = performance?.roleSubject()
        val specific = roleSubject?.let { globalBindings[it to it] ?: globalBindings["role" to it] }
        if (specific != null) return specific
        val generic = genericRoleSubject(performance)
        return globalBindings[generic to generic] ?: globalBindings["role" to generic]
    }

    private fun genericRoleSubject(performance: CharacterPerformanceProfile?): String =
        when (performance?.resolvedGender()) {
            "male" -> BookVoiceBinding.SUBJECT_UNKNOWN_MALE
            "female" -> BookVoiceBinding.SUBJECT_UNKNOWN_FEMALE
            else -> BookVoiceBinding.SUBJECT_UNKNOWN
        }

    companion object {
        /**
         * 固定降级链：同性别未占用闲置备用音色 → 书籍旁白 → 全局默认。
         * 同性别备用音色排除整章及本书所有已绑定主体（含旁白/定位/其他角色）占用的音色，绝不串音。
         *
         * 公开给 [io.legado.app.help.readaloud.cast.CastSpeechOverlay] 复用同一套降级口径，禁止复制逻辑。
         */
        internal fun fixedFallbackChain(
            characterId: String?,
            gender: String?,
            bindings: Map<Pair<String, String>, BookVoiceBinding>,
            voices: List<ReadAloudVoice>,
            traitsById: Map<String, CastVoicePicker.VoiceTraits>,
            narrator: ReadAloudVoice?,
            defaultVoice: ReadAloudVoice?,
            usage: Map<String, Int>,
            bookUrl: String,
            canonicalName: String,
            excludeId: String?,
        ): List<ReadAloudVoice> {
            val boundVoiceIds = bindings.values
                .mapNotNull { binding -> binding.voiceId.takeIf { it.isNotBlank() } }
                .toSet()
            val backupCandidates = if (gender == "male" || gender == "female") {
                voices.filter { voice ->
                    voice.id != excludeId &&
                        voice.id !in boundVoiceIds &&
                        (traitsById[voice.id] ?: CastVoicePicker.VoiceTraits())
                            .voiceGender == gender
                }.sortedWith(
                    compareBy<ReadAloudVoice> { usage[it.id] ?: 0 }
                        .thenBy { CastVoicePicker.stableHash(bookUrl, canonicalName, it.id) },
                )
            } else {
                emptyList()
            }
            return buildList {
                addAll(backupCandidates)
                if (narrator != null) add(narrator)
                if (defaultVoice != null) add(defaultVoice)
            }.distinctBy(ReadAloudVoice::id)
                .filterNot { it.id == excludeId }
        }
    }

    private fun characterUsage(bindings: Collection<BookVoiceBinding>): Map<String, Int> =
        bindings
            .filter {
                it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER && it.voiceId.isNotBlank()
            }
            .groupingBy { it.voiceId }
            .eachCount()

    /** 只有已知的角色标识才对应绑定主体，避免任意角色文本参与查询 */
    private fun CharacterPerformanceProfile.roleSubject(): String? = when (role) {
        BookVoiceBinding.SUBJECT_MALE_LEAD,
        BookVoiceBinding.SUBJECT_FEMALE_LEAD,
        BookVoiceBinding.SUBJECT_MALE_SUPPORTING,
        BookVoiceBinding.SUBJECT_FEMALE_SUPPORTING -> role

        else -> null
    }

    private fun CharacterPerformanceProfile.resolvedGender(): String? = when (voiceGender) {
        "male", "female" -> voiceGender
        else -> when (role) {
            BookVoiceBinding.SUBJECT_MALE_LEAD,
            BookVoiceBinding.SUBJECT_MALE_SUPPORTING -> "male"

            BookVoiceBinding.SUBJECT_FEMALE_LEAD,
            BookVoiceBinding.SUBJECT_FEMALE_SUPPORTING -> "female"

            else -> null
        }
    }
}

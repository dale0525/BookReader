package io.legado.app.service

import com.google.gson.JsonParser
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookKnowledgeEntry
import io.legado.app.data.entities.BookOutlineNode
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.AiAvailableModel
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerateResponse
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiMessageRole
import io.legado.app.domain.model.AiModelConfig
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiProfileDraft
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderConfig
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackQueue
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.RoutedSpeechVoice
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechEngineRoute
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechVoiceRouter
import io.legado.app.domain.usecase.AnalyzeChapterSpeechUseCase
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.domain.usecase.RefineSpeechWithAiUseCase
import io.legado.app.domain.usecase.ResolveLocalSpeakersUseCase
import io.legado.app.domain.usecase.resolveEffectiveSpeechAnalysisMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1+T2 跨票整合接线的纯 JUnit4 回归：
 * - PrepareChapterSpeechPlanUseCase 情绪开关透传与音色回退通知链；
 * - 引擎路由回退上报的活跃/离线门控与去重（离线预生成红线）。
 */
class ReadAloudCrossTicketWiringTest {

    @Test
    fun `effective speech analysis mode auto enables RuleWithAi when multi speaker and ai configured`() {
        assertEquals(
            SpeechAnalysisMode.RuleWithAi,
            resolveEffectiveSpeechAnalysisMode(SpeechAnalysisMode.Rule, true, true),
        )
        assertEquals(
            SpeechAnalysisMode.Rule,
            resolveEffectiveSpeechAnalysisMode(SpeechAnalysisMode.Rule, true, false),
        )
        assertEquals(
            SpeechAnalysisMode.Rule,
            resolveEffectiveSpeechAnalysisMode(SpeechAnalysisMode.RuleWithAi, false, true),
        )
        assertEquals(
            SpeechAnalysisMode.AiUnderstanding,
            resolveEffectiveSpeechAnalysisMode(SpeechAnalysisMode.AiUnderstanding, true, true),
        )
    }

    @Test
    fun `preferred default voice resolves matching enabled voice by engine and speaker`() {
        val matching = ReadAloudVoice(
            id = "voice-custom-id",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "engine-1",
            speakerId = "speaker-a",
            displayName = "默认旁白",
        )
        val other = matching.copy(id = "other", speakerId = "speaker-b")
        val selection = """{"engineType":"${ReadAloudVoice.ENGINE_CLOUD}","engineId":"engine-1","speakerId":"speaker-a"}"""

        assertEquals(
            "voice-custom-id",
            resolvePreferredDefaultVoiceId(selection, null, listOf(matching, other)),
        )
        assertEquals(
            null,
            resolvePreferredDefaultVoiceId(selection, null, listOf(other)),
        )
        assertEquals(
            null,
            resolvePreferredDefaultVoiceId(
                """{"engineType":"${ReadAloudVoice.ENGINE_CLOUD}","engineId":"engine-1","speakerId":""}""",
                null,
                listOf(matching),
            ),
        )
    }

    @Test
    fun `live routed fallback produces a notice carrying requested and fallback voices`() {
        val requested = voice("requested", "绑定音色")
        val fallback = voice("fallback", "备用音色")
        val routed = RoutedSpeechVoice(voice = fallback, usedFallback = true)

        val notice = routedVoiceFallbackNotice(
            isLivePlayback = true,
            cue = cue(voice = requested),
            routed = routed,
            reason = "测试回退",
        )

        assertNotNull(notice)
        assertEquals("character-1", notice!!.characterId)
        assertEquals("requested", notice.requestedVoiceId)
        assertEquals("绑定音色", notice.requestedName)
        assertEquals("fallback", notice.fallbackVoiceId)
        assertEquals("备用音色", notice.fallbackName)
        assertEquals("测试回退", notice.reason)
    }

    @Test
    fun `offline pre generation never reports routed voice fallback`() {
        val requested = voice("requested")
        val fallback = voice("fallback")

        assertNull(
            routedVoiceFallbackNotice(
                isLivePlayback = false,
                cue = cue(voice = requested),
                routed = RoutedSpeechVoice(voice = fallback, usedFallback = true),
                reason = "离线预生成",
            )
        )
    }

    @Test
    fun `routed fallback is ignored when the original voice was kept or cue has no bound voice`() {
        val requested = voice("requested")
        val fallback = voice("fallback")

        assertNull(
            routedVoiceFallbackNotice(
                isLivePlayback = true,
                cue = cue(voice = requested),
                routed = RoutedSpeechVoice(voice = requested, usedFallback = false),
                reason = "未回退",
            )
        )
        assertNull(
            routedVoiceFallbackNotice(
                isLivePlayback = true,
                cue = cue(voice = null),
                routed = RoutedSpeechVoice(voice = fallback, usedFallback = true),
                reason = "无原始音色",
            )
        )
    }

    @Test
    fun `same cue fallback dedupe key keeps one notice`() {
        val requested = voice("requested")
        val fallback = voice("fallback")
        val notice = routedVoiceFallbackNotice(
            isLivePlayback = true,
            cue = cue(voice = requested),
            routed = RoutedSpeechVoice(voice = fallback, usedFallback = true),
            reason = "测试回退",
        )!!
        val seen = mutableSetOf<String>()

        val firstKey = voiceFallbackDedupeKey(cue(voice = requested), notice)
        val secondKey = voiceFallbackDedupeKey(cue(voice = requested), notice)

        assertTrue(seen.add(firstKey))
        assertFalse(seen.add(secondKey))
    }

    @Test
    fun `queued watermark union keeps earlier enqueued segment ids when window shrinks`() {
        val earlier = setOf("seg-0", "seg-1", "seg-2")
        val shrunkenWindow = setOf("seg-2", "seg-3")

        val merged = queuedSegmentWatermark(shrunkenWindow, earlier)

        assertEquals(setOf("seg-0", "seg-1", "seg-2", "seg-3"), merged)
    }

    @Test
    fun `mergeRefinedPlaybackTail keeps enqueued segment beyond fixed lookahead window`() {
        val existing = (0 until 6).map { index ->
            planItem("old-$index", chapterPosition = index * 2, text = "旧$index")
        }
        val queue = ReadAloudPlaybackQueue.from(existing)
        val refined = (0 until 6).map { index ->
            planItem("new-$index", chapterPosition = index * 2, text = "新$index")
        }

        val merged = mergeRefinedPlaybackTail(
            existingPlan = existing,
            existingQueue = queue,
            refinedPlan = refined,
            currentCueIndex = 0,
            lookaheadCues = 1,
            protectedSegmentIds = setOf("old-4"),
        )

        assertNotNull(merged)
        assertEquals(
            listOf("old-0", "old-1", "old-2", "old-3", "old-4", "new-5"),
            merged!!.map { it.segment.id },
        )
    }

    @Test
    fun `prefetched system cue fallback reports once and stays gated to live playback`() {
        val requested = voice("requested")
        val fallback = voice("fallback").copy(engineType = ReadAloudVoice.ENGINE_SYSTEM)
        val cue = cue(voice = requested).copy(fallbackVoices = listOf(fallback))
        val routed = SpeechVoiceRouter.route(
            cue = cue,
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_SYSTEM),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_SYSTEM, "engine"),
        )

        assertTrue(routed.usedFallback)
        assertEquals(fallback, routed.voice)
        val notice = routedVoiceFallbackNotice(
            isLivePlayback = true,
            cue = cue,
            routed = routed,
            reason = "系统 TTS 音色不可用，已按可用音色回退",
        )
        assertNotNull(notice)
        assertEquals("requested", notice!!.requestedVoiceId)
        assertEquals("fallback", notice.fallbackVoiceId)
        val seen = mutableSetOf<String>()
        assertTrue(seen.add(voiceFallbackDedupeKey(cue, notice)))
        assertFalse(seen.add(voiceFallbackDedupeKey(cue, notice)))
        assertNull(
            routedVoiceFallbackNotice(
                isLivePlayback = false,
                cue = cue,
                routed = routed,
                reason = "系统 TTS 音色不可用，已按可用音色回退",
            )
        )
    }

    @Test
    fun `prepare speech plan neutralizes emotion when enableSpeechEmotion is false`() = runBlocking {
        val (useCase, _) = prepareUseCase(withAi = true)

        val plan = useCase(
            bookUrl = "book",
            chapterIndex = 0,
            paragraphs = listOf(CanonicalSpeechParagraph(0, "“你好。”", 0)),
            analysisMode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            enableSpeechEmotion = false,
        )

        assertTrue(plan.isNotEmpty())
        assertTrue(plan.all { it.segment.emotion == SpeechEmotion.Neutral.storageValue })
    }

    @Test
    fun `prepare speech plan keeps ai emotion when enableSpeechEmotion is true`() = runBlocking {
        val (useCase, _) = prepareUseCase(withAi = true)

        val plan = useCase(
            bookUrl = "book",
            chapterIndex = 0,
            paragraphs = listOf(CanonicalSpeechParagraph(0, "“你好。”", 0)),
            analysisMode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            enableSpeechEmotion = true,
        )

        assertTrue(plan.any { it.segment.emotion == SpeechEmotion.Angry.storageValue })
    }

    @Test
    fun `prepare speech plan forwards voice fallback notice from plan builder`() = runBlocking {
        val (useCase, _) = prepareUseCase(
            withAi = false,
            voices = listOf(voice("available-narrator")),
            bindings = listOf(
                BookVoiceBinding(
                    bookUrl = "book",
                    subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                    subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                    voiceId = "missing-voice",
                )
            ),
        )
        val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

        useCase(
            bookUrl = "book",
            chapterIndex = 0,
            paragraphs = listOf(CanonicalSpeechParagraph(0, "今天天气不错。", 0)),
            analysisMode = SpeechAnalysisMode.Rule,
            policy = ContentSplitPolicy.SentenceLevel,
            onVoiceFallback = { notices += it },
        )

        assertEquals(1, notices.size)
        assertEquals("missing-voice", notices.single().requestedVoiceId)
    }

    @Test
    fun `enqueue ticket captures segment id before suspension and rejects stale plan or generation`() {
        val oldPlan = listOf(
            planItem("old-0", chapterPosition = 0, text = "旧0"),
            planItem("old-1", chapterPosition = 2, text = "旧1"),
        )
        val ticket = buildEnqueueCueTicket(
            hasSpeechPlaybackQueue = true,
            speechPlan = oldPlan,
            leadingTitleCueCount = 0,
            index = 1,
            sessionGeneration = 7L,
        )
        assertNotNull(ticket)
        assertEquals("old-1", ticket!!.segmentId)

        // 跨挂起后即使当前计划同下标换成新段，也只登记捕获的真实 segmentId，绝不按旧下标反查新计划。
        val newPlan = listOf(planItem("new-0", chapterPosition = 0, text = "新0"))
        assertNull(
            buildEnqueueCueTicket(
                hasSpeechPlaybackQueue = true,
                speechPlan = newPlan,
                leadingTitleCueCount = 0,
                index = 1,
                sessionGeneration = 7L,
            )
        )
        assertEquals("old-1", resolveEnqueuedSegmentId(ticket, currentSessionGeneration = 7L))
        // 会话代际变化后丢弃过期捕获，不误登记新会话。
        assertNull(resolveEnqueuedSegmentId(ticket, currentSessionGeneration = 8L))
        // 非队列模式不登记；标题 cue 前导偏移按真实下标换算。
        assertNull(
            buildEnqueueCueTicket(false, oldPlan, leadingTitleCueCount = 0, index = 0, sessionGeneration = 7L)
        )
        assertEquals(
            "old-1",
            buildEnqueueCueTicket(true, oldPlan, leadingTitleCueCount = 1, index = 2, sessionGeneration = 7L)
                ?.segmentId,
        )
    }

    @Test
    fun `atomic cue capture keeps cue text and segment id from the same tail revision`() {
        val oldPlan = (0 until 4).map { index ->
            planItem("old-$index", chapterPosition = index * 2, text = "旧$index")
        }
        val oldQueue = ReadAloudPlaybackQueue.from(oldPlan)
        val refined = (0 until 4).map { index ->
            planItem("new-$index", chapterPosition = index * 2, text = "新$index")
        }
        val mergedPlan = mergeRefinedPlaybackTail(
            existingPlan = oldPlan,
            existingQueue = oldQueue,
            refinedPlan = refined,
            currentCueIndex = 0,
            lookaheadCues = 1,
        )
        assertNotNull(mergedPlan)
        val newQueue = ReadAloudPlaybackQueue.from(mergedPlan!!)
        // 同代际尾部替换：新队列下标 2 已换成新句，旧计划同下标仍是旧句。
        assertEquals("新2", newQueue.cues[2].text)
        assertEquals("new-2", mergedPlan[2].segment.id)

        val oldCapture = captureCueSnapshot(
            hasSpeechPlaybackQueue = true,
            speechPlan = oldPlan,
            leadingTitleCueCount = oldQueue.leadingTitleCueCount,
            cues = oldQueue.cues,
            contentList = oldQueue.cues.map { it.text },
            index = 2,
            sessionGeneration = 7L,
        )!!
        val newCapture = captureCueSnapshot(
            hasSpeechPlaybackQueue = true,
            speechPlan = mergedPlan,
            leadingTitleCueCount = newQueue.leadingTitleCueCount,
            cues = newQueue.cues,
            contentList = newQueue.cues.map { it.text },
            index = 2,
            sessionGeneration = 7L,
        )!!
        // 每份快照的 cue/text/segmentId 严格同源，绝不出现「合成新句却登记旧 segmentId」。
        assertEquals("old-2", oldCapture.segmentId)
        assertEquals("旧2", oldCapture.text)
        assertEquals("旧2", oldCapture.cue?.text)
        assertEquals("new-2", newCapture.segmentId)
        assertEquals("新2", newCapture.text)
        assertEquals("新2", newCapture.cue?.text)
        assertNotEquals("old-2", newCapture.segmentId)
        assertEquals(7L, oldCapture.sessionGeneration)
        assertEquals(7L, newCapture.sessionGeneration)
        // 预留水位使用的 ticket 与快照 segmentId 一致。
        val reservedTicket = newCapture.segmentId?.let {
            EnqueueCueTicket(newCapture.sessionGeneration, it)
        }
        assertEquals("new-2", resolveEnqueuedSegmentId(reservedTicket, 7L))

        // 带章节标题时下标偏移同样与同一份计划对齐。
        val titledQueue = oldQueue.withChapterTitle("标题")
        val titledCapture = captureCueSnapshot(
            hasSpeechPlaybackQueue = true,
            speechPlan = oldPlan,
            leadingTitleCueCount = titledQueue.leadingTitleCueCount,
            cues = titledQueue.cues,
            contentList = titledQueue.cues.map { it.text },
            index = 3,
            sessionGeneration = 7L,
        )!!
        assertEquals("old-2", titledCapture.segmentId)
        assertEquals("旧2", titledCapture.text)
        assertEquals("旧2", titledCapture.cue?.text)
    }

    private fun prepareUseCase(
        withAi: Boolean,
        voices: List<ReadAloudVoice>? = null,
        bindings: List<BookVoiceBinding>? = null,
    ): Pair<PrepareChapterSpeechPlanUseCase, FakeChapterSpeechGateway> {
        val resolvedVoices = voices ?: listOf(voice("narrator-voice"))
        val resolvedBindings = bindings ?: listOf(
            BookVoiceBinding(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                voiceId = "narrator-voice",
            )
        )
        val speechGateway = FakeChapterSpeechGateway()
        val bookKnowledge = FakeBookKnowledgeGateway(emptyList())
        val useCase = PrepareChapterSpeechPlanUseCase(
            analyzeChapterSpeech = AnalyzeChapterSpeechUseCase(speechGateway),
            resolveLocalSpeakers = ResolveLocalSpeakersUseCase(bookKnowledge, speechGateway),
            refineSpeechWithAi = RefineSpeechWithAiUseCase(
                aiProfileGateway = FakeAiProfileGateway(if (withAi) speechPreset() else null),
                aiTextGateway = FakeAiTextGateway(),
                bookKnowledgeGateway = bookKnowledge,
                chapterSpeechGateway = speechGateway,
            ),
            buildSpeechPlan = BuildSpeechPlanUseCase(
                FakeReadAloudVoiceGateway(resolvedVoices, resolvedBindings)
            ),
        )
        return useCase to speechGateway
    }

    private fun voice(id: String, displayName: String = id) = ReadAloudVoice(
        id = id,
        engineType = ReadAloudVoice.ENGINE_HTTP,
        engineId = "engine-1",
        speakerId = "speaker-$id",
        displayName = displayName,
    )

    private fun planItem(
        id: String,
        chapterPosition: Int,
        text: String,
    ): SpeechPlanItem = SpeechPlanItem(
        segment = ChapterSpeechSegment(
            id = id,
            analysisId = "analysis",
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = 0,
            start = chapterPosition,
            end = chapterPosition + text.length,
            chapterPosition = chapterPosition,
            text = text,
            roleType = SpeechRoleType.Narrator,
            source = SpeechResolutionSource.Rule,
        ),
        voice = voice("voice-$id"),
        fallbackVoices = emptyList(),
    )

    private fun cue(voice: ReadAloudVoice?) = ReadAloudPlaybackCue(
        text = "你好",
        chapterStart = 0,
        chapterEnd = 2,
        paragraphIndex = 0,
        voice = voice,
        fallbackVoices = emptyList(),
        roleType = SpeechRoleType.Character,
        characterId = "character-1",
    )

    private fun speechPreset() = AiTaskPresetConfig(
        id = "preset-analysis",
        taskType = AiTaskType.ANALYZE_SPEECH,
        name = "Default Analysis",
        model = AiModelConfig(
            id = "model-1",
            provider = AiProviderConfig(
                id = "provider-1",
                name = "Test Provider",
                protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
            ),
            displayName = "Test Model",
            modelId = "test-model",
            defaultParams = AiGenerationParams(reasoningLevel = AiReasoningLevel.OFF),
        ),
        promptTemplate = "prompt",
        params = AiGenerationParams(reasoningLevel = AiReasoningLevel.OFF),
    )
}

private class FakeAiTextGateway : AiTextGateway {
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> {
        val user = request.messages.last { it.role == AiMessageRole.USER }
        val segments = JsonParser.parseString(user.content).asJsonObject.getAsJsonArray("segments")
        val segmentId = segments.first().asJsonObject.get("segmentId").asString
        val response = """
            {"segments":[{"segmentId":"$segmentId","roleType":"narrator",
            "characterId":null,"emotion":"angry","confidence":0.9}]}
        """.trimIndent()
        return Result.success(AiGenerateResponse(response))
    }

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flowOf()

    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class FakeAiProfileGateway(
    private val preset: AiTaskPresetConfig?,
) : AiProfileGateway {
    override fun observeProviders(): Flow<List<AiProviderProfile>> = flowOf(emptyList())
    override fun observeModels(): Flow<List<AiModelProfile>> = flowOf(emptyList())
    override fun observePresets(): Flow<List<AiTaskPreset>> = flowOf(emptyList())
    override suspend fun getProvider(id: String): AiProviderProfile? = null
    override suspend fun getModel(id: String): AiModelProfile? = null
    override suspend fun getModelConfig(id: String): AiModelConfig? = preset?.model
    override suspend fun getTaskPreset(taskType: String): AiTaskPresetConfig? =
        preset?.takeIf { it.taskType == taskType }

    override suspend fun getProviderApiKey(providerId: String): String = ""
    override suspend fun saveProvider(draft: AiProviderDraft): AiProviderProfile = error("unused")
    override suspend fun saveModel(draft: AiModelDraft): AiModelProfile = error("unused")
    override suspend fun importProviderModels(
        providerId: String,
        models: List<AiAvailableModel>,
    ): List<AiModelProfile> = emptyList()

    override suspend fun setDefaultModel(modelProfileId: String): AiTaskPresetConfig = preset!!
    override suspend fun saveDefaultChatProfile(draft: AiProfileDraft): AiTaskPresetConfig = preset!!
    override suspend fun saveTaskPreset(
        taskType: String,
        promptTemplate: String,
        temperature: Float,
        maxOutputTokens: Int,
        reasoningLevel: AiReasoningLevel?,
    ): AiTaskPresetConfig = preset!!

    override suspend fun deleteProvider(providerId: String) = Unit
    override suspend fun deleteModel(modelId: String) = Unit
}

private class FakeBookKnowledgeGateway(
    private val profiles: List<BookCharacterProfile>,
) : BookKnowledgeGateway {
    override suspend fun searchCharacterProfiles(
        bookUrl: String, query: String, limit: Int,
    ): List<BookCharacterProfile> = profiles

    override suspend fun getCharacterProfiles(bookUrl: String, limit: Int) = profiles
    override suspend fun getCharacterProfile(bookUrl: String, idOrName: String) =
        profiles.firstOrNull { it.id == idOrName || it.name == idOrName }

    override suspend fun getCharacterEvents(
        bookUrl: String, characterId: String?, maxChapterIndex: Int?, limit: Int,
    ): List<BookCharacterEvent> = emptyList()

    override suspend fun getCharacterRelations(
        bookUrl: String, characterId: String, limit: Int,
    ): List<BookCharacterRelation> = emptyList()

    override suspend fun getBookCharacterRelations(
        bookUrl: String, limit: Int,
    ): List<BookCharacterRelation> = emptyList()

    override suspend fun searchKnowledgeEntries(
        bookUrl: String, query: String, type: String?, chapterIndex: Int?, limit: Int,
    ): List<BookKnowledgeEntry> = emptyList()

    override suspend fun getOutlineNodes(
        bookUrl: String, chapterIndex: Int?, nodeType: String?, limit: Int,
    ): List<BookOutlineNode> = emptyList()

    override suspend fun upsertCharacterProfile(profile: BookCharacterProfile) = Unit
    override suspend fun upsertCharacterEvent(event: BookCharacterEvent) = Unit
    override suspend fun upsertCharacterRelation(relation: BookCharacterRelation) = Unit
    override suspend fun upsertKnowledgeEntry(entry: BookKnowledgeEntry) = Unit
    override suspend fun upsertOutlineNode(node: BookOutlineNode) = Unit
    override suspend fun deleteCharacterProfile(
        bookUrl: String, characterId: String, deleteRelations: Boolean, deleteEvents: Boolean,
    ) = Unit

    override suspend fun deleteCharacterRelation(relationId: String) = Unit
    override suspend fun deleteKnowledgeEntry(entryId: String) = Unit
}

private class FakeChapterSpeechGateway : ChapterSpeechGateway {
    private val analyses = mutableMapOf<String, ChapterSpeechAnalysis>()
    private val segmentsByAnalysis = mutableMapOf<String, List<ChapterSpeechSegment>>()

    override suspend fun getAnalysis(
        bookUrl: String, chapterIndex: Int, contentHash: String, resolverVersion: String,
    ): ChapterSpeechAnalysis? = analyses.values.firstOrNull {
        it.bookUrl == bookUrl && it.chapterIndex == chapterIndex &&
            it.contentHash == contentHash && it.resolverVersion == resolverVersion
    }

    override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) {
        analyses[analysis.id] = analysis
    }

    override suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysis, segments: List<ChapterSpeechSegment>,
    ) {
        analyses[analysis.id] = analysis
        segmentsByAnalysis[analysis.id] = segments
    }

    override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> =
        segmentsByAnalysis[analysisId].orEmpty()

    override suspend fun replaceSegments(
        analysisId: String, segments: List<ChapterSpeechSegment>,
    ) {
        segmentsByAnalysis[analysisId] = segments
    }

    override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) = Unit
}

private class FakeReadAloudVoiceGateway(
    private val voices: List<ReadAloudVoice>,
    private val bindings: List<BookVoiceBinding>,
) : ReadAloudVoiceGateway {
    override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
    override suspend fun countExcludedVoices(): Int = voices.count { it.excluded }
    override fun observeVoices(): Flow<List<ReadAloudVoice>> = flowOf(voices)
    override suspend fun getVoices(): List<ReadAloudVoice> = voices
    override suspend fun getEnabledVoices(): List<ReadAloudVoice> = voices
    override suspend fun getVoice(id: String): ReadAloudVoice? = voices.firstOrNull { it.id == id }
    override suspend fun upsertVoice(voice: ReadAloudVoice) = Unit
    override suspend fun deleteVoice(voice: ReadAloudVoice) = Unit
    override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> = flowOf(bindings)
    override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> = bindings
    override suspend fun getBinding(
        bookUrl: String,
        subjectType: String,
        subjectId: String,
    ): BookVoiceBinding? = bindings.firstOrNull {
        it.bookUrl == bookUrl && it.subjectType == subjectType && it.subjectId == subjectId
    }
    override suspend fun upsertBinding(binding: BookVoiceBinding) = Unit
    override suspend fun deleteBinding(binding: BookVoiceBinding) = Unit
}

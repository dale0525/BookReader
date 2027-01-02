package io.legado.app.domain.usecase

import android.app.Application
import com.google.gson.JsonParser
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.repository.BookKnowledgeRepository
import io.legado.app.data.repository.ReadAloudVoiceRepository
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.AiAvailableModel
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerateResponse
import io.legado.app.domain.model.AiGenerationParams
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
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.cast.CastVoicePicker
import io.legado.app.help.readaloud.playback.FishAudioVoiceFeatureParser
import io.legado.app.help.readaloud.playback.FishAudioVoicePage
import io.legado.app.help.readaloud.playback.FishAudioVoiceQuery
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import java.io.IOException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AutoCastOnlineVoicesUseCaseTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var knowledge: BookKnowledgeRepository
    private lateinit var voices: ReadAloudVoiceRepository
    private lateinit var engineGateway: FakeCloudTtsEngineGateway
    private lateinit var settingsGateway: FakeReadAloudSettingsGateway
    private lateinit var profileGateway: AutoCastFakeAiProfileGateway
    private lateinit var textGateway: AutoCastFakeAiTextGateway
    private val bookUrl = "book-autocast"
    private val engineId = "engine-1"

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        knowledge = BookKnowledgeRepository(fixture.database.bookKnowledgeDao)
        voices = ReadAloudVoiceRepository(fixture.database.readAloudVoiceDao, fixture.database)
        engineGateway = FakeCloudTtsEngineGateway(emptyList())
        settingsGateway = FakeReadAloudSettingsGateway(
            ReadAloudSettings(
                ttsEngine = GSON.toJson(
                    ReadAloudEngineSelection(
                        engineType = ReadAloudVoice.ENGINE_CLOUD,
                        engineId = engineId,
                    ),
                ),
            ),
        )
        profileGateway = AutoCastFakeAiProfileGateway(preset())
        textGateway = AutoCastFakeAiTextGateway { "{}" }
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `anonymous recall and batch ai rerank bind auto voices with full traits and no key leakage`() =
        runBlocking {
            seedEngine()
            seedProfile("char-1", "张三", "male", "young_adult")
            seedProfile("char-2", "李四", "female", "young_adult")
            seedLocalVoice("narrator-local", "narrator-spk", listOf("男声", "中年", "沉稳"))
            voices.upsertBinding(
                BookVoiceBinding(
                    bookUrl = bookUrl,
                    subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                    subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                    voiceId = "narrator-local",
                    locked = false,
                    source = BookVoiceBinding.SOURCE_USER,
                ),
            )
            val descriptors = (1..20).map { index ->
                descriptor(
                    id = "v$index",
                    title = "青年声线 $index",
                    tags = listOf("男声", "青年", "磁性"),
                )
            }
            val engines = mutableListOf<CloudTtsEngine>()
            val queries = mutableListOf<FishAudioVoiceQuery>()
            val selected = LinkedHashMap<String, String>()
            textGateway.handler = { request ->
                val root = JsonParser.parseString(request.messages.last().content).asJsonObject
                val chars = root.getAsJsonArray("characters")
                val parts = mutableListOf<String>()
                chars.forEachIndexed { index, element ->
                    val obj = element.asJsonObject
                    val characterId = obj.get("characterId").asString
                    val candidates = obj.getAsJsonArray("candidates")
                    val pick = candidates[minOf(index, candidates.size() - 1)]
                        .asJsonObject.get("voiceId").asString
                    selected[characterId] = pick
                    parts += """{"characterId":"$characterId","voiceId":"$pick"}"""
                }
                """{"selections":[${parts.joinToString(",")}]}"""
            }
            val useCase = useCase { engine, query ->
                engines += engine
                queries += query
                FishAudioVoicePage(descriptors, hasMore = false, pageSize = 20, pageNumber = 1)
            }
            val segments = listOf(
                segment("seg-1", "char-1", "张三"),
                segment("seg-2", "char-2", "李四"),
            )

            useCase.invoke(
                bookUrl = bookUrl,
                chapterIndex = 0,
                segments = segments,
                voiceSearchKeywords = mapOf(
                    "char-1" to listOf("青年男声", "磁性男声"),
                    "char-2" to listOf("温柔女声"),
                ),
            )

            assertTrue(engines.isNotEmpty())
            assertTrue(engines.all { it.apiKey.isEmpty() && it.baseUrl.isEmpty() })
            assertTrue(queries.all {
                it.language == "zh" && it.pageSize == 20 && it.sortBy == "task_count"
            })
            assertEquals(3, queries.size)
            assertTrue(queries.all { it.tag == "character-voice" })
            assertEquals(setOf("青年男声", "磁性男声", "温柔女声"), queries.map { it.title }.toSet())
            assertEquals(1, textGateway.requests.size)
            val request = textGateway.requests.single()
            assertEquals(20_000L, request.timeoutMillis)
            assertEquals(0f, request.params.temperature ?: -1f)
            assertEquals(AiReasoningLevel.OFF, request.params.reasoningLevel)
            assertEquals(2, selected.size)

            for (profileId in listOf("char-1", "char-2")) {
                val binding = voices.getBinding(
                    bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, profileId,
                )
                assertNotNull(binding)
                assertEquals(selected.getValue(profileId), binding!!.voiceId)
                assertEquals(false, binding.locked)
                assertEquals(BookVoiceBinding.SOURCE_AUTO, binding.source)
                val voice = voices.getVoice(binding.voiceId)
                assertNotNull(voice)
                assertEquals(engineId, voice!!.engineId)
                val config = GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
                assertNotNull(config.sampleAudioUrl)
                assertEquals("https://samples.example/${voice.speakerId}.mp3", config.sampleAudioUrl)
                assertTrue(CastVoicePicker.parseTraits(voice.traitsJson).known)
            }
            assertEquals(
                "narrator-local",
                voices.getBinding(
                    bookUrl,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                )!!.voiceId,
            )
            assertEquals(0, settingsGateway.updateCount)
            assertTrue(settingsGateway.currentSettings.ttsEngine!!.contains(engineId))
        }

    @Test
    fun `cross chapter reuse keeps fixed voice without another recall or ai call`() = runBlocking {
        seedEngine()
        seedProfile("char-1", "张三", "male", "young_adult")
        val descriptors = listOf(
            descriptor("v1", "青年男声", listOf("男声", "青年", "磁性")),
            descriptor("v2", "沉稳男声", listOf("男声", "中年", "沉稳")),
        )
        var searchCalls = 0
        textGateway.handler = { request ->
            val root = JsonParser.parseString(request.messages.last().content).asJsonObject
            val character = root.getAsJsonArray("characters").first().asJsonObject
            val characterId = character.get("characterId").asString
            val voiceId = character.getAsJsonArray("candidates")
                .first().asJsonObject.get("voiceId").asString
            """{"selections":[{"characterId":"$characterId","voiceId":"$voiceId"}]}"""
        }
        val useCase = useCase { _, _ ->
            searchCalls++
            FishAudioVoicePage(descriptors, hasMore = false, pageSize = 20, pageNumber = 1)
        }
        val segments = listOf(segment("seg-1", "char-1", "张三"))
        useCase.invoke(bookUrl, 0, segments, mapOf("char-1" to listOf("青年男声")))
        val firstBinding = voices.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "char-1",
        )!!
        val searchAfterFirst = searchCalls
        val aiAfterFirst = textGateway.requests.size

        useCase.invoke(bookUrl, 1, segments, emptyMap())

        assertEquals(searchAfterFirst, searchCalls)
        assertEquals(aiAfterFirst, textGateway.requests.size)
        assertEquals(
            firstBinding.voiceId,
            voices.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "char-1")!!.voiceId,
        )
    }

    @Test
    fun `occupied speakerId is filtered and hallucinated voice id is rejected`() = runBlocking {
        seedEngine()
        seedProfile("other", "路人甲", "male", "adult")
        seedProfile("target", "张三", "male", "young_adult")
        voices.upsertVoice(
            ReadAloudVoice(
                id = "voice-other",
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engineId,
                speakerId = "taken-speaker",
                displayName = "已占用",
                traitsJson = GSON.toJson(
                    FishAudioVoiceFeatureParser.parse(
                        tags = listOf("男声", "中年"),
                        title = "已占用",
                    ),
                ),
            ),
        )
        voices.upsertBinding(
            BookVoiceBinding(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "other",
                voiceId = "voice-other",
                locked = false,
                source = BookVoiceBinding.SOURCE_USER,
            ),
        )
        val descriptors = listOf(
            descriptor("taken-speaker", "已占用", listOf("男声", "中年")),
            descriptor("good-1", "青年男声", listOf("男声", "青年", "磁性")),
            descriptor("good-2", "少年男声", listOf("男声", "少年")),
        )
        textGateway.handler = {
            """{"selections":[{"characterId":"target","voiceId":"hallucinated-id"}]}"""
        }
        val useCase = useCase { _, _ ->
            FishAudioVoicePage(descriptors, hasMore = false, pageSize = 20, pageNumber = 1)
        }

        useCase.invoke(
            bookUrl, 0, listOf(segment("seg-1", "target", "张三")),
            mapOf("target" to listOf("青年男声")),
        )

        val binding = voices.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "target",
        )
        assertNotNull(binding)
        val voice = voices.getVoice(binding!!.voiceId)
        assertNotNull(voice)
        assertNotEquals("taken-speaker", voice!!.speakerId)
        assertTrue(voice.speakerId == "good-1" || voice.speakerId == "good-2")
        assertNull(voices.getVoice("hallucinated-id"))
    }

    @Test
    fun `ai cross character voice collision keeps distinct voices via local fallback`() = runBlocking {
        seedEngine()
        seedProfile("a", "张三", "male", "young_adult")
        seedProfile("b", "李四", "male", "young_adult")
        val descriptors = listOf(
            descriptor("v1", "青年男声一", listOf("男声", "青年", "磁性")),
            descriptor("v2", "青年男声二", listOf("男声", "青年", "清亮")),
        )
        textGateway.handler = { request ->
            val root = JsonParser.parseString(request.messages.last().content).asJsonObject
            val parts = root.getAsJsonArray("characters").map { element ->
                val obj = element.asJsonObject
                val characterId = obj.get("characterId").asString
                val voiceId = obj.getAsJsonArray("candidates")
                    .first().asJsonObject.get("voiceId").asString
                """{"characterId":"$characterId","voiceId":"$voiceId"}"""
            }
            """{"selections":[${parts.joinToString(",")}]}"""
        }
        val useCase = useCase { _, _ ->
            FishAudioVoicePage(descriptors, hasMore = false, pageSize = 20, pageNumber = 1)
        }

        useCase.invoke(
            bookUrl, 0,
            listOf(segment("seg-1", "a", "张三"), segment("seg-2", "b", "李四")),
            mapOf("a" to listOf("青年男声"), "b" to listOf("青年男声")),
        )

        val bindingA = voices.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "a")
        val bindingB = voices.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "b")
        assertNotNull(bindingA)
        assertNotNull(bindingB)
        assertNotEquals(bindingA!!.voiceId, bindingB!!.voiceId)
    }

    @Test
    fun `network and ai failure degrade to local cast scoring`() = runBlocking {
        seedEngine()
        seedProfile("char-1", "张三", "male", "young_adult")
        seedLocalVoice("local-1", "local-speaker", listOf("男声", "青年", "磁性"))
        textGateway.handler = { throw TimeoutException("timeout") }
        val useCase = useCase { _, _ -> throw IOException("offline") }

        useCase.invoke(
            bookUrl, 0, listOf(segment("seg-1", "char-1", "张三")),
            mapOf("char-1" to listOf("青年男声")),
        )

        val binding = voices.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "char-1",
        )
        assertNotNull(binding)
        assertEquals("local-1", binding!!.voiceId)
        assertEquals(false, binding.locked)
        assertEquals(BookVoiceBinding.SOURCE_AUTO, binding.source)
        assertEquals(1, voices.getVoices().size)
    }

    @Test
    fun `search failure with no local voices writes no orphan records`() = runBlocking {
        seedEngine()
        seedProfile("char-1", "张三", "male", "young_adult")
        textGateway.handler = { throw IOException("offline") }
        val useCase = useCase { _, _ -> throw IOException("offline") }

        useCase.invoke(
            bookUrl, 0, listOf(segment("seg-1", "char-1", "张三")),
            mapOf("char-1" to listOf("青年男声")),
        )

        assertTrue(voices.getVoices().isEmpty())
        assertTrue(voices.getBindings(bookUrl).isEmpty())
    }

    @Test
    fun `locked true and existing valid bindings are never overwritten`() = runBlocking {
        seedEngine()
        seedProfile("locked-char", "锁定角色", "male", "adult")
        seedProfile("existing-char", "已有角色", "female", "young_adult")
        seedProfile("new-char", "新角色", "male", "young_adult")
        seedLocalVoice("locked-voice", "locked-spk", listOf("男声", "中年", "沉稳"))
        seedLocalVoice("existing-voice", "existing-spk", listOf("女声", "青年", "温柔"))
        voices.upsertBinding(
            BookVoiceBinding(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "locked-char",
                voiceId = "locked-voice",
                locked = true,
                source = BookVoiceBinding.SOURCE_USER,
            ),
        )
        voices.upsertBinding(
            BookVoiceBinding(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "existing-char",
                voiceId = "existing-voice",
                locked = false,
                source = BookVoiceBinding.SOURCE_USER,
            ),
        )
        val descriptors = listOf(
            descriptor("new-1", "青年男声", listOf("男声", "青年", "磁性")),
        )
        val queries = mutableListOf<FishAudioVoiceQuery>()
        textGateway.handler = { request ->
            val root = JsonParser.parseString(request.messages.last().content).asJsonObject
            val character = root.getAsJsonArray("characters").first().asJsonObject
            val characterId = character.get("characterId").asString
            val voiceId = character.getAsJsonArray("candidates")
                .first().asJsonObject.get("voiceId").asString
            """{"selections":[{"characterId":"$characterId","voiceId":"$voiceId"}]}"""
        }
        val useCase = useCase { _, query ->
            queries += query
            FishAudioVoicePage(descriptors, hasMore = false, pageSize = 20, pageNumber = 1)
        }

        useCase.invoke(
            bookUrl, 0,
            listOf(
                segment("seg-1", "locked-char", "锁定角色"),
                segment("seg-2", "existing-char", "已有角色"),
                segment("seg-3", "new-char", "新角色"),
            ),
            mapOf(
                "locked-char" to listOf("锁定角色"),
                "existing-char" to listOf("已有角色"),
                "new-char" to listOf("新角色"),
            ),
        )

        val locked = voices.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "locked-char",
        )!!
        assertEquals("locked-voice", locked.voiceId)
        assertTrue(locked.locked)
        assertEquals(BookVoiceBinding.SOURCE_USER, locked.source)
        val existing = voices.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "existing-char",
        )!!
        assertEquals("existing-voice", existing.voiceId)
        assertEquals(false, existing.locked)
        assertEquals(BookVoiceBinding.SOURCE_USER, existing.source)
        val created = voices.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "new-char",
        )
        assertNotNull(created)
        assertEquals(false, created!!.locked)
        assertEquals(BookVoiceBinding.SOURCE_AUTO, created.source)
        assertEquals(
            listOf("新角色"),
            queries.filter { it.tag == "character-voice" }.map { it.title },
        )
    }

    @Test
    fun `zero config narrator fallback selects narration voice and never changes global ttsEngine`() =
        runBlocking {
            seedEngine()
            val queries = mutableListOf<FishAudioVoiceQuery>()
            val descriptors = listOf(
                descriptor("n-low", "普通女声", listOf("女声")),
                descriptor("n-high", "沉稳旁白", listOf("旁白", "沉稳", "磁性", "男声")),
                descriptor("n-mid", "旁白男声", listOf("旁白", "男声")),
            )
            var aiCalls = 0
            textGateway.handler = { aiCalls++; "{}" }
            val useCase = useCase { _, query ->
                queries += query
                FishAudioVoicePage(descriptors, hasMore = false, pageSize = 20, pageNumber = 1)
            }
            val segments = listOf(
                ChapterSpeechSegment(
                    id = "seg-narrator",
                    analysisId = "analysis-1",
                    bookUrl = bookUrl,
                    chapterIndex = 0,
                    paragraphIndex = 0,
                    start = 0,
                    end = 3,
                    chapterPosition = 0,
                    text = "旁白。",
                    roleType = SpeechRoleType.Narrator,
                    source = SpeechResolutionSource.Rule,
                ),
            )

            useCase.invoke(bookUrl, 0, segments)

            assertEquals(0, aiCalls)
            assertEquals(1, queries.size)
            val query = queries.single()
            assertEquals("narration", query.tag)
            assertEquals("zh", query.language)
            assertEquals(20, query.pageSize)
            assertEquals("task_count", query.sortBy)
            val binding = voices.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_NARRATOR,
                BookVoiceBinding.SUBJECT_NARRATOR,
            )
            assertNotNull(binding)
            assertEquals(
                SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, engineId, "n-high"),
                binding!!.voiceId,
            )
            assertEquals(false, binding.locked)
            assertEquals(BookVoiceBinding.SOURCE_AUTO, binding.source)
            val voice = voices.getVoice(binding.voiceId)!!
            val config = GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
            assertEquals("https://samples.example/n-high.mp3", config.sampleAudioUrl)
            assertTrue(config.narratorScore > 0)
            assertEquals(0, settingsGateway.updateCount)
            assertTrue(settingsGateway.currentSettings.ttsEngine!!.contains(engineId))
        }

    @Test
    fun `ensureNarratorFallback only runs when voices and narrator binding are empty`() = runBlocking {
        seedEngine()
        var searchCalls = 0
        val descriptors = listOf(
            descriptor("n-high", "沉稳旁白", listOf("旁白", "沉稳", "磁性", "男声")),
        )
        val useCase = useCase { _, _ ->
            searchCalls++
            FishAudioVoicePage(descriptors, hasMore = false, pageSize = 20, pageNumber = 1)
        }

        useCase.ensureNarratorFallback(bookUrl)

        assertEquals(1, searchCalls)
        assertNotNull(
            voices.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_NARRATOR,
                BookVoiceBinding.SUBJECT_NARRATOR,
            ),
        )
        assertEquals(0, textGateway.requests.size)
        useCase.ensureNarratorFallback(bookUrl)
        assertEquals(1, searchCalls)
    }

    @Test
    fun `no configured gateway writes no orphan records`() = runBlocking {
        engineGateway.engines = emptyList()
        seedProfile("char-1", "张三", "male", "young_adult")
        var searchCalls = 0
        val useCase = useCase { _, _ ->
            searchCalls++
            FishAudioVoicePage(emptyList(), hasMore = false, pageSize = 20, pageNumber = 1)
        }

        useCase.invoke(
            bookUrl, 0, listOf(segment("seg-1", "char-1", "张三")),
            mapOf("char-1" to listOf("青年男声")),
        )
        useCase.ensureNarratorFallback(bookUrl)

        assertEquals(0, searchCalls)
        assertTrue(textGateway.requests.isEmpty())
        assertTrue(voices.getVoices().isEmpty())
        assertTrue(voices.getBindings(bookUrl).isEmpty())
    }

    @Test
    fun `ai cast params force off by default and preserve preset on explicit auto`() {
        val preset = preset(AiReasoningLevel.MEDIUM)
        assertEquals(AiReasoningLevel.OFF, aiCastSelectionParams(preset).reasoningLevel)
        assertEquals(AiReasoningLevel.MEDIUM, aiCastSelectionParams(preset, AiReasoningLevel.AUTO).reasoningLevel)
        assertEquals(0f, aiCastSelectionParams(preset).temperature ?: -1f)
    }

    private fun useCase(
        search: suspend (CloudTtsEngine, FishAudioVoiceQuery) -> FishAudioVoicePage,
    ): AutoCastOnlineVoicesUseCase = AutoCastOnlineVoicesUseCase(
        aiProfileGateway = profileGateway,
        aiTextGateway = textGateway,
        bookKnowledgeGateway = knowledge,
        readAloudVoiceGateway = voices,
        cloudTtsEngineGateway = engineGateway,
        readAloudSettingsGateway = settingsGateway,
    ).also {
        it.searchVoices = search
        it.nowProvider = { 1_000L }
    }

    private suspend fun seedEngine() {
        fixture.database.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = engineId,
                name = "Fish Audio",
                provider = CloudTtsProviderType.FishAudio.storageValue,
                baseUrl = "https://gateway.example.com/v1",
                apiKey = "secret-gateway-key",
                model = "fishaudio/s3-pro-free",
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        engineGateway.engines = listOf(
            CloudTtsEngine(
                id = engineId,
                name = "Fish Audio",
                provider = CloudTtsProviderType.FishAudio,
                baseUrl = "https://gateway.example.com/v1",
                apiKey = "secret-gateway-key",
                model = "fishaudio/s3-pro-free",
                enabled = true,
            ),
        )
    }

    private suspend fun seedProfile(
        id: String,
        name: String,
        gender: String,
        ageBand: String,
    ) {
        knowledge.upsertCharacterProfile(
            BookCharacterProfile(
                id = id,
                bookUrl = bookUrl,
                name = name,
                voiceGender = gender,
                voiceAgeBand = ageBand,
                status = BookCharacterProfile.STATUS_ACTIVE,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
    }

    private suspend fun seedLocalVoice(
        id: String,
        speakerId: String,
        tags: List<String>,
    ) {
        voices.upsertVoice(
            ReadAloudVoice(
                id = id,
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engineId,
                speakerId = speakerId,
                displayName = id,
                traitsJson = GSON.toJson(
                    FishAudioVoiceFeatureParser.parse(tags = tags, title = id),
                ),
            ),
        )
    }

    private fun descriptor(
        id: String,
        title: String,
        tags: List<String>,
    ): CloudTtsVoiceDescriptor {
        val sample = "https://samples.example/$id.mp3"
        val config = FishAudioVoiceFeatureParser.parse(
            tags = tags,
            title = title,
            description = "",
            sampleAudioUrl = sample,
        )
        return CloudTtsVoiceDescriptor(
            id = id,
            displayName = title,
            gender = config.voiceGender,
            sampleAudioUrl = sample,
            traitsJson = GSON.toJson(config),
        )
    }

    private fun segment(id: String, characterId: String, name: String) =
        ChapterSpeechSegment(
            id = id,
            analysisId = "analysis-1",
            bookUrl = bookUrl,
            chapterIndex = 0,
            paragraphIndex = 0,
            start = 0,
            end = 3,
            chapterPosition = 0,
            text = "你好。",
            roleType = SpeechRoleType.Character,
            characterId = characterId,
            characterName = name,
            source = SpeechResolutionSource.Ai,
        )

    private fun preset(reasoningLevel: AiReasoningLevel = AiReasoningLevel.OFF) =
        AiTaskPresetConfig(
            id = "preset-analysis",
            taskType = AiTaskType.ANALYZE_SPEECH,
            name = "Default Analysis",
            model = AiModelConfig(
                id = "model-1",
                provider = AiProviderConfig(
                    id = "provider",
                    name = "Provider",
                    protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                    baseUrl = "https://example.com/v1",
                    apiKey = "test",
                ),
                displayName = "Model",
                modelId = "model-id",
                defaultParams = AiGenerationParams(reasoningLevel = reasoningLevel),
            ),
            promptTemplate = "prompt",
            params = AiGenerationParams(temperature = 0.7f, reasoningLevel = reasoningLevel),
        )
}

private class FakeCloudTtsEngineGateway(
    var engines: List<CloudTtsEngine>,
) : CloudTtsEngineGateway {
    override fun observeAll(): Flow<List<CloudTtsEngine>> = flowOf(engines)
    override suspend fun getAll(): List<CloudTtsEngine> = engines
    override suspend fun get(id: String): CloudTtsEngine? = engines.firstOrNull { it.id == id }
    override suspend fun upsert(engine: CloudTtsEngine) = Unit
    override suspend fun delete(engine: CloudTtsEngine) = Unit
}

private class FakeReadAloudSettingsGateway(
    initial: ReadAloudSettings,
) : ReadAloudSettingsGateway {
    private val state = MutableStateFlow(initial)
    var updateCount = 0
    override val currentSettings: ReadAloudSettings get() = state.value
    override val settings: Flow<ReadAloudSettings> = state
    override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
        updateCount++
        state.value = transform(state.value)
    }
}

private class AutoCastFakeAiTextGateway(
    var handler: suspend (AiGenerateRequest) -> String,
) : AiTextGateway {
    val requests = mutableListOf<AiGenerateRequest>()
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> {
        requests += request
        return Result.success(AiGenerateResponse(handler(request)))
    }

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flowOf()
    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class AutoCastFakeAiProfileGateway(
    var preset: AiTaskPresetConfig?,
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

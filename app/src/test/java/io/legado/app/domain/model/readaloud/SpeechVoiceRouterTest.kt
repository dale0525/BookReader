package io.legado.app.domain.model.readaloud

import android.app.Application
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.CharacterPerformanceProfile
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.help.readaloud.cast.CastVoicePicker
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SpeechVoiceRouterTest {

    @Test
    fun `missing source skips entire voice and chooses executable fallback`() {
        val missing = voice("missing-source", ReadAloudVoice.ENGINE_HTTP).copy(speakerId = "tone-A")
        val fallback = voice("existing-source", ReadAloudVoice.ENGINE_HTTP).copy(speakerId = "tone-B")
        val routed = SpeechVoiceRouter.route(
            cue = cue(missing, listOf(fallback)),
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "default"),
            isExecutable = { it.engineId != missing.engineId },
        )
        assertEquals(fallback, routed.voice)
        assertTrue(routed.usedFallback)
    }

    @Test
    fun `uses primary voice supported by backend`() {
        val primary = voice("http-primary", ReadAloudVoice.ENGINE_HTTP)
        val routed = SpeechVoiceRouter.route(
            cue = cue(primary),
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "default"),
        )

        assertEquals(primary, routed.voice)
        assertEquals(false, routed.usedFallback)
    }

    @Test
    fun `skips incompatible and unavailable voices before fallback`() {
        val system = voice("system", ReadAloudVoice.ENGINE_SYSTEM)
        val unavailable = voice("unavailable", ReadAloudVoice.ENGINE_HTTP).copy(available = false)
        val fallback = voice("fallback", ReadAloudVoice.ENGINE_HTTP)
        val routed = SpeechVoiceRouter.route(
            cue = cue(system, listOf(unavailable, fallback)),
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "default"),
        )

        assertEquals(fallback, routed.voice)
        assertTrue(routed.usedFallback)
    }

    @Test
    fun `creates runtime route when no configured voice is executable`() {
        val routed = SpeechVoiceRouter.route(
            cue = cue(null),
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "42"),
        )

        assertEquals(ReadAloudVoice.ENGINE_HTTP, routed.voice?.engineType)
        assertEquals("42", routed.voice?.engineId)
        assertTrue(routed.usedFallback)
    }

    @Test
    fun `keeps cloud voice on mixed engine playback coordinator`() {
        val cloud = voice("cloud", ReadAloudVoice.ENGINE_CLOUD)
        val routed = SpeechVoiceRouter.route(
            cue = cue(cloud),
            supportedEngineTypes = setOf(
                ReadAloudVoice.ENGINE_HTTP,
                ReadAloudVoice.ENGINE_SYSTEM,
                ReadAloudVoice.ENGINE_CLOUD,
            ),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_SYSTEM, "default"),
        )

        assertEquals(ReadAloudVoice.ENGINE_CLOUD, routed.voice?.engineType)
        assertEquals(cloud, routed.voice)
    }

    @Test
    fun `fixed chain prefers same gender backup before narrator`() {
        val disabledCharacter = voice("char", ReadAloudVoice.ENGINE_HTTP).copy(enabled = false)
        val sameGenderBackup = voice("same-gender-backup", ReadAloudVoice.ENGINE_HTTP)
        val narrator = voice("narrator", ReadAloudVoice.ENGINE_HTTP)
        val routed = SpeechVoiceRouter.route(
            cue = cue(disabledCharacter, listOf(sameGenderBackup, narrator)),
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "default"),
        )
        assertEquals(sameGenderBackup, routed.voice)
        assertTrue(routed.usedFallback)
    }

    @Test
    fun `fixed chain falls to narrator when same gender backup unavailable`() {
        val disabledCharacter = voice("char", ReadAloudVoice.ENGINE_HTTP).copy(enabled = false)
        val unavailableBackup = voice("backup", ReadAloudVoice.ENGINE_HTTP)
            .copy(available = false)
        val narrator = voice("narrator", ReadAloudVoice.ENGINE_HTTP)
        val routed = SpeechVoiceRouter.route(
            cue = cue(disabledCharacter, listOf(unavailableBackup, narrator)),
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "default"),
        )
        assertEquals(narrator, routed.voice)
        assertTrue(routed.usedFallback)
    }

    @Test
    fun `fixed chain falls to global default voice when nothing else is usable`() {
        val disabledCharacter = voice("char", ReadAloudVoice.ENGINE_HTTP).copy(enabled = false)
        val routed = SpeechVoiceRouter.route(
            cue = cue(disabledCharacter, emptyList()),
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "global-default"),
        )
        assertEquals(ReadAloudVoice.ENGINE_HTTP, routed.voice?.engineType)
        assertEquals("global-default", routed.voice?.engineId)
        assertTrue(routed.usedFallback)
    }

    @Test
    fun `real plan and router use same gender backup then narrator then default without other character voice`() =
        runBlocking {
            val disabledBound = "disabled-char-voice"
            val backupFemale = voice("backup-female", ReadAloudVoice.ENGINE_HTTP).copy(
                traitsJson = """{"voiceGender":"female","narratorScore":5}""",
            )
            val otherChar = voice("other-character", ReadAloudVoice.ENGINE_HTTP).copy(
                traitsJson = """{"voiceGender":"female","narratorScore":5}""",
            )
            val narrator = voice("narrator", ReadAloudVoice.ENGINE_HTTP)
            val default = voice("global-default", ReadAloudVoice.ENGINE_HTTP)
            val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

            // 1) 同性别未占用备用优先
            val gateway1 = RouterFakeGateway(
                voices = listOf(backupFemale, otherChar, narrator, default),
                bindings = listOf(
                    binding("character", "heroine", disabledBound),
                    binding("character", "other", otherChar.id),
                    binding("narrator", "narrator", narrator.id),
                ),
            )
            val plan1 = BuildSpeechPlanUseCase(gateway1)(
                bookUrl = "book",
                segments = listOf(segment("heroine")),
                characterPerformances = mapOf(
                    "heroine" to CharacterPerformanceProfile(
                        characterId = "heroine", voiceGender = "female",
                    ),
                ),
                preferredDefaultVoiceId = default.id,
                onVoiceFallback = { notices += it },
            ).single()
            assertEquals(backupFemale, plan1.voice)
            assertEquals(listOf(narrator, default), plan1.fallbackVoices)
            assertEquals(disabledBound, notices.single().requestedVoiceId)
            assertEquals(backupFemale.id, notices.single().fallbackVoiceId)
            val routed1 = SpeechVoiceRouter.route(
                cue = cue(plan1.voice, plan1.fallbackVoices),
                supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
                defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "runtime"),
            )
            assertEquals(backupFemale, routed1.voice)
            assertFalse(routed1.usedFallback)
            assertNotEquals(otherChar, routed1.voice)
            // 已解析的兜底主音色若本身不可执行，路由按 fallbackVoices 继续降级到旁白
            val routed1Skipped = SpeechVoiceRouter.route(
                cue = cue(plan1.voice, plan1.fallbackVoices),
                supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
                defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "runtime"),
                isExecutable = { it.id != plan1.voice?.id },
            )
            assertEquals(narrator, routed1Skipped.voice)
            assertTrue(routed1Skipped.usedFallback)
            assertNotEquals(otherChar, routed1Skipped.voice)

            // 2) 同性别备用不可用 -> 书籍旁白
            notices.clear()
            val gateway2 = RouterFakeGateway(
                voices = listOf(otherChar, narrator, default),
                bindings = gateway1.bindings,
            )
            val plan2 = BuildSpeechPlanUseCase(gateway2)(
                bookUrl = "book",
                segments = listOf(segment("heroine")),
                characterPerformances = mapOf(
                    "heroine" to CharacterPerformanceProfile(
                        characterId = "heroine", voiceGender = "female",
                    ),
                ),
                preferredDefaultVoiceId = default.id,
                onVoiceFallback = { notices += it },
            ).single()
            assertEquals(narrator, plan2.voice)
            assertEquals(listOf(default), plan2.fallbackVoices)
            assertEquals(narrator.id, notices.single().fallbackVoiceId)
            val routed2 = SpeechVoiceRouter.route(
                cue = cue(plan2.voice, plan2.fallbackVoices),
                supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
                defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "runtime"),
            )
            assertEquals(narrator, routed2.voice)
            assertFalse(routed2.usedFallback)
            assertNotEquals(otherChar, routed2.voice)
            val routed2Skipped = SpeechVoiceRouter.route(
                cue = cue(plan2.voice, plan2.fallbackVoices),
                supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
                defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "runtime"),
                isExecutable = { it.id != plan2.voice?.id },
            )
            assertEquals(default, routed2Skipped.voice)
            assertTrue(routed2Skipped.usedFallback)
            assertNotEquals(otherChar, routed2Skipped.voice)

            // 3) 旁白也不可用 -> 全局默认
            notices.clear()
            val gateway3 = RouterFakeGateway(
                voices = listOf(otherChar, default),
                bindings = gateway1.bindings,
            )
            val plan3 = BuildSpeechPlanUseCase(gateway3)(
                bookUrl = "book",
                segments = listOf(segment("heroine")),
                characterPerformances = mapOf(
                    "heroine" to CharacterPerformanceProfile(
                        characterId = "heroine", voiceGender = "female",
                    ),
                ),
                preferredDefaultVoiceId = default.id,
                onVoiceFallback = { notices += it },
            ).single()
            assertEquals(default, plan3.voice)
            assertTrue(plan3.fallbackVoices.isEmpty())
            val characterNotice = notices.first { it.characterId == "heroine" }
            assertEquals(default.id, characterNotice.fallbackVoiceId)
            val routed3 = SpeechVoiceRouter.route(
                cue = cue(plan3.voice, plan3.fallbackVoices),
                supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
                defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "runtime"),
            )
            assertEquals(default, routed3.voice)
            assertFalse(routed3.usedFallback)
            assertFalse(routed3.voice == otherChar)
            val routed3Skipped = SpeechVoiceRouter.route(
                cue = cue(plan3.voice, plan3.fallbackVoices),
                supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_HTTP),
                defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_HTTP, "runtime"),
                isExecutable = { it.id != plan3.voice?.id },
            )
            assertEquals("runtime", routed3Skipped.voice?.engineId)
            assertTrue(routed3Skipped.usedFallback)
            assertNotEquals(otherChar, routed3Skipped.voice)
        }

    @Test
    fun `invalid dedicated binding ignores usable role voice and reports fixed chain fallback`() =
        runBlocking {
            val disabledBound = "disabled-char-voice"
            val roleVoice = voice("role-female-lead", ReadAloudVoice.ENGINE_HTTP).copy(
                traitsJson = """{"voiceGender":"female","narratorScore":100}""",
            )
            val backupFemale = voice("backup-female", ReadAloudVoice.ENGINE_HTTP).copy(
                traitsJson = """{"voiceGender":"female","narratorScore":5}""",
            )
            val narrator = voice("narrator", ReadAloudVoice.ENGINE_HTTP)
            val default = voice("global-default", ReadAloudVoice.ENGINE_HTTP)
            val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()
            val gateway = RouterFakeGateway(
                voices = listOf(roleVoice, backupFemale, narrator, default),
                bindings = listOf(
                    binding("character", "heroine", disabledBound),
                    binding("female_lead", "female_lead", roleVoice.id),
                    binding("narrator", "narrator", narrator.id),
                ),
            )
            val plan = BuildSpeechPlanUseCase(gateway)(
                bookUrl = "book",
                segments = listOf(segment("heroine")),
                characterPerformances = mapOf(
                    "heroine" to CharacterPerformanceProfile(
                        characterId = "heroine",
                        role = BookVoiceBinding.SUBJECT_FEMALE_LEAD,
                        voiceGender = "female",
                    ),
                ),
                preferredDefaultVoiceId = default.id,
                onVoiceFallback = { notices += it },
            ).single()

            // 失效专属绑定优先于 roleVoice：严格走固定降级链，roleVoice 绝不悄然抢位
            assertEquals(backupFemale, plan.voice)
            assertNotEquals(roleVoice, plan.voice)
            assertEquals(listOf(narrator, default), plan.fallbackVoices)
            assertFalse(plan.fallbackVoices.contains(roleVoice))
            val notice = notices.single()
            assertEquals("heroine", notice.characterId)
            assertEquals(disabledBound, notice.requestedVoiceId)
            assertEquals(backupFemale.id, notice.fallbackVoiceId)
        }

    @Test
    fun `disabled multi speaker never auto writes narrator binding`() = runBlocking {
        val narrator = voice("narrator", ReadAloudVoice.ENGINE_HTTP)
        val gateway = RouterFakeGateway(voices = listOf(narrator), bindings = emptyList())
        val useCase = BuildSpeechPlanUseCase(gateway)
        val plan = useCase(
            bookUrl = "book",
            segments = listOf(segment("heroine")),
            preferredDefaultVoiceId = narrator.id,
            useMultiSpeaker = false,
        ).single()
        assertEquals(narrator, plan.voice)
        assertTrue(plan.fallbackVoices.isEmpty())
        assertTrue(gateway.bindings.isEmpty())

        val title = useCase.narrationVoice(
            bookUrl = "book",
            preferredDefaultVoiceId = narrator.id,
            useMultiSpeaker = false,
        )
        assertEquals(narrator, title.voice)
        assertTrue(gateway.bindings.isEmpty())
    }

    @Test
    fun `persona score beats unused opposite gender voice before usage tiebreak`() = runBlocking {
        val usedMatch = voice("used-female-youth", ReadAloudVoice.ENGINE_HTTP).copy(
            traitsJson = """{"voiceGender":"female","ageBand":"young_adult","narratorScore":10}""",
        )
        val unusedMismatch = voice("unused-male-elder", ReadAloudVoice.ENGINE_HTTP).copy(
            traitsJson = """{"voiceGender":"male","ageBand":"elderly","narratorScore":1}""",
        )
        val gateway = RouterFakeGateway(
            voices = listOf(usedMatch, unusedMismatch),
            bindings = listOf(
                binding("character", "other", usedMatch.id),
            ),
        )
        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment("new-character")),
            characterPerformances = mapOf(
                "new-character" to CharacterPerformanceProfile(
                    characterId = "new-character",
                    voiceGender = "female",
                    voiceAgeBand = "young_adult",
                ),
            ),
        ).single()
        // 高匹配已用同性音色不能被闲置异性音色反超；使用次数只能作为同分决胜
        assertEquals(usedMatch, plan.voice)
        val written = gateway.bindings.firstOrNull {
            it.subjectType == "character" && it.subjectId == "new-character"
        }
        assertEquals(usedMatch.id, written?.voiceId)
        assertFalse(written?.locked ?: true)
    }

    @Test
    fun `all chapter bindings resolve before degrade chain so later auto pick cannot steal backup`() =
        runBlocking {
            val backupFemale = voice("backup-female", ReadAloudVoice.ENGINE_HTTP).copy(
                traitsJson = """{"voiceGender":"female","ageBand":"youth","narratorScore":5}""",
            )
            val narrator = voice("narrator", ReadAloudVoice.ENGINE_HTTP).copy(
                traitsJson = """{"narratorScore":95}""",
            )
            val default = voice("global-default", ReadAloudVoice.ENGINE_HTTP)
            val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()
            val gateway = RouterFakeGateway(
                voices = listOf(backupFemale, narrator, default),
                bindings = listOf(
                    binding("character", "heroine", "disabled-char-voice"),
                    binding("narrator", "narrator", narrator.id),
                ),
            )
            val plan = BuildSpeechPlanUseCase(gateway)(
                bookUrl = "book",
                segments = listOf(segment("heroine"), segment("newcomer")),
                characterPerformances = mapOf(
                    "heroine" to CharacterPerformanceProfile(
                        characterId = "heroine", voiceGender = "female", voiceAgeBand = "youth",
                    ),
                    "newcomer" to CharacterPerformanceProfile(
                        characterId = "newcomer", voiceGender = "female", voiceAgeBand = "youth",
                    ),
                ),
                preferredDefaultVoiceId = default.id,
                onVoiceFallback = { notices += it },
            )
            // Phase 1 先给 newcomer 自动绑定 backupFemale，Phase 2 heroine 降级链必须排除它
            assertEquals(backupFemale, plan[1].voice)
            assertEquals(narrator, plan[0].voice)
            assertFalse(plan[0].fallbackVoices.contains(backupFemale))
            val notice = notices.first { it.characterId == "heroine" }
            assertEquals(narrator.id, notice.fallbackVoiceId)
            val newcomerBinding = gateway.bindings.single {
                it.subjectType == "character" && it.subjectId == "newcomer"
            }
            assertEquals(backupFemale.id, newcomerBinding.voiceId)
            assertFalse(newcomerBinding.locked)
        }

    @Test
    fun `locked disabled binding mirrors authoritative id instead of stale legacy voice`() =
        runBlocking {
            val app = RuntimeEnvironment.getApplication()
            app.injectAsAppCtx()
            val fixture = InMemoryAppDatabaseFixture(app)
            try {
                val db = fixture.database
                val bookUrl = "mirror-book"
                db.cloudTtsEngineDao.upsert(
                    CloudTtsEngineEntity(
                        id = "e", name = "Fish Engine", provider = "fish_audio",
                        createdAt = 1L, updatedAt = 1L,
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "voice-disabled", engineType = "cloud_tts", engineId = "e",
                        speakerId = "disabled", displayName = "禁用音",
                        enabled = false, available = true,
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "voice-legacy", engineType = "cloud_tts", engineId = "e",
                        speakerId = "legacy", displayName = "旧镜像音",
                        enabled = true, available = true,
                    ),
                )
                db.readAloudVoiceDao.upsertBinding(
                    BookVoiceBindingEntity(
                        bookUrl = bookUrl, subjectType = "character",
                        subjectId = "cast-locked", voiceId = "voice-disabled",
                        locked = true, source = BookVoiceBinding.SOURCE_USER,
                    ),
                )
                val character = CastCharacter(
                    id = "cast-locked", bookUrl = bookUrl, name = "锁定角色",
                    poolLabel = "女青年", voiceId = "voice-legacy",
                )
                db.castCharacterDao.insertIgnore(character)

                val ensured = CastVoicePicker.ensureVoice(character)

                // locked=true 禁用权威绑定 B 不得回退到旧镜像 A
                assertEquals("voice-disabled", ensured.voiceId)
                assertEquals(
                    "voice-disabled",
                    db.castCharacterDao.getById("cast-locked")?.voiceId,
                )
            } finally {
                fixture.close()
            }
        }

    private fun binding(type: String, subjectId: String, voiceId: String) = BookVoiceBinding(
        bookUrl = "book", subjectType = type, subjectId = subjectId, voiceId = voiceId,
    )

    private fun segment(characterId: String) = ChapterSpeechSegment(
        id = "segment-$characterId",
        analysisId = "analysis",
        bookUrl = "book",
        chapterIndex = 0,
        paragraphIndex = 0,
        start = 0,
        end = 2,
        chapterPosition = 0,
        text = "台词",
        roleType = SpeechRoleType.Character,
        characterId = characterId,
        source = SpeechResolutionSource.Rule,
    )

    private fun voice(id: String, type: String) = ReadAloudVoice(
        id = id,
        engineType = type,
        engineId = id,
        speakerId = "",
        displayName = id,
    )

    private fun cue(
        voice: ReadAloudVoice?,
        fallbacks: List<ReadAloudVoice> = emptyList(),
    ) = ReadAloudPlaybackCue(
        text = "text",
        chapterStart = 0,
        chapterEnd = 4,
        paragraphIndex = 0,
        voice = voice,
        fallbackVoices = fallbacks,
        roleType = SpeechRoleType.Narrator,
        characterId = null,
    )
}

private class RouterFakeGateway(
    private val voices: List<ReadAloudVoice>,
    bindings: List<BookVoiceBinding>,
) : ReadAloudVoiceGateway {
    val bindings = bindings.toMutableList()
    override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
    override suspend fun countExcludedVoices(): Int = voices.count { it.excluded }
    override fun observeVoices(): Flow<List<ReadAloudVoice>> = flowOf(voices)
    override suspend fun getVoices(): List<ReadAloudVoice> = voices
    override suspend fun getEnabledVoices(): List<ReadAloudVoice> = voices
    override suspend fun getVoice(id: String): ReadAloudVoice? = voices.firstOrNull { it.id == id }
    override suspend fun upsertVoice(voice: ReadAloudVoice) = Unit
    override suspend fun deleteVoice(voice: ReadAloudVoice) = Unit
    override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> =
        flowOf(bindings.filter { it.bookUrl == bookUrl })

    override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> =
        bindings.filter { it.bookUrl == bookUrl }

    override suspend fun getBinding(
        bookUrl: String,
        subjectType: String,
        subjectId: String,
    ): BookVoiceBinding? = bindings.firstOrNull {
        it.bookUrl == bookUrl && it.subjectType == subjectType && it.subjectId == subjectId
    }

    override suspend fun upsertBinding(binding: BookVoiceBinding) {
        bindings.removeAll {
            it.bookUrl == binding.bookUrl && it.subjectType == binding.subjectType &&
                it.subjectId == binding.subjectId
        }
        bindings += binding
    }

    override suspend fun deleteBinding(binding: BookVoiceBinding) {
        bindings.remove(binding)
    }
}

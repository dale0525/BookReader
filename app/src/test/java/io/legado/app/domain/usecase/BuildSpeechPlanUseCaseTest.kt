package io.legado.app.domain.usecase

import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.CharacterPerformanceProfile
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import org.koin.core.context.GlobalContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildSpeechPlanUseCaseTest {

    @Test
    fun `koin resolves single argument constructor without Function2 binding`() {
        startKoin {
            modules(
                module {
                    single<ReadAloudVoiceGateway> { FakeVoiceGateway(emptyList(), emptyList()) }
                    singleOf(::BuildSpeechPlanUseCase)
                },
            )
        }
        try {
            val resolved = GlobalContext.get().get<BuildSpeechPlanUseCase>()
            assertTrue(resolved != null)
        } finally {
            stopKoin()
        }
    }

    @Test
    fun `uses character voice and deterministic fallbacks`() = runBlocking {
        val characterVoice = voice("character")
        val unknownVoice = voice("unknown")
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(characterVoice, unknownVoice, narratorVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "character-1", characterVoice.id),
                binding(BookVoiceBinding.SUBJECT_UNKNOWN, BookVoiceBinding.SUBJECT_UNKNOWN, unknownVoice.id),
                binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narratorVoice.id),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, "character-1")),
        ).single()

        assertEquals(characterVoice, plan.voice)
        assertEquals(listOf(narratorVoice), plan.fallbackVoices)
    }

    @Test
    fun `never falls back to another character voice`() = runBlocking {
        val otherCharacterVoice = voice("other-character")
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(otherCharacterVoice, narratorVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "other", otherCharacterVoice.id),
                binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narratorVoice.id),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, "missing")),
        ).single()

        assertEquals(narratorVoice, plan.voice)
        assertEquals(emptyList<ReadAloudVoice>(), plan.fallbackVoices)
    }

    @Test
    fun `reuses used voice when pool is exhausted instead of leaving cue unbound`() = runBlocking {
        val otherCharacterVoice = voice("other-character")
        val gateway = FakeVoiceGateway(
            voices = listOf(otherCharacterVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "other", otherCharacterVoice.id),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, "missing")),
        ).single()

        // 首次自动选音不预先剔除已用音色；池耗尽时复用已用音色，不再留空不绑定
        assertEquals(otherCharacterVoice, plan.voice)
        assertEquals(emptyList<ReadAloudVoice>(), plan.fallbackVoices)
    }

    @Test
    fun `attaches performance only to resolved character cue`() = runBlocking {
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(narratorVoice),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narratorVoice.id,
                ),
            ),
        )
        val performance = CharacterPerformanceProfile(
            characterId = "character-1",
            personality = "冷静",
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, "character-1")),
            characterPerformances = mapOf(performance.characterId to performance),
        ).single()

        assertEquals(performance, plan.characterPerformance)
    }

    @Test
    fun `uses role voice when character has no individual binding`() = runBlocking {
        val roleVoice = voice("male-lead")
        val gateway = FakeVoiceGateway(
            voices = listOf(roleVoice),
            bindings = listOf(binding(
                BookVoiceBinding.SUBJECT_MALE_LEAD,
                BookVoiceBinding.SUBJECT_MALE_LEAD,
                roleVoice.id,
            )),
        )
        val performance = CharacterPerformanceProfile(
            characterId = "character-1",
            role = BookVoiceBinding.SUBJECT_MALE_LEAD,
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, performance.characterId)),
            characterPerformances = mapOf(performance.characterId to performance),
        ).single()

        assertEquals(roleVoice, plan.voice)
    }

    @Test
    fun `individual character binding overrides role voice`() = runBlocking {
        val characterVoice = voice("character")
        val roleVoice = voice("female-lead")
        val gateway = FakeVoiceGateway(
            voices = listOf(characterVoice, roleVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "character-1", characterVoice.id),
                binding(
                    BookVoiceBinding.SUBJECT_FEMALE_LEAD,
                    BookVoiceBinding.SUBJECT_FEMALE_LEAD,
                    roleVoice.id,
                ),
            ),
        )
        val performance = CharacterPerformanceProfile(
            characterId = "character-1",
            role = BookVoiceBinding.SUBJECT_FEMALE_LEAD,
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, performance.characterId)),
            characterPerformances = mapOf(performance.characterId to performance),
        ).single()

        assertEquals(characterVoice, plan.voice)
    }


    /**
     * 「多角色朗读」关掉就是彻底不接管音色：旁白绑定属于配音那一层，
     * 这时也必须回到朗读设置里选的引擎默认发音人（voice 为空 = 交给 SpeechVoiceRouter 的默认路由）。
     */
    @Test
    fun `multi-speaker off leaves every segment to the engine default`() = runBlocking {
        val narratorVoice = voice("narrator")
        val characterVoice = voice("character")
        val gateway = FakeVoiceGateway(
            voices = listOf(narratorVoice, characterVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narratorVoice.id),
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "character-1", characterVoice.id),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(
                segment(SpeechRoleType.Narrator, null),
                segment(SpeechRoleType.Character, "character-1"),
            ),
            useMultiSpeaker = false,
        )

        assertEquals(listOf(null, null), plan.map { it.voice })
        assertTrue(plan.all { it.fallbackVoices.isEmpty() })
    }

    @Test
    fun `multi-speaker off still ignores the narrator binding when an engine voice is given`() =
        runBlocking {
            val narratorVoice = voice("narrator")
            val engineVoice = voice("engine-default")
            val gateway = FakeVoiceGateway(
                voices = listOf(narratorVoice, engineVoice),
                bindings = listOf(
                    binding(
                        BookVoiceBinding.SUBJECT_NARRATOR,
                        BookVoiceBinding.SUBJECT_NARRATOR,
                        narratorVoice.id,
                    ),
                ),
            )

            val plan = BuildSpeechPlanUseCase(gateway)(
                bookUrl = "book",
                segments = listOf(segment(SpeechRoleType.Narrator, null)),
                preferredDefaultVoiceId = engineVoice.id,
                useMultiSpeaker = false,
            ).single()

            assertEquals(engineVoice, plan.voice)
        }

    @Test
    fun `multi-speaker on still reads narration with the casting narrator voice`() = runBlocking {
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(narratorVoice),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narratorVoice.id,
                ),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Narrator, null)),
        ).single()

        assertEquals(narratorVoice, plan.voice)
    }


    @Test
    fun `title narration resolves configured voices without any body narration`() = runBlocking {
        val narrator = voice("narrator")
        val engine = voice("engine")
        val gateway = FakeVoiceGateway(
            listOf(narrator, engine),
            listOf(binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narrator.id)),
        )
        val useCase = BuildSpeechPlanUseCase(gateway)

        val enabled = useCase.narrationVoice("book", engine.id, useMultiSpeaker = true)
        assertEquals(narrator, enabled.voice)
        assertEquals(listOf(engine), enabled.fallbackVoices)
        val disabled = useCase.narrationVoice("book", engine.id, useMultiSpeaker = false)
        assertEquals(engine, disabled.voice)
        assertTrue(disabled.fallbackVoices.isEmpty())
        assertEquals(null, useCase.narrationVoice("book", useMultiSpeaker = false).voice)
    }

    @Test
    fun `character without distinguishable voice falls back to narrator without persisting auto binding`() =
        runBlocking {
            val narratorVoice = voice("narrator")
            val gateway = FakeVoiceGateway(
                voices = listOf(narratorVoice),
                bindings = listOf(
                    binding(
                        BookVoiceBinding.SUBJECT_NARRATOR,
                        BookVoiceBinding.SUBJECT_NARRATOR,
                        narratorVoice.id,
                    ),
                ),
            )

            val plan = BuildSpeechPlanUseCase(gateway)(
                bookUrl = "book",
                segments = listOf(segment(SpeechRoleType.Character, "character-1")),
            ).single()

            assertEquals(narratorVoice, plan.voice)
            assertTrue(
                "no auto binding should be persisted for character when only narrator voice exists",
                gateway.upsertedBindings.none { it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER },
            )
        }

    @Test
    fun `unlocked stale narrator binding silently follows preferred default voice`() = runBlocking {
        val oldNarrator = voice("old-narrator")
        val newDefault = voice("new-default")
        val gateway = FakeVoiceGateway(
            voices = listOf(newDefault),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    oldNarrator.id,
                ),
            ),
        )
        val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Narrator, null)),
            preferredDefaultVoiceId = newDefault.id,
            onVoiceFallback = { notices += it },
        ).single()

        assertEquals(newDefault, plan.voice)
        assertTrue("stale unlocked binding must not report voice unavailable", notices.isEmpty())
    }

    @Test
    fun `unattributed dialogue falls back to narrator without voice fallback notice`() = runBlocking {
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(narratorVoice),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narratorVoice.id,
                ),
            ),
        )
        val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, null)),
            onVoiceFallback = { notices += it },
        ).single()

        assertEquals(narratorVoice, plan.voice)
        assertTrue("characterId == null is normal fallback and must stay silent", notices.isEmpty())
    }

    @Test
    fun `unattributed character and thought hit book unknown default silently`() = runBlocking {
        val bookUnknown = voice("book-unknown")
        val globalUnknown = voice("global-unknown")
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(bookUnknown, globalUnknown, narratorVoice),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_UNKNOWN,
                    BookVoiceBinding.SUBJECT_UNKNOWN,
                    bookUnknown.id,
                ),
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narratorVoice.id,
                ),
            ),
            globalBindings = listOf(
                GlobalVoiceBinding(
                    subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    voiceId = globalUnknown.id,
                ),
            ),
        )
        val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(
                segment(SpeechRoleType.Character, null),
                segment(SpeechRoleType.Thought, null),
            ),
            onVoiceFallback = { notices += it },
        )

        assertEquals(listOf(bookUnknown, bookUnknown), plan.map { it.voice })
        assertTrue("unattributed segments must not report fallback notice", notices.isEmpty())
    }

    @Test
    fun `unattributed character hits global unknown default silently`() = runBlocking {
        val globalUnknown = voice("global-unknown")
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(globalUnknown, narratorVoice),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narratorVoice.id,
                ),
            ),
            globalBindings = listOf(
                GlobalVoiceBinding(
                    subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    voiceId = globalUnknown.id,
                ),
            ),
        )
        val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, null)),
            onVoiceFallback = { notices += it },
        ).single()

        assertEquals(globalUnknown, plan.voice)
        assertTrue("unattributed segment must not report fallback notice", notices.isEmpty())
    }

    @Test
    fun `locked invalid narrator binding reports fallback notice`() = runBlocking {
        val newDefault = voice("new-default")
        val gateway = FakeVoiceGateway(
            voices = listOf(newDefault),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    "missing-voice",
                ).copy(locked = true),
            ),
        )
        val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Narrator, null)),
            preferredDefaultVoiceId = newDefault.id,
            onVoiceFallback = { notices += it },
        ).single()

        assertEquals(newDefault, plan.voice)
        assertEquals(1, notices.size)
        assertEquals("missing-voice", notices.single().requestedVoiceId)
    }

    @Test
    fun `global narrator default is used when book has no narrator binding`() = runBlocking {
        val globalNarrator = voice("global-narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(globalNarrator),
            bindings = emptyList(),
            globalBindings = listOf(
                GlobalVoiceBinding(
                    subjectType = GlobalVoiceBinding.SUBJECT_NARRATOR,
                    subjectId = GlobalVoiceBinding.SUBJECT_NARRATOR,
                    voiceId = globalNarrator.id,
                ),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Narrator, null)),
        ).single()

        assertEquals(globalNarrator, plan.voice)
        assertTrue(
            "global narrator must not be persisted as a book auto binding",
            gateway.upsertedBindings.none { it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR },
        )
    }

    @Test
    fun `global generic role default resolves by gender before auto casting`() = runBlocking {
        val maleVoice = voice("global-male")
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(maleVoice, narratorVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narratorVoice.id),
            ),
            globalBindings = listOf(
                GlobalVoiceBinding(
                    subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                    subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                    voiceId = maleVoice.id,
                ),
            ),
        )
        val performance = CharacterPerformanceProfile(
            characterId = "character-1",
            voiceGender = "male",
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, performance.characterId)),
            characterPerformances = mapOf(performance.characterId to performance),
        ).single()

        assertEquals(maleVoice, plan.voice)
        assertTrue(
            "global role default must not create a book auto binding",
            gateway.upsertedBindings.none { it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER },
        )
    }

    @Test
    fun `book generic role binding overrides global role default`() = runBlocking {
        val bookVoice = voice("book-female")
        val globalVoice = voice("global-female")
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(bookVoice, globalVoice, narratorVoice),
            bindings = listOf(
                binding(
                    BookVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                    BookVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                    bookVoice.id,
                ),
                binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narratorVoice.id),
            ),
            globalBindings = listOf(
                GlobalVoiceBinding(
                    subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                    subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                    voiceId = globalVoice.id,
                ),
            ),
        )
        val performance = CharacterPerformanceProfile(
            characterId = "character-1",
            voiceGender = "female",
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, performance.characterId)),
            characterPerformances = mapOf(performance.characterId to performance),
        ).single()

        assertEquals(bookVoice, plan.voice)
    }

    @Test
    fun `invalid global role binding reports fallback instead of silently auto casting`() = runBlocking {
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(narratorVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narratorVoice.id),
            ),
            globalBindings = listOf(
                GlobalVoiceBinding(
                    subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    voiceId = "missing-global-voice",
                ),
            ),
        )
        val performance = CharacterPerformanceProfile(
            characterId = "character-1",
            voiceGender = "unknown",
        )
        val notices = mutableListOf<ReadAloudDegradeState.VoiceFallbackNotice>()

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, performance.characterId)),
            characterPerformances = mapOf(performance.characterId to performance),
            onVoiceFallback = { notices += it },
        ).single()

        assertEquals(narratorVoice, plan.voice)
        assertEquals(1, notices.size)
        assertEquals("missing-global-voice", notices.single().requestedVoiceId)
        assertTrue(gateway.upsertedBindings.isEmpty())
    }

    @Test
    fun `unknown speaker uses global unknown default voice`() = runBlocking {
        val unknownVoice = voice("global-unknown")
        val narratorVoice = voice("narrator")
        val gateway = FakeVoiceGateway(
            voices = listOf(unknownVoice, narratorVoice),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_NARRATOR, BookVoiceBinding.SUBJECT_NARRATOR, narratorVoice.id),
            ),
            globalBindings = listOf(
                GlobalVoiceBinding(
                    subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                    voiceId = unknownVoice.id,
                ),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Unknown, null)),
        ).single()

        assertEquals(unknownVoice, plan.voice)
    }

    private fun voice(id: String) = ReadAloudVoice(
        id = id,
        engineType = "http",
        engineId = id,
        speakerId = "",
        displayName = id,
    )

    private fun binding(type: String, subjectId: String, voiceId: String) = BookVoiceBinding(
        bookUrl = "book",
        subjectType = type,
        subjectId = subjectId,
        voiceId = voiceId,
    )

    private fun segment(roleType: SpeechRoleType, characterId: String?) = ChapterSpeechSegment(
        id = "segment",
        analysisId = "analysis",
        bookUrl = "book",
        chapterIndex = 0,
        paragraphIndex = 0,
        start = 0,
        end = 2,
        chapterPosition = 0,
        text = "台词",
        roleType = roleType,
        characterId = characterId,
        source = SpeechResolutionSource.Rule,
    )
}

private class FakeVoiceGateway(
    private val voices: List<ReadAloudVoice>,
    bindings: List<BookVoiceBinding>,
    globalBindings: List<GlobalVoiceBinding> = emptyList(),
) : ReadAloudVoiceGateway {
    private val storedBindings = bindings.toMutableList()
    private val storedGlobalBindings = globalBindings.toMutableList()
    val upsertedBindings = mutableListOf<BookVoiceBinding>()

    override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
    override suspend fun countExcludedVoices(): Int = getVoices().count { it.excluded }

    override fun observeVoices(): Flow<List<ReadAloudVoice>> = flowOf(voices)
    override suspend fun getVoices(): List<ReadAloudVoice> = voices
    override suspend fun getEnabledVoices(): List<ReadAloudVoice> = voices
    override suspend fun getVoice(id: String): ReadAloudVoice? = voices.firstOrNull { it.id == id }
    override suspend fun upsertVoice(voice: ReadAloudVoice) = Unit
    override suspend fun deleteVoice(voice: ReadAloudVoice) = Unit
    override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> =
        flowOf(storedBindings.toList())
    override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> =
        storedBindings.toList()
    override suspend fun getBinding(
        bookUrl: String,
        subjectType: String,
        subjectId: String,
    ): BookVoiceBinding? = storedBindings.firstOrNull {
        it.bookUrl == bookUrl && it.subjectType == subjectType && it.subjectId == subjectId
    }
    override suspend fun upsertBinding(binding: BookVoiceBinding) {
        upsertedBindings += binding
        storedBindings.removeAll {
            it.subjectType == binding.subjectType && it.subjectId == binding.subjectId
        }
        storedBindings += binding
    }
    override suspend fun deleteBinding(binding: BookVoiceBinding) {
        storedBindings.removeAll {
            it.subjectType == binding.subjectType && it.subjectId == binding.subjectId
        }
    }
    override fun observeGlobalBindings(): Flow<List<GlobalVoiceBinding>> =
        flowOf(storedGlobalBindings.toList())
    override suspend fun getGlobalBindings(): List<GlobalVoiceBinding> =
        storedGlobalBindings.toList()
    override suspend fun getGlobalBinding(
        subjectType: String,
        subjectId: String,
    ): GlobalVoiceBinding? = storedGlobalBindings.firstOrNull {
        it.subjectType == subjectType && it.subjectId == subjectId
    }
    override suspend fun upsertGlobalBinding(binding: GlobalVoiceBinding) {
        storedGlobalBindings.removeAll {
            it.subjectType == binding.subjectType && it.subjectId == binding.subjectId
        }
        storedGlobalBindings += binding
    }
    override suspend fun deleteGlobalBinding(binding: GlobalVoiceBinding) {
        storedGlobalBindings.removeAll {
            it.subjectType == binding.subjectType && it.subjectId == binding.subjectId
        }
    }
    override suspend fun clearGlobalBindings() {
        storedGlobalBindings.clear()
    }
}

package io.legado.app.help.readaloud.cast

import android.app.Application
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.data.entities.VoicePoolEntity
import io.legado.app.data.entities.VoicePoolMember
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * 人设智能选音：narratorScore 优先、高人设分不被低使用量反超、同分最少使用 + stableHash、
 * 非字符串/损坏 traitsJson 容错、locked 保护与真实 cast/plan 路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SmartVoiceMatchingTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private val bookUrl = "smart-book"

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    private fun candidate(
        id: String,
        gender: String = "unknown",
        age: String = "unknown",
        tags: List<String> = emptyList(),
        narratorScore: Int = 0,
    ) = CastVoicePicker.VoiceCandidate(
        id,
        CastVoicePicker.VoiceTraits(gender, age, tags, narratorScore),
    )

    private fun character(
        gender: String = "unknown",
        age: String = "unknown",
        tags: List<String> = emptyList(),
    ) = CastVoicePicker.CharacterVoiceProfile(gender, age, tags)

    @Test
    fun `narrator prefers the voice with higher narrator score`() {
        val chosen = CastVoicePicker.chooseVoiceId(
            candidates = listOf(
                candidate("narration-strong", narratorScore = 90),
                candidate("narration-weak", narratorScore = 10),
            ),
            character = character(),
            isNarrator = true,
            usage = mapOf("narration-strong" to 40),
            bookUrl = "book",
            canonicalName = "旁白",
        )
        assertEquals("narration-strong", chosen)
    }

    @Test
    fun `high persona score never loses to lower usage`() {
        val chosen = CastVoicePicker.chooseVoiceId(
            candidates = listOf(
                candidate("matching-heavy", gender = "female", age = "youth", tags = listOf("温柔")),
                candidate("mismatched-free", gender = "male", age = "elder"),
            ),
            character = character(gender = "female", age = "youth", tags = listOf("温柔")),
            isNarrator = false,
            usage = mapOf("matching-heavy" to 40),
            bookUrl = "book",
            canonicalName = "李星菲",
        )
        assertEquals("matching-heavy", chosen)
    }

    @Test
    fun `character prefers same gender age and timbre tags`() {
        val sameGender = candidate("female", gender = "female", age = "youth")
        val wrongGender = candidate("male", gender = "male", age = "youth")
        assertEquals(
            "female",
            CastVoicePicker.chooseVoiceId(
                listOf(wrongGender, sameGender), character(gender = "female", age = "youth"),
                isNarrator = false, usage = emptyMap(), bookUrl = "b", canonicalName = "c",
            ),
        )
        assertEquals(
            "warm",
            CastVoicePicker.chooseVoiceId(
                listOf(
                    candidate("cold", gender = "male", tags = listOf("冷峻")),
                    candidate("warm", gender = "male", tags = listOf("温柔", "磁性")),
                ),
                character(gender = "male", tags = listOf("温柔")),
                isNarrator = false, usage = emptyMap(), bookUrl = "b", canonicalName = "c",
            ),
        )
    }

    @Test
    fun `same score tie broken by least used then stable hash`() {
        val candidates = listOf(
            candidate("used", gender = "female", age = "youth"),
            candidate("free", gender = "female", age = "youth"),
        )
        assertEquals(
            "free",
            CastVoicePicker.chooseVoiceId(
                candidates, character(gender = "female", age = "youth"),
                isNarrator = false, usage = mapOf("used" to 3), bookUrl = "b", canonicalName = "c",
            ),
        )
        val tied = listOf(
            candidate("v1", gender = "female", age = "youth"),
            candidate("v2", gender = "female", age = "youth"),
            candidate("v3", gender = "female", age = "youth"),
        )
        val picks = (1..20).map {
            CastVoicePicker.chooseVoiceId(
                tied, character(gender = "female", age = "youth"),
                isNarrator = false, usage = emptyMap(), bookUrl = "b", canonicalName = "同一角色",
            )
        }.toSet()
        assertEquals(1, picks.size)
        assertEquals(
            CastVoicePicker.stableHash("book", "同一角色"),
            CastVoicePicker.stableHash("book", "同一角色"),
        )
    }

    @Test
    fun `corrupt or non-string traits json falls back safely`() {
        val empty = CastVoicePicker.parseTraits("[]")
        assertEquals("unknown", empty.voiceGender)
        assertEquals(0, empty.narratorScore)

        val broken = CastVoicePicker.parseTraits("{not-json")
        assertEquals(0, broken.narratorScore)

        val clamped = CastVoicePicker.parseTraits(
            """{"voiceGender":"bogus","ageBand":"middle","narratorScore":250}""",
        )
        assertEquals("unknown", clamped.voiceGender)
        assertEquals("middle", clamped.ageBand)
        assertEquals(100, clamped.narratorScore)

        val nonStrings = CastVoicePicker.parseTraits(
            """{"voiceGender":1,"narratorScore":"90","timbreTags":["温柔",1,true,{"a":1},["x"],null]}""",
        )
        assertEquals("unknown", nonStrings.voiceGender)
        assertEquals(0, nonStrings.narratorScore)
        assertEquals(listOf("温柔"), nonStrings.timbreTags)

        val arrayWrapped = CastVoicePicker.parseTraits(
            """[{"voiceGender":"female","ageBand":"youth","timbreTags":["温柔"],"narratorScore":80}]""",
        )
        assertEquals("female", arrayWrapped.voiceGender)
        assertEquals(80, arrayWrapped.narratorScore)
    }

    @Test
    fun `locked binding wins while unlocked binding is not treated as lock`() {
        val locked = BookVoiceBinding(
            bookUrl = "book", subjectType = "character", subjectId = "p1",
            voiceId = "locked-voice", locked = true,
        )
        val candidates = listOf(
            candidate("better", gender = "female", age = "youth"),
            candidate("locked-voice", gender = "male", age = "elder"),
        )
        assertEquals(
            "locked-voice",
            CastVoicePicker.selectVoiceForCharacter(
                candidates, character(gender = "female", age = "youth"),
                false, locked, emptyMap(), "book", "角色",
            ),
        )
        val unlocked = locked.copy(locked = false, voiceId = "unlocked-old")
        assertEquals(
            "better",
            CastVoicePicker.selectVoiceForCharacter(
                candidates, character(gender = "female", age = "youth"),
                false, unlocked, emptyMap(), "book", "角色",
            ),
        )
    }

    @Test
    fun `build plan scores narrator by narratorScore and auto binding is unlocked`() = runBlocking {
        val high = voice("narrator-high", "http", """{"narratorScore":95}""")
        val low = voice("narrator-low", "http", """{"narratorScore":5}""")
        val gateway = RecordingVoiceGateway(
            voices = listOf(low, high),
            bindings = listOf(
                // 低分音色已被别的角色占用，也不能压低高分旁白选择
                BookVoiceBinding("book", "character", "other", "narrator-low", locked = true),
            ),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Narrator, null)),
        ).single()

        assertEquals(high, plan.voice)
        val binding = gateway.bindings.single {
            it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR
        }
        assertEquals(high.id, binding.voiceId)
        assertFalse(binding.locked)
        assertEquals(BookVoiceBinding.SOURCE_AUTO, binding.source)
    }

    @Test
    fun `build plan auto selects character by persona score with unlocked binding`() = runBlocking {
        val matching = voice(
            "female-youth", "http",
            """{"voiceGender":"female","ageBand":"youth","narratorScore":5}""",
        )
        val mismatched = voice(
            "male-elder", "http",
            """{"voiceGender":"male","ageBand":"elder","narratorScore":5}""",
        )
        val narratorVoice = voice(
            "narrator-voice", "http",
            """{"voiceGender":"neutral","ageBand":"middle","narratorScore":95}""",
        )
        val gateway = RecordingVoiceGateway(
            voices = listOf(mismatched, matching, narratorVoice), bindings = emptyList(),
        )

        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(segment(SpeechRoleType.Character, "heroine")),
            characterPerformances = mapOf(
                "heroine" to io.legado.app.domain.model.readaloud.CharacterPerformanceProfile(
                    characterId = "heroine", voiceGender = "female", voiceAgeBand = "youth",
                ),
            ),
        ).single()

        assertEquals(matching, plan.voice)
        val binding = gateway.bindings.single { it.subjectId == "heroine" }
        assertEquals(matching.id, binding.voiceId)
        assertFalse(binding.locked)
    }

    @Test
    fun `ensureVoice respects locked authoritative binding over legacy mirror`() = runBlocking {
        seedVoice("v-locked", """{"voiceGender":"female"}""")
        seedVoice("v-old", """{"voiceGender":"male"}""")
        db.castCharacterDao.insertIgnore(
            CastCharacter(
                id = "cast-1", bookUrl = bookUrl, name = "李星菲",
                poolLabel = "女青年", voiceId = "v-old",
            ),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-1", bookUrl = bookUrl, name = "李星菲",
                voiceGender = "female", voiceAgeBand = "youth",
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        db.readAloudVoiceDao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = bookUrl, subjectType = "character", subjectId = "prof-1",
                voiceId = "v-locked", locked = true, source = BookVoiceBinding.SOURCE_USER,
            ),
        )

        val result = CastVoicePicker.ensureVoice(db.castCharacterDao.getById("cast-1")!!)

        assertEquals("v-locked", result.voiceId)
        assertEquals("v-locked", db.castCharacterDao.getById("cast-1")!!.voiceId)
        val binding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-1")!!
        assertEquals("v-locked", binding.voiceId)
        assertTrue(binding.locked)
    }

    @Test
    fun `ensureVoice auto picks by traits and writes unlocked binding`() = runBlocking {
        seedVoice("v-female", """{"voiceGender":"female","ageBand":"youth"}""")
        seedVoice("v-male", """{"voiceGender":"male","ageBand":"elder"}""")
        db.voicePoolDao.insert(VoicePoolEntity(id = "pool-1", name = "女青年"))
        db.voicePoolDao.insertMembers(
            listOf(VoicePoolMember("pool-1", "v-female"), VoicePoolMember("pool-1", "v-male")),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-1", bookUrl = bookUrl, name = "李星菲",
                voiceGender = "female", voiceAgeBand = "youth",
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        val character = CastCharacter(
            id = "prof-1", bookUrl = bookUrl, name = "李星菲",
            poolLabel = "女青年", voiceId = "",
        )
        db.castCharacterDao.insertIgnore(character)

        val result = CastVoicePicker.ensureVoice(character)

        assertEquals("v-female", result.voiceId)
        val binding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-1")!!
        assertEquals("v-female", binding.voiceId)
        assertFalse(binding.locked)
    }

    private suspend fun seedVoice(id: String, traitsJson: String) {
        db.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "e", name = "Fish Engine", provider = "fish_audio",
                createdAt = 1L, updatedAt = 1L,
            ),
        )
        db.readAloudVoiceDao.upsertVoice(
            ReadAloudVoiceEntity(
                id = id, engineType = "cloud_tts", engineId = "e", speakerId = "s-$id",
                displayName = id, traitsJson = traitsJson, enabled = true, available = true,
            ),
        )
    }

    @Test
    fun `build plan stable hash tiebreak uses canonical main name not character id`() = runBlocking {
        val traits = """{"voiceGender":"female","ageBand":"youth","narratorScore":5}"""
        val first = voice("voice-a", "http", traits)
        val second = voice("voice-b", "http", traits)
        var mainName = "角色主名"
        while (listOf(first, second).minByOrNull {
                CastVoicePicker.stableHash("book", mainName, it.id)
            }!!.id == listOf(first, second).minByOrNull {
                CastVoicePicker.stableHash("book", "id-hero", it.id)
            }!!.id
        ) {
            mainName += "甲"
        }
        val expected = listOf(first, second)
            .minByOrNull { CastVoicePicker.stableHash("book", mainName, it.id) }!!.id
        val wrongById = listOf(first, second)
            .minByOrNull { CastVoicePicker.stableHash("book", "id-hero", it.id) }!!.id
        assertTrue(expected != wrongById)
        val gateway = RecordingVoiceGateway(
            voices = listOf(first, second),
            bindings = listOf(
                BookVoiceBinding("book", "narrator", "narrator", "voice-a", locked = true),
            ),
        )
        val plan = BuildSpeechPlanUseCase(gateway)(
            bookUrl = "book",
            segments = listOf(
                segment(SpeechRoleType.Character, "id-hero").copy(characterName = mainName),
            ),
        ).single()
        assertEquals(expected, plan.voice?.id)
    }

    private fun voice(id: String, engineType: String, traitsJson: String) = ReadAloudVoice(
        id = id,
        engineType = engineType,
        engineId = "engine-$id",
        speakerId = "speaker-$id",
        displayName = id,
        traitsJson = traitsJson,
        enabled = true,
        available = true,
    )

    private fun segment(roleType: SpeechRoleType, characterId: String?) = ChapterSpeechSegment(
        id = "segment-$roleType",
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

private class RecordingVoiceGateway(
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

package io.legado.app.domain.usecase

import android.app.Application
import androidx.room.Room
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookCastMemory
import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.ChapterRoleAssignment
import io.legado.app.data.entities.ChapterSpeechSegmentEntity
import io.legado.app.domain.gateway.DiscoveredCharacterCandidate
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.help.readaloud.cast.CastMemoryMirror
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MergeBookCharactersUseCaseTest {

    private lateinit var db: AppDatabase
    private lateinit var useCase: MergeBookCharactersUseCase
    private val bookUrl = "book://merge-characters"
    private val otherBook = "book://other-merge-book"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        useCase = MergeBookCharactersUseCase(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun seedProfile(
        id: String,
        name: String,
        aliases: List<String> = emptyList(),
        book: String = bookUrl,
        summary: String = "",
        voiceAgeBand: String = "男青年",
        updatedAt: Long = 100L,
        status: Int = BookCharacterProfile.STATUS_ACTIVE,
    ): BookCharacterProfile {
        val profile = BookCharacterProfile(
            id = id,
            bookUrl = book,
            name = name,
            aliasesJson = GSON.toJson(aliases),
            summary = summary,
            voiceAgeBand = voiceAgeBand,
            status = status,
            createdAt = 50L,
            updatedAt = updatedAt,
        )
        db.bookKnowledgeDao.upsertCharacterProfile(profile)
        return profile
    }

    private suspend fun seedCast(
        id: String,
        name: String,
        pool: String = "男青年",
        book: String = bookUrl,
        voiceId: String = "",
        bubbleRuleJson: String = "",
        updatedAt: Long = 100L,
    ) {
        db.castCharacterDao.insertIgnore(
            CastCharacter(
                id = id,
                bookUrl = book,
                name = name,
                poolLabel = pool,
                voiceId = voiceId,
                bubbleRuleJson = bubbleRuleJson,
                createdAt = 50L,
                updatedAt = updatedAt,
            ),
        )
    }

    private suspend fun seedBinding(
        subjectId: String,
        voiceId: String,
        locked: Boolean,
        source: String = BookVoiceBinding.SOURCE_USER,
        confidence: Float = 1f,
        createdAt: Long = 50L,
        updatedAt: Long = 100L,
        book: String = bookUrl,
    ) {
        db.readAloudVoiceDao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = book,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = subjectId,
                voiceId = voiceId,
                locked = locked,
                source = source,
                confidence = confidence,
                createdAt = createdAt,
                updatedAt = updatedAt,
            ),
        )
    }

    private suspend fun seedAssignment(
        characterId: String,
        characterName: String,
        chapterIndex: Int,
        quoteOrdinal: Int,
        updatedAt: Long = 100L,
    ) {
        db.chapterRoleAssignmentDao.upsert(
            ChapterRoleAssignment(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                quoteOrdinal = quoteOrdinal,
                characterId = characterId,
                characterName = characterName,
                voicePoolLabel = "男青年",
                createdAt = 50L,
                updatedAt = updatedAt,
            ),
        )
    }

    private fun segment(
        id: String,
        characterId: String,
        characterName: String,
        paragraphIndex: Int,
        userLocked: Boolean,
        updatedAt: Long = 100L,
    ) = ChapterSpeechSegmentEntity(
        id = id,
        analysisId = "analysis-1",
        bookUrl = bookUrl,
        chapterIndex = 0,
        paragraphIndex = paragraphIndex,
        start = 0,
        end = 3,
        chapterPosition = paragraphIndex * 10,
        text = "台词$paragraphIndex",
        roleType = "dialogue",
        characterId = characterId,
        characterName = characterName,
        source = "rule",
        userLocked = userLocked,
        createdAt = 50L,
        updatedAt = updatedAt,
    )

    @Test
    fun `rejects self merge without touching either role`() = runBlocking {
        seedProfile("source", "公子")
        seedCast("source", "公子")
        seedProfile("target", "张三")
        seedCast("target", "张三")

        val result = useCase(bookUrl, "source", "source")

        assertEquals(
            MergeBookCharactersResult.Rejected(MergeBookCharactersResult.Rejection.SelfMerge),
            result,
        )
        val source = db.bookKnowledgeDao.getCharacterProfileById("source")!!
        assertEquals(BookCharacterProfile.STATUS_ACTIVE, source.status)
        assertNotNull(db.castCharacterDao.getById("source"))
    }

    @Test
    fun `rejects missing source target and cross book roles`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedProfile("other-source", "别书角色", book = otherBook)
        seedProfile("other-target", "别书主角", book = otherBook)

        assertEquals(
            MergeBookCharactersResult.Rejected(MergeBookCharactersResult.Rejection.SourceNotFound),
            useCase(bookUrl, "missing", "target"),
        )
        assertEquals(
            MergeBookCharactersResult.Rejected(MergeBookCharactersResult.Rejection.TargetNotFound),
            useCase(bookUrl, "source", "missing"),
        )
        assertEquals(
            MergeBookCharactersResult.Rejected(MergeBookCharactersResult.Rejection.CrossBook),
            useCase(bookUrl, "other-source", "target"),
        )
        assertEquals(
            MergeBookCharactersResult.Rejected(MergeBookCharactersResult.Rejection.CrossBook),
            useCase(bookUrl, "source", "other-target"),
        )
        assertEquals(
            BookCharacterProfile.STATUS_ACTIVE,
            db.bookKnowledgeDao.getCharacterProfileById("source")!!.status,
        )
    }

    @Test
    fun `merges aliases with dedupe placeholder and ambiguity filtering`() = runBlocking {
        seedProfile(
            "source",
            "公子",
            aliases = listOf(
                "小公子", "张三", "旧称", "我", "旁白", "123", "本章",
                "共有", "独占", "四哥", "咱", "俺", "本人", "自己", "叙述者", "叙述",
            ),
        )
        seedProfile("target", "张三", aliases = listOf("旧称", "三哥", "张公子"))
        seedProfile("other", "李四", aliases = listOf("共有/独占", "四哥"))

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.bookKnowledgeDao.getCharacterProfileById("target")!!
        assertEquals(
            listOf("公子", "旧称", "三哥", "张公子", "小公子"),
            GSON.fromJsonArray<String>(target.aliasesJson).getOrNull(),
        )
    }

    @Test
    fun `keeps target aliases before source aliases when truncating`() = runBlocking {
        val targetAliases = (1..10).map { "目标$it" }
        val sourceAliases = (1..20).map { "源$it" }
        seedProfile("source", "源角色", aliases = sourceAliases)
        seedProfile("target", "主角色", aliases = targetAliases)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.bookKnowledgeDao.getCharacterProfileById("target")!!
        val aliases = GSON.fromJsonArray<String>(target.aliasesJson).getOrNull()
        assertEquals(
            listOf("源角色") + targetAliases + sourceAliases.take(5),
            aliases,
        )
    }

    @Test
    fun `rejects non active target profiles`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedCast("source", "公子")
        seedCast("target", "张三")

        listOf(
            BookCharacterProfile.STATUS_DISABLED,
            BookCharacterProfile.STATUS_DRAFT,
            BookCharacterProfile.STATUS_DELETED,
        ).forEach { status ->
            val current = db.bookKnowledgeDao.getCharacterProfileById("target")!!
            db.bookKnowledgeDao.upsertCharacterProfile(current.copy(status = status))

            val result = useCase(bookUrl, "source", "target")

            assertEquals(
                MergeBookCharactersResult.Rejected(
                    MergeBookCharactersResult.Rejection.TargetNotActive,
                ),
                result,
            )
            assertEquals(
                BookCharacterProfile.STATUS_ACTIVE,
                db.bookKnowledgeDao.getCharacterProfileById("source")!!.status,
            )
            assertEquals(status, db.bookKnowledgeDao.getCharacterProfileById("target")!!.status)
            assertNotNull(db.castCharacterDao.getById("source"))
        }
    }

    @Test
    fun `merged source alias resolves to target after soft delete while ordinary deleted stays dropped`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedProfile("deleted-only", "赵六", status = BookCharacterProfile.STATUS_DELETED)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val profiles = db.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 500)
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = bookUrl,
            candidates = listOf(
                DiscoveredCharacterCandidate(
                    tempId = "tmp-old",
                    name = "公子",
                    aliases = emptyList(),
                    voiceGender = "unknown",
                    voiceAgeBand = "unknown",
                    personality = "",
                    voiceSearchKeywords = emptyList(),
                    confidence = 0.9f,
                ),
                DiscoveredCharacterCandidate(
                    tempId = "tmp-deleted",
                    name = "赵六",
                    aliases = emptyList(),
                    voiceGender = "unknown",
                    voiceAgeBand = "unknown",
                    personality = "",
                    voiceSearchKeywords = emptyList(),
                    confidence = 0.9f,
                ),
            ),
            existingProfiles = profiles,
            referencedTempIds = setOf("tmp-old", "tmp-deleted"),
            now = 999L,
            idGenerator = { error("must not generate id") },
        )

        assertTrue(resolution.newProfiles.isEmpty())
        assertEquals("target", resolution.tempIdToProfile["tmp-old"]?.id)
        assertNull(resolution.tempIdToProfile["tmp-deleted"])
    }

    @Test
    fun `truncates merged aliases to sixteen entries`() = runBlocking {
        val manyAliases = (1..20).map { "别$it" }
        seedProfile("source", "源角色", aliases = manyAliases)
        seedProfile("target", "主角色")

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.bookKnowledgeDao.getCharacterProfileById("target")!!
        val aliases = GSON.fromJsonArray<String>(target.aliasesJson).getOrNull()
        assertEquals(16, aliases?.size)
        assertEquals(listOf("源角色") + (1..15).map { "别$it" }, aliases)
    }

    @Test
    fun `soft deletes source profile while keeping relations and events`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedCast("source", "公子")
        seedCast("target", "张三")
        db.bookKnowledgeDao.upsertCharacterEvent(
            BookCharacterEvent(
                id = "event-1",
                bookUrl = bookUrl,
                characterId = "source",
                content = "历史事件",
            ),
        )
        db.bookKnowledgeDao.upsertCharacterRelation(
            BookCharacterRelation(
                id = "relation-1",
                bookUrl = bookUrl,
                fromCharacterId = "source",
                toCharacterId = "target",
                relationType = "朋友",
            ),
        )

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val source = db.bookKnowledgeDao.getCharacterProfileById("source")!!
        assertEquals(BookCharacterProfile.STATUS_DELETED, source.status)
        assertEquals(
            listOf("target"),
            db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500).map { it.id },
        )
        assertTrue(
            db.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 500)
                .any { it.id == "source" },
        )
        assertEquals(
            1,
            db.bookKnowledgeDao.getCharacterEvents(bookUrl, "source", null, 10).size,
        )
        assertEquals(
            1,
            db.bookKnowledgeDao.getBookCharacterRelations(bookUrl, 10).size,
        )
        assertNull(db.castCharacterDao.getById("source"))
        assertNotNull(db.castCharacterDao.getById("target"))
    }

    @Test
    fun `migrates assignments and keeps target priority and target cast row`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedCast("source", "公子", voiceId = "voice-source", bubbleRuleJson = "source-bubble")
        seedCast("target", "张三", voiceId = "voice-target", bubbleRuleJson = "target-bubble")
        seedAssignment("source", "公子", chapterIndex = 0, quoteOrdinal = 0, updatedAt = 100L)
        seedAssignment("source", "公子", chapterIndex = 1, quoteOrdinal = 0, updatedAt = 100L)
        seedAssignment("target", "张三", chapterIndex = 0, quoteOrdinal = 1, updatedAt = 77L)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val assignments = db.chapterRoleAssignmentDao.getForBook(bookUrl)
        assertEquals(3, assignments.size)
        assertTrue(assignments.all { it.characterId == "target" })
        assertTrue(assignments.all { it.characterName == "张三" })
        assertTrue(assignments.all { it.voicePoolLabel == "男青年" })
        val targetRow = assignments.single { it.chapterIndex == 0 && it.quoteOrdinal == 1 }
        assertEquals(77L, targetRow.updatedAt)
        assertTrue(
            assignments.filter { it.quoteOrdinal == 0 && it.chapterIndex <= 1 }
                .all { it.updatedAt > 100L },
        )
        assertNull(db.castCharacterDao.getById("source"))
        val targetCast = db.castCharacterDao.getById("target")!!
        assertEquals("voice-target", targetCast.voiceId)
        assertEquals("target-bubble", targetCast.bubbleRuleJson)
        assertEquals("张三", targetCast.name)
    }

    @Test
    fun `target locked binding wins over source locked binding`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedBinding("source", "voice-source", locked = true)
        seedBinding("target", "voice-target", locked = true)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target",
        )!!
        assertEquals("voice-target", target.voiceId)
        assertTrue(target.locked)
        assertNull(
            db.readAloudVoiceDao.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_CHARACTER,
                "source",
            ),
        )
    }

    @Test
    fun `target unlocked binding is preserved over source locked binding`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedBinding("source", "voice-source", locked = true)
        seedBinding("target", "voice-target", locked = false, source = BookVoiceBinding.SOURCE_AUTO)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target",
        )!!
        assertEquals("voice-target", target.voiceId)
        assertFalse(target.locked)
        assertEquals(BookVoiceBinding.SOURCE_AUTO, target.source)
        assertNull(
            db.readAloudVoiceDao.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_CHARACTER,
                "source",
            ),
        )
    }

    @Test
    fun `target without binding inherits source locked binding and clears source`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedBinding(
            "source",
            "voice-source",
            locked = true,
            confidence = 0.8f,
            createdAt = 44L,
        )

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target",
        )!!
        assertEquals("voice-source", target.voiceId)
        assertTrue(target.locked)
        assertEquals(BookVoiceBinding.SOURCE_USER, target.source)
        assertEquals(0.8f, target.confidence)
        assertEquals(44L, target.createdAt)
        assertNull(
            db.readAloudVoiceDao.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_CHARACTER,
                "source",
            ),
        )
    }

    @Test
    fun `target without binding inherits source unlocked binding`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedBinding(
            "source",
            "voice-auto",
            locked = false,
            source = BookVoiceBinding.SOURCE_AUTO,
        )

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target",
        )!!
        assertEquals("voice-auto", target.voiceId)
        assertFalse(target.locked)
        assertEquals(BookVoiceBinding.SOURCE_AUTO, target.source)
    }

    @Test
    fun `target cast inherits source binding and syncs cast voiceId`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedCast("source", "公子")
        seedCast("target", "张三", voiceId = "stale-voice")
        seedBinding("source", "voice-source", locked = true)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target",
        )!!
        assertEquals("voice-source", binding.voiceId)
        assertTrue(binding.locked)
        val targetCast = db.castCharacterDao.getById("target")!!
        assertEquals("voice-source", targetCast.voiceId)
        assertTrue(targetCast.updatedAt > 100L)
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "source"))
        assertNull(db.castCharacterDao.getById("source"))
    }

    @Test
    fun `aligns legacy cast id target binding to canonical profile id`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target-profile", "张三")
        seedCast("source", "公子")
        seedCast("target-cast", "张三")
        seedBinding("source", "voice-source", locked = true)
        seedBinding("target-cast", "voice-target", locked = true, updatedAt = 200L)

        val result = useCase(bookUrl, "source", "target-profile")

        assertEquals(MergeBookCharactersResult.Success, result)
        val aligned = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target-profile",
        )!!
        assertEquals("voice-target", aligned.voiceId)
        assertTrue(aligned.locked)
        assertEquals("voice-target", db.castCharacterDao.getById("target-cast")!!.voiceId)
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "source"))
    }

    @Test
    fun `blank target voice binding does not block source inheritance`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedBinding("target", "", locked = true)
        seedBinding("source", "voice-source", locked = true)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target",
        )!!
        assertEquals("voice-source", target.voiceId)
        assertTrue(target.locked)
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "source"))
    }

    @Test
    fun `migrates and removes all same-name source cast rows across voice pools`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        seedCast("source", "公子", pool = "男青年")
        seedCast("other-pool", "公子", pool = "男少年")
        seedCast("target", "张三")
        seedBinding("other-pool", "voice-other", locked = true)
        seedAssignment("other-pool", "公子", chapterIndex = 2, quoteOrdinal = 0)

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        assertNull(db.castCharacterDao.getById("source"))
        assertNull(db.castCharacterDao.getById("other-pool"))
        assertTrue(db.castCharacterDao.getByName(bookUrl, "公子").isEmpty())
        val migrated = db.chapterRoleAssignmentDao.getForBook(bookUrl)
            .single { it.chapterIndex == 2 && it.quoteOrdinal == 0 }
        assertEquals("target", migrated.characterId)
        assertEquals("张三", migrated.characterName)
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "other-pool"))
        val inherited = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "target",
        )!!
        assertEquals("voice-other", inherited.voiceId)
        assertTrue(inherited.locked)
    }

    @Test
    fun `migrates speech segments to target while preserving user locked flags`() = runBlocking {
        seedProfile("source", "公子")
        seedProfile("target", "张三")
        db.chapterSpeechDao.upsertSegments(
            listOf(
                segment("seg-source-locked", "source", "公子", 0, userLocked = true),
                segment("seg-source-open", "source", "公子", 1, userLocked = false),
                segment("seg-target-locked", "target", "张三", 2, userLocked = true, updatedAt = 77L),
            ),
        )

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val segments = db.chapterSpeechDao.getSegments("analysis-1").associateBy { it.id }
        assertEquals("target", segments.getValue("seg-source-locked").characterId)
        assertEquals("张三", segments.getValue("seg-source-locked").characterName)
        assertTrue(segments.getValue("seg-source-locked").userLocked)
        assertEquals("target", segments.getValue("seg-source-open").characterId)
        assertFalse(segments.getValue("seg-source-open").userLocked)
        assertEquals("target", segments.getValue("seg-target-locked").characterId)
        assertTrue(segments.getValue("seg-target-locked").userLocked)
        assertEquals(77L, segments.getValue("seg-target-locked").updatedAt)
    }

    @Test
    fun `syncs cast memory and bumps target updatedAt`() = runBlocking {
        seedProfile(
            "source",
            "公子",
            aliases = listOf("小名"),
            updatedAt = 100L,
        )
        seedProfile(
            "target",
            "张三",
            aliases = listOf("旧称"),
            summary = "主简介",
            updatedAt = 100L,
        )
        seedCast("source", "公子", updatedAt = 100L)
        seedCast("target", "张三", updatedAt = 100L)
        db.bookCastMemoryDao.upsert(
            BookCastMemory(
                bookUrl = bookUrl,
                memory = listOf(
                    "张三｜旧称｜旧关系｜男青年",
                    "公子｜小名｜源关系｜男青年",
                    "李四｜四哥｜其他关系｜男青年",
                ).joinToString("\n"),
                updatedAt = 100L,
            ),
        )

        val result = useCase(bookUrl, "source", "target")

        assertEquals(MergeBookCharactersResult.Success, result)
        val target = db.bookKnowledgeDao.getCharacterProfileById("target")!!
        assertTrue(target.updatedAt > 100L)
        val targetCast = db.castCharacterDao.getById("target")!!
        assertTrue(targetCast.updatedAt > 100L)
        val lines = CastMemoryMirror.parse(db.bookCastMemoryDao.get(bookUrl)!!.memory)
        assertEquals(listOf("张三", "李四"), lines.map { it.name })
        val targetLine = lines.first { it.name == "张三" }
        assertEquals(listOf("公子", "旧称", "小名"), targetLine.aliases)
        assertEquals("主简介", targetLine.relation)
        assertEquals("男青年", targetLine.pool)
        val otherLine = lines.first { it.name == "李四" }
        assertEquals(listOf("四哥"), otherLine.aliases)
        assertEquals("其他关系", otherLine.relation)
    }

    @Test
    fun `rolls back every table when the transaction fails`() = runBlocking {
        seedProfile("source", "公子", aliases = listOf("小名"))
        seedProfile("target", "张三", aliases = listOf("旧称"))
        seedCast("source", "公子")
        seedCast("target", "张三")
        seedBinding("source", "voice-source", locked = true)
        seedAssignment("source", "公子", chapterIndex = 0, quoteOrdinal = 0)
        db.chapterSpeechDao.upsertSegments(
            listOf(segment("seg-source", "source", "公子", 0, userLocked = true)),
        )
        val originalMemory = "张三｜旧称｜关系｜男青年\n公子｜小名｜源关系｜男青年"
        db.bookCastMemoryDao.upsert(
            BookCastMemory(bookUrl = bookUrl, memory = originalMemory, updatedAt = 100L),
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_memory_update BEFORE UPDATE ON book_cast_memory " +
                "BEGIN SELECT RAISE(ABORT, 'boom'); END",
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_memory_insert BEFORE INSERT ON book_cast_memory " +
                "BEGIN SELECT RAISE(ABORT, 'boom'); END",
        )

        val result = useCase(bookUrl, "source", "target")

        assertTrue(result is MergeBookCharactersResult.Failed)
        assertEquals(
            listOf("旧称"),
            GSON.fromJsonArray<String>(
                db.bookKnowledgeDao.getCharacterProfileById("target")!!.aliasesJson,
            ).getOrNull(),
        )
        assertEquals(
            BookCharacterProfile.STATUS_ACTIVE,
            db.bookKnowledgeDao.getCharacterProfileById("source")!!.status,
        )
        assertNotNull(db.castCharacterDao.getById("source"))
        assertNotNull(
            db.readAloudVoiceDao.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_CHARACTER,
                "source",
            ),
        )
        assertEquals(
            "source",
            db.chapterRoleAssignmentDao.getForBook(bookUrl).single().characterId,
        )
        assertEquals(
            "source",
            db.chapterSpeechDao.getSegments("analysis-1").single().characterId,
        )
        assertEquals(originalMemory, db.bookCastMemoryDao.get(bookUrl)!!.memory)
    }
}

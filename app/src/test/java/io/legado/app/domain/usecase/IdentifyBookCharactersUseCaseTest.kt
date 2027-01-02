package io.legado.app.domain.usecase

import android.app.Application
import androidx.room.Room
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.repository.BookKnowledgeRepository
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class IdentifyBookCharactersUseCaseTest {

    private lateinit var db: AppDatabase
    private lateinit var useCase: IdentifyBookCharactersUseCase
    private val bookUrl = "book://identify-characters"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        val repository = BookKnowledgeRepository(db.bookKnowledgeDao, db)
        useCase = IdentifyBookCharactersUseCase(
            aiProfileGateway = unusedProxy(),
            aiToolAwareGenerationUseCase = AiToolAwareGenerationUseCase(
                unusedProxy(),
                unusedProxy(),
            ),
            aiArtifactGateway = unusedProxy(),
            aiTaskManager = AiTaskManager(unusedProxy()),
            bookKnowledgeGateway = repository,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private inline fun <reified T : Any> unusedProxy(): T =
        Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ -> error("unused ${method.name}") } as T

    private fun candidate(
        name: String,
        aliases: List<String> = emptyList(),
        role: String = "",
        summary: String = "",
    ) = IdentifyBookCharactersUseCase.Candidate(
        name = name,
        aliases = aliases,
        voiceGender = "male",
        voiceAgeBand = "男青年",
        role = role,
        personality = "",
        summary = summary,
        evidence = "",
        confidence = 0.9f,
    )

    @Test
    fun `alias hit reuses id and appends aliases without overwriting canonical name`() = runBlocking {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "profile-zhang",
                bookUrl = bookUrl,
                name = "张三",
                aliasesJson = GSON.toJson(listOf("三哥", "公子")),
                role = BookCharacterProfile.ROLE_MALE_LEAD,
                summary = "原简介",
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )

        useCase.save(
            bookUrl,
            listOf(candidate(name = "公子", aliases = listOf("小公子", "张三"))),
        )

        val profiles = db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)
        assertEquals(1, profiles.size)
        val saved = profiles.single()
        assertEquals("profile-zhang", saved.id)
        assertEquals("张三", saved.name)
        assertEquals(
            listOf("三哥", "公子", "小公子"),
            GSON.fromJsonArray<String>(saved.aliasesJson).getOrNull(),
        )
        assertEquals(BookCharacterProfile.ROLE_MALE_LEAD, saved.role)
        assertEquals("原简介", saved.summary)
        assertEquals(100L, saved.createdAt)
        assertTrue(saved.updatedAt >= 100L)
    }

    @Test
    fun `exact main name wins over another profile alias and preserves existing fields`() = runBlocking {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "profile-zhang",
                bookUrl = bookUrl,
                name = "张三",
                aliasesJson = GSON.toJson(listOf("三哥")),
                avatarUri = "content://avatar/zhang",
                tagsJson = GSON.toJson(listOf("主角")),
                role = "",
                summary = "旧简介",
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "profile-li",
                bookUrl = bookUrl,
                name = "李四",
                aliasesJson = GSON.toJson(listOf("张三")),
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )

        useCase.save(
            bookUrl,
            listOf(candidate(name = "张三", aliases = listOf("新称呼"), role = "male_lead", summary = "新简介")),
        )

        val profiles = db.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 500)
        assertEquals(2, profiles.size)
        val saved = db.bookKnowledgeDao.getCharacterProfileById("profile-zhang")!!
        assertEquals("张三", saved.name)
        assertEquals(listOf("三哥", "新称呼"), GSON.fromJsonArray<String>(saved.aliasesJson).getOrNull())
        assertEquals("content://avatar/zhang", saved.avatarUri)
        assertEquals(GSON.toJson(listOf("主角")), saved.tagsJson)
        assertEquals("male_lead", saved.role)
        assertEquals("新简介", saved.summary)
        assertEquals(100L, saved.createdAt)
        assertEquals(
            listOf("张三"),
            GSON.fromJsonArray<String>(
                db.bookKnowledgeDao.getCharacterProfileById("profile-li")!!.aliasesJson,
            ).getOrNull(),
        )
    }

    @Test
    fun `ambiguous active alias match skips without creating duplicate profile`() = runBlocking {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "profile-zhang",
                bookUrl = bookUrl,
                name = "张三",
                aliasesJson = GSON.toJson(listOf("公子")),
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "profile-li",
                bookUrl = bookUrl,
                name = "李四",
                aliasesJson = GSON.toJson(listOf("公子")),
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )

        useCase.save(
            bookUrl,
            listOf(candidate(name = "公子", aliases = listOf("小公子"))),
        )

        val profiles = db.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 500)
        assertEquals(2, profiles.size)
        assertEquals(setOf("张三", "李四"), profiles.map { it.name }.toSet())
        assertTrue(profiles.all { it.id in setOf("profile-zhang", "profile-li") })
        assertEquals(
            listOf("公子"),
            GSON.fromJsonArray<String>(
                db.bookKnowledgeDao.getCharacterProfileById("profile-zhang")!!.aliasesJson,
            ).getOrNull(),
        )
        assertEquals(
            listOf("公子"),
            GSON.fromJsonArray<String>(
                db.bookKnowledgeDao.getCharacterProfileById("profile-li")!!.aliasesJson,
            ).getOrNull(),
        )
    }

    @Test
    fun `soft deleted exact match is not revived or overwritten`() = runBlocking {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "source",
                bookUrl = bookUrl,
                name = "公子",
                aliasesJson = GSON.toJson(listOf("小名")),
                summary = "旧简介",
                status = BookCharacterProfile.STATUS_DELETED,
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )

        useCase.save(bookUrl, listOf(candidate(name = "公子", aliases = listOf("新别名"))))

        val all = db.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 500)
        assertEquals(1, all.size)
        val source = all.single()
        assertEquals("source", source.id)
        assertEquals("公子", source.name)
        assertEquals(BookCharacterProfile.STATUS_DELETED, source.status)
        assertEquals(listOf("小名"), GSON.fromJsonArray<String>(source.aliasesJson).getOrNull())
        assertEquals("旧简介", source.summary)
        assertTrue(db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500).isEmpty())
    }

    @Test
    fun `disabled exact match is not revived`() = runBlocking {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "disabled",
                bookUrl = bookUrl,
                name = "李四",
                status = BookCharacterProfile.STATUS_DISABLED,
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )

        useCase.save(bookUrl, listOf(candidate(name = "李四")))

        val all = db.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 500)
        assertEquals(1, all.size)
        assertEquals("disabled", all.single().id)
        assertEquals(BookCharacterProfile.STATUS_DISABLED, all.single().status)
        assertEquals(
            BookCharacterProfile.STATUS_DISABLED,
            db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500).single().status,
        )
    }

    @Test
    fun `deleted exact with unique active alias merges into active target`() = runBlocking {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "source",
                bookUrl = bookUrl,
                name = "公子",
                status = BookCharacterProfile.STATUS_DELETED,
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "target",
                bookUrl = bookUrl,
                name = "张三",
                aliasesJson = GSON.toJson(listOf("公子")),
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )

        useCase.save(bookUrl, listOf(candidate(name = "公子", aliases = listOf("新称呼"))))

        val source = db.bookKnowledgeDao.getCharacterProfileById("source")!!
        assertEquals(BookCharacterProfile.STATUS_DELETED, source.status)
        assertEquals("公子", source.name)
        val target = db.bookKnowledgeDao.getCharacterProfileById("target")!!
        assertEquals("张三", target.name)
        assertEquals(
            listOf("公子", "新称呼"),
            GSON.fromJsonArray<String>(target.aliasesJson).getOrNull(),
        )
        assertEquals(listOf("target"), db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500).map { it.id })
    }

    @Test
    fun `exact canonical name match updates same profile and keeps name unique`() = runBlocking {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "profile-zhang",
                bookUrl = bookUrl,
                name = "张三",
                aliasesJson = GSON.toJson(listOf("三哥")),
                role = "",
                summary = "旧简介",
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )

        useCase.save(
            bookUrl,
            listOf(candidate(name = "张三", aliases = listOf("张三", "新称呼"), role = "male_lead", summary = "新简介")),
        )

        val profiles = db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)
        assertEquals(1, profiles.size)
        val saved = profiles.single()
        assertEquals("profile-zhang", saved.id)
        assertEquals("张三", saved.name)
        assertEquals(
            listOf("三哥", "新称呼"),
            GSON.fromJsonArray<String>(saved.aliasesJson).getOrNull(),
        )
        assertEquals("male_lead", saved.role)
        assertEquals("新简介", saved.summary)
        assertEquals(100L, saved.createdAt)
    }

    @Test
    fun `unknown candidate creates a new canonical profile`() = runBlocking {
        useCase.save(
            bookUrl,
            listOf(candidate(name = "李四", aliases = listOf("四哥", "李四"))),
        )

        val saved = db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500).single()
        assertNotEquals("profile-zhang", saved.id)
        assertEquals("李四", saved.name)
        assertEquals(listOf("四哥"), GSON.fromJsonArray<String>(saved.aliasesJson).getOrNull())
    }
}

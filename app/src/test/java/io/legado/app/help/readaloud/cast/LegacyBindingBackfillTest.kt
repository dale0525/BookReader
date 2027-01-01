package io.legado.app.help.readaloud.cast

import android.app.Application
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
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

/** LegacyVoiceBindingBackfill 独立回归：旧 voiceId 无损回填、不覆盖锁定绑定、别名归并、幂等。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LegacyBindingBackfillTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private val bookUrl = "backfill-book"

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

    @Test
    fun `missing binding is backfilled from legacy cast voice without touching voice traits`() = runBlocking {
        seedVoice("voice-A", traitsJson = """{"narratorScore":88}""", revision = 7L)
        db.castCharacterDao.insertIgnore(
            CastCharacter(
                id = "cast-1", bookUrl = bookUrl, name = "张三",
                poolLabel = "男青年", voiceId = "voice-A",
            ),
        )

        LegacyVoiceBindingBackfill.backfill(bookUrl)

        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "cast-1",
        )
        assertNotNull(binding)
        assertEquals("voice-A", binding!!.voiceId)
        assertFalse(binding.locked)
        assertEquals(BookVoiceBinding.SOURCE_IMPORT, binding.source)
        val voice = db.readAloudVoiceDao.getVoice("voice-A")!!
        assertEquals("""{"narratorScore":88}""", voice.traitsJson)
        assertEquals(7L, voice.revision)
    }

    @Test
    fun `existing locked binding is never overwritten and backfill is idempotent`() = runBlocking {
        seedVoice("voice-A")
        db.castCharacterDao.insertIgnore(
            CastCharacter(
                id = "cast-1", bookUrl = bookUrl, name = "张三",
                poolLabel = "男青年", voiceId = "voice-A",
            ),
        )
        db.readAloudVoiceDao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "cast-1",
                voiceId = "locked-voice",
                locked = true,
                source = BookVoiceBinding.SOURCE_USER,
            ),
        )

        LegacyVoiceBindingBackfill.backfill(bookUrl)
        LegacyVoiceBindingBackfill.backfill(bookUrl)

        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "cast-1",
        )!!
        assertEquals("locked-voice", binding.voiceId)
        assertTrue(binding.locked)
    }

    @Test
    fun `alias name lands on canonical profile id and ambiguous alias is skipped`() = runBlocking {
        seedVoice("voice-A")
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-1", bookUrl = bookUrl, name = "李小花",
                aliasesJson = GSON.toJson(listOf("小花")),
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-2", bookUrl = bookUrl, name = "王小华",
                aliasesJson = GSON.toJson(listOf("小花")),
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        db.castCharacterDao.insertIgnore(
            CastCharacter(
                id = "cast-alias", bookUrl = bookUrl, name = "小花",
                poolLabel = "女青年", voiceId = "voice-A",
            ),
        )

        LegacyVoiceBindingBackfill.backfill(bookUrl)

        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-1"))
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-2"))
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "cast-alias"))
    }

    private suspend fun seedVoice(
        id: String,
        traitsJson: String = "[]",
        revision: Long = 0L,
    ) {
        db.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "engine", name = "Fish Engine", provider = "fish_audio",
                createdAt = 1L, updatedAt = 1L,
            ),
        )
        db.readAloudVoiceDao.upsertVoice(
            ReadAloudVoiceEntity(
                id = id,
                engineType = "cloud_tts",
                engineId = "engine",
                speakerId = "speaker-$id",
                displayName = id,
                traitsJson = traitsJson,
                revision = revision,
                enabled = true,
                available = true,
            ),
        )
    }
}

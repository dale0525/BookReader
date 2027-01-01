package io.legado.app.help.readaloud.cast

import android.app.Application
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class BookCastStoreVoiceChangeTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private val bookUrl = "book-voice-change"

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
    fun `changing cast voice locks new voice instead of restoring old locked binding`() = runBlocking {
        seedVoice("voice-old")
        seedVoice("voice-new")
        db.castCharacterDao.insertIgnore(
            CastCharacter(
                id = "cast-1",
                bookUrl = bookUrl,
                name = "张三",
                poolLabel = "男青年",
                voiceId = "voice-old",
            ),
        )
        db.readAloudVoiceDao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "cast-1",
                voiceId = "voice-old",
                locked = true,
                source = BookVoiceBinding.SOURCE_USER,
            ),
        )

        val changed = BookCastStore.updateCharacter(
            bookUrl = bookUrl,
            characterId = "cast-1",
            name = "张三",
            voiceId = "voice-new",
        )

        assertTrue(changed)
        assertEquals("voice-new", db.castCharacterDao.getById("cast-1")!!.voiceId)
        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            "cast-1",
        )
        assertNotNull(binding)
        assertEquals("voice-new", binding!!.voiceId)
        assertTrue(binding.locked)
        assertEquals(BookVoiceBinding.SOURCE_USER, binding.source)
    }

    @Test
    fun `create character with explicit voice locks that voice immediately`() = runBlocking {
        seedVoice("voice-old")
        seedVoice("voice-new")

        val created = BookCastStore.createCharacter(
            bookUrl = bookUrl,
            name = "李四",
            poolLabel = "男青年",
            voiceId = "voice-new",
        )

        assertTrue(created)
        val row = db.castCharacterDao.getByBook(bookUrl).single()
        assertEquals("voice-new", row.voiceId)
        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            row.id,
        )!!
        assertEquals("voice-new", binding.voiceId)
        assertTrue(binding.locked)
    }

    @Test
    fun `create character with empty voice auto picks unlocked binding`() = runBlocking {
        seedVoice("voice-auto")

        val created = BookCastStore.createCharacter(
            bookUrl = bookUrl,
            name = "王五",
            poolLabel = "男青年",
            voiceId = "",
        )

        assertTrue(created)
        val row = db.castCharacterDao.getByBook(bookUrl).single()
        assertEquals("voice-auto", row.voiceId)
        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_CHARACTER,
            row.id,
        )!!
        assertEquals("voice-auto", binding.voiceId)
        assertFalse(binding.locked)
    }

    private suspend fun seedVoice(id: String) {
        db.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "engine",
                name = "Fish Engine",
                provider = "fish_audio",
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        db.readAloudVoiceDao.upsertVoice(
            ReadAloudVoiceEntity(
                id = id,
                engineType = "cloud_tts",
                engineId = "engine",
                speakerId = "speaker-$id",
                displayName = id,
                enabled = true,
                available = true,
            ),
        )
    }
}

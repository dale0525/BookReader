package io.legado.app.ui.book.readaloud.player

import android.app.Application
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.repository.BookRepository
import io.legado.app.data.repository.ReadAloudVoiceRepository
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

/**
 * 用真实 Room 内存库验证单书旁白选择事务：
 * - 事务块内不再切 Dispatchers.IO，不触发 Room assertNotSuspendingTransaction；
 * - 书引擎覆盖与旁白绑定同事务提交/回滚；
 * - 连续切换、跟随全局与书不存在时行为明确。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReadAloudVoiceTransactionsRoomTest {
    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private lateinit var bookRepository: BookRepository
    private lateinit var voiceGateway: ReadAloudVoiceRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        bookRepository = BookRepository(db.bookDao, db.bookChapterDao, db)
        voiceGateway = ReadAloudVoiceRepository(db.readAloudVoiceDao, db)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    private suspend fun seed(bookUrl: String = BOOK_URL) {
        db.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = ENGINE_ID,
                name = "Fish Audio",
                provider = "fish_audio",
                baseUrl = "https://gateway.example.com/v1",
                apiKey = "key",
                model = "s3-pro-free",
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            )
        )
        db.bookDao.insert(Book(bookUrl = bookUrl, name = "Book", author = "Author"))
        voiceGateway.upsertVoice(
            ReadAloudVoice(
                id = "voice-a",
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = ENGINE_ID,
                speakerId = "speaker-a",
                displayName = "Voice A",
            )
        )
        voiceGateway.upsertVoice(
            ReadAloudVoice(
                id = "voice-b",
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = ENGINE_ID,
                speakerId = "speaker-b",
                displayName = "Voice B",
            )
        )
    }

    private suspend fun bookEngine(bookUrl: String = BOOK_URL): String? =
        db.bookDao.getBook(bookUrl)?.getTtsEngine()

    private suspend fun narratorVoiceId(bookUrl: String = BOOK_URL): String? =
        db.readAloudVoiceDao.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_NARRATOR,
            BookVoiceBinding.SUBJECT_NARRATOR,
        )?.voiceId

    @Test
    fun `select narrator writes book override and binding in one Room transaction`() = runBlocking {
        seed()
        val engineValue = "{\"engineType\":\"cloud_tts\",\"engineId\":\"$ENGINE_ID\",\"speakerId\":\"speaker-a\"}"

        persistBookNarratorSelectionInTransaction(
            bookRepository = bookRepository,
            voiceGateway = voiceGateway,
            bookUrl = BOOK_URL,
            voiceId = "voice-a",
            engineValue = engineValue,
        )

        assertEquals(engineValue, bookEngine())
        assertEquals("voice-a", narratorVoiceId())
    }

    @Test
    fun `follow global clears override and binding and missing book fails explicitly`() = runBlocking {
        seed()
        val engineValue = "{\"engineType\":\"cloud_tts\",\"engineId\":\"$ENGINE_ID\",\"speakerId\":\"speaker-a\"}"
        persistBookNarratorSelectionInTransaction(
            bookRepository = bookRepository,
            voiceGateway = voiceGateway,
            bookUrl = BOOK_URL,
            voiceId = "voice-a",
            engineValue = engineValue,
        )

        persistBookFollowGlobalInTransaction(
            bookRepository = bookRepository,
            voiceGateway = voiceGateway,
            bookUrl = BOOK_URL,
        )
        assertNull(bookEngine())
        assertNull(narratorVoiceId())

        val missingBookError = runCatching {
            persistBookFollowGlobalInTransaction(
                bookRepository = bookRepository,
                voiceGateway = voiceGateway,
                bookUrl = "missing-book",
            )
        }.exceptionOrNull()
        assertNotNull(missingBookError)

        val missingSelectError = runCatching {
            persistBookNarratorSelectionInTransaction(
                bookRepository = bookRepository,
                voiceGateway = voiceGateway,
                bookUrl = "missing-book",
                voiceId = "voice-a",
                engineValue = engineValue,
            )
        }.exceptionOrNull()
        assertNotNull(missingSelectError)
        assertNull(narratorVoiceId("missing-book"))
    }

    @Test
    fun `consecutive switches including fish voice persist final state without transaction assertion`() =
        runBlocking {
            seed()
            val engineValueA = "{\"engineType\":\"cloud_tts\",\"engineId\":\"$ENGINE_ID\",\"speakerId\":\"speaker-a\"}"
            val engineValueB = "{\"engineType\":\"cloud_tts\",\"engineId\":\"$ENGINE_ID\",\"speakerId\":\"speaker-b\"}"

            persistBookNarratorSelectionInTransaction(
                bookRepository, voiceGateway, BOOK_URL, "voice-a", engineValueA,
            )
            persistBookNarratorSelectionInTransaction(
                bookRepository, voiceGateway, BOOK_URL, "voice-b", engineValueB,
            )
            persistBookFollowGlobalInTransaction(bookRepository, voiceGateway, BOOK_URL)
            assertNull(bookEngine())
            assertNull(narratorVoiceId())

            val fishVoice = persistAndSelectBookFishVoiceInTransaction(
                bookRepository = bookRepository,
                voiceGateway = voiceGateway,
                bookUrl = BOOK_URL,
                engineId = ENGINE_ID,
                descriptor = CloudTtsVoiceDescriptor(id = "online-1", displayName = "Wenrun"),
            )
            assertNotNull(voiceGateway.getVoice(fishVoice.id))
            assertEquals(fishVoice.engineSelectionJson(), bookEngine())
            assertEquals(fishVoice.id, narratorVoiceId())

            persistBookNarratorSelectionInTransaction(
                bookRepository, voiceGateway, BOOK_URL, "voice-a", engineValueA,
            )
            assertEquals(engineValueA, bookEngine())
            assertEquals("voice-a", narratorVoiceId())
        }

    @Test
    fun `fish voice insert rolls back when book is missing`() = runBlocking {
        seed()
        val error = runCatching {
            persistAndSelectBookFishVoiceInTransaction(
                bookRepository = bookRepository,
                voiceGateway = voiceGateway,
                bookUrl = "missing-book",
                engineId = ENGINE_ID,
                descriptor = CloudTtsVoiceDescriptor(id = "online-missing", displayName = "Missing"),
            )
        }.exceptionOrNull()
        assertNotNull(error)
        val voiceId = SpeechIdentity.voiceId(
            ReadAloudVoice.ENGINE_CLOUD,
            ENGINE_ID,
            "online-missing",
        )
        assertNull(voiceGateway.getVoice(voiceId))
    }

    @Test
    fun `binding failure rolls back book override and keeps previous binding`() = runBlocking {
        seed()
        val engineValueA = "{\"engineType\":\"cloud_tts\",\"engineId\":\"$ENGINE_ID\",\"speakerId\":\"speaker-a\"}"
        val engineValueB = "{\"engineType\":\"cloud_tts\",\"engineId\":\"$ENGINE_ID\",\"speakerId\":\"speaker-b\"}"
        persistBookNarratorSelectionInTransaction(
            bookRepository, voiceGateway, BOOK_URL, "voice-a", engineValueA,
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_binding_upsert BEFORE INSERT ON book_voice_bindings " +
                "BEGIN SELECT RAISE(ABORT, 'binding failed'); END",
        )

        val error = runCatching {
            persistBookNarratorSelectionInTransaction(
                bookRepository, voiceGateway, BOOK_URL, "voice-b", engineValueB,
            )
        }.exceptionOrNull()
        assertNotNull("binding failure must propagate", error)
        assertEquals(engineValueA, bookEngine())
        assertEquals("voice-a", narratorVoiceId())
    }

    private companion object {
        const val BOOK_URL = "https://example.com/book"
        const val ENGINE_ID = "fish-1"
    }
}

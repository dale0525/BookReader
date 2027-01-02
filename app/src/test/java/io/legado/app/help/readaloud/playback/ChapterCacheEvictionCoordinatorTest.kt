package io.legado.app.help.readaloud.playback

import android.app.Application
import io.legado.app.data.entities.ChapterAudioCacheEntity
import io.legado.app.data.entities.ChapterSpeechAnalysisEntity
import io.legado.app.data.entities.ChapterSpeechSegmentEntity
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ChapterCacheEvictionCoordinatorTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var cacheDir: File
    private lateinit var explicitDir: File
    private lateinit var settings: MutableStateFlow<ReadAloudSettings>
    private lateinit var coordinator: ChapterCacheEvictionCoordinator
    private var now = 10_000_000L

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication().also { it.injectAsAppCtx() }
        fixture = InMemoryAppDatabaseFixture(app)
        cacheDir = File(app.cacheDir, "httpTTS-evict-${UUID.randomUUID()}").apply { mkdirs() }
        explicitDir = File(app.filesDir, "readAloudAudio-evict-${UUID.randomUUID()}").apply { mkdirs() }
        settings = MutableStateFlow(
            ReadAloudSettings(audioCacheKeepChapters = 10, audioPreDownloadNum = 0),
        )
        coordinator = ChapterCacheEvictionCoordinator(
            cacheDao = fixture.database.chapterCacheDao,
            speechDao = fixture.database.chapterSpeechDao,
            settingsGateway = TestSettingsGateway(settings),
            cacheDirProvider = { cacheDir },
            explicitDownloadRootProvider = { explicitDir },
            nowProvider = { now },
            gracePeriodMs = GRACE,
        )
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
        explicitDir.deleteRecursively()
        fixture.close()
    }

    @Test
    fun `lru evicts oldest chapters across shared audio and speech cache budget`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 3)
        for (chapter in 0..4) {
            val at = now - 2_000_000L + chapter * 10_000L
            seedChapter(bookUrl = "book", chapter = chapter, accessAt = at)
        }

        val result = coordinator.evictBook("book")

        assertEquals(2, result.deletedChapters)
        assertEquals(2, result.deletedFiles)
        assertEquals(2, result.deletedSpeechAnalyses)
        for (chapter in 0..1) {
            assertFalse(fileOf("book", chapter).exists())
            assertNull(cacheDao.getAudioCache(fileName("book", chapter)))
            assertNull(speechDao.getAnalysis("book", chapter, "hash", "v"))
            assertNull(cacheDao.getAccessForBook("book").firstOrNull { it.chapterIndex == chapter })
        }
        for (chapter in 2..4) {
            assertTrue(fileOf("book", chapter).exists())
            assertNotNull(cacheDao.getAudioCache(fileName("book", chapter)))
            assertNotNull(speechDao.getAnalysis("book", chapter, "hash", "v"))
        }
    }

    @Test
    fun `active playback pre download window and active precache are pinned even with zero keep`() =
        runBlocking {
            settings.value = settings.value.copy(audioCacheKeepChapters = 0, audioPreDownloadNum = 2)
            for (chapter in 0..4) {
                seedChapter(bookUrl = "book", chapter = chapter, accessAt = now - 2_000_000L + chapter * 1000)
            }
            coordinator.setActivePlayback("book", 2)
            coordinator.setActivePreCache("book", setOf(0))

            val result = coordinator.evictBook("book")

            assertEquals(1, result.deletedChapters)
            assertTrue(fileOf("book", 0).exists())
            assertTrue(fileOf("book", 2).exists())
            assertTrue(fileOf("book", 3).exists())
            assertTrue(fileOf("book", 4).exists())
            assertFalse(fileOf("book", 1).exists())
            assertNull(speechDao.getAnalysis("book", 1, "hash", "v"))
        }

    @Test
    fun `user locked speech analysis survives while its normal audio is still evicted`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 0)
        seedChapter(bookUrl = "book", chapter = 0, accessAt = now - 2_000_000L, locked = true)

        val result = coordinator.evictBook("book")

        assertFalse(fileOf("book", 0).exists())
        assertNull(cacheDao.getAudioCache(fileName("book", 0)))
        assertEquals(0, result.deletedSpeechAnalyses)
        assertEquals(0, result.deletedChapters)
        assertEquals(1, result.deletedFiles)
        assertNotNull(speechDao.getAnalysis("book", 0, "hash", "v"))
        assertEquals(
            1,
            fixture.database.chapterSpeechDao.getSegments("analysis-book-0")
                .count { it.userLocked },
        )
        assertNotNull(cacheDao.getAccessForBook("book").firstOrNull { it.chapterIndex == 0 })
    }

    @Test
    fun `grace period fresh files and part files are never deleted`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 0)
        seedChapter(
            bookUrl = "book",
            chapter = 0,
            accessAt = now - 20 * 60 * 1000L,
            fileModifiedAt = now - 20 * 60 * 1000L,
        )
        seedChapter(
            bookUrl = "book",
            chapter = 1,
            accessAt = now - 30_000L,
            fileModifiedAt = now - 30_000L,
        )
        val part = File(cacheDir, "in-flight.mp3.part").apply {
            writeText("partial")
            setLastModified(now - 60 * 60 * 1000L)
        }

        val result = coordinator.evictBook("book")

        assertEquals(1, result.deletedFiles)
        assertFalse(fileOf("book", 0).exists())
        assertTrue(fileOf("book", 1).exists())
        assertNotNull(cacheDao.getAudioCache(fileName("book", 1)))
        assertNotNull(speechDao.getAnalysis("book", 1, "hash", "v"))
        assertTrue(part.exists())
    }

    @Test
    fun `explicit download area is never touched even if pointed as cache root`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 0)
        val explicitFile = File(explicitDir, "download.mp3").apply {
            writeText("explicit")
            setLastModified(now - 60 * 60 * 1000L)
        }
        val guarded = ChapterCacheEvictionCoordinator(
            cacheDao = fixture.database.chapterCacheDao,
            speechDao = fixture.database.chapterSpeechDao,
            settingsGateway = TestSettingsGateway(settings),
            cacheDirProvider = { explicitDir },
            explicitDownloadRootProvider = { explicitDir },
            nowProvider = { now },
            gracePeriodMs = GRACE,
        )
        guarded.recordAudioCache(
            fileName = "download",
            bookUrl = "book",
            chapterIndex = 0,
            now = now - 60 * 60 * 1000L,
        )

        val result = guarded.evictBook("book")

        assertEquals(0, result.deletedFiles)
        assertTrue(explicitFile.exists())
        assertNotNull(cacheDao.getAudioCache("download"))
    }

    @Test
    fun `manual chapter clear and file clear remove normal cache only`() = runBlocking {
        seedChapter(
            bookUrl = "book",
            chapter = 0,
            accessAt = now - 100_000L,
            fileName = "clear-a",
        )
        coordinator.recordAudioCache(
            fileName = "clear-b",
            bookUrl = "book",
            chapterIndex = 0,
            now = now - 100_000L,
        )
        File(cacheDir, "clear-b.mp3").apply {
            writeText("audio-b")
            setLastModified(now - 100_000L)
        }
        seedChapter(
            bookUrl = "book",
            chapter = 1,
            accessAt = now - 100_000L,
            fileName = "keep-c",
        )
        val explicitSameName = File(explicitDir, "clear-a.mp3").apply { writeText("explicit") }

        val cleared = coordinator.clearChapterAudioCache("book", 0)

        assertEquals(2, cleared)
        assertFalse(fileOfName("clear-a").exists())
        assertFalse(fileOfName("clear-b").exists())
        assertTrue(fileOfName("keep-c").exists())
        assertTrue(explicitSameName.exists())
        assertNull(cacheDao.getAudioCache("clear-a"))
        assertNull(cacheDao.getAudioCache("clear-b"))
        assertNotNull(cacheDao.getAudioCache("keep-c"))
        assertNotNull(speechDao.getAnalysis("book", 0, "hash", "v"))

        assertTrue(coordinator.clearAudioCacheByFileName("keep-c"))
        assertFalse(fileOfName("keep-c").exists())
        assertNull(cacheDao.getAudioCache("keep-c"))
        assertFalse(coordinator.clearAudioCacheByFileName("keep-c"))
    }

    @Test
    fun `evict all applies each book budget and includes analysis only books`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 1)
        seedChapter("book-a", 0, now - 2_000_000L)
        seedChapter("book-a", 1, now - 1_000_000L)
        seedChapter("book-b", 0, now - 2_000_000L)
        seedChapter("book-b", 1, now - 1_000_000L)
        // 仅有台词分析、无音频/访问记录的书也要纳入全量维护。
        for (chapter in 0..1) {
            speechDao.saveAnalysis(
                ChapterSpeechAnalysisEntity(
                    id = "analysis-book-c-$chapter",
                    bookUrl = "book-c",
                    chapterIndex = chapter,
                    contentHash = "hash",
                    resolverVersion = "v",
                    updatedAt = now - 2_500_000L + chapter * 1_000_000L,
                ),
                listOf(segment("book-c", chapter, "analysis-book-c-$chapter", false)),
            )
        }

        val result = coordinator.evictAll()

        assertEquals(3, result.deletedChapters)
        assertEquals(2, result.deletedFiles)
        assertFalse(fileOf("book-a", 0).exists())
        assertTrue(fileOf("book-a", 1).exists())
        assertFalse(fileOf("book-b", 0).exists())
        assertTrue(fileOf("book-b", 1).exists())
        assertNull(speechDao.getAnalysis("book-c", 0, "hash", "v"))
        assertNotNull(speechDao.getAnalysis("book-c", 1, "hash", "v"))
    }

    private val cacheDao get() = fixture.database.chapterCacheDao
    private val speechDao get() = fixture.database.chapterSpeechDao

    private suspend fun seedChapter(
        bookUrl: String,
        chapter: Int,
        accessAt: Long,
        fileName: String = fileName(bookUrl, chapter),
        fileModifiedAt: Long = accessAt,
        locked: Boolean = false,
    ) {
        val analysisId = "analysis-$bookUrl-$chapter"
        speechDao.saveAnalysis(
            ChapterSpeechAnalysisEntity(
                id = analysisId,
                bookUrl = bookUrl,
                chapterIndex = chapter,
                contentHash = "hash",
                resolverVersion = "v",
                updatedAt = accessAt,
            ),
            listOf(segment(bookUrl, chapter, analysisId, locked)),
        )
        coordinator.recordAudioCache(
            fileName = fileName,
            bookUrl = bookUrl,
            chapterIndex = chapter,
            now = accessAt,
        )
        File(cacheDir, "$fileName.mp3").apply {
            writeText("audio-$bookUrl-$chapter")
            setLastModified(fileModifiedAt)
        }
    }

    private fun segment(
        bookUrl: String,
        chapter: Int,
        analysisId: String,
        locked: Boolean,
    ) = ChapterSpeechSegmentEntity(
        id = "seg-$analysisId",
        analysisId = analysisId,
        bookUrl = bookUrl,
        chapterIndex = chapter,
        paragraphIndex = 0,
        start = 0,
        end = 4,
        chapterPosition = 0,
        text = "台词",
        roleType = "narrator",
        source = "rule",
        userLocked = locked,
    )

    private fun fileName(bookUrl: String, chapter: Int) = "$bookUrl-$chapter"

    private fun fileOf(bookUrl: String, chapter: Int) = fileOfName(fileName(bookUrl, chapter))

    private fun fileOfName(name: String) = File(cacheDir, "$name.mp3")

    private class TestSettingsGateway(
        override val settings: MutableStateFlow<ReadAloudSettings>,
    ) : ReadAloudSettingsGateway {
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
            settings.value = transform(settings.value)
        }
    }

    companion object {
        private const val GRACE = 10 * 60 * 1000L
    }
}

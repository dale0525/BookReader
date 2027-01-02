package io.legado.app.help.readaloud.playback

import android.app.Application
import io.legado.app.data.entities.ChapterAudioCacheEntity
import io.legado.app.data.entities.ChapterSpeechAnalysisEntity
import io.legado.app.data.entities.ChapterSpeechSegmentEntity
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import java.nio.file.Files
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
        val partName = "in-flight.mp3.part"
        val part = File(cacheDir, partName).apply {
            writeText("partial")
            setLastModified(now - 60 * 60 * 1000L)
        }
        val partAnalysisId = "analysis-book-part"
        speechDao.saveAnalysis(
            ChapterSpeechAnalysisEntity(
                id = partAnalysisId,
                bookUrl = "book",
                chapterIndex = 2,
                contentHash = "hash",
                resolverVersion = "v",
                updatedAt = now - 60 * 60 * 1000L,
            ),
            listOf(segment("book", 2, partAnalysisId, false)),
        )
        cacheDao.upsertAudioCache(
            ChapterAudioCacheEntity(
                fileName = partName,
                bookUrl = "book",
                chapterIndex = 2,
                sizeBytes = part.length(),
                createdAt = now - 60 * 60 * 1000L,
                lastAccessedAt = now - 60 * 60 * 1000L,
                kind = ChapterAudioCacheEntity.KIND_HTTP_TTS,
            )
        )

        val result = coordinator.evictBook("book")

        assertEquals(1, result.deletedFiles)
        assertFalse(fileOf("book", 0).exists())
        assertTrue(fileOf("book", 1).exists())
        assertNotNull(cacheDao.getAudioCache(fileName("book", 1)))
        assertNotNull(speechDao.getAnalysis("book", 1, "hash", "v"))
        assertTrue(part.exists())
        assertNotNull(cacheDao.getAudioCache(partName))
        assertNotNull(speechDao.getAnalysis("book", 2, "hash", "v"))
    }

    @Test
    fun `keep zero with ignore grace evicts fresh audio but protects part locked and explicit`() =
        runBlocking {
            settings.value = settings.value.copy(audioCacheKeepChapters = 0)
            seedChapter("book", 0, accessAt = now - 30_000L, fileModifiedAt = now - 30_000L)
            seedChapter(
                "book", 1,
                accessAt = now - 30_000L,
                fileModifiedAt = now - 30_000L,
                locked = true,
            )
            val partName = "fresh-part.mp3.part"
            val partFile = File(cacheDir, partName).apply {
                writeText("partial")
                setLastModified(now - 30_000L)
            }
            val partAnalysisId = "analysis-book-2"
            speechDao.saveAnalysis(
                ChapterSpeechAnalysisEntity(
                    id = partAnalysisId,
                    bookUrl = "book",
                    chapterIndex = 2,
                    contentHash = "hash",
                    resolverVersion = "v",
                    updatedAt = now - 30_000L,
                ),
                listOf(segment("book", 2, partAnalysisId, false)),
            )
            cacheDao.upsertAudioCache(
                ChapterAudioCacheEntity(
                    fileName = partName,
                    bookUrl = "book",
                    chapterIndex = 2,
                    sizeBytes = partFile.length(),
                    createdAt = now - 30_000L,
                    lastAccessedAt = now - 30_000L,
                    kind = ChapterAudioCacheEntity.KIND_HTTP_TTS,
                )
            )
            val explicitFile = File(explicitDir, "${fileName("book", 0)}.mp3").apply {
                writeText("explicit")
                setLastModified(now - 30_000L)
            }

            val result = coordinator.evictBook("book", ignoreGracePeriod = true)

            assertEquals(2, result.deletedFiles)
            assertEquals(1, result.deletedChapters)
            assertFalse(fileOf("book", 0).exists())
            assertNull(cacheDao.getAudioCache(fileName("book", 0)))
            assertNull(speechDao.getAnalysis("book", 0, "hash", "v"))
            assertFalse(fileOf("book", 1).exists())
            assertNull(cacheDao.getAudioCache(fileName("book", 1)))
            assertNotNull(speechDao.getAnalysis("book", 1, "hash", "v"))
            assertEquals(
                1,
                speechDao.getSegments("analysis-book-1").count { it.userLocked },
            )
            assertTrue(partFile.exists())
            assertNotNull(cacheDao.getAudioCache(partName))
            assertNotNull(speechDao.getAnalysis("book", 2, "hash", "v"))
            assertTrue(explicitFile.exists())
        }

    @Test
    fun `path traversal and symlink pointing to explicit area are never deleted`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 0)
        val outside = File(cacheDir.parentFile, "outside-evil.mp3").apply {
            writeText("outside")
            setLastModified(now - 2_000_000L)
        }
        cacheDao.upsertAudioCache(
            ChapterAudioCacheEntity(
                fileName = "../outside-evil",
                bookUrl = "book",
                chapterIndex = 0,
                sizeBytes = outside.length(),
                createdAt = now - 2_000_000L,
                lastAccessedAt = now - 2_000_000L,
                kind = ChapterAudioCacheEntity.KIND_HTTP_TTS,
            )
        )
        val victim = File(explicitDir, "victim.mp3").apply {
            writeText("explicit")
            setLastModified(now - 2_000_000L)
        }
        val link = File(cacheDir, "linked.mp3")
        Files.createSymbolicLink(link.toPath(), victim.toPath())
        cacheDao.upsertAudioCache(
            ChapterAudioCacheEntity(
                fileName = "linked",
                bookUrl = "book",
                chapterIndex = 1,
                sizeBytes = victim.length(),
                createdAt = now - 2_000_000L,
                lastAccessedAt = now - 2_000_000L,
                kind = ChapterAudioCacheEntity.KIND_HTTP_TTS,
            )
        )

        val result = coordinator.evictBook("book", ignoreGracePeriod = true)

        assertEquals(0, result.deletedFiles)
        assertTrue(outside.exists())
        assertTrue(victim.exists())
        assertTrue(link.exists())
        assertNull(cacheDao.getAudioCache("../outside-evil"))
        assertNotNull(cacheDao.getAudioCache("linked"))
        assertEquals(0, coordinator.clearChapterAudioCache("book", 1))
        assertTrue(victim.exists())
        assertNotNull(cacheDao.getAudioCache("linked"))
    }

    @Test
    fun `canonicalization failure fails closed and clear keeps db row when delete fails`() =
        runBlocking {
            settings.value = settings.value.copy(audioCacheKeepChapters = 0)
            val safeFile = File(cacheDir, "safe.mp3").apply {
                writeText("audio")
                setLastModified(now - 2_000_000L)
            }
            cacheDao.upsertAudioCache(
                ChapterAudioCacheEntity(
                    fileName = "safe",
                    bookUrl = "book",
                    chapterIndex = 0,
                    sizeBytes = safeFile.length(),
                    createdAt = now - 2_000_000L,
                    lastAccessedAt = now - 2_000_000L,
                    kind = ChapterAudioCacheEntity.KIND_HTTP_TTS,
                )
            )
            val failing = ChapterCacheEvictionCoordinator(
                cacheDao = fixture.database.chapterCacheDao,
                speechDao = fixture.database.chapterSpeechDao,
                settingsGateway = TestSettingsGateway(settings),
                cacheDirProvider = { cacheDir },
                explicitDownloadRootProvider = { error("explicit root unavailable") },
                nowProvider = { now },
                gracePeriodMs = GRACE,
            )

            val result = failing.evictBook("book", ignoreGracePeriod = true)

            assertEquals(0, result.deletedFiles)
            assertTrue(safeFile.exists())
            assertNotNull(cacheDao.getAudioCache("safe"))
            assertEquals(0, failing.clearChapterAudioCache("book", 0))
            assertTrue(safeFile.exists())
            assertNotNull(cacheDao.getAudioCache("safe"))

            val explicitFile = File(explicitDir, "blocked.mp3").apply {
                writeText("explicit")
                setLastModified(now - 2_000_000L)
            }
            cacheDao.upsertAudioCache(
                ChapterAudioCacheEntity(
                    fileName = "blocked",
                    bookUrl = "book",
                    chapterIndex = 1,
                    sizeBytes = explicitFile.length(),
                    createdAt = now - 2_000_000L,
                    lastAccessedAt = now - 2_000_000L,
                    kind = ChapterAudioCacheEntity.KIND_HTTP_TTS,
                )
            )
            val guarded = ChapterCacheEvictionCoordinator(
                cacheDao = fixture.database.chapterCacheDao,
                speechDao = fixture.database.chapterSpeechDao,
                settingsGateway = TestSettingsGateway(settings),
                cacheDirProvider = { explicitDir },
                explicitDownloadRootProvider = { explicitDir },
                nowProvider = { now },
                gracePeriodMs = GRACE,
            )
            assertEquals(0, guarded.clearChapterAudioCache("book", 1))
            assertTrue(explicitFile.exists())
            assertNotNull(cacheDao.getAudioCache("blocked"))
        }

    @Test
    fun `concurrent record evict and clear are serialized`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 2)
        coroutineScope {
            val writes = (0 until 8).map { index ->
                async {
                    val name = "concurrent-$index"
                    File(cacheDir, "$name.mp3").apply {
                        writeText("audio")
                        setLastModified(now - 2_000_000L + index)
                    }
                    coordinator.recordAudioCache(
                        fileName = name,
                        bookUrl = "book",
                        chapterIndex = index,
                        now = now - 2_000_000L + index,
                    )
                }
            }
            val evictions = (0 until 4).map {
                async { coordinator.evictBook("book") }
            }
            val clears = (0 until 4).map { index ->
                async { coordinator.clearChapterAudioCache("book", index) }
            }
            writes.awaitAll()
            evictions.awaitAll()
            clears.awaitAll()
        }
        coordinator.evictBook("book")
        assertTrue(cacheDao.getAudioCacheForBook("book").size <= 2)
    }

    @Test
    fun `precache registration does not advance chapter access or lru timestamp`() = runBlocking {
        settings.value = settings.value.copy(audioCacheKeepChapters = 1)
        val currentFile = File(cacheDir, "current.mp3").apply {
            writeText("current")
            setLastModified(now - 2_000_000L)
        }
        coordinator.recordAudioCache(
            fileName = "current",
            bookUrl = "book",
            chapterIndex = 1,
            now = now - 60_000L,
        )
        val futureFile = File(cacheDir, "future.mp3").apply {
            writeText("future")
            setLastModified(now - 2_000_000L)
        }
        coordinator.recordAudioCache(
            fileName = "future",
            bookUrl = "book",
            chapterIndex = 2,
            now = now,
            touchChapterAccess = false,
        )

        assertNull(cacheDao.getAccessForBook("book").firstOrNull { it.chapterIndex == 2 })
        assertEquals(0L, cacheDao.getAudioCache("future")?.lastAccessedAt)

        coordinator.evictBook("book")

        assertTrue(currentFile.exists())
        assertFalse(futureFile.exists())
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

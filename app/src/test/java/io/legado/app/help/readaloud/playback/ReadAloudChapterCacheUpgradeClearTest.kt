package io.legado.app.help.readaloud.playback

import android.app.Application
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.model.clearChapterAudioCacheWithDiskFallback
import io.legado.app.support.InMemoryAppDatabaseFixture
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class ReadAloudChapterCacheUpgradeClearTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var cacheDir: File
    private lateinit var explicitDir: File
    private lateinit var coordinator: ChapterCacheEvictionCoordinator

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication().also { it.injectAsAppCtx() }
        fixture = InMemoryAppDatabaseFixture(app)
        cacheDir = File(app.cacheDir, "httpTTS-upgrade-${UUID.randomUUID()}").apply { mkdirs() }
        explicitDir = File(app.filesDir, "readAloudAudio-upgrade-${UUID.randomUUID()}").apply { mkdirs() }
        val settings = MutableStateFlow(ReadAloudSettings(audioCacheKeepChapters = 10))
        coordinator = ChapterCacheEvictionCoordinator(
            cacheDao = fixture.database.chapterCacheDao,
            speechDao = fixture.database.chapterSpeechDao,
            settingsGateway = TestSettingsGateway(settings),
            cacheDirProvider = { cacheDir },
            explicitDownloadRootProvider = { explicitDir },
        )
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
        explicitDir.deleteRecursively()
        fixture.close()
    }

    @Test
    fun `legacy httpTTS file without ledger row is cleared and reprobed uncached while explicit area survives`() =
        runBlocking {
            val fileName = "legacy-cache"
            val plan = PreCacheChapterPlan(
                bookUrl = "book",
                chapterIndex = 0,
                chapterTitle = "Chapter 1",
                items = listOf(
                    PreCacheCueItem(
                        bookUrl = "book",
                        chapterIndex = 0,
                        chapterTitle = "Chapter 1",
                        cueIndex = 0,
                        content = "台词",
                        fileName = fileName,
                    )
                ),
            )
            val cacheFile = File(cacheDir, "$fileName.mp3").apply { writeText("cached") }
            val explicitFile = File(explicitDir, "$fileName.mp3").apply { writeText("explicit") }
            assertNull(fixture.database.chapterCacheDao.getAudioCache(fileName))

            val probe = ChapterAudioPreCacheCoordinator(
                scope = this,
                loadChapterItems = { _, _ -> plan },
                loadProbeChapterItems = { _, _ -> plan },
                isCached = { item ->
                    File(cacheDir, "${item.fileName}.mp3").let { it.isFile && it.length() > 0 }
                },
                synthesize = { Result.success(Unit) },
            )
            assertEquals(1, probe.probeChapter("book", 0).cachedCount)

            val deleted = clearChapterAudioCacheWithDiskFallback(
                coordinator = coordinator,
                bookUrl = "book",
                chapterIndex = 0,
                loadPlan = { _, _, _ -> plan },
            )

            assertTrue(deleted > 0)
            assertFalse(cacheFile.exists())
            assertTrue(explicitFile.isFile)
            assertEquals("explicit", explicitFile.readText())
            assertNull(fixture.database.chapterCacheDao.getAudioCache(fileName))
            val after = probe.probeChapter("book", 0)
            assertEquals(0, after.cachedCount)
            assertEquals(1, after.totalCount)
            assertFalse(after.isChapterAudioCached)
        }

    private class TestSettingsGateway(
        override val settings: MutableStateFlow<ReadAloudSettings>,
    ) : ReadAloudSettingsGateway {
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
            settings.value = transform(settings.value)
        }
    }
}

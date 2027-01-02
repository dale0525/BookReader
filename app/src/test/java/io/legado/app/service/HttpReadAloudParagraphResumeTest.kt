package io.legado.app.service

import android.app.Application
import android.support.v4.media.session.MediaSessionCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.google.gson.JsonParser
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookContent
import io.legado.app.model.reader.ReaderChapterInput
import io.legado.app.feature.reader.core.source.ReaderChapterSource
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.FishAudioConnectionState
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechEngineRoute
import io.legado.app.domain.model.settings.OtherSettings
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.readaloud.playback.CloudTtsAudioSynthesizer
import io.legado.app.help.readaloud.playback.CloudTtsProvider
import io.legado.app.help.readaloud.playback.CloudTtsProviderRegistry
import io.legado.app.help.readaloud.playback.DynamicConcurrencyLimiter
import io.legado.app.help.readaloud.playback.preCacheSpeakFileName
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudConfigurationIssue
import io.legado.app.model.ReadAloudSessionStore
import io.legado.app.model.ReadBook
import io.legado.app.service.readaloud.ReadAloudBookSession
import io.legado.app.support.InMemoryAppDatabaseFixture
import java.io.File
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.Continuation
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

/**
 * 云端段落间隔续播的保留契约（从基线 HttpReadAloudParagraphResumeTest 迁回，
 * 去掉已删除的系统/HTTP TTS 依赖，改用 Fish 云引擎快照）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class HttpReadAloudParagraphResumeTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var service: HttpReadAloudService
    private val items = mutableListOf<MediaItem>()
    private val playerMutationThreads = Collections.synchronizedList(mutableListOf<Thread>())
    private var prepareCount = 0
    private var playCount = 0
    private lateinit var cacheDirectory: File
    private val aloudSettings = MutableStateFlow(
        ReadAloudSettings(
            ignoreAudioFocus = true,
            readAloudWakeLock = false,
            streamReadAloudAudio = false,
            ttsParagraphInterval = 100,
        ),
    )
    private var fishEngine = CloudTtsEngine(
        id = FISH_ENGINE_ID,
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        model = CloudTtsFishAudio.FREE_MODEL,
        enabled = true,
    )

    @Before
    fun setUp() {
        stopKoin()
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        startKoin {
            modules(module {
                single { ReadAloudSessionStore() }
                single<CloudTtsEngineGateway> { FakeCloudTtsEngineGateway { fishEngine } }
                single<ReadAloudSettingsGateway> { object : ReadAloudSettingsGateway {
                    override val settings = aloudSettings
                    override val currentSettings get() = settings.value
                    override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
                        settings.value = transform(settings.value)
                    }
                } }
                single<ReadSettingsGateway> { object : ReadSettingsGateway {
                    override val settings = MutableStateFlow(ReadSettings())
                    override val currentSettings get() = settings.value
                    override suspend fun update(transform: (ReadSettings) -> ReadSettings) {
                        settings.value = transform(settings.value)
                    }
                } }
                single<OtherSettingsGateway> { object : OtherSettingsGateway {
                    override val settings = MutableStateFlow(OtherSettings())
                    override val currentSettings get() = settings.value
                    override suspend fun update(transform: (OtherSettings) -> OtherSettings) {
                        settings.value = transform(settings.value)
                    }
                } }
                single<ChapterSpeechGateway> { object : ChapterSpeechGateway {
                    override suspend fun getAnalysis(
                        bookUrl: String,
                        chapterIndex: Int,
                        contentHash: String,
                        resolverVersion: String,
                    ): ChapterSpeechAnalysis? = null
                    override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) = Unit
                    override suspend fun saveAnalysis(
                        analysis: ChapterSpeechAnalysis,
                        segments: List<ChapterSpeechSegment>,
                    ) = Unit
                    override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> =
                        emptyList()
                    override suspend fun replaceSegments(
                        analysisId: String,
                        segments: List<ChapterSpeechSegment>,
                    ) = Unit
                    override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) = Unit
                } }
                single<ReadAloudVoiceGateway> { object : ReadAloudVoiceGateway {
                    override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
                    override suspend fun countExcludedVoices(): Int = 0
                    override fun observeVoices(): Flow<List<ReadAloudVoice>> = flowOf(emptyList())
                    override suspend fun getVoices(): List<ReadAloudVoice> = emptyList()
                    override suspend fun getEnabledVoices(): List<ReadAloudVoice> = emptyList()
                    override suspend fun getVoice(id: String): ReadAloudVoice? = null
                    override suspend fun upsertVoice(voice: ReadAloudVoice) = Unit
                    override suspend fun deleteVoice(voice: ReadAloudVoice) = Unit
                    override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> =
                        flowOf(emptyList())
                    override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> =
                        emptyList()
                    override suspend fun getBinding(
                        bookUrl: String,
                        subjectType: String,
                        subjectId: String,
                    ): BookVoiceBinding? = null
                    override suspend fun upsertBinding(binding: BookVoiceBinding) = Unit
                    override suspend fun deleteBinding(binding: BookVoiceBinding) = Unit
                } }
            })
        }
        setStatic("isRun", false)
        FishAudioConnectionStatusHolder.clear()
        ReadAloud.bookSession.adopt(ReadAloudBookSession.Snapshot())
        ReadBook.clearCurrentBook()
        setStatic("stopRequested", false)
        setStatic("pause", false)
        setCoordinatorRoute(ReadAloudVoice.ENGINE_CLOUD, VOICE_ID)
        service = Robolectric.buildService(HttpReadAloudService::class.java).get()
        service.contentList = listOf("下一段")
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "getMediaItemCount" -> items.size
                "getMediaItemAt" -> items.getOrNull(args!![0] as Int)
                "getCurrentMediaItem" -> items.firstOrNull()
                "getCurrentMediaItemIndex" -> 0
                "setMediaItem" -> {
                    playerMutationThreads += Thread.currentThread()
                    items.clear()
                    items.add(args!![0] as MediaItem)
                    null
                }
                "addMediaItem" -> {
                    playerMutationThreads += Thread.currentThread()
                    items.add(args!![0] as MediaItem)
                    null
                }
                "removeMediaItem" -> {
                    playerMutationThreads += Thread.currentThread()
                    args!![0].let { index -> if (index is Int && index in items.indices) items.removeAt(index) }
                    null
                }
                "removeMediaItems" -> {
                    playerMutationThreads += Thread.currentThread()
                    items.clear()
                    null
                }
                "clearMediaItems" -> {
                    playerMutationThreads += Thread.currentThread()
                    items.clear()
                    null
                }
                "prepare" -> {
                    playerMutationThreads += Thread.currentThread()
                    prepareCount++
                    null
                }
                "play" -> {
                    playerMutationThreads += Thread.currentThread()
                    playCount++
                    null
                }
                "stop", "pause", "release", "setPlaybackParameters" -> null
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
        setField("exoPlayer\$delegate", lazyOf(player))
        cacheDirectory = File(app.cacheDir, "paragraph-resume-test").apply { mkdirs() }
        cacheDirectory.listFiles()?.forEach { it.delete() }
        setField("ttsFolderPath\$delegate", lazyOf(cacheDirectory.absolutePath + File.separator))
    }

    @After
    fun tearDown() {
        if (::service.isInitialized) {
            service.playStop()
            service.lifecycleScope.cancel()
            BaseReadAloudService::class.java.getDeclaredMethod("getMediaSessionCompat").apply {
                isAccessible = true
                (invoke(service) as MediaSessionCompat).release()
            }
        }
        ReadAloud.httpTTS = null
        FishAudioConnectionStatusHolder.clear()
        ReadAloud.bookSession.adopt(ReadAloudBookSession.Snapshot())
        setCoordinatorRoute(ReadAloudVoice.ENGINE_UNCONFIGURED, "")
        BaseReadAloudService.requestStop()
        ReadBook.stopAutoSaveSession()
        fixture.close()
        stopKoin()
        Dispatchers.resetMain()
    }

    @Test
    fun pauseCancelsBothTheGapAndThePendingFileResume() {
        val interval = pendingJob()
        val resume = pendingJob()
        setField("paragraphIntervalJob", interval)
        setField("paragraphResumeJob", resume)

        service.pauseReadAloud(false)

        assertTrue(BaseReadAloudService.pause)
        assertTrue("Gap timer must not outlive pause", interval.isCancelled)
        assertTrue("File wait must not outlive pause", resume.isCancelled)
    }

    @Test
    fun resumeWithEmptyPlaylistInstallsTheCurrentCachedParagraphWithoutRestartingSynthesis() {
        cacheCurrentParagraph()
        val download = pendingJob()
        setField("downloadTask", download)
        setStatic("pause", true)

        service.resumeReadAloud()
        drainUntil { items.isNotEmpty() }

        assertFalse(BaseReadAloudService.pause)
        assertEquals(1, items.size)
        assertEquals(1, prepareCount)
        assertTrue("Current chapter synthesis must survive resume", download.isActive)
    }

    @Test
    fun pauseDuringFileWaitCannotBeUndoneWhenSynthesisStops() {
        val download = pendingJob()
        setField("downloadTask", download)
        invokeNextParagraph()
        dispatcher.scheduler.runCurrent()
        val resume = getField("paragraphResumeJob") as Coroutine<*>

        service.pauseReadAloud(false)
        download.cancel()
        drainUntil { resume.isCompleted }

        assertTrue("Failed wait must preserve explicit pause", BaseReadAloudService.pause)
        assertTrue(items.isEmpty())
        assertEquals(0, prepareCount)
    }

    @Test
    fun resumeWithExistingMediaKeepsItsPlaybackPosition() {
        items.add(MediaItem.fromUri("file:///already-playing.mp3"))
        setStatic("pause", true)

        service.resumeReadAloud()

        assertFalse(BaseReadAloudService.pause)
        assertEquals(1, playCount)
        assertEquals(0, prepareCount)
    }

    @Test
    fun cachedParagraphWithBlankKeyPlaysLocallyWithoutGuidance() {
        cacheCurrentParagraph()
        val (issues, guidanceJob) = collectGuidance()
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { items.isNotEmpty() }
            assertEquals(1, items.size)
            assertTrue("cached audio must not report configuration guidance", issues.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun cachedParagraphWithRejectedKeyPlaysLocallyWithoutGuidance() {
        fishEngine = configuredFishEngine()
        recordRejectedKey(fishEngine)
        cacheCurrentParagraph()
        val (issues, guidanceJob) = collectGuidance()
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { items.isNotEmpty() }
            assertEquals(1, items.size)
            assertTrue("cached audio must not report configuration guidance", issues.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun uncachedParagraphWithBlankKeyReportsGatewayGuidance() {
        val (issues, guidanceJob) = collectGuidance()
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { issues.isNotEmpty() }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.GatewayNotConfigured),
                issues,
            )
            assertTrue("synthesis must not produce media items", items.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun uncachedParagraphWithRejectedKeyReportsInvalidKeyGuidance() {
        fishEngine = configuredFishEngine()
        recordRejectedKey(fishEngine)
        val (issues, guidanceJob) = collectGuidance()
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { issues.isNotEmpty() }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.ApiKeyInvalid),
                issues,
            )
            assertTrue("synthesis must not produce media items", items.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun cachedFirstCueWithBlankKeySecondCueUncachedKeepsFirstCueAndGuidesOnSwitch() {
        service.contentList = listOf("第一段", "第二段")
        cacheParagraph("第一段")
        val (issues, guidanceJob) = collectGuidance()
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { items.size == 1 && downloadTaskFinished() }
            assertFalse("pre-read config issue must not pause playback", BaseReadAloudService.pause)
            assertTrue("pre-read config issue must not report guidance yet", issues.isEmpty())

            invokeNextCueSwitch()
            drainUntil { issues.isNotEmpty() && BaseReadAloudService.pause }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.GatewayNotConfigured),
                issues,
            )
            assertTrue("switching to uncached cue pauses and clears queue", items.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun cachedFirstCueWithRejectedKeySecondCueUncachedKeepsFirstCueAndGuidesOnSwitch() {
        fishEngine = configuredFishEngine()
        recordRejectedKey(fishEngine)
        service.contentList = listOf("第一段", "第二段")
        cacheParagraph("第一段")
        val (issues, guidanceJob) = collectGuidance()
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { items.size == 1 && downloadTaskFinished() }
            assertFalse("pre-read auth error must not pause playback", BaseReadAloudService.pause)
            assertTrue("pre-read auth error must not report guidance yet", issues.isEmpty())

            invokeNextCueSwitch()
            drainUntil { issues.isNotEmpty() && BaseReadAloudService.pause }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.ApiKeyInvalid),
                issues,
            )
            assertTrue("switching to uncached cue pauses and clears queue", items.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun zeroIntervalStateEndedWhileProducerStillRunningDoesNotPreempt() {
        useZeroParagraphInterval()
        service.contentList = listOf("第一段", "第二段")
        cacheParagraph("第一段")
        cacheParagraph("第二段")
        val generation = getField("playbackGeneration") as Long
        val download = pendingJob()
        setField("downloadTask", download)
        setField("downloadTaskGeneration", generation)
        setStatic("isRun", true)
        try {
            service.onPlaybackStateChanged(Player.STATE_ENDED)
            dispatcher.scheduler.runCurrent()

            assertNull("STATE_ENDED must not preempt while producer still runs", getField("paragraphResumeJob"))
            assertTrue("no media item should be enqueued by a preempted takeover", items.isEmpty())
            assertEquals(1, service.nowSpeak)
            assertEquals(true, getField("queueEndedWhileProducing"))
        } finally {
            download.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun zeroIntervalPreReadStoppedThenStateEndedTakesOverAndGuidesOnSecondCue() {
        useZeroParagraphInterval()
        service.contentList = listOf("第一段", "第二段")
        cacheParagraph("第一段")
        val (issues, guidanceJob) = collectGuidance()
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { items.size == 1 && downloadTaskFinished() }
            assertTrue("pre-read config issue must not report guidance yet", issues.isEmpty())
            assertFalse(BaseReadAloudService.pause)

            service.onPlaybackStateChanged(Player.STATE_ENDED)
            drainUntil { issues.isNotEmpty() && BaseReadAloudService.pause }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.GatewayNotConfigured),
                issues,
            )
            assertTrue("switching to uncached cue pauses and clears queue", items.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun zeroIntervalStateEndedWhileProducingThenPreReadStoppedTakesOverNextCue() {
        useZeroParagraphInterval()
        service.contentList = listOf("第一段", "第二段")
        val generation = getField("playbackGeneration") as Long
        val download = pendingJob()
        setField("downloadTask", download)
        setField("downloadTaskGeneration", generation)
        setStatic("isRun", true)
        val (issues, guidanceJob) = collectGuidance()
        try {
            service.onPlaybackStateChanged(Player.STATE_ENDED)
            assertEquals(true, getField("queueEndedWhileProducing"))
            assertEquals(1, service.nowSpeak)

            download.cancel()
            setField("preReadStoppedGeneration", generation)
            HttpReadAloudService::class.java
                .getDeclaredMethod("resumeNextCueIfQueueEndedWhileProducing", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(service, generation)
            drainUntil { issues.isNotEmpty() && BaseReadAloudService.pause }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.GatewayNotConfigured),
                issues,
            )
            assertTrue("takeover advances to cue 2 and pauses on missing config", items.isEmpty())
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun zeroIntervalPreReadStoppedFlagWithActiveProducerStateEndedTakesOverOnce() {
        useZeroParagraphInterval()
        service.contentList = listOf("第一段", "第二段")
        val generation = getField("playbackGeneration") as Long
        val download = pendingJob()
        setField("downloadTask", download)
        setField("downloadTaskGeneration", generation)
        setField("preReadStoppedGeneration", generation)
        setStatic("isRun", true)
        val (issues, guidanceJob) = collectGuidance()
        try {
            service.onPlaybackStateChanged(Player.STATE_ENDED)
            // 关键窗口：写标志后 downloadTask 仍可能 isActive=true，此时代码必须优先单次接管。
            assertEquals("producer job is still active at STATE_ENDED", true, download.isActive)
            assertEquals(
                "takeover must reset pre-read stop generation",
                -1L,
                getField("preReadStoppedGeneration"),
            )
            assertEquals(false, getField("queueEndedWhileProducing"))
            assertTrue(
                "STATE_ENDED must immediately take over the next cue",
                getField("paragraphResumeJob") != null,
            )
            // isActive 是外层包装的瞬态；这里让包装任务结束，模拟它即将完成。
            download.cancel()
            drainUntil { issues.isNotEmpty() && BaseReadAloudService.pause }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.GatewayNotConfigured),
                issues,
            )
            assertTrue("takeover advances to cue 2 and pauses on missing config", items.isEmpty())
            assertEquals("takeover must happen exactly once", 1, issues.size)
        } finally {
            guidanceJob.cancel()
            setStatic("isRun", false)
        }
    }

    @Test
    fun slidingWindowSynthesizesConcurrentlyAndCommitsInOrderOnMainThread() {
        useZeroParagraphInterval()
        aloudSettings.value = aloudSettings.value.copy(ttsPreSynthesisConcurrency = 2)
        setField("readAloudSettings", aloudSettings.value)
        fishEngine = configuredFishEngine()
        service.contentList = listOf("第一段", "第二段", "第三段")
        val gateFirst = CompletableDeferred<Unit>()
        val gateSecond = CompletableDeferred<Unit>()
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val started = Collections.synchronizedList(mutableListOf<String>())
        val completed = Collections.synchronizedList(mutableListOf<String>())
        installFakeSynthesizer(RecordingCloudTtsProvider { text ->
            started += text
            val current = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, current) }
            try {
                when (text) {
                    "第一段" -> gateFirst.await()
                    "第二段" -> gateSecond.await()
                }
                completed += text
            } finally {
                active.decrementAndGet()
            }
        })
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { started.containsAll(listOf("第一段", "第二段")) }
            assertEquals(2, maxActive.get())

            gateSecond.complete(Unit)
            drainUntil { completed.contains("第二段") }
            assertTrue("later cue finishing first must not overtake head", items.isEmpty())

            gateFirst.complete(Unit)
            drainUntil { items.size == 3 && downloadTaskFinished() }
            assertEquals(
                listOf("第一段", "第二段", "第三段"),
                items.map {
                    (it.localConfiguration!!.tag as HttpReadAloudSpeechPosition).remainingText
                },
            )
            assertTrue(playerMutationThreads.isNotEmpty())
            assertTrue(
                "ExoPlayer must only be accessed on main thread",
                playerMutationThreads.all { it == Thread.currentThread() },
            )
        } finally {
            gateFirst.complete(Unit)
            gateSecond.complete(Unit)
            setStatic("isRun", false)
        }
    }

    @Test
    fun lookaheadWatermarkCapsEnqueuedCuesAndResumesOnPlaybackAdvance() {
        useZeroParagraphInterval()
        aloudSettings.value = aloudSettings.value.copy(ttsPreSynthesisConcurrency = 2)
        setField("readAloudSettings", aloudSettings.value)
        service.contentList = (0 until 8).map { "第${it}段" }
        service.contentList.forEach(::cacheParagraph)
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { items.size == 3 }
            dispatcher.scheduler.runCurrent()
            assertEquals(3, items.size)

            invokePrivate("updateNextPos", false)
            drainUntil { items.size == 4 }
            assertEquals(4, items.size)
        } finally {
            setStatic("isRun", false)
        }
    }

    @Test
    fun speechPlanContentReplacedContinuesTailProducer() {
        useZeroParagraphInterval()
        service.contentList = listOf("第一段")
        cacheParagraph("第一段")
        setStatic("isRun", true)
        try {
            invokeDownloadAndPlayAudios()
            drainUntil { items.size == 1 && downloadTaskFinished() }
            assertEquals(
                listOf("第一段"),
                items.map {
                    (it.localConfiguration!!.tag as HttpReadAloudSpeechPosition).remainingText
                },
            )
            service.contentList = listOf("第一段", "第二段")
            cacheParagraph("第二段")
            setField("downloadTaskGeneration", getField("playbackGeneration")!!)
            invokePrivate("onSpeechPlanContentReplaced", 1, 2)
            drainUntil { items.size == 2 && downloadTaskFinished() }
            assertEquals(
                listOf("第一段", "第二段"),
                items.map {
                    (it.localConfiguration!!.tag as HttpReadAloudSpeechPosition).remainingText
                },
            )
        } finally {
            setStatic("isRun", false)
        }
    }

    @Test
    fun zeroIntervalResumeUsesTailProducerWithoutDoubleEnqueue() {
        useZeroParagraphInterval()
        service.contentList = listOf("第一段", "第二段")
        cacheParagraph("第一段")
        cacheParagraph("第二段")
        setStatic("pause", true)
        service.resumeReadAloud()
        drainUntil { items.size == 2 && downloadTaskFinished() }
        assertFalse(BaseReadAloudService.pause)
        assertEquals(2, items.size)
        assertEquals(1, prepareCount)
    }

    @Test
    fun playNextParagraphRecordsLastEnqueuedCueIndex() {
        useZeroParagraphInterval()
        service.contentList = listOf("下一段")
        cacheCurrentParagraph()
        invokeNextParagraph()
        drainUntil { items.isNotEmpty() }
        assertEquals(0, getField("lastEnqueuedCueIndex"))
    }

    @Test
    fun pausedSpeechPlanReplacementDoesNotRestartProducerOrPreDownload() {
        val generation = getField("playbackGeneration") as Long
        setStatic("pause", true)
        try {
            setField("downloadTaskGeneration", generation)
            val before = getField("speechQueueRevision") as Long
            invokePrivate("onSpeechPlanContentReplaced", 1, 2)
            assertEquals(before + 1, getField("speechQueueRevision"))
            assertNull(getField("downloadTask"))
            assertNull(getField("preDownloadJob"))

            invokePrivate("onCueEnqueued", generation)
            assertEquals(-1L, getField("firstCueStartedGeneration"))
            assertNull(getField("preDownloadJob"))
        } finally {
            setStatic("pause", false)
        }
    }

    @Test
    fun writeTextIndexEntryIsThreadSafeUnderConcurrency() {
        val baseDir = service.externalCacheDir ?: service.cacheDir
        val indexFile = File(baseDir, "httpTTS/tts_cache_index.json")
        indexFile.delete()
        val method = HttpReadAloudService::class.java.getDeclaredMethod(
            "writeTextIndexEntry", String::class.java, String::class.java,
        ).apply { isAccessible = true }
        val threadCount = 8
        val perThread = 25
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val workers = (0 until threadCount).map { t ->
            Thread {
                try {
                    start.await()
                    for (i in 0 until perThread) {
                        method.invoke(service, "f-$t-$i.mp3", "文本$t-$i")
                    }
                } catch (e: Throwable) {
                    failures += e
                } finally {
                    done.countDown()
                }
            }
        }
        workers.forEach(Thread::start)
        start.countDown()
        assertTrue(done.await(15, TimeUnit.SECONDS))
        workers.forEach(Thread::join)
        assertTrue("concurrent index writes failed: $failures", failures.isEmpty())
        val root = JsonParser.parseString(indexFile.readText()).asJsonObject
        assertEquals(threadCount * perThread, root.size())
    }

    @Test
    fun cueEnqueuedTriggersPreDownloadOncePerGeneration() {
        val generation = getField("playbackGeneration") as Long
        setField("firstCueStartedGeneration", -1L)
        setStatic("pause", false)
        try {
            invokePrivate("onCueEnqueued", generation)
            val firstJob = getField("preDownloadJob") as Job
            invokePrivate("onCueEnqueued", generation)
            assertSame(firstJob, getField("preDownloadJob"))
            assertEquals(generation, getField("firstCueStartedGeneration"))
        } finally {
            (getField("preDownloadJob") as? Job)?.cancel()
        }
    }

    @Test
    fun completedPreDownloadIsNotRelaunchedOnResume() {
        useZeroParagraphInterval()
        service.contentList = emptyList()
        val generation = getField("playbackGeneration") as Long
        setField("firstCueStartedGeneration", generation)
        setField("preDownloadCompletedGeneration", generation)
        setStatic("pause", true)
        try {
            service.resumeReadAloud()
            assertNull(getField("preDownloadJob"))
        } finally {
            setStatic("pause", false)
        }
    }

    @Test
    fun pauseStopAndChapterRestartCancelPreDownload() {
        val prePause = pendingPreDownloadJob()
        setField("preDownloadJob", prePause)
        service.pauseReadAloud(false)
        assertTrue(prePause.isCancelled)
        setStatic("pause", false)

        val preStop = pendingPreDownloadJob()
        setField("preDownloadJob", preStop)
        service.playStop()
        assertTrue(preStop.isCancelled)

        val preRestart = pendingPreDownloadJob()
        setField("preDownloadJob", preRestart)
        service.contentList = emptyList()
        invokeDownloadAndPlayAudios()
        assertTrue(preRestart.isCancelled)
        drainUntil { downloadTaskFinished() }
    }

    @Test
    fun lowPriorityPreDownloadDoesNotStarveHighPriorityRealtimeCue() = runBlocking {
        val limiter = DynamicConcurrencyLimiter(1)
        val order = Collections.synchronizedList(mutableListOf<String>())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val firstLow = launch(Dispatchers.Default) {
            limiter.withLowPriorityPermit {
                order += "pre-1"
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
        }
        firstStarted.await()
        val queuedLow = (2..60).map { index ->
            launch(Dispatchers.Default) {
                limiter.withLowPriorityPermit { order += "pre-$index" }
            }
        }
        delay(80)
        val realtime = launch(Dispatchers.Default) {
            limiter.withPermit { order += "realtime" }
        }
        delay(80)
        releaseFirst.complete(Unit)
        joinAll(firstLow, realtime, *queuedLow.toTypedArray())

        assertEquals("pre-1", order.first())
        assertEquals(
            "high priority realtime cue must not wait behind whole pre-download queue",
            "realtime",
            order[1],
        )
    }

    @Test
    fun preDownloadChapterFetchesUncachedContentWithInjectedBookSource() {
        val bookUrl = "book-predownload-test"
        val sourceUrl = "https://source.example.com/predownload"
        val book = Book(
            bookUrl = bookUrl,
            origin = sourceUrl,
            originName = "测试源",
            name = "预下载测试书",
            author = "作者",
            durChapterIndex = 0,
        )
        val chapter0 = BookChapter(
            url = "第一章地址",
            title = "第一章",
            bookUrl = bookUrl,
            index = 0,
        )
        val chapter1 = BookChapter(
            url = "无缓存正文第一段。\n无缓存正文第二段。",
            title = "第二章",
            bookUrl = bookUrl,
            index = 1,
        )
        val source = BookSource(bookSourceUrl = sourceUrl, bookSourceName = "测试源")
        fixture.database.bookDao.insert(book)
        fixture.database.bookChapterDao.insert(chapter0, chapter1)
        fixture.database.bookSourceDao.insert(source)
        val currentInput = ReaderChapterInput(
            book = book,
            bookSource = null,
            chapter = chapter0,
            displayTitle = "第一章",
            content = BookContent(
                sameTitleRemoved = false,
                textList = listOf("当前正文"),
                effectiveReplaceRules = null,
            ),
            source = ReaderChapterSource(
                chapterIndex = 0,
                title = "第一章",
                blocks = emptyList(),
                characterCount = 4,
            ),
            contentHash = 0,
            contentProcessesHash = 0,
            sourceHash = 0,
            bookSourceHash = 0,
            pageEstimateGeneration = 0,
        )
        ReadAloud.bookSession.adopt(
            ReadAloudBookSession.Snapshot(
                book = book,
                bookSource = null,
                chapterIndex = 0,
                input = currentInput,
            ),
        )

        val prepared = runBlocking {
            val deferred = async(dispatcher) {
                suspendCoroutine<Any?> { continuation ->
                    val method = HttpReadAloudService::class.java.getDeclaredMethod(
                        "getPreDownloadChapter",
                        Book::class.java,
                        BookChapter::class.java,
                        Continuation::class.java,
                    ).apply { isAccessible = true }
                    method.invoke(service, book, chapter1, continuation)
                }
            }
            val deadline = System.currentTimeMillis() + 15_000
            while (!deferred.isCompleted && System.currentTimeMillis() < deadline) {
                dispatcher.scheduler.runCurrent()
                Thread.sleep(10)
            }
            assertTrue("getPreDownloadChapter timed out", deferred.isCompleted)
            deferred.await()
        }
        assertNotNull(prepared)
        val contentList = prepared!!.javaClass.getDeclaredField("contentList").apply {
            isAccessible = true
        }.get(prepared) as List<*>
        assertTrue(contentList.any { it.toString().contains("无缓存正文第一段") })
        assertTrue(contentList.any { it.toString().contains("无缓存正文第二段") })
    }

    @Test
    fun attachFallbackBookSourceInjectsMissingSource() {
        val source = BookSource(bookSourceUrl = "https://example.com", bookSourceName = "测试源")
        val snapshot = ReadAloudBookSession.Snapshot(bookSource = null)
        val attached = attachFallbackBookSource(snapshot, source)
        assertSame(source, attached.bookSource)

        val existing = BookSource(bookSourceUrl = "https://other.example.com", bookSourceName = "已有")
        val preserved = attachFallbackBookSource(
            ReadAloudBookSession.Snapshot(bookSource = existing),
            source,
        )
        assertSame(existing, preserved.bookSource)
    }

    private fun useZeroParagraphInterval() {
        aloudSettings.value = aloudSettings.value.copy(ttsParagraphInterval = 0)
        setField("readAloudSettings", aloudSettings.value)
    }

    private fun configuredFishEngine(): CloudTtsEngine = fishEngine.copy(
        baseUrl = "https://gateway.example.com/v1",
        apiKey = "test-key",
    )

    private fun recordRejectedKey(engine: CloudTtsEngine) {
        FishAudioConnectionStatusHolder.record(
            engineId = engine.id,
            apiKey = engine.apiKey,
            model = engine.model,
            baseUrl = engine.baseUrl,
            state = FishAudioConnectionState.AuthError,
        )
    }

    private fun collectGuidance(): Pair<MutableList<ReadAloudConfigurationIssue>, Job> {
        val issues = mutableListOf<ReadAloudConfigurationIssue>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            ReadAloud.configurationGuidance.collect { issues += it }
        }
        return issues to job
    }

    private fun installFakeSynthesizer(provider: CloudTtsProvider) {
        val synthesizer = CloudTtsAudioSynthesizer(
            FakeCloudTtsEngineGateway { fishEngine },
            CloudTtsProviderRegistry(listOf(provider)),
        )
        setField("cloudTtsAudioSynthesizer\$delegate", lazyOf(synthesizer))
    }

    private fun invokePrivate(name: String, vararg args: Any?): Any? {
        val method = HttpReadAloudService::class.java.declaredMethods.firstOrNull {
            it.name == name && it.parameterCount == args.size
        } ?: error("No method $name/${args.size}")
        method.isAccessible = true
        return method.invoke(service, *args)
    }

    private fun invokeDownloadAndPlayAudios() {
        HttpReadAloudService::class.java.getDeclaredMethod("downloadAndPlayAudios").apply {
            isAccessible = true
        }.invoke(service)
    }

    private fun pendingJob() = service.execute(context = dispatcher) { awaitCancellation() }

    private fun pendingPreDownloadJob(): Job =
        CoroutineScope(dispatcher).launch { awaitCancellation() }

    private fun downloadTaskFinished(): Boolean =
        (getField("downloadTask") as? Coroutine<*>)?.isCompleted == true

    private fun invokeNextCueSwitch() {
        BaseReadAloudService::class.java.getDeclaredMethod("nextP").apply {
            isAccessible = true
        }.invoke(service)
    }

    private fun cacheCurrentParagraph() = cacheParagraph("下一段")

    private fun cacheParagraph(content: String) {
        val voice = preCacheVoiceForCue(
            cue = null,
            defaultRoute = SpeechEngineRoute(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = FISH_ENGINE_ID,
                speakerId = VOICE_ID,
            ),
        )
        val sourceKey = preCacheSourceKeyForCue(
            routedVoice = voice,
            cue = null,
            cloudEngine = fishEngine,
            enableSpeechEmotion = true,
        )
        val name = preCacheSpeakFileName(
            content = content,
            chapterTitle = "",
            sourceKey = sourceKey,
            speechRate = 0,
        )
        File(cacheDirectory, "$name.mp3").writeBytes(byteArrayOf(1, 2, 3))
    }

    private fun invokeNextParagraph() {
        HttpReadAloudService::class.java.getDeclaredMethod("playNextParagraph").apply {
            isAccessible = true
        }.invoke(service)
    }

    private fun drainUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            dispatcher.scheduler.runCurrent()
            Thread.sleep(10)
        }
        dispatcher.scheduler.runCurrent()
        assertTrue("Async playback operation did not finish", done())
    }

    private fun setCoordinatorRoute(engineType: String, speakerId: String) {
        setReadAloudField("coordinatorDefaultEngineType", engineType)
        setReadAloudField(
            "coordinatorDefaultEngineId",
            if (engineType == ReadAloudVoice.ENGINE_CLOUD) FISH_ENGINE_ID else "",
        )
        setReadAloudField("coordinatorDefaultSpeakerId", speakerId)
    }

    private fun setReadAloudField(name: String, value: Any) {
        ReadAloud::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(ReadAloud, value)
        }
    }

    private fun setStatic(name: String, value: Any) {
        BaseReadAloudService::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(null, value)
        }
    }

    private fun setField(name: String, value: Any) {
        HttpReadAloudService::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(service, value)
        }
    }

    private fun getField(name: String): Any? =
        HttpReadAloudService::class.java.getDeclaredField(name).run {
            isAccessible = true
            get(service)
        }

    private class RecordingCloudTtsProvider(
        private val onSynthesize: suspend (String) -> Unit = {},
    ) : CloudTtsProvider {
        override val type: CloudTtsProviderType = CloudTtsProviderType.FishAudio

        override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> =
            emptyList()

        override fun synthesize(
            engine: CloudTtsEngine,
            request: CloudTtsSynthesisRequest,
        ): CloudTtsAudio = CloudTtsAudio(byteArrayOf(1, 2, 3), "mp3")

        override suspend fun synthesizeAsync(
            engine: CloudTtsEngine,
            request: CloudTtsSynthesisRequest,
        ): CloudTtsAudio {
            onSynthesize(request.text)
            return CloudTtsAudio(byteArrayOf(1, 2, 3), "mp3")
        }
    }

    private class FakeCloudTtsEngineGateway(
        private val engineProvider: () -> CloudTtsEngine,
    ) : CloudTtsEngineGateway {
        private val engine: CloudTtsEngine get() = engineProvider()
        override fun observeAll(): Flow<List<CloudTtsEngine>> = flowOf(listOf(engine))
        override suspend fun getAll(): List<CloudTtsEngine> = listOf(engine)
        override suspend fun get(id: String): CloudTtsEngine? = engine.takeIf { it.id == id }
        override suspend fun upsert(engine: CloudTtsEngine) = Unit
        override suspend fun delete(engine: CloudTtsEngine) = Unit
    }

    private companion object {
        const val FISH_ENGINE_ID = "fish-paragraph-resume"
        const val VOICE_ID = "fish-voice-a"
    }
}

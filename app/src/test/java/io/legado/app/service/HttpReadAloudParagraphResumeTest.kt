package io.legado.app.service

import android.app.Application
import android.support.v4.media.session.MediaSessionCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.FishAudioConnectionState
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechEngineRoute
import io.legado.app.domain.model.settings.OtherSettings
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.readaloud.playback.preCacheSpeakFileName
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudConfigurationIssue
import io.legado.app.model.ReadAloudSessionStore
import io.legado.app.model.ReadBook
import io.legado.app.service.readaloud.ReadAloudBookSession
import io.legado.app.support.InMemoryAppDatabaseFixture
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
                "setMediaItem" -> { items.clear(); items.add(args!![0] as MediaItem); null }
                "clearMediaItems" -> { items.clear(); null }
                "prepare" -> { prepareCount++; null }
                "play" -> { playCount++; null }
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

    private fun invokeDownloadAndPlayAudios() {
        HttpReadAloudService::class.java.getDeclaredMethod("downloadAndPlayAudios").apply {
            isAccessible = true
        }.invoke(service)
    }

    private fun pendingJob() = service.execute(context = dispatcher) { awaitCancellation() }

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

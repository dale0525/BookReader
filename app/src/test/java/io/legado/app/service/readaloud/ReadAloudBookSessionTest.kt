package io.legado.app.service.readaloud

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.text.TextPaint
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.AppShellSettingsGateway
import io.legado.app.domain.gateway.ThemeSettingsGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.settings.OtherSettings
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.ThemeSettings
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.FishAudioConnectionState
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.feature.reader.core.model.ReaderTextStyle
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.feature.reader.platform.ReaderAndroidPaginationStyle
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.globalExecutor
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudConfigurationIssue
import io.legado.app.model.ReadAloudSessionStore
import io.legado.app.model.ReadBook
import io.legado.app.model.ReaderPaginationEnvironment
import io.legado.app.service.BaseReadAloudService
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The reader and playback deliberately use the same chapter number in different books. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class ReadAloudBookSessionTest {
    private val mainDispatcher = StandardTestDispatcher()
    private lateinit var database: InMemoryAppDatabaseFixture
    private val sessions = ReadAloudSessionStore()
    private lateinit var a: Book
    private lateinit var b: Book
    private lateinit var service: PlaybackService
    private val aloudSettings = AloudSettings()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        stopKoin()
        FishAudioConnectionStatusHolder.clear()
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        AppConfigStore.init(RuntimeEnvironment.getApplication())
        database = InMemoryAppDatabaseFixture(RuntimeEnvironment.getApplication())
        runBlocking {
            appDb.cloudTtsEngineDao.upsert(
                CloudTtsEngineEntity(
                    id = "fish-session", name = "Fish", provider = "fish_audio",
                    baseUrl = "https://gateway.example.com/v1",
                    apiKey = "test-key",
                    model = "fish-model",
                    createdAt = 1L, updatedAt = 1L,
                ),
            )
        }
        aloudSettings.settings.value = ReadAloudSettings(
            ttsEngine = GSON.toJson(
                ReadAloudEngineSelection(
                    ReadAloudVoice.ENGINE_CLOUD, "fish-session", "speaker", "Fish",
                ),
            ),
        )
        startKoin { modules(module {
            single { sessions }
            single<ReadAloudSettingsGateway> { aloudSettings }
            single<ReadSettingsGateway> { ReadingSettings() }
            single<OtherSettingsGateway> { OtherPreferences() }
            single<AppShellSettingsGateway> { ShellSettings() }
            // 分页要按当前阅读模式取高亮规则的颜色（ReadStyleResolver），它还会读主题设置判墨水屏。
            single<ThemeSettingsGateway> { ThemeSettingsStub() }
        }) }
        flag("isRun", false)
        flag("stopRequested", false)
        flag("pause", false)
        a = Book(bookUrl = "https://session.test/a", origin = "https://session.test/source",
            name = "A", durChapterIndex = 5, durChapterPos = 20)
        b = a.copy(bookUrl = "https://session.test/b", name = "B")
        appDb.bookDao.insert(a, b)
        val chapter = BookChapter(bookUrl = a.bookUrl, url = "a/6", index = 6, title = "A 的下一章")
        appDb.bookChapterDao.insert(chapter)
        BookHelp.saveText(a, chapter, "只有 A 的正文。\n继续听 A。")
        ReadAloud.bookSession.adopt(ReadAloudBookSession.Snapshot(
            book = a, chapterIndex = 5, environment = environment(), paragraphIndent = "　　",
        ))
        ReadBook.replaceCurrentBook(b)
        ReadBook::class.java.getDeclaredField("durChapterIndex").apply {
            isAccessible = true; setInt(null, 5)
        }
        ReadBook.isUiActive = true
        ReadBook.updateReadingPosition(20)
        service = Robolectric.buildService(PlaybackService::class.java).get()
        service.readerReadAloudChapter = ReaderReadAloudChapter.create(
            chapterIndex = 5, title = "A 的当前章", semanticContent = "正文".repeat(100),
            pageStarts = listOf(0, 60, 120, 180),
        )
        flag("isRun", true)
    }

    @After
    fun tearDown() {
        flag("isRun", false)
        ReadBook.isUiActive = false
        globalExecutor.submit {}.get(5, TimeUnit.SECONDS)
        ReadAloud.bookSession.adopt(ReadAloudBookSession.Snapshot())
        ReadBook.clearCurrentBook()
        database.close()
        FishAudioConnectionStatusHolder.clear()
        stopKoin()
        Dispatchers.resetMain()
    }

    @Test
    fun openingAndTurningBDoesNotChangePlaybackOrFollowState() {
        assertFalse(ReadBook.isCurrentBookReadAloud)
        assertFalse(ReadBook.onComposeManualPageTurn())
        ReadBook.updateReadingPosition(100)
        assertEquals(a.bookUrl, ReadAloud.bookSession.book?.bookUrl)
        assertEquals(5, ReadAloud.bookSession.chapterIndex)
        assertTrue(sessions.state.value.followReadAloudPosition)
    }

    @Test
    fun playbackPageAdvanceDoesNotMoveBAndSavesProgressOnlyToA() {
        service.advancePage(65)
        ReadAloud.bookSession.updateProgress(65, forceSave = true)
        globalExecutor.submit {}.get(5, TimeUnit.SECONDS)
        assertEquals(1, service.pageIndex)
        assertEquals(20, ReadBook.durChapterPos)
        assertEquals(65, appDb.bookDao.getBook(a.bookUrl)?.durChapterPos)
        assertEquals(20, appDb.bookDao.getBook(b.bookUrl)?.durChapterPos)
        assertEquals(20, b.durChapterPos)
    }

    @Test
    fun nextChapterLoadsAndPaginatesAWhileReaderStaysOnB() = runBlocking {
        ReadAloud.bookSession.selectChapter(6)
        val prepared = ReadAloud.bookSession.prepareChapter()
        assertEquals(a.bookUrl, prepared.input?.book?.bookUrl)
        assertEquals("A 的下一章", prepared.input?.displayTitle)
        assertTrue(prepared.input!!.source.semanticContent.contains("只有 A 的正文"))
        assertTrue(prepared.input.source.semanticContent.startsWith("　　"))
        assertTrue(prepared.pagination!!.pageStarts.isNotEmpty())
        ReadAloud.bookSession.updateProgress(0, forceSave = true)
        globalExecutor.submit {}.get(5, TimeUnit.SECONDS)
        assertEquals("A 的下一章", appDb.bookDao.getBook(a.bookUrl)?.durChapterTitle)
        assertEquals(b.bookUrl, ReadBook.book?.bookUrl)
        assertEquals(5, ReadBook.durChapterIndex)
        assertEquals(20, ReadBook.durChapterPos)
    }

    @Test
    fun chapterTimerPersistsAEndWithoutTouchingB() {
        BaseReadAloudService::class.java.getDeclaredField("finishChapterAtIndex").apply {
            isAccessible = true; setInt(service, 5)
        }
        service.completeChapter()
        globalExecutor.submit {}.get(5, TimeUnit.SECONDS)
        assertFalse(BaseReadAloudService.isRun)
        assertEquals(199, appDb.bookDao.getBook(a.bookUrl)?.durChapterPos)
        assertEquals(20, appDb.bookDao.getBook(b.bookUrl)?.durChapterPos)
        assertEquals(20, ReadBook.durChapterPos)
    }

    @Test
    fun adoptingBRequiresAnExplicitPlaybackRequestAndDoesNotShareMutableBook() {
        val request = ReadAloudBookSession.Snapshot(book = b, chapterIndex = 5, chapterPosition = 20)
        assertTrue(ReadAloud.bookSession.owns(a.bookUrl))
        ReadAloud.bookSession.adopt(request)
        b.name = "B 的新标题"
        assertTrue(ReadAloud.bookSession.owns(b.bookUrl))
        assertEquals("B", ReadAloud.bookSession.book?.name)
        assertTrue(ReadBook.isCurrentBookReadAloud)
    }

    @Test
    fun lateProgressFromPreviousChapterCannotOverwriteTheNewChapter() {
        ReadAloud.bookSession.selectChapter(6)
        ReadAloud.bookSession.updateProgress(150, forceSave = true, expectedChapterIndex = 5)
        assertEquals(6, ReadAloud.bookSession.chapterIndex)
        assertEquals(0, ReadAloud.bookSession.state.value.chapterPosition)
    }

    @Test
    fun explicitSwitchWaitsForOldServiceTeardownBeforeAdoptingB() = runTest(mainDispatcher) {
        try {
            flag("isAlive", true)
            ReadAloud.playRequest(RuntimeEnvironment.getApplication(),
                ReadAloudBookSession.Snapshot(book = b, chapterIndex = 5), chapterPosition = 20)
            // 路由解析已切到 IO；等待旧服务收到停止请求后再断言代次等待。
            awaitCondition { !BaseReadAloudService.isRun }
            assertEquals(a.bookUrl, ReadAloud.bookSession.book?.bookUrl)
            advanceTimeBy(100)
            runCurrent()
            assertEquals(a.bookUrl, ReadAloud.bookSession.book?.bookUrl)
            flag("isAlive", false)
            advanceTimeBy(20)
            runCurrent()
            assertEquals(b.bookUrl, ReadAloud.bookSession.book?.bookUrl)
            val started = Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedService
            assertNotNull(started)
            assertEquals(20, started.getIntExtra("chapterPosition", -1))
        } finally {
            flag("isAlive", false)
        }
    }

    @Test
    fun unconfiguredPlayRequestReportsGuidanceWithoutStartingService() = runTest(mainDispatcher) {
        aloudSettings.settings.value = ReadAloudSettings()
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        val (issues, guidanceJob) = collectGuidance()
        try {
            val request = ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(book = b, chapterIndex = 5),
                chapterPosition = 20,
            )
            awaitCondition { request.isCompleted }
            assertEquals(
                listOf(ReadAloudConfigurationIssue.GatewayNotConfigured),
                issues,
            )
            assertTrue(context.startedServices.isEmpty())
        } finally {
            guidanceJob.cancel()
        }
    }

    @Test
    fun blankKeyRouteIsNotInterceptedBeforePlayback() = runTest(mainDispatcher) {
        runBlocking {
            val engine = appDb.cloudTtsEngineDao.get("fish-session")!!
            appDb.cloudTtsEngineDao.upsert(engine.copy(apiKey = ""))
        }
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        val (issues, guidanceJob) = collectGuidance()
        try {
            val request = ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(book = b, chapterIndex = 5),
                chapterPosition = 20,
            )
            awaitCondition { request.isCompleted }
            assertTrue(
                "route with blank key must still start playback service",
                context.startedServices.isNotEmpty(),
            )
            assertTrue("start must not emit guidance before checking local cache", issues.isEmpty())
        } finally {
            guidanceJob.cancel()
        }
    }

    @Test
    fun rejectedKeyRouteIsNotInterceptedBeforePlayback() = runTest(mainDispatcher) {
        FishAudioConnectionStatusHolder.record(
            engineId = "fish-session",
            apiKey = "test-key",
            model = "fish-model",
            baseUrl = "https://gateway.example.com/v1",
            state = FishAudioConnectionState.AuthError,
        )
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        val (issues, guidanceJob) = collectGuidance()
        try {
            val request = ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(book = b, chapterIndex = 5),
                chapterPosition = 20,
            )
            awaitCondition { request.isCompleted }
            assertTrue(
                "route with rejected key must still start playback service",
                context.startedServices.isNotEmpty(),
            )
            assertTrue("start must not emit guidance before checking local cache", issues.isEmpty())
        } finally {
            guidanceJob.cancel()
        }
    }

    @Test
    fun slowPlayRequestDoesNotStopNewerBookPlayback() = runTest(mainDispatcher) {
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val calls = AtomicInteger(0)
        aloudSettings.onRead = {
            if (calls.getAndIncrement() == 0) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            flag("isAlive", true)
            flag("isRun", true)
            flag("stopRequested", false)
            ReadAloud.bookSession.adopt(ReadAloudBookSession.Snapshot(book = b, chapterIndex = 5))
            // A 的路由解析被阻塞在 IO；B 随后完成解析并起播。
            val slowRequestA = ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(book = a, chapterIndex = 5),
                chapterPosition = 20,
            )
            awaitCondition { firstEntered.count == 0L }
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(book = b, chapterIndex = 5),
                chapterPosition = 20,
            )
            awaitCondition { context.startedServices.isNotEmpty() }
            releaseFirst.countDown()
            awaitCondition { slowRequestA.isCompleted }
            slowRequestA.join()
            runCurrent()
            assertEquals(1, context.startedServices.size)
            assertTrue("slow A must not stop newer B", context.stoppedServices.isEmpty())
            assertTrue(BaseReadAloudService.isRun)
            assertEquals(b.bookUrl, ReadAloud.bookSession.book?.bookUrl)
        } finally {
            releaseFirst.countDown()
            aloudSettings.onRead = null
            flag("isAlive", false)
        }
    }

    @Test
    fun multiSpeakerOffCancelsInFlightPreAnalysisAndBlocksScheduling() {
        val session = ReadAloudBookSession()
        session.adopt(ReadAloudBookSession.Snapshot(
            book = a, chapterIndex = 5, environment = environment(), paragraphIndent = "　　",
        ))
        val jobField = ReadAloudBookSession::class.java.getDeclaredField("preAnalysisJob").apply {
            isAccessible = true
        }
        val running = Job()
        jobField.set(session, running)

        aloudSettings.settings.value = aloudSettings.settings.value.copy(useMultiSpeaker = false)
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!running.isCancelled && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("in-flight pre-analysis job must be cancelled", running.isCancelled)
        assertNull(jobField.get(session))

        session.scheduleNextChapterPreAnalysis(
            book = a,
            currentChapterIndex = 5,
            analysisMode = SpeechAnalysisMode.RuleWithAi,
            reasoningLevel = null,
            policy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge),
            enableSpeechEmotion = true,
            expectedGeneration = session.currentGeneration(),
            bookUrl = a.bookUrl,
        )
        assertNull(jobField.get(session))
    }

    private fun collectGuidance(): Pair<MutableList<ReadAloudConfigurationIssue>, Job> {
        val issues = mutableListOf<ReadAloudConfigurationIssue>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            ReadAloud.configurationGuidance.collect { issues += it }
        }
        return issues to job
    }

    private fun TestScope.awaitCondition(
        timeoutMs: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition() && System.nanoTime() < deadline) {
            runCurrent()
            Thread.sleep(10)
        }
        runCurrent()
        assertTrue("condition not met before timeout", condition())
    }

    private fun environment(): ReaderPaginationEnvironment {
        val paint = TextPaint().apply { textSize = 20f }
        val style = ReaderTextStyle(0xff000000.toInt(), 20f)
        return ReaderPaginationEnvironment(400, 800, ReaderAndroidPaginationStyle(
            paint, TextPaint(paint), style, style, 10, 10, 10, 10,
            24f, 24f, 20f, 20f, 1f, 1f, 10,
        ))
    }

    private fun flag(name: String, value: Boolean) {
        BaseReadAloudService::class.java.getDeclaredField(name).apply {
            isAccessible = true; setBoolean(null, value)
        }
    }

    class PlaybackService : BaseReadAloudService() {
        fun advancePage(position: Int) = moveToReadAloudPage(position)
        fun completeChapter() = completeCurrentChapter()
        override fun playStop() = Unit
        override fun upSpeechRate(reset: Boolean) = Unit
        override fun aloudServicePendingIntent(actionStr: String): PendingIntent? = null
    }

    private class AloudSettings : ReadAloudSettingsGateway {
        @Volatile var onRead: (() -> Unit)? = null
        override val settings = MutableStateFlow(ReadAloudSettings())
        override val currentSettings get(): ReadAloudSettings {
            onRead?.invoke()
            return settings.value
        }
        override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
            settings.value = transform(settings.value)
        }
    }

    private class RecordingContext(base: Application) : ContextWrapper(base) {
        val startedServices = mutableListOf<Intent>()
        val stoppedServices = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName? {
            startedServices.add(service)
            return service.component
        }
        override fun startForegroundService(service: Intent): ComponentName? {
            startedServices.add(service)
            return service.component
        }
        override fun stopService(name: Intent): Boolean {
            stoppedServices.add(name)
            return true
        }
    }
    private class ReadingSettings : ReadSettingsGateway {
        override val settings = MutableStateFlow(ReadSettings())
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (ReadSettings) -> ReadSettings) {
            settings.value = transform(settings.value)
        }
    }
    private class OtherPreferences : OtherSettingsGateway {
        override val settings = MutableStateFlow(OtherSettings())
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (OtherSettings) -> OtherSettings) {
            settings.value = transform(settings.value)
        }
    }
    private class ThemeSettingsStub : ThemeSettingsGateway {
        override val settings = MutableStateFlow(ThemeSettings())
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (ThemeSettings) -> ThemeSettings) {
            settings.value = transform(settings.value)
        }
    }
    private class ShellSettings : AppShellSettingsGateway {
        override val settings = MutableStateFlow(AppShellSettings(themeMode = "1"))
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (AppShellSettings) -> AppShellSettings) {
            settings.value = transform(settings.value)
        }
    }
}

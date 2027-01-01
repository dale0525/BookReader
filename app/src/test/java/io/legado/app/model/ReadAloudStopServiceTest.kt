package io.legado.app.model

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import io.legado.app.R
import io.legado.app.constant.IntentAction
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.HttpTTS
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.playback.ChapterAudioPreCacheCoordinator
import io.legado.app.help.readaloud.playback.ReadAloudAudioStore
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.HttpReadAloudService
import io.legado.app.service.TTSReadAloudService
import io.legado.app.service.readaloud.ReadAloudBookSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReadAloudStopServiceTest {
    private var previousServiceClass: Class<*>? = null

    @Before
    fun setUp() {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        stopKoin()
        startKoin {
            modules(module {
                single<ReadAloudSettingsGateway> { TestReadAloudSettingsGateway() }
            })
        }
        val serviceClassField = ReadAloud::class.java.getDeclaredField("selectedAloudClass").apply {
            isAccessible = true
        }
        previousServiceClass = serviceClassField.get(ReadAloud) as Class<*>?
        serviceClassField.set(ReadAloud, TTSReadAloudService::class.java)
        setServiceFlag("isRun", true)
        setServiceFlag("stopRequested", false)
    }

    @After
    fun tearDown() {
        ReadAloud.clearPendingSystemPlayRequest()
        ReadAloud::class.java.getDeclaredField("selectedAloudClass").apply {
            isAccessible = true
            set(ReadAloud, previousServiceClass)
        }
        setServiceFlag("isRun", false)
        setServiceFlag("stopRequested", false)
        stopKoin()
    }

    @Test
    fun stopFromExternalCapsuleDoesNotStartAnotherForegroundService() {
        val context = RecordingContext(RuntimeEnvironment.getApplication())

        ReadAloud.stop(context)

        assertEquals(
            TTSReadAloudService::class.java.name,
            context.stoppedService?.component?.className
        )
        assertEquals(0, context.foregroundStartCount)
        assertFalse(BaseReadAloudService.isRun)
        assertFalse(BaseReadAloudService.requestStop())
    }

    @Test
    fun controlCommandsWhileRunningDoNotStartForegroundService() {
        val context = RecordingContext(RuntimeEnvironment.getApplication())

        ReadAloud.pause(context)
        ReadAloud.resume(context)
        ReadAloud.prevParagraph(context)
        ReadAloud.nextParagraph(context)
        ReadAloud.upTtsSpeechRate(context)
        ReadAloud.setTimer(context, 15)
        ReadAloud.setTimerChapters(context, 3)

        assertEquals(0, context.foregroundStartCount)
        assertEquals(7, context.startedServices.size)
    }

    @Test
    fun systemDirectPlaybackNeverForcesIdlePreCacheServiceToHttp() {
        val gateway = GlobalContext.get().get<ReadAloudSettingsGateway>() as TestReadAloudSettingsGateway
        gateway.settings.value = ReadAloudSettings(ttsEngine = null, useMultiSpeaker = false)
        val previousHttpTts = ReadAloud.httpTTS
        val previousCoordinator = ReadAloud.preCacheCoordinator
        ReadAloud.httpTTS = null
        ReadAloud.preCacheCoordinator = null
        ReadAloudAudioStore.finishProgress()
        setServiceFlag("isRun", false)
        setServiceFlag("isAlive", true)
        setServiceFlag("isPreCacheOnly", true)
        val context = RecordingContext(RuntimeEnvironment.getApplication()) { intent ->
            if (intent.component?.className == HttpReadAloudService::class.java.name) {
                setServiceFlag("isAlive", false)
                setServiceFlag("isPreCacheOnly", false)
            }
        }
        try {
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(
                    book = Book(bookUrl = "https://system-direct.test/book", name = "系统直读"),
                    chapterIndex = 0,
                ),
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue(
                "应停掉旧的纯预缓存服务",
                context.stoppedServices.any {
                    it.component?.className == HttpReadAloudService::class.java.name
                },
            )
            assertTrue(
                "绝不能把无 httpTTS 的播放任务强塞给 HttpReadAloudService",
                context.startedServices.none {
                    it.component?.className == HttpReadAloudService::class.java.name
                },
            )
            val started = context.startedServices.last()
            assertEquals(TTSReadAloudService::class.java.name, started.component?.className)
            assertEquals(IntentAction.play, started.action)
            assertEquals(null, ReadAloud.httpTTS)
        } finally {
            ReadAloud.httpTTS = previousHttpTts
            ReadAloud.preCacheCoordinator = previousCoordinator
            ReadAloudAudioStore.finishProgress()
            setServiceFlag("isRun", false)
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
        }
    }

    @Test
    fun preCacheActiveSystemDirectPlayCancelsPreCacheAndStartsTtsWhenIdle() {
        val gateway = GlobalContext.get().get<ReadAloudSettingsGateway>() as TestReadAloudSettingsGateway
        gateway.settings.value = ReadAloudSettings(ttsEngine = null, useMultiSpeaker = false)
        val previousHttpTts = ReadAloud.httpTTS
        val previousCoordinator = ReadAloud.preCacheCoordinator
        ReadAloud.httpTTS = null
        ReadAloud.clearPendingSystemPlayRequest()
        ReadAloudAudioStore.finishProgress()
        val bookUrl = "https://system-direct.test/book"
        val coordinator = ChapterAudioPreCacheCoordinator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            loadChapterItems = { _, _ -> null },
            isCached = { false },
            synthesize = { Result.success(Unit) },
        )
        coordinator.prepareStart(bookUrl, 0)
        ReadAloud.preCacheCoordinator = coordinator
        setServiceFlag("isRun", false)
        setServiceFlag("isAlive", true)
        setServiceFlag("isPreCacheOnly", true)
        setServiceFlag("stopRequested", false)
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        try {
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(
                    book = Book(bookUrl = bookUrl, name = "系统直读"),
                    chapterIndex = 0,
                ),
                pageIndex = 1,
                startPos = 10,
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "仅预缓存活跃时应请求取消预缓存任务",
                context.startedServices.any { it.action == IntentAction.cancelPreCacheChapter },
            )
            assertTrue(
                "空闲回调前不得提前启动系统直读",
                context.startedServices.none {
                    it.component?.className == TTSReadAloudService::class.java.name
                },
            )
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(
                    book = Book(bookUrl = bookUrl, name = "系统直读"),
                    chapterIndex = 0,
                ),
                pageIndex = 2,
                startPos = 20,
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "空闲回调前仍不得提前启动系统直读",
                context.startedServices.none {
                    it.component?.className == TTSReadAloudService::class.java.name
                },
            )
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
            ReadAloud.consumePendingSystemPlayRequest(context)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val started = context.startedServices.last()
            assertEquals(TTSReadAloudService::class.java.name, started.component?.className)
            assertEquals(IntentAction.play, started.action)
            assertEquals(2, started.getIntExtra("pageIndex", -1))
            assertEquals(20, started.getIntExtra("startPos", -1))
            assertTrue(
                "绝不能把系统直读请求强塞给 HttpReadAloudService",
                context.startedServices.none {
                    it.component?.className == HttpReadAloudService::class.java.name &&
                        it.action == IntentAction.play
                },
            )
        } finally {
            ReadAloud.httpTTS = previousHttpTts
            ReadAloud.preCacheCoordinator = previousCoordinator
            ReadAloud.clearPendingSystemPlayRequest()
            ReadAloudAudioStore.finishProgress()
            setServiceFlag("isRun", false)
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
        }
    }

    @Test
    fun downloadActiveSystemDirectPlayKeepsDownloadAndStartsTtsWhenIdle() {
        val gateway = GlobalContext.get().get<ReadAloudSettingsGateway>() as TestReadAloudSettingsGateway
        gateway.settings.value = ReadAloudSettings(ttsEngine = null, useMultiSpeaker = false)
        val previousHttpTts = ReadAloud.httpTTS
        val previousCoordinator = ReadAloud.preCacheCoordinator
        ReadAloud.httpTTS = null
        ReadAloud.preCacheCoordinator = null
        ReadAloud.clearPendingSystemPlayRequest()
        val bookUrl = "https://system-direct.test/book"
        ReadAloudAudioStore.beginDownload(bookUrl, 2)
        setServiceFlag("isRun", true)
        setServiceFlag("isAlive", true)
        setServiceFlag("isPreCacheOnly", false)
        setServiceFlag("stopRequested", false)
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        try {
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(
                    book = Book(bookUrl = bookUrl, name = "系统直读"),
                    chapterIndex = 0,
                ),
                pageIndex = 4,
                startPos = 44,
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("离线下载不得被误杀", ReadAloudAudioStore.progress.value.running)
            assertTrue("不得停掉正在下载的 HttpReadAloudService", context.stoppedServices.isEmpty())
            assertTrue(
                "不得发送取消下载意图",
                context.startedServices.none {
                    it.action == IntentAction.cancelDownloadReadAloudAudio
                },
            )
            assertTrue(
                "空闲前不得提前启动系统直读",
                context.startedServices.none {
                    it.component?.className == TTSReadAloudService::class.java.name
                },
            )
            assertEquals(
                RuntimeEnvironment.getApplication()
                    .getString(R.string.t4_precache_downloading_pending_play),
                ShadowToast.getTextOfLatestToast(),
            )
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(
                    book = Book(bookUrl = bookUrl, name = "系统直读"),
                    chapterIndex = 0,
                ),
                pageIndex = 5,
                startPos = 55,
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            ReadAloudAudioStore.finishProgress()
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
            setServiceFlag("isRun", false)
            ReadAloud.consumePendingSystemPlayRequest(context)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val started = context.startedServices.last()
            assertEquals(TTSReadAloudService::class.java.name, started.component?.className)
            assertEquals(IntentAction.play, started.action)
            assertEquals(5, started.getIntExtra("pageIndex", -1))
            assertEquals(55, started.getIntExtra("startPos", -1))
            assertTrue(
                "绝不能把系统直读请求强塞给 HttpReadAloudService",
                context.startedServices.none {
                    it.component?.className == HttpReadAloudService::class.java.name &&
                        it.action == IntentAction.play
                },
            )
        } finally {
            ReadAloud.httpTTS = previousHttpTts
            ReadAloud.preCacheCoordinator = previousCoordinator
            ReadAloud.clearPendingSystemPlayRequest()
            ReadAloudAudioStore.finishProgress()
            setServiceFlag("isRun", false)
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
        }
    }

    @Test
    fun downloadActiveSystemDirectPlayDoesNotPolluteInFlightRouteUntilConsumed() {
        val gateway = GlobalContext.get().get<ReadAloudSettingsGateway>() as TestReadAloudSettingsGateway
        gateway.settings.value = ReadAloudSettings(ttsEngine = null, useMultiSpeaker = false)
        val previousHttpTts = ReadAloud.httpTTS
        val previousCoordinator = ReadAloud.preCacheCoordinator
        val previousRouteType = ReadAloud.coordinatorDefaultEngineType
        val previousRouteId = ReadAloud.coordinatorDefaultEngineId
        val previousRouteSpeaker = ReadAloud.coordinatorDefaultSpeakerId
        val previousSnapshot = ReadAloud.bookSession.state.value
        val bookA = Book(bookUrl = "https://download.test/book-a", name = "书A")
        val bookB = Book(bookUrl = "https://system-direct.test/book-b", name = "书B")
        val httpTtsA = HttpTTS(id = 42L, name = "书A下载源")
        ReadAloud.httpTTS = httpTtsA
        setCoordinatorRoute(ReadAloudVoice.ENGINE_HTTP, "42", "speaker-a")
        ReadAloud.bookSession.adopt(ReadAloudBookSession.Snapshot(book = bookA, chapterIndex = 0))
        ReadAloud.preCacheCoordinator = null
        ReadAloud.clearPendingSystemPlayRequest()
        ReadAloudAudioStore.beginDownload(bookA.bookUrl, 2)
        setServiceFlag("isRun", true)
        setServiceFlag("isAlive", true)
        setServiceFlag("isPreCacheOnly", false)
        setServiceFlag("stopRequested", false)
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        try {
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(book = bookB, chapterIndex = 0),
                pageIndex = 3,
                startPos = 33,
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            // 排队期间绝不 adopt 书 B，也不清空/改写书 A 的 httpTTS 与全局路由。
            assertEquals(bookA.bookUrl, ReadAloud.bookSession.book?.bookUrl)
            assertSame(httpTtsA, ReadAloud.httpTTS)
            assertEquals(ReadAloudVoice.ENGINE_HTTP, ReadAloud.coordinatorDefaultEngineType)
            assertEquals("42", ReadAloud.coordinatorDefaultEngineId)
            assertEquals("speaker-a", ReadAloud.coordinatorDefaultSpeakerId)
            assertTrue(
                "下载空闲前不得提前启动系统直读",
                context.startedServices.none {
                    it.component?.className == TTSReadAloudService::class.java.name
                },
            )
            // 服务销毁后消费待播请求，才切到书 B、提交路由并启动 TTSReadAloudService。
            ReadAloudAudioStore.finishProgress()
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
            setServiceFlag("isRun", false)
            ReadAloud.consumePendingSystemPlayRequest(context)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(bookB.bookUrl, ReadAloud.bookSession.book?.bookUrl)
            assertNull(ReadAloud.httpTTS)
            assertEquals(ReadAloudVoice.ENGINE_SYSTEM, ReadAloud.coordinatorDefaultEngineType)
            val started = context.startedServices.last()
            assertEquals(TTSReadAloudService::class.java.name, started.component?.className)
            assertEquals(IntentAction.play, started.action)
            assertEquals(3, started.getIntExtra("pageIndex", -1))
            assertEquals(33, started.getIntExtra("startPos", -1))
        } finally {
            ReadAloud.bookSession.adopt(previousSnapshot)
            setCoordinatorRoute(previousRouteType, previousRouteId, previousRouteSpeaker)
            ReadAloud.httpTTS = previousHttpTts
            ReadAloud.preCacheCoordinator = previousCoordinator
            ReadAloud.clearPendingSystemPlayRequest()
            ReadAloudAudioStore.finishProgress()
            setServiceFlag("isRun", false)
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
            setServiceFlag("stopRequested", false)
        }
    }

    @Test
    fun stopClearsPendingSystemDirectPlayRequest() {
        val gateway = GlobalContext.get().get<ReadAloudSettingsGateway>() as TestReadAloudSettingsGateway
        gateway.settings.value = ReadAloudSettings(ttsEngine = null, useMultiSpeaker = false)
        val previousHttpTts = ReadAloud.httpTTS
        val previousCoordinator = ReadAloud.preCacheCoordinator
        ReadAloud.httpTTS = null
        ReadAloud.preCacheCoordinator = null
        ReadAloud.clearPendingSystemPlayRequest()
        val bookUrl = "https://system-direct.test/book"
        ReadAloudAudioStore.beginDownload(bookUrl, 2)
        setServiceFlag("isRun", true)
        setServiceFlag("isAlive", true)
        setServiceFlag("isPreCacheOnly", false)
        setServiceFlag("stopRequested", false)
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        try {
            ReadAloud.playRequest(
                context,
                ReadAloudBookSession.Snapshot(
                    book = Book(bookUrl = bookUrl, name = "系统直读"),
                    chapterIndex = 0,
                ),
                pageIndex = 6,
                startPos = 66,
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            ReadAloud.stop(context)
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
            ReadAloud.consumePendingSystemPlayRequest(context)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "显式 stop() 后不得再自动拉起系统直读",
                context.startedServices.none {
                    it.component?.className == TTSReadAloudService::class.java.name
                },
            )
        } finally {
            ReadAloud.httpTTS = previousHttpTts
            ReadAloud.preCacheCoordinator = previousCoordinator
            ReadAloud.clearPendingSystemPlayRequest()
            ReadAloudAudioStore.finishProgress()
            setServiceFlag("isRun", false)
            setServiceFlag("isAlive", false)
            setServiceFlag("isPreCacheOnly", false)
            setServiceFlag("stopRequested", false)
        }
    }

    private fun setServiceFlag(name: String, value: Boolean) {
        BaseReadAloudService::class.java.getDeclaredField(name).apply {
            isAccessible = true
            setBoolean(null, value)
        }
    }

    private fun setCoordinatorRoute(type: String, id: String, speaker: String) {
        listOf(
            "coordinatorDefaultEngineType" to type,
            "coordinatorDefaultEngineId" to id,
            "coordinatorDefaultSpeakerId" to speaker,
        ).forEach { (name, value) ->
            ReadAloud::class.java.getDeclaredField(name).apply {
                isAccessible = true
                set(ReadAloud, value)
            }
        }
    }

    private class RecordingContext(
        base: Application,
        private val onStopService: (Intent) -> Unit = {},
    ) : ContextWrapper(base) {
        var stoppedService: Intent? = null
        val stoppedServices = mutableListOf<Intent>()
        var foregroundStartCount = 0
        val startedServices = mutableListOf<Intent>()

        override fun getApplicationContext(): Context = this

        override fun stopService(name: Intent): Boolean {
            stoppedService = name
            stoppedServices.add(name)
            onStopService(name)
            return true
        }

        override fun startService(service: Intent): ComponentName? {
            startedServices.add(service)
            return service.component
        }

        override fun startForegroundService(service: Intent): ComponentName? {
            foregroundStartCount++
            startedServices.add(service)
            return service.component
        }
    }

    private class TestReadAloudSettingsGateway : ReadAloudSettingsGateway {
        override val settings = MutableStateFlow(ReadAloudSettings())
        override val currentSettings get() = settings.value

        override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
            settings.value = transform(settings.value)
        }
    }
}

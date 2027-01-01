package io.legado.app.ui.book.readaloud.cloudtts

import android.app.Application
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import io.legado.app.domain.model.settings.ReadAloudSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import splitties.init.injectAsAppCtx

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CloudTtsViewModelPruneTest {

    @Before
    fun setUp() {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `observation never deletes fish voices or bindings and hides removed engine voices`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val fishEngine = fishEngine()
        val fishVoice = fishVoice()
        val orphan = ReadAloudVoice(
            id = "cloud-removed-orphan",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "removed-engine",
            speakerId = "old",
            displayName = "旧引擎孤儿",
        )
        val legacyProviderVoice = ReadAloudVoice(
            id = "cloud-legacy-mimo",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "legacy-mimo-engine",
            speakerId = "mimo-speaker",
            displayName = "旧 MiMo 音色",
        )
        val binding = binding(fishVoice)
        val voiceGateway = FakeVoiceGateway(
            voices = mutableMapOf(
                fishVoice.id to fishVoice,
                orphan.id to orphan,
                legacyProviderVoice.id to legacyProviderVoice,
            ),
            bindings = mutableMapOf((binding.subjectType to binding.subjectId) to binding),
        )
        val viewModel = CloudTtsViewModel(
            application = RuntimeEnvironment.getApplication(),
            engineGateway = FakeEngineGateway(MutableStateFlow(listOf(fishEngine))),
            voiceGateway = voiceGateway,
            readAloudSettingsGateway = FakeSettingsGateway(),
        )

        // 观察侧不得物理删除任何音色或单书绑定。
        assertTrue(voiceGateway.voices.containsKey(fishVoice.id))
        assertTrue(voiceGateway.voices.containsKey(orphan.id))
        assertTrue(voiceGateway.voices.containsKey(legacyProviderVoice.id))
        assertEquals(binding, voiceGateway.bindings[binding.subjectType to binding.subjectId])
        // 界面只暴露当前 Fish 引擎名下音色；旧引擎/旧供应商音色不暴露也不崩溃。
        assertTrue(viewModel.uiState.value.voices.any { it.id == fishVoice.id })
        assertFalse(viewModel.uiState.value.voices.any { it.id == orphan.id })
        assertFalse(viewModel.uiState.value.voices.any { it.id == legacyProviderVoice.id })
        assertTrue(viewModel.uiState.value.fishAudioVoiceIds.contains("voice-a"))
    }

    @Test
    fun `out of order empty engine snapshot does not delete fish voice or binding`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val fishEngine = fishEngine()
        val fishVoice = fishVoice()
        val binding = binding(fishVoice)
        val engineFlow = MutableStateFlow<List<CloudTtsEngine>>(emptyList())
        val voiceFlow = MutableStateFlow(listOf(fishVoice))
        val voiceGateway = FakeVoiceGateway(
            voices = mutableMapOf(fishVoice.id to fishVoice),
            bindings = mutableMapOf((binding.subjectType to binding.subjectId) to binding),
            voiceFlow = voiceFlow,
        )
        val viewModel = CloudTtsViewModel(
            application = RuntimeEnvironment.getApplication(),
            engineGateway = FakeEngineGateway(engineFlow),
            voiceGateway = voiceGateway,
            readAloudSettingsGateway = FakeSettingsGateway(),
        )

        // 先到空引擎快照 + 新 Fish 音色快照：不得误删音色或绑定。
        assertTrue(voiceGateway.voices.containsKey(fishVoice.id))
        assertEquals(binding, voiceGateway.bindings[binding.subjectType to binding.subjectId])
        assertTrue(viewModel.uiState.value.voices.none { it.id == fishVoice.id })

        // 引擎快照随后到达，音色与绑定仍完好并可正常展示。
        engineFlow.value = listOf(fishEngine)
        assertTrue(voiceGateway.voices.containsKey(fishVoice.id))
        assertEquals(binding, voiceGateway.bindings[binding.subjectType to binding.subjectId])
        assertTrue(viewModel.uiState.value.voices.any { it.id == fishVoice.id })
        assertTrue(viewModel.uiState.value.fishAudioVoiceIds.contains("voice-a"))
    }

    @Test
    fun `dao exposes only fish engine voices and excludes legacy provider system and http rows`() =
        runBlocking {
            val fixture = InMemoryAppDatabaseFixture(RuntimeEnvironment.getApplication())
            try {
                val db = fixture.database
                db.cloudTtsEngineDao.upsert(
                    CloudTtsEngineEntity(
                        id = "fish-1", name = "Fish", provider = "fish_audio",
                        createdAt = 1L, updatedAt = 1L,
                    ),
                )
                db.cloudTtsEngineDao.upsert(
                    CloudTtsEngineEntity(
                        id = "legacy-mimo", name = "MiMo", provider = "mimo",
                        createdAt = 1L, updatedAt = 1L,
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "fish-voice", engineType = "cloud_tts", engineId = "fish-1",
                        speakerId = "a", displayName = "Fish 音色",
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "legacy-provider", engineType = "cloud_tts", engineId = "legacy-mimo",
                        speakerId = "b", displayName = "旧供应商音色",
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "http-voice", engineType = "http", engineId = "old-http",
                        speakerId = "c", displayName = "旧 HTTP 音色",
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "system-voice", engineType = "system", engineId = "sys",
                        speakerId = "d", displayName = "旧系统音色",
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "excluded-fish", engineType = "cloud_tts", engineId = "fish-1",
                        speakerId = "e", displayName = "已排除 Fish 音色", excluded = true,
                    ),
                )
                db.readAloudVoiceDao.upsertVoice(
                    ReadAloudVoiceEntity(
                        id = "excluded-legacy", engineType = "cloud_tts", engineId = "legacy-mimo",
                        speakerId = "f", displayName = "已排除旧音色", excluded = true,
                    ),
                )

                // getVoices 含被排除的 Fish 音色（同步保留排除标记），但不含任何旧引擎/旧协议行。
                assertEquals(
                    setOf("fish-voice", "excluded-fish"),
                    db.readAloudVoiceDao.getVoices().map { it.id }.toSet(),
                )
                assertEquals(
                    listOf("fish-voice"),
                    db.readAloudVoiceDao.observeVoices().first().map { it.id },
                )
                assertEquals(
                    listOf("fish-voice"),
                    db.readAloudVoiceDao.getEnabledVoices().map { it.id },
                )
                assertEquals("fish-voice", db.readAloudVoiceDao.getVoice("fish-voice")?.id)
                assertNull(db.readAloudVoiceDao.getVoice("legacy-provider"))
                assertNull(db.readAloudVoiceDao.getVoice("http-voice"))
                assertNull(db.readAloudVoiceDao.getVoice("system-voice"))
                assertEquals("fish-1", db.readAloudVoiceDao.getVoice("excluded-fish")?.engineId)
                assertEquals(1, db.readAloudVoiceDao.countExcludedVoices())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `deleting book engine does not clear unrelated global default and cleans voices`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val app = RuntimeEnvironment.getApplication()
            val fixture = InMemoryAppDatabaseFixture(app)
            val engineA = fishEngine().copy(id = "fish-a", name = "Fish A")
            val engineB = fishEngine().copy(id = "fish-b", name = "Fish B")
            val voiceA = fishVoice().copy(
                id = "cloud-fish-a-va", engineId = "fish-a", speakerId = "va", displayName = "A",
            )
            val voiceB = fishVoice().copy(
                id = "cloud-fish-b-vb", engineId = "fish-b", speakerId = "vb", displayName = "B",
            )
            val bindingA = binding(voiceA).copy(
                bookUrl = "https://prune.test/book-a", subjectId = "narrator-a",
            )
            val bindingB = binding(voiceB).copy(
                bookUrl = "https://prune.test/book-b", subjectId = "narrator-b",
            )
            val selectionA = GSON.toJson(
                ReadAloudEngineSelection(
                    ReadAloudVoice.ENGINE_CLOUD, "fish-a", "va", "Fish A",
                ),
            )
            val selectionB = GSON.toJson(
                ReadAloudEngineSelection(
                    ReadAloudVoice.ENGINE_CLOUD, "fish-b", "vb", "Fish B",
                ),
            )
            val settingsGateway = FakeSettingsGateway(ReadAloudSettings(ttsEngine = selectionA))
            val voiceGateway = FakeVoiceGateway(
                voices = mutableMapOf(voiceA.id to voiceA, voiceB.id to voiceB),
                bindings = mutableMapOf(
                    (bindingA.subjectType to bindingA.subjectId) to bindingA,
                    (bindingB.subjectType to bindingB.subjectId) to bindingB,
                ),
            )
            val engineGateway = FakeEngineGateway(
                MutableStateFlow(listOf(engineA, engineB)),
                onDelete = { engineId -> voiceGateway.deleteCloudEngineVoices(engineId) },
            )
            val bookB = Book(bookUrl = bindingB.bookUrl, name = "Book B").apply {
                setTtsEngine(selectionB)
            }
            fixture.database.bookDao.insert(bookB)
            fixture.database.cloudTtsEngineDao.upsert(
                CloudTtsEngineEntity(
                    id = "fish-a", name = "Fish A", provider = "fish_audio",
                    createdAt = 1L, updatedAt = 1L,
                ),
            )
            fixture.database.cloudTtsEngineDao.upsert(
                CloudTtsEngineEntity(
                    id = "fish-b", name = "Fish B", provider = "fish_audio",
                    createdAt = 1L, updatedAt = 1L,
                ),
            )
            startKoin { modules(module { single<ReadAloudSettingsGateway> { settingsGateway } }) }
            try {
                val viewModel = CloudTtsViewModel(
                    application = app,
                    engineGateway = engineGateway,
                    voiceGateway = voiceGateway,
                    readAloudSettingsGateway = settingsGateway,
                )
                viewModel.onIntent(CloudTtsIntent.SetBookContext(bookB.bookUrl))
                awaitCondition {
                    viewModel.uiState.value.engines.any { it.id == "fish-b" && it.selected }
                }
                viewModel.onIntent(CloudTtsIntent.DeleteEngine("fish-b"))
                awaitCondition {
                    appDb.bookDao.getBook(bookB.bookUrl)?.getTtsEngine() == null &&
                        !voiceGateway.voices.containsKey(voiceB.id)
                }
                // 单书 B 被删只清 B；全局 A 必须保持不变。
                assertEquals(selectionA, settingsGateway.currentSettings.ttsEngine)
                assertNull(appDb.bookDao.getBook(bookB.bookUrl)?.getTtsEngine())
                assertTrue(voiceGateway.voices.containsKey(voiceA.id))
                assertFalse(voiceGateway.voices.containsKey(voiceB.id))
                assertTrue(voiceGateway.bindings.values.any { it.voiceId == voiceA.id })
                assertFalse(voiceGateway.bindings.values.any { it.voiceId == voiceB.id })
            } finally {
                stopKoin()
                fixture.close()
            }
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

    private fun fishEngine() = CloudTtsEngine(
        id = "fish-1",
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        model = CloudTtsFishAudio.FREE_MODEL,
    )

    private fun fishVoice() = ReadAloudVoice(
        id = "cloud-fish-1-voice-a",
        engineType = ReadAloudVoice.ENGINE_CLOUD,
        engineId = "fish-1",
        speakerId = "voice-a",
        displayName = "Fish 音色",
    )

    private fun binding(voice: ReadAloudVoice) = BookVoiceBinding(
        bookUrl = "https://prune.test/book",
        subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
        subjectId = "narrator",
        voiceId = voice.id,
    )

    private class FakeEngineGateway(
        private val engineFlow: MutableStateFlow<List<CloudTtsEngine>>,
        private val onDelete: suspend (String) -> Unit = {},
    ) : CloudTtsEngineGateway {
        override fun observeAll(): Flow<List<CloudTtsEngine>> = engineFlow
        override suspend fun getAll(): List<CloudTtsEngine> = engineFlow.value
        override suspend fun get(id: String): CloudTtsEngine? =
            engineFlow.value.firstOrNull { it.id == id }
        override suspend fun upsert(engine: CloudTtsEngine) = Unit
        override suspend fun delete(engine: CloudTtsEngine) {
            onDelete(engine.id)
            engineFlow.value = engineFlow.value.filterNot { it.id == engine.id }
        }
    }

    private class FakeVoiceGateway(
        val voices: MutableMap<String, ReadAloudVoice>,
        val bindings: MutableMap<Pair<String, String>, BookVoiceBinding>,
        private val voiceFlow: Flow<List<ReadAloudVoice>> = flowOf(voices.values.toList()),
    ) : ReadAloudVoiceGateway {
        override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
        override suspend fun countExcludedVoices(): Int = 0
        override fun observeVoices(): Flow<List<ReadAloudVoice>> = voiceFlow
        override suspend fun getVoices(): List<ReadAloudVoice> = voices.values.toList()
        override suspend fun getEnabledVoices(): List<ReadAloudVoice> = voices.values.toList()
        override suspend fun getVoice(id: String): ReadAloudVoice? = voices[id]
        override suspend fun upsertVoice(voice: ReadAloudVoice) { voices[voice.id] = voice }
        override suspend fun deleteVoice(voice: ReadAloudVoice) { voices.remove(voice.id) }
        override suspend fun deleteCloudEngineVoices(engineId: String) {
            val doomedIds = voices.values
                .filter { it.engineType == ReadAloudVoice.ENGINE_CLOUD && it.engineId == engineId }
                .mapTo(mutableSetOf()) { it.id }
            doomedIds.forEach { voices.remove(it) }
            bindings.values.removeAll { it.voiceId in doomedIds }
        }
        override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> =
            flowOf(bindings.values.filter { it.bookUrl == bookUrl })
        override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> =
            bindings.values.filter { it.bookUrl == bookUrl }
        override suspend fun getBinding(bookUrl: String, subjectType: String, subjectId: String) =
            bindings[subjectType to subjectId]?.takeIf { it.bookUrl == bookUrl }
        override suspend fun upsertBinding(binding: BookVoiceBinding) {
            bindings[binding.subjectType to binding.subjectId] = binding
        }
        override suspend fun deleteBinding(binding: BookVoiceBinding) {
            bindings.remove(binding.subjectType to binding.subjectId)
        }
    }

    private class FakeSettingsGateway(
        initial: ReadAloudSettings = ReadAloudSettings(),
    ) : ReadAloudSettingsGateway {
        override val settings = MutableStateFlow(initial)
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
            settings.value = transform(settings.value)
        }
    }
}

package io.legado.app.ui.book.readaloud.cloudtts

import io.legado.app.R
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.cast.BookCastStore
import io.legado.app.help.readaloud.playback.FishAudioError
import io.legado.app.help.readaloud.playback.FishAudioVoicePage
import io.legado.app.help.readaloud.playback.FishAudioVoiceQuery
import io.legado.app.ui.book.readaloud.casting.persistFishAudioVoiceAndLock
import io.legado.app.utils.GSON
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fish 在线音色浏览器的纯 JVM 逻辑单测：不依赖 Compose/Android/MediaPlayer，不引入 MockK。
 * 覆盖：筛选→查询参数映射、300ms 防抖与代际丢弃过期响应、未配置不发请求、
 * hasMore/MAX_VOICE_OFFSET 截断与 LoadMore 去重、错误分类、试听三态与停止生命周期、
 * 以及选用/入池合并 traitsJson 不丢画像字段。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FishAudioVoiceBrowserStateTest {

    private class FakePreviewPlayer : FishAudioPreviewPlayer {
        val played = mutableListOf<String>()
        var stopCount = 0
        var releaseCount = 0
        override var onStarted: (() -> Unit)? = null
        override var onCompleted: (() -> Unit)? = null
        override var onError: ((Throwable) -> Unit)? = null
        override fun play(url: String) {
            played += url
        }
        override fun stop() {
            stopCount++
        }
        override fun release() {
            releaseCount++
        }
    }

    private fun engine(apiKey: String = "fish-key") = CloudTtsEngine(
        id = "fish-engine",
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = CloudTtsFishAudio.DEFAULT_BASE_URL,
        apiKey = apiKey,
        model = CloudTtsFishAudio.FREE_MODEL,
    )

    private fun descriptor(
        id: String,
        name: String = "音色$id",
        sampleUrl: String? = "https://cdn.example.test/$id.mp3",
    ) = CloudTtsVoiceDescriptor(
        id = id,
        displayName = name,
        locale = "zh-CN",
        gender = "male",
        styles = listOf("[calm]"),
        sampleAudioUrl = sampleUrl,
        traitsJson = GSON.toJson(
            CloudTtsVoiceConfig(
                locale = "zh-CN",
                voiceGender = "male",
                ageBand = "youth",
                timbreTags = listOf("沉稳"),
                narratorScore = 85,
                sampleAudioUrl = sampleUrl,
            )
        ),
    )

    private fun page(
        query: FishAudioVoiceQuery,
        voices: List<CloudTtsVoiceDescriptor>,
        hasMore: Boolean,
    ) = FishAudioVoicePage(
        voices = voices,
        hasMore = hasMore,
        pageSize = query.pageSize,
        pageNumber = query.pageNumber,
    )

    @Test
    fun filterAndKeywordMapToQueryParameters() = runTest {
        val requests = mutableListOf<FishAudioVoiceQuery>()
        val controller = FishAudioVoiceBrowserController(
            scope = this,
            preview = FakePreviewPlayer(),
            mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            ioDispatcher = StandardTestDispatcher(testScheduler),
            pageSize = 20,
        ) { _, query ->
            requests += query
            page(query, listOf(descriptor("v-${query.pageNumber}")), hasMore = false)
        }
        controller.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
        advanceUntilIdle()
        assertEquals(1, requests.size)
        assertEquals(20, requests.last().pageSize)
        assertEquals(1, requests.last().pageNumber)
        assertEquals("zh", requests.last().language)

        // 匿名角色音筛选：language=zh & tag=character-voice，不再请求个人自建（self=true）。
        controller.onIntent(FishAudioVoiceBrowserIntent.SelectFilter(FishAudioVoiceFilter.Role))
        advanceUntilIdle()
        assertEquals("zh", requests.last().language)
        assertEquals("character-voice", requests.last().tag)
        assertFalse(requests.last().self)

        controller.onIntent(FishAudioVoiceBrowserIntent.QueryChanged("青松"))
        advanceUntilIdle()
        assertEquals("青松", requests.last().title)
        assertEquals("character-voice", requests.last().tag)
        assertFalse(requests.last().self)
        assertTrue(controller.state.value.items.none { it.fromMine })

        controller.onIntent(FishAudioVoiceBrowserIntent.SelectFilter(FishAudioVoiceFilter.Female))
        advanceUntilIdle()
        assertEquals("female", requests.last().tag)
        assertEquals("青松", requests.last().title)
        assertFalse(requests.last().self)
        assertTrue(controller.state.value.items.none { it.fromMine })

        controller.onIntent(FishAudioVoiceBrowserIntent.ClearFilters)
        advanceUntilIdle()
        assertEquals("", requests.last().title)
        assertEquals(FishAudioVoiceFilter.ChinesePopular, controller.state.value.filter)
    }

    @Test
    fun queryDebounceAndGenerationGuardDiscardStaleResponse() = runTest {
        val requests = mutableListOf<FishAudioVoiceQuery>()
        val staleGate = CompletableDeferred<FishAudioVoicePage>()
        val controller = FishAudioVoiceBrowserController(
            scope = this,
            preview = FakePreviewPlayer(),
            mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            ioDispatcher = StandardTestDispatcher(testScheduler),
            debounceMs = 300,
            pageSize = 10,
        ) { _, query ->
            requests += query
            when (query.title) {
                "old" -> withContext(NonCancellable) { staleGate.await() }
                "ab" -> page(query, listOf(descriptor("new-result")), hasMore = false)
                else -> page(query, listOf(descriptor("base")), hasMore = false)
            }
        }
        controller.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
        advanceUntilIdle()
        requests.clear()

        // 防抖：连续输入只发最后一次查询。
        controller.onIntent(FishAudioVoiceBrowserIntent.QueryChanged("a"))
        advanceTimeBy(100)
        controller.onIntent(FishAudioVoiceBrowserIntent.QueryChanged("ab"))
        advanceTimeBy(250)
        runCurrent()
        assertTrue(requests.isEmpty())
        advanceTimeBy(60)
        runCurrent()
        advanceUntilIdle()
        assertEquals(1, requests.size)
        assertEquals("ab", requests.single().title)
        assertEquals(listOf("new-result"), controller.state.value.items.map { it.id })

        // 过期响应：旧请求晚到也必须被代际校验丢弃。
        controller.onIntent(FishAudioVoiceBrowserIntent.QueryChanged("old"))
        advanceTimeBy(300)
        runCurrent()
        assertEquals("old", requests.last().title)
        controller.onIntent(FishAudioVoiceBrowserIntent.QueryChanged("ab"))
        advanceTimeBy(300)
        runCurrent()
        advanceUntilIdle()
        assertEquals(listOf("new-result"), controller.state.value.items.map { it.id })
        staleGate.complete(
            FishAudioVoicePage(
                voices = listOf(descriptor("stale-result")),
                hasMore = false,
                pageSize = 10,
                pageNumber = 1,
            )
        )
        advanceUntilIdle()
        assertEquals(listOf("new-result"), controller.state.value.items.map { it.id })
    }

    @Test
    fun anonymousSearchWorksWithoutApiKeyAndNeverReportsNotConfigured() = runTest {
        val sentEngines = mutableListOf<CloudTtsEngine>()
        val requests = mutableListOf<FishAudioVoiceQuery>()
        val controller = FishAudioVoiceBrowserController(
            scope = this,
            preview = FakePreviewPlayer(),
            mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            ioDispatcher = StandardTestDispatcher(testScheduler),
        ) { searchEngine, query ->
            sentEngines += searchEngine
            requests += query
            page(query, listOf(descriptor("v-public")), hasMore = false)
        }
        // 未配置引擎（engine=null）：匿名浏览 /model，不再被空 Key 拦截。
        controller.open(null, FishAudioVoiceBrowserMode.AddToPool)
        advanceUntilIdle()
        assertTrue(controller.state.value.visible)
        assertNull(controller.state.value.error)
        assertEquals(1, sentEngines.size)
        assertEquals("", sentEngines.single().apiKey)
        assertEquals(CloudTtsProviderType.FishAudio, sentEngines.single().provider)
        assertEquals(CloudTtsFishAudio.PUBLIC_MODEL_BASE_URL, sentEngines.single().baseUrl)
        assertEquals(listOf("v-public"), controller.state.value.items.map { it.id })

        // 空白 Key 的已配置引擎也走同一条匿名路径，不被拦截。
        controller.open(engine(apiKey = "   "), FishAudioVoiceBrowserMode.SelectAndLock)
        advanceUntilIdle()
        assertNull(controller.state.value.error)
        assertEquals(2, sentEngines.size)
        assertEquals("   ", sentEngines.last().apiKey)
        assertEquals(2, requests.size)
    }

    @Test
    fun anonymousSearchErrorsNeverMarkKeyInvalid() {
        assertFalse(fishAudioBrowserErrorMarksKeyInvalid(null))
        FishAudioVoiceErrorKind.entries.forEach { kind ->
            assertFalse("anonymous $kind must not mark key invalid", fishAudioBrowserErrorMarksKeyInvalid(kind))
        }
    }

    @Test
    fun anonymousCatalogAuthErrorsStayDecoupledFromGatewayKeyErrors() = runTest {
        // 真实网关鉴权错误保留密钥/配置检查引导。
        assertEquals(
            R.string.fish_tts_error_invalid_key,
            fishAudioErrorMessageRes(FishAudioVoiceErrorKind.InvalidApiKey),
        )
        assertEquals(
            R.string.fish_tts_error_permission_denied,
            fishAudioErrorMessageRes(FishAudioVoiceErrorKind.PermissionDenied),
        )
        assertTrue(
            fishAudioVoiceErrorIsGatewayAuth(
                FishAudioVoiceError(FishAudioVoiceErrorKind.InvalidApiKey)
            )
        )
        assertFalse(
            fishAudioVoiceErrorIsGatewayAuth(
                FishAudioVoiceError(
                    kind = FishAudioVoiceErrorKind.InvalidApiKey,
                    fromPublicCatalog = true,
                )
            )
        )
        // 匿名 /model 目录查询的 401/403 标记公共目录来源，绝不诱导改网关 Key。
        listOf(
            401 to FishAudioVoiceErrorKind.InvalidApiKey,
            403 to FishAudioVoiceErrorKind.PermissionDenied,
        ).forEach { (status, expected) ->
            val controller = FishAudioVoiceBrowserController(
                scope = this,
                preview = FakePreviewPlayer(),
                mainDispatcher = UnconfinedTestDispatcher(testScheduler),
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ) { _, _ -> throw FishAudioError.classify(status) }
            controller.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
            advanceUntilIdle()
            val error = controller.state.value.error
            assertNotNull(error)
            assertEquals(expected, error?.kind)
            assertTrue("HTTP $status must be anonymous catalog error", error!!.fromPublicCatalog)
            assertFalse(fishAudioVoiceErrorIsGatewayAuth(error))
            assertFalse(fishAudioBrowserErrorMarksKeyInvalid(error.kind))
        }
    }

    @Test
    fun manualVoiceIdValidationBuildsVoiceItem() {
        val valid = "0123456789abcdef0123456789abcdef"
        val item = buildManualFishAudioVoiceItem(" $valid ", "手动音色")
        assertNotNull(item)
        requireNotNull(item)
        assertEquals(valid, item.id)
        assertEquals("手动音色", item.displayName)
        assertEquals(valid, item.descriptor.id)
        assertEquals("手动音色", item.descriptor.displayName)
        assertTrue(item.descriptor.styles.isNotEmpty())

        // 未填名称时回退为音色 ID 本身。
        val unnamed = buildManualFishAudioVoiceItem(valid, "  ")
        assertNotNull(unnamed)
        assertEquals(valid, unnamed!!.displayName)

        // 长度不足、非十六进制、空串都拒绝。
        assertNull(buildManualFishAudioVoiceItem("short", "非法"))
        assertNull(buildManualFishAudioVoiceItem("z".repeat(32), "非法"))
        assertNull(buildManualFishAudioVoiceItem("", ""))
    }

    @Test
    fun loadMoreDeduplicatesAndRespectsHasMoreAndOffsetLimit() = runTest {
        val requests = mutableListOf<FishAudioVoiceQuery>()
        val controller = FishAudioVoiceBrowserController(
            scope = this,
            preview = FakePreviewPlayer(),
            mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            ioDispatcher = StandardTestDispatcher(testScheduler),
            pageSize = 10,
            maxVoiceOffset = 20,
        ) { _, query ->
            requests += query
            when (query.pageNumber) {
                1 -> page(
                    query,
                    (1..10).map { descriptor("v$it") },
                    hasMore = true,
                )
                else -> page(
                    query,
                    // 与第 1 页重复 v10，验证追加去重。
                    listOf(descriptor("v10")) + (11..20).map { descriptor("v$it") },
                    hasMore = true,
                )
            }
        }
        controller.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
        advanceUntilIdle()
        assertEquals(10, controller.state.value.items.size)
        assertTrue(controller.state.value.hasMore)

        controller.onIntent(FishAudioVoiceBrowserIntent.LoadMore)
        advanceUntilIdle()
        assertEquals(2, requests.size)
        assertEquals(2, requests.last().pageNumber)
        assertEquals(20, controller.state.value.items.size)
        assertEquals(20, controller.state.value.items.map { it.id }.toSet().size)
        // pageNumber(2) * pageSize(10) == maxVoiceOffset(20) -> 不再继续翻页。
        assertFalse(controller.state.value.hasMore)

        controller.onIntent(FishAudioVoiceBrowserIntent.LoadMore)
        advanceUntilIdle()
        assertEquals(2, requests.size)
    }

    @Test
    fun errorClassificationCoversFishStatusesAndNetwork() = runTest {
        val statusToKind = listOf(
            401 to FishAudioVoiceErrorKind.InvalidApiKey,
            402 to FishAudioVoiceErrorKind.InsufficientBalance,
            403 to FishAudioVoiceErrorKind.PermissionDenied,
            400 to FishAudioVoiceErrorKind.BadRequest,
            429 to FishAudioVoiceErrorKind.RateLimited,
            503 to FishAudioVoiceErrorKind.ServiceUnavailable,
        )
        statusToKind.forEach { (status, expected) ->
            val controller = FishAudioVoiceBrowserController(
                scope = this,
                preview = FakePreviewPlayer(),
                mainDispatcher = UnconfinedTestDispatcher(testScheduler),
                ioDispatcher = StandardTestDispatcher(testScheduler),
            ) { _, _ -> throw FishAudioError.classify(status) }
            controller.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
            advanceUntilIdle()
            assertEquals("HTTP $status", expected, controller.state.value.error?.kind)
        }

        val networkController = FishAudioVoiceBrowserController(
            scope = this,
            preview = FakePreviewPlayer(),
            mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            ioDispatcher = StandardTestDispatcher(testScheduler),
        ) { _, _ -> throw IOException("offline") }
        networkController.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
        advanceUntilIdle()
        assertEquals(FishAudioVoiceErrorKind.Network, networkController.state.value.error?.kind)

        val unknownController = FishAudioVoiceBrowserController(
            scope = this,
            preview = FakePreviewPlayer(),
            mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            ioDispatcher = StandardTestDispatcher(testScheduler),
        ) { _, _ -> throw IllegalStateException("boom") }
        unknownController.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
        advanceUntilIdle()
        assertEquals(FishAudioVoiceErrorKind.Unknown, unknownController.state.value.error?.kind)
    }

    @Test
    fun previewToggleCyclesThreeStatesAndStopsOnDismissAndRelease() = runTest {
        val preview = FakePreviewPlayer()
        val controller = FishAudioVoiceBrowserController(
            scope = this,
            preview = preview,
            mainDispatcher = UnconfinedTestDispatcher(testScheduler),
            ioDispatcher = StandardTestDispatcher(testScheduler),
        ) { _, query ->
            page(
                query,
                listOf(descriptor("v1"), descriptor("v2")),
                hasMore = false,
            )
        }
        controller.open(engine(), FishAudioVoiceBrowserMode.AddToPool)
        advanceUntilIdle()

        controller.onIntent(FishAudioVoiceBrowserIntent.TogglePreview("v1"))
        assertEquals("v1", controller.state.value.previewVoiceId)
        assertEquals(FishAudioPreviewState.Loading, controller.state.value.previewState)
        assertEquals(listOf("https://cdn.example.test/v1.mp3"), preview.played)

        preview.onStarted?.invoke()
        assertEquals(FishAudioPreviewState.Playing, controller.state.value.previewState)

        // 播放中再点同一条：切换为停止。
        val stopsBeforeToggle = preview.stopCount
        controller.onIntent(FishAudioVoiceBrowserIntent.TogglePreview("v1"))
        assertNull(controller.state.value.previewVoiceId)
        assertEquals(FishAudioPreviewState.Idle, controller.state.value.previewState)
        assertTrue(preview.stopCount > stopsBeforeToggle)

        // 点另一条：先 stop 再 play 新样本。
        controller.onIntent(FishAudioVoiceBrowserIntent.TogglePreview("v2"))
        assertEquals("v2", controller.state.value.previewVoiceId)
        assertEquals(FishAudioPreviewState.Loading, controller.state.value.previewState)
        assertEquals("https://cdn.example.test/v2.mp3", preview.played.last())
        preview.onCompleted?.invoke()
        assertEquals(FishAudioPreviewState.Idle, controller.state.value.previewState)
        assertNull(controller.state.value.previewVoiceId)

        controller.onIntent(FishAudioVoiceBrowserIntent.TogglePreview("v1"))
        preview.onStarted?.invoke()
        assertEquals(FishAudioPreviewState.Playing, controller.state.value.previewState)
        val stopsBeforeDismiss = preview.stopCount
        controller.dismiss()
        assertFalse(controller.state.value.visible)
        assertEquals(FishAudioPreviewState.Idle, controller.state.value.previewState)
        assertTrue(preview.stopCount > stopsBeforeDismiss)

        val stopsBeforeRelease = preview.stopCount
        controller.release()
        assertEquals(1, preview.releaseCount)
        assertTrue(preview.stopCount > stopsBeforeRelease)
    }

    private class FakeReadAloudVoiceGateway : ReadAloudVoiceGateway {
        val voices = linkedMapOf<String, ReadAloudVoice>()
        val bindings = linkedMapOf<Pair<String, String>, BookVoiceBinding>()
        var failBindingSubjectId: String? = null

        override suspend fun <T> withTransaction(block: suspend () -> T): T {
            val voiceSnapshot = voices.toMap()
            val bindingSnapshot = bindings.toMap()
            return try {
                block()
            } catch (error: Throwable) {
                voices.clear()
                voices.putAll(voiceSnapshot)
                bindings.clear()
                bindings.putAll(bindingSnapshot)
                throw error
            }
        }

        override suspend fun countExcludedVoices(): Int = 0
        override fun observeVoices(): Flow<List<ReadAloudVoice>> = flowOf(voices.values.toList())
        override suspend fun getVoices(): List<ReadAloudVoice> = voices.values.toList()
        override suspend fun getEnabledVoices(): List<ReadAloudVoice> = voices.values.toList()
        override suspend fun getVoice(id: String): ReadAloudVoice? = voices[id]
        override suspend fun upsertVoice(voice: ReadAloudVoice) { voices[voice.id] = voice }
        override suspend fun deleteVoice(voice: ReadAloudVoice) { voices.remove(voice.id) }
        override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> =
            flowOf(bindings.values.filter { it.bookUrl == bookUrl })

        override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> =
            bindings.values.filter { it.bookUrl == bookUrl }

        override suspend fun getBinding(
            bookUrl: String,
            subjectType: String,
            subjectId: String,
        ): BookVoiceBinding? =
            bindings[subjectType to subjectId]?.takeIf { it.bookUrl == bookUrl }

        override suspend fun upsertBinding(binding: BookVoiceBinding) {
            if (binding.subjectId == failBindingSubjectId) throw IOException("bind failed")
            bindings[binding.subjectType to binding.subjectId] = binding
        }

        override suspend fun deleteBinding(binding: BookVoiceBinding) {
            bindings.remove(binding.subjectType to binding.subjectId)
        }
    }

    private class RecordingCloudTtsEngineGateway : CloudTtsEngineGateway {
        val upserts = mutableListOf<CloudTtsEngine>()
        override fun observeAll(): Flow<List<CloudTtsEngine>> = flowOf(upserts.toList())
        override suspend fun getAll(): List<CloudTtsEngine> = upserts.toList()
        override suspend fun get(id: String): CloudTtsEngine? = upserts.lastOrNull { it.id == id }
        override suspend fun upsert(engine: CloudTtsEngine) { upserts += engine }
        override suspend fun delete(engine: CloudTtsEngine) {
            upserts.removeAll { it.id == engine.id }
        }
    }

    @Test
    fun newDescriptorPortraitOverridesOldPortraitAndKeepsManualInstructions() {
        val old = CloudTtsVoiceConfig(
            locale = "zh-TW",
            instructions = "慢一点",
            voiceGender = "female",
            ageBand = "youth",
            timbreTags = listOf("旧"),
            narratorScore = 30,
            sampleAudioUrl = "https://old.example.test/v.mp3",
            sampleRate = 24000,
        )
        val discovered = CloudTtsVoiceConfig(
            voiceGender = "male",
            ageBand = "middle",
            timbreTags = listOf("磁性", "沉稳"),
            narratorScore = 82,
            sampleAudioUrl = "https://new.example.test/v.mp3",
        )
        val merged = mergeCloudTtsVoiceConfig(
            base = old,
            discovered = discovered,
            discoveredGender = "male",
            discoveredSampleAudioUrl = "https://fallback.example.test/v.mp3",
        )
        assertEquals("zh-TW", merged.locale)
        assertEquals("慢一点", merged.instructions)
        assertEquals(24000, merged.sampleRate ?: 0)
        assertEquals("male", merged.voiceGender)
        assertEquals("middle", merged.ageBand)
        assertEquals(listOf("磁性", "沉稳"), merged.timbreTags)
        assertEquals(82, merged.narratorScore)
        assertEquals("https://new.example.test/v.mp3", merged.sampleAudioUrl)

        // 新 descriptor 缺失画像字段时才回退旧画像；手动编辑字段仍保留。
        val fallback = mergeCloudTtsVoiceConfig(
            base = old,
            discovered = CloudTtsVoiceConfig(),
            discoveredGender = "unknown",
        )
        assertEquals("female", fallback.voiceGender)
        assertEquals("youth", fallback.ageBand)
        assertEquals(listOf("旧"), fallback.timbreTags)
        assertEquals(30, fallback.narratorScore)
        assertEquals("https://old.example.test/v.mp3", fallback.sampleAudioUrl)
        assertEquals("慢一点", fallback.instructions)
    }

    @Test
    fun fishAudioLockAlignsCastRowAndCanonicalProfileIds() = runTest {
        val gateway = FakeReadAloudVoiceGateway()
        val bookUrl = "book-1"
        val profiles = listOf(
            BookCharacterProfile(id = "profile-1", bookUrl = bookUrl, name = "福顺")
        )
        val rows = mapOf(
            "cast-1" to BookCastStore.BookCharacterRow(
                id = "cast-1",
                name = "福顺",
                poolLabel = "",
                voiceId = "",
                voiceName = "",
                voiceEffect = "",
                sortOrder = 0,
                chapterCount = 0,
                lineCount = 0,
                bubbleRuleJson = "",
            )
        )
        val voiceId = persistFishAudioVoiceAndLock(
            voiceGateway = gateway,
            bookUrl = bookUrl,
            subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
            subjectId = "cast-1",
            engineId = "engine-1",
            descriptor = descriptor("fish-close-1"),
            profiles = profiles,
            rowsById = rows,
            now = 100L,
        )
        assertEquals(
            SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, "engine-1", "fish-close-1"),
            voiceId,
        )
        assertEquals(1, gateway.voices.size)
        listOf("cast-1", "profile-1").forEach { id ->
            val binding = gateway.bindings[BookVoiceBinding.SUBJECT_CHARACTER to id]
            assertEquals(voiceId, binding?.voiceId)
            assertTrue(binding?.locked == true)
            assertEquals(BookVoiceBinding.SOURCE_USER, binding?.source)
        }
    }

    @Test
    fun fishAudioLockRollsBackVoiceWhenBindingFails() = runTest {
        val gateway = FakeReadAloudVoiceGateway().apply { failBindingSubjectId = "profile-1" }
        val bookUrl = "book-1"
        val result = runCatching {
            persistFishAudioVoiceAndLock(
                voiceGateway = gateway,
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "cast-1",
                engineId = "engine-1",
                descriptor = descriptor("fish-close-1"),
                profiles = listOf(
                    BookCharacterProfile(id = "profile-1", bookUrl = bookUrl, name = "福顺")
                ),
                rowsById = mapOf(
                    "cast-1" to BookCastStore.BookCharacterRow(
                        id = "cast-1",
                        name = "福顺",
                        poolLabel = "",
                        voiceId = "",
                        voiceName = "",
                        voiceEffect = "",
                        sortOrder = 0,
                        chapterCount = 0,
                        lineCount = 0,
                        bubbleRuleJson = "",
                    )
                ),
                now = 100L,
            )
        }
        assertTrue(result.isFailure)
        assertTrue("绑定失败不能留下孤儿音色", gateway.voices.isEmpty())
        assertTrue("绑定失败不能留下半成品绑定", gateway.bindings.isEmpty())
    }

    @Test
    fun clearingApiKeyPersistsBlankKeyToEngineRepository() = runTest {
        val gateway = RecordingCloudTtsEngineGateway()
        val existing = engine(apiKey = "fish-old-key")
        val result = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existing,
            current = FishAudioQuickConfigUi(engineId = existing.id, apiKey = "", dirty = true),
            apiKeyInput = "",
            modelInput = CloudTtsFishAudio.FREE_MODEL,
            now = 1000L,
        )
        assertEquals("", result?.apiKey)
        assertEquals(existing.id, result?.id)
        assertEquals(1, gateway.upserts.size)
        assertEquals("", gateway.upserts.single().apiKey)
        assertEquals(existing.id, gateway.upserts.single().id)

        // 从未建过引擎且 Key 为空：不创建空引擎。
        val fresh = RecordingCloudTtsEngineGateway()
        assertNull(
            persistFishAudioEngineConfig(
                engineGateway = fresh,
                existing = null,
                current = FishAudioQuickConfigUi(),
                apiKeyInput = "   ",
                modelInput = CloudTtsFishAudio.FREE_MODEL,
            )
        )
        assertTrue(fresh.upserts.isEmpty())
    }

    @Test
    fun switchingGatewayOriginPersistsBlankKeyToNewGateway() = runTest {
        val gateway = RecordingCloudTtsEngineGateway()
        val gatewayA = "https://gw-a.example.com/v1"
        val gatewayB = "https://gw-b.example.com/v1"
        val existingA = engine(apiKey = "sk-a").copy(baseUrl = gatewayA)
        val boundState = FishAudioQuickConfigUi(
            engineId = existingA.id,
            apiKey = "sk-a",
            baseUrl = gatewayA,
            model = CloudTtsFishAudio.FREE_MODEL,
            status = FishAudioQuickStatus.Connected,
            statusFingerprint = fishAudioConfigFingerprint(
                "sk-a",
                CloudTtsFishAudio.FREE_MODEL,
                gatewayA,
            ),
        )

        // 网关 A → 网关 B（不同 origin）：草稿立即清空旧 Key，0ms 落盘，不把 A 的 Key 带给 B。
        val draftB = boundState.withBaseUrlForGateway(gatewayB)
        assertEquals("", draftB.apiKey)
        assertEquals(FishAudioQuickStatus.NotConfigured, draftB.status)
        assertEquals(0L, fishAudioSaveDelayMillis(draftB.apiKey))
        val savedB = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existingA,
            current = draftB,
            apiKeyInput = draftB.apiKey,
            modelInput = draftB.model,
            baseUrlInput = draftB.baseUrl,
            now = 1000L,
        )
        assertEquals(gatewayB, savedB?.baseUrl)
        assertEquals("", savedB?.apiKey)
        assertEquals(1, gateway.upserts.size)
        assertEquals(gatewayB, gateway.upserts.single().baseUrl)
        assertEquals("", gateway.upserts.single().apiKey)

        // 纵深防御：即便调用方把旧 Key 与新网关一起传入，也绝不把 A 的 Key 保存到 B。
        val forcedGateway = RecordingCloudTtsEngineGateway()
        val forced = persistFishAudioEngineConfig(
            engineGateway = forcedGateway,
            existing = existingA,
            current = draftB,
            apiKeyInput = "sk-a",
            modelInput = CloudTtsFishAudio.FREE_MODEL,
            baseUrlInput = gatewayB,
            now = 1000L,
        )
        assertEquals(gatewayB, forced?.baseUrl)
        assertEquals("", forced?.apiKey)
        assertEquals(1, forcedGateway.upserts.size)
        assertEquals("", forcedGateway.upserts.single().apiKey)

        // 同 origin 去/加 /v1：保留原 Key，正常保存。
        val sameOriginGateway = RecordingCloudTtsEngineGateway()
        val removedV1 = boundState.withBaseUrlForGateway("https://gw-a.example.com/")
        assertEquals("sk-a", removedV1.apiKey)
        val savedSameOrigin = persistFishAudioEngineConfig(
            engineGateway = sameOriginGateway,
            existing = existingA,
            current = removedV1,
            apiKeyInput = removedV1.apiKey,
            modelInput = removedV1.model,
            baseUrlInput = removedV1.baseUrl,
            now = 1000L,
        )
        assertEquals("https://gw-a.example.com/", savedSameOrigin?.baseUrl)
        assertEquals("sk-a", savedSameOrigin?.apiKey)
        assertEquals("sk-a", sameOriginGateway.upserts.single().apiKey)
    }

    @Test
    fun boundDraftKeyNeverPersistsToDifferentGateway() = runTest {
        val gateway = RecordingCloudTtsEngineGateway()
        val gatewayA = "https://gw-a.example.com/v1"
        val gatewayB = "https://gw-b.example.com/v1"
        val gatewayC = "https://gw-c.example.com/v1"
        val existingA = engine(apiKey = "sk-a").copy(baseUrl = gatewayA)
        val draftAtC = FishAudioQuickConfigUi(
            engineId = existingA.id,
            apiKey = "sk-b",
            apiKeyBoundOrigin = fishOriginOf(gatewayB),
            baseUrl = gatewayC,
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        // 未保存草稿里的 keyB 绑定的是 B；即使绕过编辑器更新直接保存/测试到 C，也必须被清空。
        val saved = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existingA,
            current = draftAtC,
            apiKeyInput = "sk-b",
            modelInput = CloudTtsFishAudio.FREE_MODEL,
            baseUrlInput = gatewayC,
            now = 1000L,
        )
        assertEquals(gatewayC, saved?.baseUrl)
        assertEquals("", saved?.apiKey)
        assertEquals(1, gateway.upserts.size)
        assertEquals("", gateway.upserts.single().apiKey)
        assertTrue(gateway.upserts.none { it.apiKey == "sk-b" })
    }

    @Test
    fun invalidIntermediateGatewayNeverErasesTrustedOriginBeforeGatewaySwitch() = runTest {
        val gateway = RecordingCloudTtsEngineGateway()
        val gatewayA = "https://gw-a.example.com/v1"
        val gatewayB = "https://gw-b.example.com/v1"
        val existingA = engine(apiKey = "sk-a").copy(baseUrl = gatewayA)
        var draft = FishAudioQuickConfigUi(
            engineId = existingA.id,
            apiKey = "sk-a",
            baseUrl = gatewayA,
            model = CloudTtsFishAudio.FREE_MODEL,
            status = FishAudioQuickStatus.Connected,
            statusFingerprint = fishAudioConfigFingerprint(
                "sk-a",
                CloudTtsFishAudio.FREE_MODEL,
                gatewayA,
            ),
        )

        // 有效网关 A + Key → 输入非空但不可解析的中间态 "https://"，等待 600ms 防抖到点。
        val previousA = if (fishAudioGatewayOrigin(draft.baseUrl) != null) {
            draft.baseUrl
        } else {
            existingA.baseUrl
        }
        draft = draft.withBaseUrlForGateway("https://", previousA)
        assertEquals("sk-a", draft.apiKey)
        val rejectedInvalid = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existingA,
            current = draft,
            apiKeyInput = draft.apiKey,
            modelInput = draft.model,
            baseUrlInput = draft.baseUrl,
            now = 1000L,
        )
        assertNull(rejectedInvalid)
        assertTrue("无效中间态不得落盘覆盖 A", gateway.upserts.isEmpty())
        assertEquals(gatewayA, existingA.baseUrl)
        assertEquals("", effectiveFishAudioGatewayKey("sk-a", existingA, "https://"))

        // 随后改 B：回退到 DB 里仍可信的 A，origin A != B 仍 100% 触发并自动清空旧 Key。
        val trustedFallback = if (fishAudioGatewayOrigin(draft.baseUrl) != null) {
            draft.baseUrl
        } else {
            existingA.baseUrl
        }
        val draftB = draft.withBaseUrlForGateway(gatewayB, trustedFallback)
        assertEquals("", draftB.apiKey)
        assertEquals(FishAudioQuickStatus.NotConfigured, draftB.status)
        assertNull(draftB.statusFingerprint)
        val savedB = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existingA,
            current = draftB,
            apiKeyInput = draftB.apiKey,
            modelInput = draftB.model,
            baseUrlInput = draftB.baseUrl,
            now = 2000L,
        )
        assertEquals(gatewayB, savedB?.baseUrl)
        assertEquals("", savedB?.apiKey)
        assertEquals(1, gateway.upserts.size)
        assertEquals(gatewayB, gateway.upserts.single().baseUrl)
        assertEquals("", gateway.upserts.single().apiKey)

        // 无效地址下显式清空 Key：保留 A 的可信地址，只清空 Key。
        val clearedKey = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existingA,
            current = draft.copy(apiKey = ""),
            apiKeyInput = "",
            modelInput = draft.model,
            baseUrlInput = "https://",
            now = 3000L,
        )
        assertEquals(gatewayA, clearedKey?.baseUrl)
        assertEquals("", clearedKey?.apiKey)
    }

    @Test
    fun fishEngineConfigNeverPersistsBlankBaseUrl() = runTest {
        val gateway = RecordingCloudTtsEngineGateway()
        assertNull(
            persistFishAudioEngineConfig(
                engineGateway = gateway,
                existing = null,
                current = FishAudioQuickConfigUi(),
                apiKeyInput = "sk-new",
                modelInput = CloudTtsFishAudio.FREE_MODEL,
                baseUrlInput = "   ",
            )
        )
        assertTrue("new engine with blank base url must not be persisted", gateway.upserts.isEmpty())

        val existing = engine(apiKey = "sk-old").copy(baseUrl = "https://gw.example.com/v1")
        val unchanged = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existing,
            current = FishAudioQuickConfigUi(
                engineId = existing.id,
                apiKey = existing.apiKey,
                model = existing.model,
                baseUrl = "",
            ),
            apiKeyInput = existing.apiKey,
            modelInput = existing.model,
            baseUrlInput = "   ",
        )
        assertEquals(existing.baseUrl, unchanged?.baseUrl)
        assertTrue("unchanged fallback must not rewrite engine", gateway.upserts.isEmpty())

        val cleared = persistFishAudioEngineConfig(
            engineGateway = gateway,
            existing = existing,
            current = FishAudioQuickConfigUi(
                engineId = existing.id,
                apiKey = "",
                model = existing.model,
                baseUrl = "",
            ),
            apiKeyInput = "",
            modelInput = existing.model,
            baseUrlInput = "   ",
        )
        assertEquals("", cleared?.apiKey)
        assertEquals(existing.baseUrl, cleared?.baseUrl)
        assertEquals(1, gateway.upserts.size)
        assertEquals(existing.baseUrl, gateway.upserts.single().baseUrl)

        // 清空网关地址后填写新 Key：绝不回填旧网关地址保存。
        assertNull(
            persistFishAudioEngineConfig(
                engineGateway = gateway,
                existing = existing,
                current = FishAudioQuickConfigUi(
                    engineId = existing.id,
                    apiKey = "sk-new",
                    model = existing.model,
                    baseUrl = "",
                ),
                apiKeyInput = "sk-new",
                modelInput = existing.model,
                baseUrlInput = "   ",
            )
        )
        // 清空网关地址后改模型：同样拒绝回填旧网关地址。
        assertNull(
            persistFishAudioEngineConfig(
                engineGateway = gateway,
                existing = existing,
                current = FishAudioQuickConfigUi(
                    engineId = existing.id,
                    apiKey = existing.apiKey,
                    model = CloudTtsFishAudio.PAID_MODEL,
                    baseUrl = "",
                ),
                apiKeyInput = existing.apiKey,
                modelInput = CloudTtsFishAudio.PAID_MODEL,
                baseUrlInput = "",
            )
        )
        // 清空网关地址时即使同时清空 Key，也不允许借机改写模型。
        assertNull(
            persistFishAudioEngineConfig(
                engineGateway = gateway,
                existing = existing,
                current = FishAudioQuickConfigUi(
                    engineId = existing.id,
                    apiKey = "",
                    model = CloudTtsFishAudio.PAID_MODEL,
                    baseUrl = "",
                ),
                apiKeyInput = "",
                modelInput = CloudTtsFishAudio.PAID_MODEL,
                baseUrlInput = "",
            )
        )
        assertEquals(1, gateway.upserts.size)
        assertTrue(gateway.upserts.none { it.apiKey == "sk-new" })
        assertEquals(existing.baseUrl, gateway.upserts.single().baseUrl)
    }

    @Test
    fun buildFishAudioVoicePreservesTraitsAndSampleAudioUrl() {
        val descriptor = descriptor("fish-voice-1")
        val voice = buildFishAudioReadAloudVoice(
            engineId = "engine-1",
            descriptor = descriptor,
            existing = null,
            now = 1234L,
        )
        assertEquals(
            SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, "engine-1", "fish-voice-1"),
            voice.id,
        )
        assertEquals(ReadAloudVoice.ENGINE_CLOUD, voice.engineType)
        assertEquals("engine-1", voice.engineId)
        assertEquals("fish-voice-1", voice.speakerId)
        assertEquals(ReadAloudVoice.MANAGED_BY_USER, voice.managedBy)
        assertEquals(1234L, voice.createdAt)
        assertEquals(1234L, voice.updatedAt)
        assertEquals(1L, voice.revision)
        val traits = GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
        assertEquals("male", traits.voiceGender)
        assertEquals("youth", traits.ageBand)
        assertEquals(listOf("沉稳"), traits.timbreTags)
        assertEquals(85, traits.narratorScore)
        assertEquals("https://cdn.example.test/fish-voice-1.mp3", traits.sampleAudioUrl)
        assertEquals("zh-CN", traits.locale)

        // 已存在的音色（用户改过 locale/instructions）合并时不得丢画像字段与 sampleAudioUrl。
        val existing = voice.copy(
            traitsJson = GSON.toJson(
                CloudTtsVoiceConfig(
                    locale = "zh-TW",
                    instructions = "慢一点",
                    voiceGender = "unknown",
                    sampleAudioUrl = "https://cdn.example.test/fish-voice-1.mp3",
                )
            ),
            emotionCatalogJson = "[]",
            createdAt = 99L,
            revision = 4L,
        )
        val descriptorWithoutPortrait = CloudTtsVoiceDescriptor(
            id = "fish-voice-1",
            displayName = "音色fish-voice-1",
            locale = "",
            gender = "male",
            sampleAudioUrl = null,
            traitsJson = GSON.toJson(
                CloudTtsVoiceConfig(
                    voiceGender = "male",
                    ageBand = "middle",
                    timbreTags = listOf("磁性"),
                    narratorScore = 70,
                )
            ),
        )
        val merged = buildFishAudioReadAloudVoice(
            engineId = "engine-1",
            descriptor = descriptorWithoutPortrait,
            existing = existing,
            now = 5678L,
        )
        assertEquals(99L, merged.createdAt)
        assertEquals(5L, merged.revision)
        assertEquals(5678L, merged.updatedAt)
        val mergedTraits = GSON.fromJson(merged.traitsJson, CloudTtsVoiceConfig::class.java)
        assertEquals("zh-TW", mergedTraits.locale)
        assertEquals("慢一点", mergedTraits.instructions)
        assertEquals("male", mergedTraits.voiceGender)
        assertEquals("middle", mergedTraits.ageBand)
        assertEquals(listOf("磁性"), mergedTraits.timbreTags)
        assertEquals(70, mergedTraits.narratorScore)
        assertEquals("https://cdn.example.test/fish-voice-1.mp3", mergedTraits.sampleAudioUrl)
    }

    @Test
    fun `fish connection test busy state is shared and non reentrant across cards`() {
        val fishEngine = engine(apiKey = "sk-a")
        val initial = CloudTtsUiState(
            fishAudio = FishAudioQuickConfigUi(
                engineId = fishEngine.id,
                apiKey = "sk-a",
                model = CloudTtsFishAudio.FREE_MODEL,
                status = FishAudioQuickStatus.Configured,
            )
        )

        val launch = initial.beginConnectionTest(fishEngine, fishGeneration = 1L)
        val busy = launch!!.state
        assertTrue(busy.testing)
        assertTrue(busy.fishAudio.testing)
        // 旧引擎卡入口与快捷卡入口共用忙态：测试期间都不可重入。
        assertNull(busy.beginConnectionTest(fishEngine, fishGeneration = 2L))
        assertNull(busy.beginFishConnectionTest(fishEngine.baseUrl, fishGeneration = 2L))

        val finished = busy.finishConnectionTest()
        assertFalse(finished.testing)
        assertFalse(finished.fishAudio.testing)
    }

    @Test
    fun `stale fish connection test result keeps newer draft and never marks it connected`() {
        val fishEngine = engine(apiKey = "sk-a")
        val startState = CloudTtsUiState(
            fishAudio = FishAudioQuickConfigUi(
                engineId = fishEngine.id,
                apiKey = "sk-a",
                model = CloudTtsFishAudio.FREE_MODEL,
                status = FishAudioQuickStatus.Configured,
            )
        )
        val launch = startState.beginConnectionTest(fishEngine, fishGeneration = 1L)!!
        val snapshot = launch.fishSnapshot!!

        // 测试 A（Key A / model A）返回前用户改输入 B（Key B / model B）。
        val edited = launch.state.fishAudio
            .withApiKey("sk-b")
            .withModel(CloudTtsFishAudio.PAID_MODEL)

        // A 返回时即使代际未推进，指纹不一致也不能覆盖 B 或把 B 错标为已连接。
        val appliedSameGeneration = edited.applyConnectionTestResult(
            snapshot = snapshot,
            currentGeneration = 1L,
            engine = fishEngine,
            currentBaseUrl = fishEngine.baseUrl,
            success = true,
        )
        assertEquals("sk-b", appliedSameGeneration.apiKey)
        assertEquals(CloudTtsFishAudio.PAID_MODEL, appliedSameGeneration.model)
        assertEquals(FishAudioQuickStatus.Configured, appliedSameGeneration.status)
        assertNull(appliedSameGeneration.statusFingerprint)

        // 请求代际过期同样丢弃：失败结果也不得把 B 标成密钥异常。
        val appliedStaleGeneration = edited.applyConnectionTestResult(
            snapshot = snapshot,
            currentGeneration = 2L,
            engine = fishEngine,
            currentBaseUrl = fishEngine.baseUrl,
            success = false,
            invalidKey = true,
        )
        assertEquals("sk-b", appliedStaleGeneration.apiKey)
        assertEquals(CloudTtsFishAudio.PAID_MODEL, appliedStaleGeneration.model)
        assertEquals(FishAudioQuickStatus.Configured, appliedStaleGeneration.status)
        assertNull(appliedStaleGeneration.statusFingerprint)

        // baseUrl 变化同样视为配置已被改写。
        val changedBaseUrl = launch.state.fishAudio.applyConnectionTestResult(
            snapshot = snapshot,
            currentGeneration = 1L,
            engine = fishEngine,
            currentBaseUrl = "https://other.example.test",
            success = true,
        )
        assertEquals(FishAudioQuickStatus.Configured, changedBaseUrl.status)

        // 配置未变时正常写回已连接。
        val fresh = launch.state.fishAudio.applyConnectionTestResult(
            snapshot = snapshot,
            currentGeneration = 1L,
            engine = fishEngine,
            currentBaseUrl = fishEngine.baseUrl,
            success = true,
        )
        assertEquals(FishAudioQuickStatus.Connected, fresh.status)
    }
}

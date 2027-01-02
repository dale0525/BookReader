package io.legado.app.ui.book.readaloud.global

import android.app.Application
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.GlobalVoiceBindingEntity
import io.legado.app.data.repository.ReadAloudVoiceRepository
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class GlobalDefaultCastingViewModelTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private lateinit var settingsGateway: FakeGlobalSettingsGateway
    private lateinit var voiceGateway: ReadAloudVoiceRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        Dispatchers.setMain(StandardTestDispatcher())
        fixture = InMemoryAppDatabaseFixture(app)
        kotlinx.coroutines.runBlocking {
            fixture.database.cloudTtsEngineDao.upsert(
                CloudTtsEngineEntity(id = "fish-test", name = "Fish Test", provider = "fish_audio")
            )
        }
        settingsGateway = FakeGlobalSettingsGateway()
        voiceGateway = ReadAloudVoiceRepository(
            dao = db.readAloudVoiceDao,
            database = db,
            settingsGateway = settingsGateway,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        fixture.close()
    }

    private suspend fun seedVoice(
        id: String,
        speakerId: String,
        displayName: String,
    ): ReadAloudVoice {
        val voice = ReadAloudVoice(
            id = id,
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "fish-test",
            speakerId = speakerId,
            displayName = displayName,
            enabled = true,
            available = true,
        )
        voiceGateway.upsertVoice(voice)
        return voice
    }

    private suspend fun kotlinx.coroutines.test.TestScope.waitUntil(
        condition: suspend () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 8000L
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) error("Timed out waiting for condition")
            Thread.sleep(20)
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun `four global slots write T3 subject key pairs and clear single slot`() = runTest {
        val vMale = seedVoice("voice-male", "spk-male", "通用男声甲")
        val vFemale = seedVoice("voice-female", "spk-female", "通用女声乙")
        val vUnknown = seedVoice("voice-unknown", "spk-unknown", "未知角色兜底丙")
        val vm = GlobalDefaultCastingViewModel(settingsGateway, voiceGateway)
        val scheduler = testScheduler

        waitUntil { !vm.uiState.value.isLoading }
        scheduler.advanceUntilIdle()
        assertEquals(4, vm.uiState.value.slots.size)
        assertEquals(
            GlobalDefaultCastingSubjects,
            vm.uiState.value.slots.map { it.subject },
        )

        vm.onIntent(
            GlobalDefaultCastingIntent.SetSlotVoice(
                GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                vMale.id,
            )
        )
        vm.onIntent(
            GlobalDefaultCastingIntent.SetSlotVoice(
                GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                vFemale.id,
            )
        )
        vm.onIntent(
            GlobalDefaultCastingIntent.SetSlotVoice(
                GlobalVoiceBinding.SUBJECT_UNKNOWN,
                vUnknown.id,
            )
        )
        scheduler.advanceUntilIdle()
        waitUntil {
            vm.uiState.value.slots.count { it.hasBinding } == 3
        }

        // 严格沿用 T3 (subject, subject) 键名
        val stored = db.readAloudVoiceDao.getGlobalBindings()
        assertEquals(3, stored.size)
        assertEquals(
            setOf("unknown_male", "unknown_female", "unknown"),
            stored.mapTo(HashSet()) { it.subjectType },
        )
        stored.forEach { entity: GlobalVoiceBindingEntity ->
            assertEquals(entity.subjectType, entity.subjectId)
        }
        assertEquals(vMale.id, voiceGateway.getGlobalBinding("unknown_male", "unknown_male")?.voiceId)
        assertEquals(vFemale.id, voiceGateway.getGlobalBinding("unknown_female", "unknown_female")?.voiceId)
        assertEquals(vUnknown.id, voiceGateway.getGlobalBinding("unknown", "unknown")?.voiceId)

        // 清除单个通用槽位不影响其它槽位
        vm.onIntent(
            GlobalDefaultCastingIntent.ClearSlotVoice(
                GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE
            )
        )
        scheduler.advanceUntilIdle()
        waitUntil {
            vm.uiState.value.slots.first { it.subject == "unknown_male" }.hasBinding.not()
        }
        assertNull(voiceGateway.getGlobalBinding("unknown_male", "unknown_male"))
        assertEquals(vFemale.id, voiceGateway.getGlobalBinding("unknown_female", "unknown_female")?.voiceId)
        assertEquals(vUnknown.id, voiceGateway.getGlobalBinding("unknown", "unknown")?.voiceId)
    }

    @Test
    fun `default narrator and global ttsEngine stay bidirectionally synchronized`() = runTest {
        val v1 = seedVoice("voice-n1", "spk-n1", "默认旁白甲")
        val v2 = seedVoice("voice-n2", "spk-n2", "默认旁白乙")
        val vm = GlobalDefaultCastingViewModel(settingsGateway, voiceGateway)
        val scheduler = testScheduler

        waitUntil { !vm.uiState.value.isLoading }
        scheduler.advanceUntilIdle()
        assertFalse(vm.uiState.value.slots.first { it.subject == "narrator" }.hasBinding)

        // 方向 1：全局默认人物配音页改默认旁白 -> 全局 ttsEngine 同步更新
        vm.onIntent(
            GlobalDefaultCastingIntent.OpenPicker(GlobalVoiceBinding.SUBJECT_NARRATOR)
        )
        scheduler.advanceUntilIdle()
        assertEquals("narrator", vm.uiState.value.editingSubject)
        vm.onIntent(
            GlobalDefaultCastingIntent.SetSlotVoice("narrator", v1.id)
        )
        scheduler.advanceUntilIdle()
        waitUntil {
            vm.uiState.value.slots.first { it.subject == "narrator" }.voiceId == v1.id
        }
        val ttsEngineAfterPick = settingsGateway.currentSettings.ttsEngine
        assertNotNull(ttsEngineAfterPick)
        val sel1 = GSON.fromJson(ttsEngineAfterPick, ReadAloudEngineSelection::class.java)
        assertEquals(v1.speakerId, sel1.speakerId)
        assertEquals(v1.id, voiceGateway.getGlobalBinding("narrator", "narrator")?.voiceId)
        assertNull(vm.uiState.value.editingSubject)

        // 方向 2：外部（全局朗读设置）改 ttsEngine -> 默认旁白槽位即时一致反映
        val externalJson = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = v2.engineType,
                engineId = v2.engineId,
                speakerId = v2.speakerId,
                displayName = v2.displayName,
            )
        )
        settingsGateway.update { it.copy(ttsEngine = externalJson) }
        scheduler.advanceUntilIdle()
        waitUntil {
            vm.uiState.value.slots.first { it.subject == "narrator" }.voiceId == v2.id
        }
        assertEquals(
            "默认旁白乙",
            vm.uiState.value.slots.first { it.subject == "narrator" }.voiceName,
        )
        assertEquals(v2.id, voiceGateway.getGlobalBinding("narrator", "narrator")?.voiceId)

        // 外部清空 ttsEngine -> 全局默认旁白同步清空
        settingsGateway.update { it.copy(ttsEngine = null) }
        scheduler.advanceUntilIdle()
        waitUntil {
            !vm.uiState.value.slots.first { it.subject == "narrator" }.hasBinding
        }
        assertNull(voiceGateway.getGlobalBinding("narrator", "narrator"))
    }

    @Test
    fun `AddAndSelectFishVoice commits atomically and rolls back voice on binding failure`() = runTest {
        val vm = GlobalDefaultCastingViewModel(settingsGateway, voiceGateway)
        waitUntil { !vm.uiState.value.isLoading }
        val descriptor = CloudTtsVoiceDescriptor(id = "spk-fish-ok", displayName = "在线男声一号")
        vm.onIntent(
            GlobalDefaultCastingIntent.AddAndSelectFishVoice(
                subject = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                engineId = "fish-test",
                descriptor = descriptor,
            )
        )
        waitUntil {
            vm.uiState.value.slots.first { it.subject == GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE }.hasBinding
        }
        val maleSlot = vm.uiState.value.slots.first { it.subject == GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE }
        assertEquals("在线男声一号", maleSlot.voiceName)
        assertEquals(voiceGateway.getVoice(maleSlot.voiceId)?.speakerId, "spk-fish-ok")
        assertEquals(
            maleSlot.voiceId,
            voiceGateway.getGlobalBinding("unknown_male", "unknown_male")?.voiceId,
        )

        // 绑定失败时同事务回滚新插入的 Fish 音色，不留孤儿音色
        val failingGateway = object : ReadAloudVoiceGateway by voiceGateway {
            override suspend fun upsertGlobalBinding(binding: GlobalVoiceBinding) {
                throw IllegalStateException("模拟全局绑定写入失败")
            }
        }
        val failVm = GlobalDefaultCastingViewModel(settingsGateway, failingGateway)
        val toasts = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            failVm.effects.collect { effect ->
            if (effect is GlobalDefaultCastingEffect.ShowToast) toasts += effect.message
        }
        }
        waitUntil { !failVm.uiState.value.isLoading }
        val failDescriptor = CloudTtsVoiceDescriptor(id = "spk-fish-orphan", displayName = "孤儿候选音色")
        val expectedId = io.legado.app.domain.model.readaloud.SpeechIdentity.voiceId(
            ReadAloudVoice.ENGINE_CLOUD, "fish-test", failDescriptor.id,
        )
        failVm.onIntent(
            GlobalDefaultCastingIntent.AddAndSelectFishVoice(
                subject = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                engineId = "fish-test",
                descriptor = failDescriptor,
            )
        )
        waitUntil { toasts.contains("模拟全局绑定写入失败") }
        assertNull(voiceGateway.getVoice(expectedId))
        assertNull(voiceGateway.getGlobalBinding("unknown_female", "unknown_female"))
    }

    @Test
    fun `ttsEngine pointing to disabled or deleted voice reports unavailable and keeps name`() = runTest {
        val v = seedVoice("voice-del", "spk-del", "即将失效的旁白")
        val json = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = v.engineType,
                engineId = v.engineId,
                speakerId = v.speakerId,
                displayName = v.displayName,
            )
        )
        settingsGateway.update { it.copy(ttsEngine = json) }
        val vm = GlobalDefaultCastingViewModel(settingsGateway, voiceGateway)
        waitUntil {
            vm.uiState.value.slots.firstOrNull { it.subject == "narrator" }?.voiceId == v.id
        }
        assertTrue(vm.uiState.value.slots.first { it.subject == "narrator" }.voiceAvailable)

        // 禁用音色：ttsEngine 仍能解析到 displayName，但标记不可用
        voiceGateway.upsertVoice(v.copy(enabled = false))
        waitUntil {
            val s = vm.uiState.value.slots.first { it.subject == "narrator" }
            s.hasBinding && !s.voiceAvailable
        }
        assertEquals("即将失效的旁白", vm.uiState.value.slots.first { it.subject == "narrator" }.voiceName)

        // 删除音色：仍按 ttsEngine 显示已覆盖名但标不可用，不回退旧 narrator 绑定
        voiceGateway.deleteVoice(v)
        waitUntil {
            val s = vm.uiState.value.slots.first { it.subject == "narrator" }
            s.hasBinding && s.voiceId.isEmpty()
        }
        val slot = vm.uiState.value.slots.first { it.subject == "narrator" }
        assertTrue(slot.hasBinding)
        assertFalse(slot.voiceAvailable)
        assertEquals("即将失效的旁白", slot.voiceName)
    }

    @Test
    fun `clearSlotVoice refuses narrator and preserves ttsEngine`() = runTest {
        val v = seedVoice("voice-n-keep", "spk-n-keep", "保留旁白")
        val vm = GlobalDefaultCastingViewModel(settingsGateway, voiceGateway)
        waitUntil { !vm.uiState.value.isLoading }
        vm.onIntent(GlobalDefaultCastingIntent.SetSlotVoice("narrator", v.id))
        waitUntil {
            vm.uiState.value.slots.first { it.subject == "narrator" }.voiceId == v.id
        }
        val ttsEngineBefore = settingsGateway.currentSettings.ttsEngine
        assertNotNull(ttsEngineBefore)

        vm.onIntent(GlobalDefaultCastingIntent.ClearSlotVoice("narrator"))
        testScheduler.advanceUntilIdle()
        assertEquals(ttsEngineBefore, settingsGateway.currentSettings.ttsEngine)
        assertTrue(vm.uiState.value.slots.first { it.subject == "narrator" }.hasBinding)
        assertNotNull(voiceGateway.getGlobalBinding("narrator", "narrator"))
    }

    @Test
    fun `CancellationException in fish voice binding propagates without error toast`() = runTest {
        val cancelHit = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cancellingGateway = object : ReadAloudVoiceGateway by voiceGateway {
            override suspend fun upsertGlobalBinding(binding: GlobalVoiceBinding) {
                if (binding.subjectType == GlobalVoiceBinding.SUBJECT_UNKNOWN) {
                    cancelHit.complete(Unit)
                    throw CancellationException("模拟取消写入")
                }
                voiceGateway.upsertGlobalBinding(binding)
            }
        }
        val vm = GlobalDefaultCastingViewModel(settingsGateway, cancellingGateway)
        val toasts = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.effects.collect { effect ->
            if (effect is GlobalDefaultCastingEffect.ShowToast) toasts += effect.message
        }
        }
        waitUntil { !vm.uiState.value.isLoading }
        val descriptor = CloudTtsVoiceDescriptor(id = "spk-cancel-fish", displayName = "取消音色")
        vm.onIntent(
            GlobalDefaultCastingIntent.AddAndSelectFishVoice(
                subject = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                engineId = "fish-test",
                descriptor = descriptor,
            )
        )
        testScheduler.advanceUntilIdle()
        // CancellationException 原样抛出走协程取消路径，不转成普通错误弹 toast
        waitUntil { cancelHit.isCompleted }
        testScheduler.advanceUntilIdle()
        assertTrue(toasts.isEmpty())

        // 取消只取消当次写协程，VM 其余写入仍正常
        val v = seedVoice("voice-after-cancel", "spk-after-cancel", "取消后可用音色")
        vm.onIntent(
            GlobalDefaultCastingIntent.SetSlotVoice(
                GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                v.id,
            )
        )
        waitUntil {
            vm.uiState.value.slots.first { it.subject == "unknown_male" }.voiceId == v.id
        }
    }
}

private class FakeGlobalSettingsGateway : ReadAloudSettingsGateway {
    private val state = MutableStateFlow(ReadAloudSettings())
    override val currentSettings: ReadAloudSettings get() = state.value
    override val settings: Flow<ReadAloudSettings> = state
    override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
        state.value = transform(state.value)
    }
}

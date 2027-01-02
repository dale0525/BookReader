package io.legado.app.ui.book.readaloud.casting

import android.app.Application
import io.legado.app.R
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.repository.BookKnowledgeRepository
import io.legado.app.data.repository.ReadAloudVoiceRepository
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.usecase.MergeBookCharactersResult
import io.legado.app.domain.usecase.MergeBookCharactersUseCase
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import org.junit.Assert.fail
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
class BookVoiceCastingInheritanceMergeViewModelTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private val bookUrl = "book://t4b-casting-vm"
    private lateinit var bookKnowledgeGateway: BookKnowledgeRepository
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
        bookKnowledgeGateway = BookKnowledgeRepository(db.bookKnowledgeDao, db)
        voiceGateway = ReadAloudVoiceRepository(db.readAloudVoiceDao, db)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        fixture.close()
    }

    private suspend fun seedVoice(id: String, name: String): ReadAloudVoice {
        val voice = ReadAloudVoice(
            id = id,
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "fish-test",
            speakerId = "spk-$id",
            displayName = name,
            enabled = true,
            available = true,
        )
        voiceGateway.upsertVoice(voice)
        return voice
    }

    private suspend fun seedCharacter(id: String, name: String) {
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(id = id, bookUrl = bookUrl, name = name),
        )
        db.castCharacterDao.insertIgnore(
            CastCharacter(id = id, bookUrl = bookUrl, name = name, poolLabel = "", voiceId = ""),
        )
    }

    private suspend fun TestScope.waitUntil(condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8000L
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) error("Timed out waiting for condition")
            Thread.sleep(20)
            testScheduler.advanceUntilIdle()
        }
    }

    private fun TestScope.collectToasts(vm: BookVoiceCastingViewModel): MutableList<String> {
        val toasts = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.effects.collect { effect ->
                if (effect is BookVoiceCastingEffect.ShowToast) toasts += effect.message
            }
        }
        testScheduler.advanceUntilIdle()
        return toasts
    }

    @Test
    fun `special slots distinguish follow global and override and restore follow global`() = runTest {
        val globalVoice = seedVoice("gv-1", "全局男声默认")
        val bookVoice = seedVoice("bv-1", "本书覆盖男声")
        val globalNarrator = seedVoice("gv-n", "全局旁白音色")
        val bookNarrator = seedVoice("bv-n", "本书旁白音色")
        voiceGateway.upsertGlobalBinding(
            GlobalVoiceBinding("unknown_male", "unknown_male", globalVoice.id),
        )
        voiceGateway.upsertGlobalBinding(
            GlobalVoiceBinding("narrator", "narrator", globalNarrator.id),
        )

        val vm = BookVoiceCastingViewModel(
            bookUrl = bookUrl,
            bookKnowledgeGateway = bookKnowledgeGateway,
            voiceGateway = voiceGateway,
        )
        waitUntil { !vm.uiState.value.isLoading }

        // 未覆盖：跟随全局，并展示全局默认音色名
        val maleFollow = vm.uiState.value.items.first { it.subjectId == "unknown_male" }
        assertFalse(maleFollow.hasBinding)
        assertEquals("全局男声默认", maleFollow.globalVoiceName)

        // 单书覆盖通用槽位
        vm.onIntent(BookVoiceCastingIntent.SetSlotVoice("unknown_male", bookVoice.id))
        testScheduler.advanceUntilIdle()
        waitUntil {
            vm.uiState.value.items.first { it.subjectId == "unknown_male" }.hasBinding
        }
        assertEquals(
            "本书覆盖男声",
            vm.uiState.value.items.first { it.subjectId == "unknown_male" }.voiceName,
        )
        assertNotNull(voiceGateway.getBinding(bookUrl, "unknown_male", "unknown_male"))

        // 恢复跟随全局：移除单书覆盖记录，回落显示全局音色
        vm.onIntent(BookVoiceCastingIntent.RestoreFollowGlobal("unknown_male", "unknown_male"))
        waitUntil {
            !vm.uiState.value.items.first { it.subjectId == "unknown_male" }.hasBinding
        }
        assertNull(voiceGateway.getBinding(bookUrl, "unknown_male", "unknown_male"))
        assertEquals(
            "全局男声默认",
            vm.uiState.value.items.first { it.subjectId == "unknown_male" }.globalVoiceName,
        )

        // 旁白同理
        vm.onIntent(BookVoiceCastingIntent.SetNarratorVoice(bookNarrator.id))
        waitUntil {
            vm.uiState.value.items.first { it.subjectId == "narrator" }.hasBinding
        }
        vm.onIntent(BookVoiceCastingIntent.RestoreFollowGlobal("narrator", "narrator"))
        waitUntil {
            !vm.uiState.value.items.first { it.subjectId == "narrator" }.hasBinding
        }
        assertNull(voiceGateway.getBinding(bookUrl, "narrator", "narrator"))
        assertEquals(globalNarrator.id, voiceGateway.getGlobalBinding("narrator", "narrator")?.voiceId)
    }

    @Test
    fun `merge disabled below two active named characters and dialog does not open`() = runTest {
        seedCharacter("only-one", "独苗")
        val vm = BookVoiceCastingViewModel(
            bookUrl = bookUrl,
            bookKnowledgeGateway = bookKnowledgeGateway,
            voiceGateway = voiceGateway,
        )
        waitUntil { !vm.uiState.value.isLoading }
        assertFalse(vm.uiState.value.canMergeCharacters)
        vm.onIntent(BookVoiceCastingIntent.OpenMergeCharacters)
        testScheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.mergeFlow)
    }

    @Test
    fun `merge source excludes target self merge and VM defends self merge`() = runTest {
        seedCharacter("c1", "角色甲")
        seedCharacter("c2", "角色乙")
        val vm = BookVoiceCastingViewModel(
            bookUrl = bookUrl,
            bookKnowledgeGateway = bookKnowledgeGateway,
            voiceGateway = voiceGateway,
        )
        val toasts = collectToasts(vm)
        waitUntil { vm.uiState.value.canMergeCharacters }

        vm.onIntent(BookVoiceCastingIntent.OpenMergeCharacters)
        testScheduler.advanceUntilIdle()
        assertNotNull(vm.uiState.value.mergeFlow)

        vm.onIntent(BookVoiceCastingIntent.SelectMergeSource("c1"))
        // 选目标为源角色本人 -> VM 拒绝自合并
        vm.onIntent(BookVoiceCastingIntent.SelectMergeTarget("c1"))
        testScheduler.advanceUntilIdle()
        assertEquals("c1", vm.uiState.value.mergeFlow?.sourceId)
        assertEquals("", vm.uiState.value.mergeFlow?.targetId)
        assertTrue(toasts.contains(bookUrlApp().getString(R.string.merge_characters_rejected_self)))

        // 自合并防御：即使绕过选择层进入确认流程，executeCharacterMerge 也不会调用合并 lambda
        vm.onIntent(BookVoiceCastingIntent.ProceedToMergeConfirm)
        testScheduler.advanceUntilIdle()
        assertEquals(false, vm.uiState.value.mergeFlow?.confirming)

        // 选目标 c2 后改选源为 c2 -> 旧目标自动清空，避免残留源=目标
        vm.onIntent(BookVoiceCastingIntent.SelectMergeTarget("c2"))
        vm.onIntent(BookVoiceCastingIntent.SelectMergeSource("c2"))
        testScheduler.advanceUntilIdle()
        assertEquals("c2", vm.uiState.value.mergeFlow?.sourceId)
        assertEquals("", vm.uiState.value.mergeFlow?.targetId)

        var directCallCount = 0
        val vmDirect = BookVoiceCastingViewModel(
            bookUrl = bookUrl,
            bookKnowledgeGateway = bookKnowledgeGateway,
            voiceGateway = voiceGateway,
            mergeCharacters = { _, _, _ ->
                directCallCount++
                MergeBookCharactersResult.Success
            },
        )
        waitUntil { vmDirect.uiState.value.canMergeCharacters }
        vmDirect.executeCharacterMerge("c1", "c1")
        assertEquals(0, directCallCount)
    }

    private fun bookUrlApp() = RuntimeEnvironment.getApplication()

    @Test
    fun `confirm merge calls use case refreshes list and bindings and closes dialog`() = runTest {
        seedCharacter("c1", "源角色名字很长很长很长")
        seedCharacter("c2", "目标主角色")
        val voice = seedVoice("merge-v1", "源角色音色")
        voiceGateway.upsertBinding(
            BookVoiceBinding(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "c1",
                voiceId = voice.id,
                locked = true,
            )
        )
        val realUseCase = MergeBookCharactersUseCase(db)
        val calls = mutableListOf<Triple<String, String, String>>()
        val vm = BookVoiceCastingViewModel(
            bookUrl = bookUrl,
            bookKnowledgeGateway = bookKnowledgeGateway,
            voiceGateway = voiceGateway,
            mergeCharacters = { b, s, t ->
                calls += Triple(b, s, t)
                realUseCase(b, s, t)
            },
        )
        val toasts = collectToasts(vm)
        waitUntil { vm.uiState.value.canMergeCharacters }

        vm.onIntent(BookVoiceCastingIntent.OpenMergeCharacters)
        vm.onIntent(BookVoiceCastingIntent.SelectMergeSource("c1"))
        vm.onIntent(BookVoiceCastingIntent.SelectMergeTarget("c2"))
        vm.onIntent(BookVoiceCastingIntent.ProceedToMergeConfirm)
        testScheduler.advanceUntilIdle()
        assertEquals(true, vm.uiState.value.mergeFlow?.confirming)

        vm.onIntent(BookVoiceCastingIntent.ConfirmMergeCharacters)
        waitUntil { vm.uiState.value.mergeFlow == null && toasts.isNotEmpty() }

        assertEquals(listOf(Triple(bookUrl, "c1", "c2")), calls)
        val characters = vm.uiState.value.items.filter { it.kind == CastingSubjectKind.Character }
        assertEquals(1, characters.size)
        assertEquals("目标主角色", characters.single().name)
        assertTrue(characters.single().hasBinding)
        assertEquals(voice.id, characters.single().voiceId)
        assertEquals(
            BookCharacterProfile.STATUS_DELETED,
            db.bookKnowledgeDao.getCharacterProfileById("c1")?.status,
        )
        assertTrue(toasts.contains(bookUrlApp().getString(R.string.merge_characters_success)))
    }

    @Test
    fun `merge failure shows error toast keeps dialog and reentry blocked`() = runTest {
        seedCharacter("c1", "角色一")
        seedCharacter("c2", "角色二")
        var calls = 0
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val vm = BookVoiceCastingViewModel(
            bookUrl = bookUrl,
            bookKnowledgeGateway = bookKnowledgeGateway,
            voiceGateway = voiceGateway,
            mergeCharacters = { _, _, _ ->
                calls++
                started.complete(Unit)
                release.await()
                MergeBookCharactersResult.Failed(IllegalStateException("模拟合并失败"))
            },
        )
        val toasts = collectToasts(vm)
        waitUntil { vm.uiState.value.canMergeCharacters }

        vm.onIntent(BookVoiceCastingIntent.OpenMergeCharacters)
        vm.onIntent(BookVoiceCastingIntent.SelectMergeSource("c1"))
        vm.onIntent(BookVoiceCastingIntent.SelectMergeTarget("c2"))
        vm.onIntent(BookVoiceCastingIntent.ProceedToMergeConfirm)
        testScheduler.advanceUntilIdle()

        vm.onIntent(BookVoiceCastingIntent.ConfirmMergeCharacters)
        testScheduler.advanceUntilIdle()
        while (!started.isCompleted) {
            Thread.sleep(10)
            testScheduler.advanceUntilIdle()
        }
        assertTrue(vm.uiState.value.mergeFlow?.isMerging == true)
        // 合并中重复确认或取消：不重复调用、不误关弹窗
        vm.onIntent(BookVoiceCastingIntent.ConfirmMergeCharacters)
        vm.onIntent(BookVoiceCastingIntent.DismissMergeCharacters)
        testScheduler.advanceUntilIdle()
        assertEquals(1, calls)
        assertNotNull(vm.uiState.value.mergeFlow)

        release.complete(Unit)
        waitUntil { toasts.isNotEmpty() }
        assertTrue(toasts.contains("模拟合并失败"))
        assertEquals(1, calls)
        val flow = vm.uiState.value.mergeFlow
        assertNotNull(flow)
        assertFalse(flow!!.isMerging)
        assertFalse(vm.uiState.value.items.isEmpty())
    }

    @Test
    fun `CancellationException from merge propagates and resets loading`() = runTest {
        seedCharacter("c1", "角色一")
        seedCharacter("c2", "角色二")
        var calls = 0
        val vm = BookVoiceCastingViewModel(
            bookUrl = bookUrl,
            bookKnowledgeGateway = bookKnowledgeGateway,
            voiceGateway = voiceGateway,
            mergeCharacters = { _, _, _ ->
                calls++
                throw CancellationException("user cancelled merge")
            },
        )
        waitUntil { vm.uiState.value.canMergeCharacters }
        vm.onIntent(BookVoiceCastingIntent.OpenMergeCharacters)
        vm.onIntent(BookVoiceCastingIntent.SelectMergeSource("c1"))
        vm.onIntent(BookVoiceCastingIntent.SelectMergeTarget("c2"))
        vm.onIntent(BookVoiceCastingIntent.ProceedToMergeConfirm)
        testScheduler.advanceUntilIdle()

        try {
            vm.executeCharacterMerge("c1", "c2")
            fail("Expected CancellationException to propagate")
        } catch (e: CancellationException) {
            assertEquals("user cancelled merge", e.message)
        }
        assertEquals(1, calls)
        assertFalse(vm.uiState.value.mergeFlow?.isMerging ?: true)
        // 再次点击 Dismiss 不被永久 isMerging 卡死
        vm.onIntent(BookVoiceCastingIntent.DismissMergeCharacters)
        testScheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.mergeFlow)
    }
}

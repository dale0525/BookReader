package io.legado.app.ui.book.readaloud.preview

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import io.legado.app.R
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechAiDegradeReason
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w600dp-h1200dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ChapterSpeechPreviewScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun setUpApp(): Application {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        return app
    }

    private fun setScreenContent(
        state: ChapterSpeechPreviewUiState,
        onIntent: (ChapterSpeechPreviewIntent) -> Unit = {},
        effects: Flow<ChapterSpeechPreviewEffect> = emptyFlow(),
        onBackClick: () -> Unit = {},
        onOpenSettings: () -> Unit = {},
        onStartReadAloud: (Int, Int) -> Unit = { _, _ -> },
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(AppUiConfiguration()) {
                    ChapterSpeechPreviewScreen(
                        state = state,
                        onIntent = onIntent,
                        effects = effects,
                        onBackClick = onBackClick,
                        onOpenSettings = onOpenSettings,
                        onStartReadAloud = onStartReadAloud,
                    )
                }
            }
        }
    }

    private fun sampleState(
        segments: kotlinx.collections.immutable.ImmutableList<SpeechPreviewSegmentUi>,
        editing: ChapterSpeechEditUi? = null,
        degrade: SpeechPreviewDegradeUi? = null,
        enableSpeechEmotion: Boolean = true,
        loadingSegmentId: String? = null,
        playingSegmentId: String? = null,
        preCache: ChapterPreCacheState = ChapterPreCacheState(),
    ): ChapterSpeechPreviewUiState = ChapterSpeechPreviewUiState(
        chapterTitle = "第一章 初见",
        isLoading = false,
        isAnalyzing = false,
        loadFailed = false,
        segments = segments,
        characters = persistentListOf(
            SpeechPreviewCharacterUi(
                id = "char-lin",
                name = "林墨",
                voiceId = "voice-lin",
                voiceName = "清朗少年音",
            ),
        ),
        enableSpeechEmotion = enableSpeechEmotion,
        editing = editing,
        degrade = degrade,
        loadingSegmentId = loadingSegmentId,
        playingSegmentId = playingSegmentId,
        preCache = preCache,
    )

    private fun sampleSegments() = persistentListOf(
        SpeechPreviewSegmentUi(
            id = "seg-narrator",
            paragraphIndex = 0,
            start = 0,
            end = 6,
            chapterPosition = 0,
            text = "第一句旁白。",
            roleType = SpeechRoleType.Narrator,
            characterId = null,
            characterName = "",
            emotion = SpeechEmotion.Neutral.storageValue,
            source = SpeechResolutionSource.Rule,
            userLocked = false,
            voiceId = "voice-narrator",
            voiceName = "旁白音色",
        ),
        SpeechPreviewSegmentUi(
            id = "seg-character",
            paragraphIndex = 1,
            start = 0,
            end = 5,
            chapterPosition = 10,
            text = "“你好。”",
            roleType = SpeechRoleType.Character,
            characterId = "char-lin",
            characterName = "林墨",
            emotion = SpeechEmotion.Cheerful.storageValue,
            source = SpeechResolutionSource.Ai,
            userLocked = false,
            voiceId = "voice-lin",
            voiceName = "清朗少年音",
        ),
        SpeechPreviewSegmentUi(
            id = "seg-thought",
            paragraphIndex = 2,
            start = 0,
            end = 4,
            chapterPosition = 20,
            text = "他在想什么？",
            roleType = SpeechRoleType.Thought,
            characterId = "char-lin",
            characterName = "林墨",
            emotion = SpeechEmotion.Whispering.storageValue,
            source = SpeechResolutionSource.Ai,
            userLocked = true,
            voiceId = "voice-lin",
            voiceName = "清朗少年音",
        ),
        SpeechPreviewSegmentUi(
            id = "seg-pending",
            paragraphIndex = 3,
            start = 0,
            end = 3,
            chapterPosition = 30,
            text = "谁在说话？",
            roleType = SpeechRoleType.Unknown,
            characterId = null,
            characterName = "",
            emotion = SpeechEmotion.Neutral.storageValue,
            source = SpeechResolutionSource.Rule,
            userLocked = false,
            voiceId = "",
            voiceName = "",
        ),
    )

    @Test
    fun `renders filters degrade banner and card semantics`() {
        val app = setUpApp()
        val intents = mutableListOf<ChapterSpeechPreviewIntent>()
        var openSettings = 0
        setScreenContent(
            state = sampleState(
                segments = sampleSegments(),
                degrade = SpeechPreviewDegradeUi(SpeechAiDegradeReason.Failed),
            ),
            onIntent = { intents += it },
            effects = flowOf(ChapterSpeechPreviewEffect.OpenSettings),
            onOpenSettings = { openSettings++ },
        )

        compose.onNodeWithText(app.getString(R.string.speech_preview_title)).assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_filter_all, 4))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_filter_ai, 2))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_filter_pending, 1))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_filter_locked, 1))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_degrade_failed))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_role_narrator))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_role_pending))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_role_thought_name, "林墨"))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_pending_hint))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_locked)).assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_emotion_cheerful))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_emotion_whispering))
            .assertExists()
        // 每条台词卡片都渲染真实关联音色名（未绑定才显示未绑定文案）。
        compose.onNodeWithText("旁白音色").assertExists()
        compose.onAllNodesWithText("清朗少年音").assertCountEquals(2)
        compose.onNodeWithText(app.getString(R.string.speech_preview_voice_unbound))
            .assertExists()

        compose.onNodeWithText(app.getString(R.string.speech_preview_retry)).performClick()
        compose.onNodeWithText(app.getString(R.string.speech_preview_check_settings))
            .performClick()
        assertEquals(1, openSettings)
        assertTrue(
            intents.contains(ChapterSpeechPreviewIntent.RetryAiAnalysis)
        )
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.OpenSettings))

        compose.onNodeWithContentDescription(app.getString(R.string.speech_preview_ai_reanalyze))
            .performClick()
        compose.onNodeWithText(app.getString(R.string.speech_preview_filter_ai, 2))
            .performClick()
        compose.onNodeWithText(app.getString(R.string.speech_preview_filter_pending, 1))
            .performClick()
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.ReanalyzeWithAi))
        assertTrue(
            intents.contains(
                ChapterSpeechPreviewIntent.SelectFilter(SpeechPreviewFilter.AiInferred)
            )
        )
        assertTrue(
            intents.contains(
                ChapterSpeechPreviewIntent.SelectFilter(SpeechPreviewFilter.Pending)
            )
        )
    }

    @Test
    fun `interactive controls meet minimum 48dp touch target`() {
        val app = setUpApp()
        setScreenContent(
            state = sampleState(
                segments = sampleSegments(),
                degrade = SpeechPreviewDegradeUi(SpeechAiDegradeReason.Failed),
                preCache = ChapterPreCacheState(
                    bookUrl = "book-1",
                    chapterIndex = 0,
                    status = ChapterPreCacheStatus.Running,
                    cachedCount = 5,
                    totalCount = 24,
                ),
            ),
        )
        val boundsList = listOf(
            "back" to compose.onNodeWithContentDescription(app.getString(R.string.back))
                .getUnclippedBoundsInRoot(),
            "precache" to compose.onNodeWithContentDescription(
                app.getString(R.string.read_aloud_precache_action)
            ).getUnclippedBoundsInRoot(),
            "reanalyze" to compose.onNodeWithContentDescription(
                app.getString(R.string.speech_preview_ai_reanalyze)
            ).getUnclippedBoundsInRoot(),
            "filter-all" to compose.onNodeWithText(
                app.getString(R.string.speech_preview_filter_all, 4)
            ).getUnclippedBoundsInRoot(),
            "filter-ai" to compose.onNodeWithText(
                app.getString(R.string.speech_preview_filter_ai, 2)
            ).getUnclippedBoundsInRoot(),
            "filter-pending" to compose.onNodeWithText(
                app.getString(R.string.speech_preview_filter_pending, 1)
            ).getUnclippedBoundsInRoot(),
            "filter-locked" to compose.onNodeWithText(
                app.getString(R.string.speech_preview_filter_locked, 1)
            ).getUnclippedBoundsInRoot(),
            "precache-cancel" to compose.onNodeWithText(
                app.getString(R.string.read_aloud_precache_running, 5, 24)
            ).getUnclippedBoundsInRoot(),
            "degrade-retry" to compose.onNodeWithText(
                app.getString(R.string.speech_preview_retry)
            ).getUnclippedBoundsInRoot(),
            "degrade-settings" to compose.onNodeWithText(
                app.getString(R.string.speech_preview_check_settings)
            ).getUnclippedBoundsInRoot(),
            "segment-card" to compose.onNodeWithText("第一句旁白。")
                .getUnclippedBoundsInRoot(),
            "audition" to compose.onAllNodesWithContentDescription(
                app.getString(R.string.speech_preview_audition_play)
            )[0].getUnclippedBoundsInRoot(),
        )
        boundsList.forEach { (name, bounds) ->
            assertTrue("$name width=${bounds.width}", bounds.width >= 48.dp)
            assertTrue("$name height=${bounds.height}", bounds.height >= 48.dp)
        }
    }

    @Test
    fun `load failed retry meets minimum 48dp touch target`() {
        val app = setUpApp()
        setScreenContent(
            state = ChapterSpeechPreviewUiState(
                chapterTitle = "第一章 初见",
                isLoading = false,
                loadFailed = true,
                segments = persistentListOf(),
            ),
        )
        val retry = compose.onNodeWithText(app.getString(R.string.speech_preview_retry))
        retry.assertExists()
        val bounds = retry.getUnclippedBoundsInRoot()
        assertTrue("retry width=${bounds.width}", bounds.width >= 48.dp)
        assertTrue("retry height=${bounds.height}", bounds.height >= 48.dp)
    }

    @Test
    fun `renders audition tri-state and emits card and audition intents`() {
        val app = setUpApp()
        val intents = mutableListOf<ChapterSpeechPreviewIntent>()
        setScreenContent(
            state = sampleState(
                segments = sampleSegments(),
                loadingSegmentId = "seg-pending",
                playingSegmentId = "seg-character",
            ),
            onIntent = { intents += it },
        )

        compose.onAllNodesWithContentDescription(
            app.getString(R.string.speech_preview_audition_play)
        ).assertCountEquals(2)
        compose.onAllNodesWithContentDescription(
            app.getString(R.string.speech_preview_audition_pause)
        ).assertCountEquals(1)
        compose.onAllNodesWithContentDescription(
            app.getString(R.string.speech_preview_audition_loading)
        ).assertCountEquals(1)

        compose.onAllNodesWithContentDescription(
            app.getString(R.string.speech_preview_audition_play)
        )[0].performClick()
        compose.onNodeWithText("第一句旁白。").performClick()
        assertTrue(
            intents.contains(
                ChapterSpeechPreviewIntent.ToggleAudition("seg-narrator")
            )
        )
        assertTrue(
            intents.contains(
                ChapterSpeechPreviewIntent.OpenSegmentEditor("seg-narrator")
            )
        )
    }

    @Test
    fun `edit sheet selects speaker and emotion and saves or dismisses`() {
        val app = setUpApp()
        val intents = mutableListOf<ChapterSpeechPreviewIntent>()
        val segments = persistentListOf(
            sampleSegments()[1].copy(emotion = SpeechEmotion.Neutral.storageValue),
        )
        val editing = ChapterSpeechEditUi(
            segmentId = "seg-character",
            text = "“你好。”",
            roleType = SpeechRoleType.Character,
            characterId = "char-lin",
            characterName = "林墨",
            emotion = SpeechEmotion.Neutral.storageValue,
        )
        setScreenContent(
            state = sampleState(segments = segments, editing = editing),
            onIntent = { intents += it },
        )

        compose.onNodeWithText(app.getString(R.string.speech_preview_sheet_title))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_sheet_speaker_section))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_sheet_emotion_section))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.speech_preview_sheet_lock_hint))
            .assertExists()

        compose.onNodeWithText(app.getString(R.string.speech_preview_sheet_speaker_narrator))
            .performClick()
        compose.onNodeWithText(
            app.getString(
                R.string.speech_preview_character_with_voice,
                "林墨",
                "清朗少年音",
            )
        ).performClick()
        compose.onNodeWithText(app.getString(R.string.speech_preview_emotion_cheerful))
            .performClick()
        compose.onNodeWithText(app.getString(R.string.speech_preview_sheet_save_lock))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.speech_preview_sheet_close))
            .performClick()
        assertTrue(
            intents.contains(
                ChapterSpeechPreviewIntent.SelectSpeaker(roleType = SpeechRoleType.Narrator)
            )
        )
        assertTrue(
            intents.contains(
                ChapterSpeechPreviewIntent.SelectSpeaker(
                    roleType = SpeechRoleType.Character,
                    characterId = "char-lin",
                    characterName = "林墨",
                )
            )
        )
        assertTrue(
            intents.contains(
                ChapterSpeechPreviewIntent.SelectEmotion(SpeechEmotion.Cheerful.storageValue)
            )
        )
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.SaveSegmentEdit))
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.DismissSegmentEditor))

        compose.onNodeWithText(app.getString(R.string.speech_preview_sheet_add_character))
            .performClick()
        compose.onNodeWithText(
            app.getString(R.string.speech_preview_sheet_new_character_confirm)
        ).assertExists()
    }

    @Test
    fun `emotion badge hides when emotion disabled while voice name still renders`() {
        val app = setUpApp()
        setScreenContent(
            state = sampleState(
                segments = sampleSegments(),
                enableSpeechEmotion = false,
            ),
        )

        compose.onAllNodesWithText(app.getString(R.string.speech_preview_emotion_cheerful))
            .assertCountEquals(0)
        compose.onAllNodesWithText(app.getString(R.string.speech_preview_emotion_whispering))
            .assertCountEquals(0)
        compose.onNodeWithText("旁白音色").assertExists()
        compose.onAllNodesWithText("清朗少年音").assertCountEquals(2)
    }

    @Test
    fun `top bar precache action emits precache intent`() {
        val app = setUpApp()
        val intents = mutableListOf<ChapterSpeechPreviewIntent>()
        setScreenContent(
            state = sampleState(segments = sampleSegments()),
            onIntent = { intents += it },
        )
        val cache = compose.onNodeWithContentDescription(
            app.getString(R.string.read_aloud_precache_action)
        )
        cache.assertExists()
        val bounds = cache.getUnclippedBoundsInRoot()
        assertTrue("width=${bounds.width}", bounds.width >= 48.dp)
        assertTrue("height=${bounds.height}", bounds.height >= 48.dp)
        cache.performClick()
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.PreCacheChapter))
    }

    @Test
    fun `precache progress row covers idle running completed failed and cancelled`() {
        val app = setUpApp()
        val state = mutableStateOf(
            sampleState(
                segments = sampleSegments(),
                preCache = ChapterPreCacheState(
                    bookUrl = "book-1",
                    chapterIndex = 0,
                    status = ChapterPreCacheStatus.Idle,
                    cachedCount = 3,
                    totalCount = 24,
                ),
            )
        )
        val intents = mutableListOf<ChapterSpeechPreviewIntent>()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(AppUiConfiguration()) {
                    ChapterSpeechPreviewScreen(
                        state = state.value,
                        onIntent = { intents += it },
                        effects = emptyFlow(),
                        onBackClick = {},
                        onOpenSettings = {},
                    )
                }
            }
        }
        // 空闲未缓存：左侧有明确未缓存状态说明，右侧为缓存主操作，左右无重叠。
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_not_cached))
            .assertIsDisplayed()
        val idleMsgBounds = compose.onNodeWithTag("speech_preview_precache_message")
            .getUnclippedBoundsInRoot()
        val idleActionBounds = compose.onNodeWithTag("speech_preview_precache_action")
            .getUnclippedBoundsInRoot()
        assertTrue("uncached message width=${idleMsgBounds.width}", idleMsgBounds.width > 0.dp)
        assertTrue("uncached action width=${idleActionBounds.width}", idleActionBounds.width >= 48.dp)
        assertTrue("uncached action height=${idleActionBounds.height}", idleActionBounds.height >= 48.dp)
        assertTrue("message overlaps action: $idleMsgBounds vs $idleActionBounds", idleMsgBounds.right <= idleActionBounds.left)
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_action_ratio, 3, 24))
            .performClick()
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.PreCacheChapter))

        // 正在缓存：展示进度文案，点击取消。
        compose.runOnIdle {
            state.value = state.value.copy(
                preCache = state.value.preCache.copy(
                    cachedCount = 5,
                    status = ChapterPreCacheStatus.Running,
                )
            )
        }
        val cancelBounds = compose
            .onNodeWithText(app.getString(R.string.read_aloud_precache_running, 5, 24))
            .getUnclippedBoundsInRoot()
        assertTrue("cancel width=${cancelBounds.width}", cancelBounds.width >= 48.dp)
        assertTrue("cancel height=${cancelBounds.height}", cancelBounds.height >= 48.dp)
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_running, 5, 24))
            .performClick()
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.CancelPreCacheChapter))

        // 完成：展示 24/24。
        compose.runOnIdle {
            state.value = state.value.copy(
                preCache = state.value.preCache.copy(
                    status = ChapterPreCacheStatus.Completed,
                    cachedCount = 24,
                )
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_completed, 24, 24))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_clear))
            .performClick()
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.ClearChapterCache))

        // 失败：保留已缓存句数并提供重试。
        compose.runOnIdle {
            state.value = state.value.copy(
                preCache = state.value.preCache.copy(
                    status = ChapterPreCacheStatus.Failed,
                    cachedCount = 22,
                    failedCount = 2,
                )
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_failed, 2, 22, 24))
            .assertExists()
        val failedRetryBounds = compose.onNodeWithText(app.getString(R.string.retry))
            .getUnclippedBoundsInRoot()
        assertTrue("failed-retry width=${failedRetryBounds.width}", failedRetryBounds.width >= 48.dp)
        assertTrue(
            "failed-retry height=${failedRetryBounds.height}",
            failedRetryBounds.height >= 48.dp,
        )
        compose.onNodeWithText(app.getString(R.string.retry)).performClick()

        // 取消：保留已缓存句数并提供重试。
        compose.runOnIdle {
            state.value = state.value.copy(
                preCache = state.value.preCache.copy(
                    status = ChapterPreCacheStatus.Cancelled,
                    cachedCount = 10,
                    failedCount = 0,
                )
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_cancelled, 10, 24))
            .assertExists()
        val cancelledRetryBounds = compose.onNodeWithText(app.getString(R.string.retry))
            .getUnclippedBoundsInRoot()
        assertTrue(
            "cancelled-retry width=${cancelledRetryBounds.width}",
            cancelledRetryBounds.width >= 48.dp,
        )
        assertTrue(
            "cancelled-retry height=${cancelledRetryBounds.height}",
            cancelledRetryBounds.height >= 48.dp,
        )
        compose.onNodeWithText(app.getString(R.string.retry)).performClick()
    }

    @Test
    fun `precache row controls meet minimum touch size`() {
        val app = setUpApp()
        setScreenContent(
            state = sampleState(
                segments = sampleSegments(),
                preCache = ChapterPreCacheState(
                    bookUrl = "book-1",
                    chapterIndex = 0,
                    status = ChapterPreCacheStatus.Idle,
                    cachedCount = 3,
                    totalCount = 24,
                ),
            ),
        )
        listOf(
            app.getString(R.string.read_aloud_precache_action_ratio, 3, 24),
        ).forEach { label ->
            val bounds = compose.onNodeWithText(label).getUnclippedBoundsInRoot()
            assertTrue("$label width=${bounds.width}", bounds.width >= 48.dp)
            assertTrue("$label height=${bounds.height}", bounds.height >= 48.dp)
        }
    }

    @Test
    fun `emotion disabled lock keeps original emotion and enabled uses edited value`() {
        assertEquals(
            SpeechEmotion.Whispering.storageValue,
            resolveEmotionForLock(
                enableSpeechEmotion = false,
                editedEmotion = SpeechEmotion.Cheerful.storageValue,
                originalEmotion = SpeechEmotion.Whispering.storageValue,
            ),
        )
        assertEquals(
            SpeechEmotion.Cheerful.storageValue,
            resolveEmotionForLock(
                enableSpeechEmotion = true,
                editedEmotion = SpeechEmotion.Cheerful.storageValue,
                originalEmotion = SpeechEmotion.Whispering.storageValue,
            ),
        )
    }

    @Test
    fun `audition resolves bound narrator voice instead of first available voice`() {
        val narratorVoice = ReadAloudVoice(
            id = "voice-narrator",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "engine-1",
            speakerId = "speaker-narrator",
            displayName = "旁白音色",
        )
        val unrelatedVoice = ReadAloudVoice(
            id = "voice-other",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "engine-1",
            speakerId = "speaker-other",
            displayName = "其他音色",
        )
        val voices = mapOf(narratorVoice.id to narratorVoice, unrelatedVoice.id to unrelatedVoice)
        val bindings = mapOf(
            (BookVoiceBinding.SUBJECT_NARRATOR to BookVoiceBinding.SUBJECT_NARRATOR) to
                BookVoiceBinding(
                    bookUrl = "book",
                    subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                    subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                    voiceId = narratorVoice.id,
                ),
        )
        val unassignedCharacter = SpeechPreviewSegmentUi(
            id = "seg-unassigned",
            paragraphIndex = 0,
            start = 0,
            end = 2,
            chapterPosition = 0,
            text = "台词",
            roleType = SpeechRoleType.Character,
            characterId = null,
            characterName = "",
            emotion = SpeechEmotion.Neutral.storageValue,
            source = SpeechResolutionSource.Ai,
            userLocked = false,
            voiceId = "",
            voiceName = "",
        )

        assertEquals(
            narratorVoice.id,
            resolveAuditionVoice(unassignedCharacter, bindings, voices)?.id,
        )
        assertNull(resolveAuditionVoice(unassignedCharacter, emptyMap(), voices))

        val legacyHttpGlobalVoice = ReadAloudVoice(
            id = "voice-global",
            engineType = ReadAloudVoice.ENGINE_HTTP,
            engineId = "42",
            speakerId = "",
            displayName = "全局默认",
        )
        assertNull(
            "已下线的 HTTP 脚本音色不能再作为全局默认试听音色",
            resolveAuditionVoice(
                unassignedCharacter,
                emptyMap(),
                mapOf(legacyHttpGlobalVoice.id to legacyHttpGlobalVoice, unrelatedVoice.id to unrelatedVoice),
                globalDefaultTtsEngine = "42",
            ),
        )
    }

    @Test
    fun `read from here emits segment intent without opening editor`() {
        val app = setUpApp()
        val intents = mutableListOf<ChapterSpeechPreviewIntent>()
        setScreenContent(
            state = sampleState(segments = sampleSegments()),
            onIntent = { intents += it },
        )
        val label = app.getString(R.string.speech_preview_read_from_here)
        compose.onAllNodesWithText(label)[0].performClick()
        assertEquals(
            listOf<ChapterSpeechPreviewIntent>(
                ChapterSpeechPreviewIntent.ReadFromSegment("seg-narrator")
            ),
            intents,
        )
        compose.onNodeWithText("第一句旁白。").performClick()
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.OpenSegmentEditor("seg-narrator")))
    }

    @Test
    fun `start read aloud effect reports segment chapter position`() {
        setUpApp()
        val started = mutableListOf<Pair<Int, Int>>()
        setScreenContent(
            state = sampleState(segments = sampleSegments()),
            effects = flowOf(
                ChapterSpeechPreviewEffect.StartReadAloud(
                    chapterIndex = 2,
                    chapterPosition = 345,
                )
            ),
            onStartReadAloud = { chapterIndex, position ->
                started += chapterIndex to position
            },
        )
        compose.waitForIdle()
        assertEquals(listOf(2 to 345), started)
    }

    @Test
    fun `uncached zero progress bar shows not cached status beside cache chapter action`() {
        val app = setUpApp()
        val intents = mutableListOf<ChapterSpeechPreviewIntent>()
        setScreenContent(
            state = sampleState(
                segments = sampleSegments(),
                preCache = ChapterPreCacheState(
                    bookUrl = "book-1",
                    chapterIndex = 0,
                    status = ChapterPreCacheStatus.Idle,
                    cachedCount = 0,
                    totalCount = 0,
                ),
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_not_cached))
            .assertIsDisplayed()
        compose.onNodeWithTag("speech_preview_precache_message", useUnmergedTree = true)
            .assertTextEquals(app.getString(R.string.read_aloud_precache_not_cached))
        val actionNode = compose.onNodeWithTag("speech_preview_precache_action")
        actionNode.assertIsDisplayed().performClick()
        assertTrue(intents.contains(ChapterSpeechPreviewIntent.PreCacheChapter))
    }
}

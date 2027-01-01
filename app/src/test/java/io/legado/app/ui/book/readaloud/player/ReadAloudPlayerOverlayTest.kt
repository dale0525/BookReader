package io.legado.app.ui.book.readaloud.player

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.legado.app.R
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ReadAloudPlayerOverlayTest {

    @get:Rule
    val compose = createComposeRule()

    private fun setUpApp(): Application {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        return app
    }

    private fun setOverlayContent(content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(AppUiConfiguration()) {
                    Box(Modifier.fillMaxSize()) {
                        content()
                    }
                }
            }
        }
    }

    @Test
    fun `no degrade hides hint bar`() {
        val app = setUpApp()
        setOverlayContent {
            ReadAloudDegradeHintHost(
                degrade = ReadAloudDegradeUi(),
                chapterIndex = 0,
                onRetry = {},
                onOpenAiSettings = {},
                onOpenVoiceCasting = {},
            )
        }
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_degrade_dismiss))
            .assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.read_aloud_degrade_ai_failed))
            .assertDoesNotExist()
    }

    @Test
    fun `ai failed shows retry and settings actions`() {
        val app = setUpApp()
        var retries = 0
        var settings = 0
        setOverlayContent {
            ReadAloudDegradeHintHost(
                degrade = ReadAloudDegradeUi(
                    hasAiDegrade = true,
                    aiReason = "failed",
                ),
                chapterIndex = 2,
                onRetry = { retries++ },
                onOpenAiSettings = { settings++ },
                onOpenVoiceCasting = {},
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_degrade_ai_failed))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.retry)).performClick()
        compose.onNodeWithText(app.getString(R.string.read_aloud_degrade_check_settings))
            .performClick()
        assertEquals(1, retries)
        assertEquals(1, settings)
    }

    @Test
    fun `ai timeout shows timeout copy and retry action`() {
        val app = setUpApp()
        var retries = 0
        setOverlayContent {
            ReadAloudDegradeHintHost(
                degrade = ReadAloudDegradeUi(
                    hasAiDegrade = true,
                    aiReason = "timeout",
                    aiDetail = "request timed out",
                ),
                chapterIndex = 2,
                onRetry = { retries++ },
                onOpenAiSettings = {},
                onOpenVoiceCasting = {},
            )
        }
        val expected = app.getString(
            R.string.read_aloud_degrade_ai_with_detail,
            app.getString(R.string.read_aloud_degrade_ai_timeout),
            "request timed out",
        )
        compose.onNodeWithText(expected).assertExists()
        compose.onNodeWithText(app.getString(R.string.retry)).performClick()
        assertEquals(1, retries)
    }

    @Test
    fun `ai not configured shows settings without retry`() {
        val app = setUpApp()
        var settings = 0
        setOverlayContent {
            ReadAloudDegradeHintHost(
                degrade = ReadAloudDegradeUi(
                    hasAiDegrade = true,
                    aiReason = "not_configured",
                ),
                chapterIndex = 1,
                onRetry = {},
                onOpenAiSettings = { settings++ },
                onOpenVoiceCasting = {},
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_degrade_ai_not_configured))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.read_aloud_degrade_check_settings))
            .performClick()
        assertEquals(1, settings)
    }

    @Test
    fun `voice fallback shows names and change action`() {
        val app = setUpApp()
        var changes = 0
        val separator = app.getString(R.string.read_aloud_degrade_name_separator)
        val expected = app.getString(
            R.string.read_aloud_degrade_voice_fallback,
            listOf("青松", "晓月").joinToString(separator),
        )
        setOverlayContent {
            ReadAloudDegradeHintHost(
                degrade = ReadAloudDegradeUi(
                    hasVoiceFallback = true,
                    voiceFallbackNames = persistentListOf("青松", "晓月"),
                ),
                chapterIndex = 3,
                onRetry = {},
                onOpenAiSettings = {},
                onOpenVoiceCasting = { changes++ },
            )
        }
        compose.onNodeWithText(expected).assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_degrade_change_voice))
            .performClick()
        assertEquals(1, changes)
    }

    @Test
    fun `dismiss hides hint bar and new chapter shows it again`() {
        val app = setUpApp()
        val chapter = mutableStateOf(0)
        setOverlayContent {
            ReadAloudDegradeHintHost(
                degrade = ReadAloudDegradeUi(
                    hasAiDegrade = true,
                    aiReason = "failed",
                ),
                chapterIndex = chapter.value,
                onRetry = {},
                onOpenAiSettings = {},
                onOpenVoiceCasting = {},
            )
        }
        val message = app.getString(R.string.read_aloud_degrade_ai_failed)
        compose.onNodeWithText(message).assertExists()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_degrade_dismiss))
            .performClick()
        compose.onNodeWithText(message).assertDoesNotExist()

        compose.runOnIdle { chapter.value = 1 }
        compose.onNodeWithText(message).assertExists()
    }

    @Test
    fun `precache hint shows for slow free model and is dismissible per chapter`() {
        val app = setUpApp()
        val chapter = mutableStateOf(0)
        val slowFree = mutableStateOf(true)
        val preCache = mutableStateOf(
            ChapterPreCacheState(
                bookUrl = "book-1",
                chapterIndex = 0,
                status = ChapterPreCacheStatus.Idle,
                cachedCount = 0,
                totalCount = 24,
            )
        )
        var preCacheClicks = 0
        setOverlayContent {
            ReadAloudPreCacheHintHost(
                preCache = preCache.value,
                chapterIndex = chapter.value,
                isSlowFreeFishModel = slowFree.value,
                onPreCache = { preCacheClicks++ },
            )
        }
        val message = app.getString(R.string.read_aloud_precache_hint_message)
        compose.onNodeWithText(message).assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_action))
            .performClick()
        assertEquals(1, preCacheClicks)

        // 本章关闭后不再出现，切到下一章重新提示。
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_precache_dismiss))
            .performClick()
        compose.onNodeWithText(message).assertDoesNotExist()
        compose.runOnIdle { chapter.value = 1 }
        compose.onNodeWithText(message).assertExists()

        // 非免费慢模型、已全部缓存、正在缓存三种情况都不显示提示。
        compose.runOnIdle { slowFree.value = false }
        compose.onNodeWithText(message).assertDoesNotExist()
        compose.runOnIdle { slowFree.value = true }
        compose.onNodeWithText(message).assertExists()

        compose.runOnIdle {
            preCache.value = preCache.value.copy(cachedCount = 24, totalCount = 24)
        }
        compose.onNodeWithText(message).assertDoesNotExist()

        compose.runOnIdle {
            preCache.value = preCache.value.copy(
                cachedCount = 5,
                totalCount = 24,
                status = ChapterPreCacheStatus.Running,
            )
        }
        compose.onNodeWithText(message).assertDoesNotExist()
    }

    @Test
    fun `precache hint keeps full copy and 48dp touch targets`() {
        val app = setUpApp()
        setOverlayContent {
            ReadAloudPreCacheHintHost(
                preCache = ChapterPreCacheState(
                    bookUrl = "book-1",
                    chapterIndex = 0,
                    status = ChapterPreCacheStatus.Idle,
                    cachedCount = 0,
                    totalCount = 24,
                ),
                chapterIndex = 0,
                isSlowFreeFishModel = true,
                onPreCache = {},
            )
        }
        val message = app.getString(R.string.read_aloud_precache_hint_message)
        val messageNode = compose.onNodeWithText(message, useUnmergedTree = true)
        messageNode.assertExists()
        val layoutResults = mutableListOf<TextLayoutResult>()
        messageNode.fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layoutResults)
        assertTrue("missing text layout result", layoutResults.isNotEmpty())
        assertFalse("hint message overflows", layoutResults.first().hasVisualOverflow)

        val actionLabel = app.getString(R.string.read_aloud_precache_action)
        val actionBounds = compose.onNodeWithText(actionLabel).getUnclippedBoundsInRoot()
        assertTrue("action width=${actionBounds.width}", actionBounds.width >= 48.dp)
        assertTrue("action height=${actionBounds.height}", actionBounds.height >= 48.dp)

        val dismissBounds = compose.onNodeWithContentDescription(
            app.getString(R.string.read_aloud_precache_dismiss)
        ).getUnclippedBoundsInRoot()
        assertTrue("dismiss width=${dismissBounds.width}", dismissBounds.width >= 48.dp)
        assertTrue("dismiss height=${dismissBounds.height}", dismissBounds.height >= 48.dp)
    }

    @Test
    fun `precache status bar renders running with cancel action`() {
        val app = setUpApp()
        var cancels = 0
        setOverlayContent {
            ReadAloudPreCacheStatusBar(
                preCache = ChapterPreCacheState(
                    bookUrl = "book-1",
                    chapterIndex = 0,
                    status = ChapterPreCacheStatus.Running,
                    cachedCount = 5,
                    totalCount = 24,
                ),
                onPreCache = {},
                onCancel = { cancels++ },
            )
        }
        val runningLabel = app.getString(R.string.read_aloud_precache_running, 5, 24)
        compose.onNodeWithText(runningLabel).assertIsDisplayed()
        val cancelBounds = compose.onNodeWithText(runningLabel).getUnclippedBoundsInRoot()
        assertTrue("cancel width=${cancelBounds.width}", cancelBounds.width >= 48.dp)
        assertTrue("cancel height=${cancelBounds.height}", cancelBounds.height >= 48.dp)
        compose.onNodeWithText(runningLabel).performClick()
        assertEquals(1, cancels)
    }

    @Test
    fun `precache status bar renders completed failed cancelled and idle actions`() {
        val app = setUpApp()
        val preCache = mutableStateOf(
            ChapterPreCacheState(
                bookUrl = "book-1",
                chapterIndex = 0,
                status = ChapterPreCacheStatus.Completed,
                cachedCount = 24,
                totalCount = 24,
            )
        )
        val requests = mutableListOf<Boolean>()
        setOverlayContent {
            ReadAloudPreCacheStatusBar(
                preCache = preCache.value,
                onPreCache = { requests += it },
                onCancel = {},
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_completed, 24, 24))
            .assertIsDisplayed()

        // 失败：保留已缓存句数并可重试。
        compose.runOnIdle {
            preCache.value = preCache.value.copy(
                status = ChapterPreCacheStatus.Failed,
                cachedCount = 22,
                failedCount = 2,
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_failed, 2, 22, 24))
            .assertIsDisplayed()
        val retryBounds = compose.onNodeWithText(app.getString(R.string.retry))
            .getUnclippedBoundsInRoot()
        assertTrue("retry width=${retryBounds.width}", retryBounds.width >= 48.dp)
        assertTrue("retry height=${retryBounds.height}", retryBounds.height >= 48.dp)
        compose.onNodeWithText(app.getString(R.string.retry)).performClick()
        assertEquals(listOf(false), requests)

        // 取消：保留已缓存句数并可重试。
        compose.runOnIdle {
            preCache.value = preCache.value.copy(
                status = ChapterPreCacheStatus.Cancelled,
                cachedCount = 10,
                failedCount = 0,
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_cancelled, 10, 24))
            .assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.retry)).performClick()
        assertEquals(listOf(false, false), requests)

        // 空闲：主操作缓存本章，次要操作顺带缓存下一章。
        compose.runOnIdle {
            preCache.value = preCache.value.copy(
                status = ChapterPreCacheStatus.Idle,
                cachedCount = 3,
                totalCount = 24,
                nextChapterTotalCount = 20,
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_action_ratio, 3, 24))
            .assertIsDisplayed()
        val primaryBounds = compose
            .onNodeWithText(app.getString(R.string.read_aloud_precache_action_ratio, 3, 24))
            .getUnclippedBoundsInRoot()
        assertTrue("primary width=${primaryBounds.width}", primaryBounds.width >= 48.dp)
        assertTrue("primary height=${primaryBounds.height}", primaryBounds.height >= 48.dp)
        val nextBounds = compose
            .onNodeWithText(app.getString(R.string.read_aloud_precache_next_chapter))
            .getUnclippedBoundsInRoot()
        assertTrue("next width=${nextBounds.width}", nextBounds.width >= 48.dp)
        assertTrue("next height=${nextBounds.height}", nextBounds.height >= 48.dp)
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_action_ratio, 3, 24))
            .performClick()
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_next_chapter))
            .performClick()
        assertEquals(listOf(false, false, false, true), requests)

        // 包含下一章完成时展示两行完成文案。
        compose.runOnIdle {
            preCache.value = preCache.value.copy(
                status = ChapterPreCacheStatus.Completed,
                cachedCount = 24,
                includeNextChapter = true,
                nextChapterCachedCount = 18,
                nextChapterTotalCount = 20,
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_precache_completed, 24, 24))
            .assertIsDisplayed()
        compose.onNodeWithText(
            app.getString(R.string.read_aloud_precache_next_completed, 18, 20)
        ).assertIsDisplayed()
    }

    @Test
    fun `speaker capsule shows info and opens speech preview`() {
        val app = setUpApp()
        var opened = 0
        val state = ReadAloudPlayerUiState(
            speakerName = "林墨",
            currentVoiceName = "清朗少年音",
            currentEmotion = "whispering",
            currentSegmentId = "speech-segment:1",
            enableSpeechEmotion = true,
        )
        setOverlayContent {
            ReadAloudSpeakerCapsule(
                state = state,
                onOpenSpeechPreview = { opened++ },
            )
        }
        compose.onNodeWithText("林墨", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("清朗少年音", useUnmergedTree = true).assertExists()
        compose.onNodeWithText(
            app.getString(R.string.read_aloud_emotion_whispering),
            useUnmergedTree = true,
        ).assertExists()
        val description = app.getString(
            R.string.read_aloud_speaker_capsule_cd,
            "林墨",
            "清朗少年音",
        )
        compose.onNodeWithContentDescription(description).performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `speaker capsule hides emotion tag when emotion switch is off`() {
        val app = setUpApp()
        val state = ReadAloudPlayerUiState(
            speakerName = "林墨",
            currentVoiceName = "清朗少年音",
            currentEmotion = "whispering",
            currentSegmentId = "speech-segment:1",
            enableSpeechEmotion = false,
        )
        setOverlayContent {
            ReadAloudSpeakerCapsule(state = state)
        }
        compose.onNodeWithText("林墨", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("清朗少年音", useUnmergedTree = true).assertExists()
        compose.onNodeWithText(
            app.getString(R.string.read_aloud_emotion_whispering),
            useUnmergedTree = true,
        ).assertDoesNotExist()
    }

    @Test
    fun `speaker capsule hidden without speaker info`() {
        val app = setUpApp()
        setOverlayContent {
            ReadAloudSpeakerCapsule(state = ReadAloudPlayerUiState())
        }
        compose.onNodeWithText("林墨", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `cover meta row hides legacy speaker chip when new speaker capsule shows`() {
        val app = setUpApp()
        val state = ReadAloudPlayerUiState(
            speakerName = "narrator",
            engineName = "1.百度",
            currentVoiceName = "1.百度",
            currentSegmentId = "speech-segment:1",
            speed = 20,
        )
        setOverlayContent {
            ReadAloudCoverMetaRow(state = state, onIntent = {})
        }
        val legacy = app.getString(
            R.string.read_aloud_speaker_engine,
            "narrator",
            "1.百度",
        )
        compose.onNodeWithText(legacy).assertDoesNotExist()
        compose.onNodeWithText("${formatReadAloudSpeedLabel(state.speed)}x").assertExists()
        assertTrue(shouldShowReadAloudSpeakerCapsule(state))
    }

    @Test
    fun `cover meta row keeps legacy speaker chip when new capsule is hidden`() {
        val app = setUpApp()
        val state = ReadAloudPlayerUiState(
            speakerName = "narrator",
            engineName = "1.百度",
            speed = 20,
        )
        setOverlayContent {
            ReadAloudCoverMetaRow(state = state, onIntent = {})
        }
        val legacy = app.getString(
            R.string.read_aloud_speaker_engine,
            "narrator",
            "1.百度",
        )
        compose.onNodeWithText(legacy).assertExists()
        compose.onNodeWithText("${formatReadAloudSpeedLabel(state.speed)}x").assertExists()
        assertFalse(shouldShowReadAloudSpeakerCapsule(state))
    }
}

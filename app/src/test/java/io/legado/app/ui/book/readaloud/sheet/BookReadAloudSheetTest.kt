package io.legado.app.ui.book.readaloud.sheet

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import io.legado.app.R
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.ui.theme.AppTheme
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
import org.robolectric.shadows.ShadowDialog
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w600dp-h1200dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class BookReadAloudSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        state: BookReadAloudSheetUiState,
        onIntent: (BookReadAloudSheetIntent) -> Unit = {},
    ) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    BookReadAloudSheet(state = state, onIntent = onIntent)
                }
            }
        }
    }

    @Test
    fun `single page sheet shows book section and cache controls without tabs`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookReadAloudSheetIntent>()
        setContent(
            state = BookReadAloudSheetUiState(
                visible = true,
                bookName = "Test Book",
                chapterIndex = 2,
                narratorVoiceName = "Qingsong",
                narratorFollowsGlobal = true,
                globalDefaultVoiceName = "Qingsong",
                castCount = 2,
                castTotalCount = 5,
                preCache = ChapterPreCacheState(
                    bookUrl = "book",
                    chapterIndex = 2,
                    status = ChapterPreCacheStatus.Idle,
                ),
                speed = 10,
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_group_book)).assertIsDisplayed()
        compose.onNodeWithText(
            app.getString(R.string.book_read_aloud_follow_global_named, "Qingsong")
        ).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_cast_table)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_cast_voiced_ratio, 2, 5)).assertIsDisplayed()
        val previewTitle = app.getString(R.string.book_read_aloud_preview)
        assertFalse("row 3 title is still truncated", previewTitle.startsWith("Chapter line"))
        compose.onNodeWithText(previewTitle).assertIsDisplayed()
        val previewLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(previewTitle, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action?.invoke(previewLayouts)
        assertTrue("missing row 3 title layout", previewLayouts.isNotEmpty())
        val previewLayout = previewLayouts.first()
        assertFalse("row 3 title truncated", previewLayout.multiParagraph.didExceedMaxLines)
        assertEquals(
            "row 3 title truncated",
            previewTitle.length,
            previewLayout.getLineEnd(previewLayout.lineCount - 1, visibleEnd = true),
        )
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_group_cache)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_precache_idle)).assertIsDisplayed()
        compose.onNodeWithText("1.5x").assertIsDisplayed()
        compose.onNodeWithTag("book_sheet_narrator").performClick()
        assertEquals(BookReadAloudSheetIntent.OpenNarratorPicker, intents.last())
        compose.onNodeWithTag("book_sheet_precache_action").performClick()
        assertEquals(BookReadAloudSheetIntent.PreCacheChapter, intents.last())
        compose.onNodeWithTag("book_sheet_fullscreen").performClick()
        assertEquals(BookReadAloudSheetIntent.OpenFullscreenPlayer, intents.last())
        compose.onNodeWithTag("book_sheet_global_settings").performClick()
        assertEquals(BookReadAloudSheetIntent.OpenGlobalSettings, intents.last())
    }

    @Test
    fun `fullscreen host offers classic panel switch`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookReadAloudSheetIntent>()
        setContent(
            state = BookReadAloudSheetUiState(
                visible = true,
                chapterIndex = 0,
                isFullscreenHost = true,
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_classic_panel))
            .assertIsDisplayed()
        compose.onNodeWithTag("book_sheet_fullscreen").performClick()
        assertEquals(BookReadAloudSheetIntent.SwitchToClassicPanel, intents.last())
    }

    @Test
    fun `completed pre-cache shows cached state and clear action instead of cache action`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookReadAloudSheetIntent>()
        setContent(
            state = BookReadAloudSheetUiState(
                visible = true,
                chapterIndex = 1,
                preCache = ChapterPreCacheState(
                    bookUrl = "book",
                    chapterIndex = 1,
                    status = ChapterPreCacheStatus.Completed,
                    cachedCount = 4,
                    totalCount = 4,
                ),
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_precache_done_progress, 4, 4))
            .assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_precache_clear))
            .assertIsDisplayed()
        compose.onAllNodesWithText(app.getString(R.string.book_read_aloud_precache_action))
            .assertCountEquals(0)
        compose.onNodeWithTag("book_sheet_precache_clear").performClick()
        assertEquals(BookReadAloudSheetIntent.ClearChapterCache, intents.last())
    }

    @Test
    fun `running or empty pre-cache never offers clear action`() {
        val app = RuntimeEnvironment.getApplication()
        val state = mutableStateOf(
            BookReadAloudSheetUiState(
                visible = true,
                chapterIndex = 1,
                preCache = ChapterPreCacheState(
                    bookUrl = "book",
                    chapterIndex = 1,
                    status = ChapterPreCacheStatus.Running,
                    cachedCount = 4,
                    totalCount = 4,
                ),
            )
        )
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    BookReadAloudSheet(state = state.value, onIntent = {})
                }
            }
        }
        compose.onAllNodesWithText(app.getString(R.string.book_read_aloud_precache_clear))
            .assertCountEquals(0)
        compose.runOnIdle {
            state.value = state.value.copy(
                preCache = state.value.preCache.copy(
                    status = ChapterPreCacheStatus.Completed,
                    cachedCount = 0,
                    totalCount = 0,
                )
            )
        }
        compose.onAllNodesWithText(app.getString(R.string.book_read_aloud_precache_clear))
            .assertCountEquals(0)
    }

    @Test
    fun `configured cast count counts bound character subjects`() {
        val bindings = listOf(
            BookVoiceBinding(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                voiceId = "v-narrator",
            ),
            BookVoiceBinding(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "char-1",
                voiceId = "v-1",
            ),
            BookVoiceBinding(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "char-1",
                voiceId = "v-1",
            ),
            BookVoiceBinding(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "char-2",
                voiceId = "v-2",
            ),
            BookVoiceBinding(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "char-3",
                voiceId = "",
            ),
        )
        assertEquals(2, countConfiguredBookCharacters(bindings))
    }

    @Test
    fun `running pre-cache shows progress and cancel`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookReadAloudSheetIntent>()
        setContent(
            state = BookReadAloudSheetUiState(
                visible = true,
                bookName = "Test Book",
                chapterIndex = 0,
                preCache = ChapterPreCacheState(
                    bookUrl = "book",
                    chapterIndex = 0,
                    status = ChapterPreCacheStatus.Running,
                    cachedCount = 2,
                    totalCount = 5,
                ),
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_precache_progress, 2, 5))
            .assertIsDisplayed()
        compose.onNodeWithTag("book_sheet_precache_action").performClick()
        assertTrue(intents.contains(BookReadAloudSheetIntent.CancelPreCache))
    }

    private fun setDismissibleContent(
        visible: MutableState<Boolean>,
        onDismiss: () -> Unit,
    ) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    BookReadAloudSheet(
                        state = BookReadAloudSheetUiState(
                            visible = visible.value,
                            bookName = "Test Book",
                            chapterIndex = 0,
                        ),
                        onIntent = { intent ->
                            if (intent == BookReadAloudSheetIntent.Dismiss) {
                                onDismiss()
                                visible.value = false
                            }
                        },
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `tapping outside the read aloud sheet emits dismiss`() {
        val app = RuntimeEnvironment.getApplication()
        var dismissals = 0
        setDismissibleContent(mutableStateOf(true)) { dismissals++ }

        compose.onAllNodes(isRoot()).onLast().performTouchInput {
            click(Offset(center.x, 4f))
        }
        compose.waitForIdle()

        assertEquals(1, dismissals)
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_group_book))
            .assertDoesNotExist()
    }

    @Test
    fun `swiping down the read aloud sheet emits dismiss`() {
        val app = RuntimeEnvironment.getApplication()
        var dismissals = 0
        setDismissibleContent(mutableStateOf(true)) { dismissals++ }
        val group = compose.onNodeWithText(app.getString(R.string.book_read_aloud_group_book))
        val bounds = group.fetchSemanticsNode().boundsInRoot

        compose.onAllNodes(isRoot()).onLast().performTouchInput {
            down(Offset(bounds.center.x, bounds.top + 4f))
            moveBy(Offset(0f, 120f), delayMillis = 100)
            moveBy(Offset(0f, 480f), delayMillis = 200)
            up()
        }
        compose.waitForIdle()

        assertEquals(1, dismissals)
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_group_book))
            .assertDoesNotExist()
    }

    @Test
    fun `system back closes the read aloud sheet`() {
        val app = RuntimeEnvironment.getApplication()
        var dismissals = 0
        setDismissibleContent(mutableStateOf(true)) { dismissals++ }
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue("expected modal sheet dialog", dialog != null)

        compose.runOnIdle { dialog.onBackPressed() }
        compose.waitForIdle()

        assertEquals(1, dismissals)
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_group_book))
            .assertDoesNotExist()
    }

    @Test
    fun `cast table row shows voiced progress for active characters or empty label`() {
        val app = RuntimeEnvironment.getApplication()
        val state = mutableStateOf(
            BookReadAloudSheetUiState(
                visible = true,
                bookName = "角色计数测试书",
                castCount = 0,
                castTotalCount = 3,
            )
        )
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    BookReadAloudSheet(state = state.value, onIntent = {})
                }
            }
        }
        // 3 个活跃角色、0 个已绑音色：显示「已配音 0/3 位」而不是「0 位角色」
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_cast_voiced_ratio, 0, 3))
            .assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_cast_count, 0))
            .assertDoesNotExist()

        compose.runOnIdle {
            state.value = state.value.copy(castCount = 2, castTotalCount = 3)
        }
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_cast_voiced_ratio, 2, 3))
            .assertIsDisplayed()

        compose.runOnIdle {
            state.value = state.value.copy(castCount = 0, castTotalCount = 0)
        }
        compose.onNodeWithText(app.getString(R.string.book_read_aloud_cast_empty))
            .assertIsDisplayed()
    }
}

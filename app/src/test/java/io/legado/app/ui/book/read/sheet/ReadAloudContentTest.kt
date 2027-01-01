package io.legado.app.ui.book.read.sheet

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import io.legado.app.R
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.ui.book.read.ReadBookIntent
import io.legado.app.ui.book.read.ReadBookUiState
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
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ReadAloudContentTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        state: ReadBookUiState = ReadBookUiState(),
        onIntent: (ReadBookIntent) -> Unit = {},
        onShowReadAloudConfig: () -> Unit = {},
    ) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    ReadAloudContent(
                        state = state,
                        onIntent = onIntent,
                        onDismissRequest = {},
                        onOpenChapterList = {},
                        onGoToBackground = {},
                        onOpenMainMenu = {},
                        onShowReadAloudConfig = onShowReadAloudConfig,
                        onShowTimerSettings = {},
                    )
                }
            }
        }
    }

    @Test
    fun `classic speed uses formatted multiplier label`() {
        setContent(state = ReadBookUiState(readAloudTtsSpeechRate = 16))
        compose.onNodeWithText("2.1x").assertIsDisplayed()
    }

    @Test
    fun `classic speed subtitle fits without ellipsis`() {
        val app = RuntimeEnvironment.getApplication()
        setContent()
        val subtitle = app.getString(R.string.read_aloud_speed_summary)
        val node = compose.onNodeWithText(subtitle, useUnmergedTree = true)
        node.assertExists()
        val results = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
            .action?.invoke(results)
        assertTrue("missing text layout result", results.isNotEmpty())
        val layout = results.first()
        val lastLineEnd = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        assertFalse("speed subtitle truncated", layout.multiParagraph.didExceedMaxLines)
        assertEquals("speed subtitle truncated", subtitle.length, lastLineEnd)
    }

    @Test
    fun `classic settings button opens read aloud config sheet`() {
        val app = RuntimeEnvironment.getApplication()
        var opened = 0
        setContent(onShowReadAloudConfig = { opened++ })
        compose.onNodeWithContentDescription(app.getString(R.string.setting)).performClick()
        assertEquals(1, opened)
    }
}

package io.legado.app.ui.book.read.sheet

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.ui.theme.AppTheme
import org.junit.Assert.assertEquals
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
@Config(application = Application::class, sdk = [35], qualifiers = "en-rUS-ldltr-sw411dp-w891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class TtsConcurrencySettingUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun setUpApp(): Application {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        return app
    }

    private fun setContent(initial: Int, onChanged: (Int) -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(AppUiConfiguration()) {
                    Box(Modifier.fillMaxSize()) {
                        var value by remember { mutableIntStateOf(initial) }
                        TtsConcurrencySettingItem(
                            value = value,
                            onValueChange = {
                                value = it
                                onChanged(it)
                            },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `shows default five with title and summary and steps up and down`() {
        val app = setUpApp()
        val changes = mutableListOf<Int>()
        setContent(initial = 5) { changes += it }

        compose.onNodeWithText(app.getString(R.string.tts_concurrency_title)).assertExists()
        compose.onNodeWithText(app.getString(R.string.tts_concurrency_summary)).assertExists()
        compose.onNodeWithText("5").assertExists()

        val decrease = app.getString(R.string.a11y_decrease)
        val increase = app.getString(R.string.a11y_increase)
        compose.onNodeWithContentDescription(decrease)
            .assertExists()
            .assertIsEnabled()
            .assertHeightIsEqualTo(48.dp)
            .performClick()
        compose.onNodeWithContentDescription(increase)
            .assertExists()
            .assertIsEnabled()
            .assertHeightIsEqualTo(48.dp)
            .performClick()
        compose.waitForIdle()
        assertEquals(listOf(4, 5), changes)
        compose.onNodeWithText("5").assertExists()
    }

    @Test
    fun `disables decrease at lower bound and increase at upper bound`() {
        val app = setUpApp()
        setContent(initial = 1) {}
        compose.onNodeWithContentDescription(app.getString(R.string.a11y_decrease))
            .assertIsNotEnabled()
        compose.onNodeWithContentDescription(app.getString(R.string.a11y_increase))
            .assertIsEnabled()
        compose.onNodeWithText("1").assertExists()
    }

    @Test
    fun `disables increase at upper bound sixteen`() {
        val app = setUpApp()
        setContent(initial = 16) {}
        compose.onNodeWithContentDescription(app.getString(R.string.a11y_increase))
            .assertIsNotEnabled()
        compose.onNodeWithContentDescription(app.getString(R.string.a11y_decrease))
            .assertIsEnabled()
        compose.onNodeWithText("16").assertExists()
    }
}

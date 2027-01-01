package io.legado.app.ui.book.readaloud.casting

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import io.legado.app.R
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.emptyFlow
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
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class BookVoiceCastingVoiceEntryTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(state: BookVoiceCastingUiState) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    BookVoiceCastingScreen(
                        state = state,
                        onIntent = {},
                        effects = emptyFlow(),
                        onBack = {},
                        onManageCloudTts = {},
                        onOpenCharacterDetail = {},
                    )
                }
            }
        }
    }

    @Test
    fun `each character row exposes a 48dp voice entry that opens the picker`() {
        val app = RuntimeEnvironment.getApplication()
        setContent(
            BookVoiceCastingUiState(
                bookUrl = "book://casting",
                isLoading = false,
                items = persistentListOf(
                    VoiceCastingItemUi(
                        subjectType = "narrator",
                        subjectId = "narrator",
                        kind = CastingSubjectKind.Narrator,
                        name = "Narrator",
                    ),
                    VoiceCastingItemUi(
                        subjectType = "character",
                        subjectId = "char-1",
                        kind = CastingSubjectKind.Character,
                        name = "Fushun",
                        hasBinding = true,
                        voiceId = "voice-1",
                        voiceName = "Qingsong",
                        voiceAvailable = true,
                    ),
                ),
                voices = persistentListOf(
                    VoiceOptionUi(
                        id = "voice-1",
                        name = "Qingsong",
                        engineType = "cloud_tts",
                        engineName = "Fish Audio",
                        selectable = true,
                    ),
                ),
            )
        )
        val entry = compose.onNodeWithTag("cast_voice_entry_char-1")
        entry.assertIsDisplayed()
        val bounds = entry.getUnclippedBoundsInRoot()
        assertTrue("width=${bounds.width}", bounds.width >= 48.dp)
        assertTrue("height=${bounds.height}", bounds.height >= 48.dp)
        entry.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.voice_picker_title_character))
            .assertIsDisplayed()
    }
}

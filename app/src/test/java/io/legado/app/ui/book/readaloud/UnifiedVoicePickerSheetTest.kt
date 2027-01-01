package io.legado.app.ui.book.readaloud

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.legado.app.R
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceItemUi
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Assert.assertEquals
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
class UnifiedVoicePickerSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        state: UnifiedVoicePickerUiState,
        onIntent: (UnifiedVoicePickerIntent) -> Unit = {},
    ) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    UnifiedVoicePickerSheet(state = state, onIntent = onIntent)
                }
            }
        }
    }

    private fun sampleState() = UnifiedVoicePickerUiState(
        visible = true,
        showFollowGlobal = true,
        followGlobal = true,
        globalDefaultVoiceName = "Qingsong",
        savedVoices = persistentListOf(
            UnifiedVoiceOptionUi(
                id = "voice-1",
                name = "Qingsong",
                subtitle = "Fish Audio",
                sampleAudioUrl = "https://example.com/qingsong.mp3",
                isGlobalDefault = true,
                selected = false,
            ),
        ),
        online = UnifiedOnlineVoicesUi(
            items = persistentListOf(
                FishAudioVoiceItemUi(
                    id = "online-1",
                    displayName = "Wenrun",
                    voiceGender = "male",
                    sampleAudioUrl = "https://example.com/wenrun.mp3",
                    descriptor = CloudTtsVoiceDescriptor(id = "online-1", displayName = "Wenrun"),
                ),
            ),
        ),
    )

    @Test
    fun `follow global and online list intents`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<UnifiedVoicePickerIntent>()
        setContent(sampleState(), onIntent = { intents += it })
        compose.onNodeWithText(app.getString(R.string.voice_picker_follow_global_named, "Qingsong"))
            .assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.voice_picker_current_effective)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.voice_picker_online)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.voice_picker_filter_popular)).assertIsDisplayed()
        compose.onNodeWithText("Wenrun").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.voice_picker_follow_global_named, "Qingsong"))
            .performClick()
        assertEquals(UnifiedVoicePickerIntent.FollowGlobalSelected, intents.last())
        compose.onNodeWithTag("online_preview_online-1").performClick()
        assertEquals(UnifiedVoicePickerIntent.ToggleOnlinePreview("online-1"), intents.last())
        compose.onNodeWithText(app.getString(R.string.voice_picker_select)).performClick()
        assertEquals(
            UnifiedVoicePickerIntent.SelectOnlineVoice(
                FishAudioVoiceItemUi(
                    id = "online-1",
                    displayName = "Wenrun",
                    voiceGender = "male",
                    sampleAudioUrl = "https://example.com/wenrun.mp3",
                    descriptor = CloudTtsVoiceDescriptor(id = "online-1", displayName = "Wenrun"),
                )
            ),
            intents.last(),
        )
    }

    @Test
    fun `online row matching global default shows neutral global badge instead of added`() {
        val app = RuntimeEnvironment.getApplication()
        val base = sampleState()
        setContent(
            base.copy(
                globalDefaultSpeakerId = "online-1",
                online = base.online.copy(addedVoiceIds = persistentSetOf("online-1")),
            )
        )
        compose.onNodeWithText(app.getString(R.string.voice_picker_global_default))
            .assertIsDisplayed()
        compose.onAllNodesWithText(app.getString(R.string.voice_picker_added))
            .assertCountEquals(0)
    }

    @Test
    fun `saved tab neutral global badge while following global and preview intent`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<UnifiedVoicePickerIntent>()
        setContent(sampleState(), onIntent = { intents += it })
        compose.onNodeWithText(app.getString(R.string.voice_picker_my_voices, 1)).performClick()
        assertEquals(
            UnifiedVoicePickerIntent.SelectTab(UnifiedVoicePickerTab.Mine),
            intents.last(),
        )
        compose.onNodeWithText("Qingsong").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.voice_picker_global_default)).assertIsDisplayed()
        compose.onAllNodesWithText(app.getString(R.string.voice_picker_select)).assertCountEquals(0)
        compose.onNodeWithTag("saved_preview_voice-1").performClick()
        assertEquals(UnifiedVoicePickerIntent.ToggleSavedPreview("voice-1"), intents.last())
    }

    @Test
    fun `saved tab selects non-global voice`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<UnifiedVoicePickerIntent>()
        setContent(
            sampleState().copy(
                followGlobal = false,
                savedVoices = persistentListOf(
                    UnifiedVoiceOptionUi(
                        id = "voice-2",
                        name = "Wenrun",
                        sampleAudioUrl = "https://example.com/wenrun.mp3",
                        isGlobalDefault = false,
                        selected = false,
                    ),
                ),
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.voice_picker_my_voices, 1)).performClick()
        compose.onNodeWithText(app.getString(R.string.voice_picker_select)).performClick()
        assertEquals(UnifiedVoicePickerIntent.SelectSavedVoice("voice-2"), intents.last())
    }

    @Test
    fun `empty saved list offers online library action`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<UnifiedVoicePickerIntent>()
        setContent(
            sampleState().copy(savedVoices = persistentListOf()),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.voice_picker_my_voices, 0)).performClick()
        compose.onNodeWithText(app.getString(R.string.voice_picker_browse_online))
            .assertIsDisplayed()
        compose.onNodeWithTag("voice_picker_browse_online").performClick()
        assertEquals(
            UnifiedVoicePickerIntent.SelectTab(UnifiedVoicePickerTab.Online),
            intents.last(),
        )
    }

    @Test
    fun `missing gateway shows prompt and opens gateway settings`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<UnifiedVoicePickerIntent>()
        setContent(
            sampleState().copy(gatewayConfigured = false),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.voice_picker_gateway_missing))
            .assertIsDisplayed()
        compose.onNodeWithTag("voice_picker_configure_gateway").performClick()
        assertEquals(UnifiedVoicePickerIntent.OpenGatewaySettings, intents.last())
    }

    @Test
    fun `manual id opens dialog instead of inline stacking`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<UnifiedVoicePickerIntent>()
        setContent(sampleState(), onIntent = { intents += it })
        compose.onAllNodesWithTag("voice_picker_manual_id_field").assertCountEquals(0)
        compose.onNodeWithTag("voice_picker_manual_id_toggle").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.voice_picker_manual_dialog_title))
            .assertExists()
        compose.onNodeWithTag("voice_picker_manual_id_field").assertExists()
        compose.onNodeWithTag("voice_picker_manual_name_field").assertExists()
    }

    @Test
    fun `saved voice with unavailable gateway cannot be selected and shows configure prompt`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<UnifiedVoicePickerIntent>()
        setContent(
            sampleState().copy(
                followGlobal = false,
                savedVoices = persistentListOf(
                    UnifiedVoiceOptionUi(
                        id = "voice-1",
                        name = "Qingsong",
                        subtitle = "Fish Audio",
                        sampleAudioUrl = "https://example.com/qingsong.mp3",
                        engineConfigured = false,
                        selectable = false,
                    ),
                ),
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.voice_picker_my_voices, 1)).performClick()
        compose.onNodeWithText(app.getString(R.string.voice_picker_saved_gateway_unavailable))
            .assertIsDisplayed()
        compose.onAllNodesWithText(app.getString(R.string.voice_picker_select))
            .assertCountEquals(0)
        compose.onNodeWithTag("saved_configure_gateway_voice-1").performClick()
        assertEquals(UnifiedVoicePickerIntent.OpenGatewaySettings, intents.last())
        assertTrue(intents.none { it is UnifiedVoicePickerIntent.SelectSavedVoice })
    }
}

package io.legado.app.ui.book.readaloud.global

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.legado.app.R
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.ui.book.readaloud.cache.TtsCacheViewModel
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioQuickConfigUi
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioQuickStatus
import io.legado.app.ui.theme.AppTheme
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
class GlobalReadAloudSettingsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        state: GlobalReadAloudSettingsUiState,
        onIntent: (GlobalReadAloudSettingsIntent) -> Unit = {},
        focusGatewayRequest: Int = 0,
    ) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    GlobalReadAloudSettingsScreen(
                        state = state,
                        onIntent = onIntent,
                        onBackClick = {},
                        focusGatewayRequest = focusGatewayRequest,
                    )
                }
            }
        }
    }

    @Test
    fun `renders four cards status badge and model grid`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<GlobalReadAloudSettingsIntent>()
        setContent(
            state = GlobalReadAloudSettingsUiState(
                fish = FishAudioQuickConfigUi(
                    engineId = "fish",
                    apiKey = "key",
                    baseUrl = "https://gateway.example.com/v1",
                    model = CloudTtsFishAudio.FREE_MODEL,
                    status = FishAudioQuickStatus.Connected,
                ),
                showUpgradeBanner = true,
                narratorVoiceName = "Qingsong",
                voiceLibraryCount = 3,
                concurrency = 5,
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_voice_service)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_status_connected)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_voices_and_narrator)).assertIsDisplayed()
        val list = compose.onNodeWithTag("global_read_aloud_list")
        list.performScrollToNode(hasText(app.getString(R.string.global_read_aloud_ai_section)))
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_ai_section)).assertIsDisplayed()
        list.performScrollToNode(hasText(app.getString(R.string.global_read_aloud_playback_cache)))
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_playback_cache)).assertIsDisplayed()
        list.performScrollToNode(hasText(app.getString(R.string.global_read_aloud_concurrency_title)))
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_concurrency_title)).assertIsDisplayed()
        list.performScrollToNode(hasTestTag("global_model_free"))
        compose.onNodeWithTag("global_model_free").assertIsDisplayed()
        compose.onNodeWithTag("global_model_secondary").assertIsDisplayed()
        compose.onNodeWithTag("global_model_paid").assertIsDisplayed()
        compose.onNodeWithTag("global_model_custom").assertIsDisplayed()
        compose.onNodeWithTag("global_model_custom").performClick()
        assertTrue(intents.contains(GlobalReadAloudSettingsIntent.SetCustomModelExpanded(true)))
        list.performScrollToNode(hasText(app.getString(R.string.global_read_aloud_upgrade_dismiss)))
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_upgrade_dismiss)).performClick()
        assertTrue(intents.contains(GlobalReadAloudSettingsIntent.DismissUpgradeBanner))
    }

    @Test
    fun `custom model reveals single line field and concurrency clamps at bounds`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<GlobalReadAloudSettingsIntent>()
        setContent(
            state = GlobalReadAloudSettingsUiState(
                fish = FishAudioQuickConfigUi(
                    engineId = "fish",
                    model = "custom/model",
                    customModelExpanded = true,
                ),
                concurrency = ReadAloudSettings.TTS_CONCURRENCY_MAX,
            ),
            onIntent = { intents += it },
        )
        val list = compose.onNodeWithTag("global_read_aloud_list")
        list.performScrollToNode(hasTestTag("global_custom_model_field"))
        compose.onNodeWithTag("global_custom_model_field").assertIsDisplayed()
        list.performScrollToNode(hasContentDescription(app.getString(R.string.a11y_increase)))
        compose.onNodeWithContentDescription(app.getString(R.string.a11y_increase))
            .assertIsNotEnabled()
        compose.onNodeWithContentDescription(app.getString(R.string.a11y_decrease))
            .performClick()
        assertEquals(
            listOf<GlobalReadAloudSettingsIntent>(
                GlobalReadAloudSettingsIntent.SetConcurrency(
                    ReadAloudSettings.TTS_CONCURRENCY_MAX - 1,
                )
            ),
            intents,
        )
    }

    @Test
    fun `configured badge maps correctly and custom preset highlight is exclusive`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<GlobalReadAloudSettingsIntent>()
        setContent(
            state = GlobalReadAloudSettingsUiState(
                fish = FishAudioQuickConfigUi(
                    engineId = "fish",
                    apiKey = "key",
                    baseUrl = "https://gateway.example.com/v1",
                    model = CloudTtsFishAudio.FREE_MODEL,
                    customModelExpanded = true,
                    status = FishAudioQuickStatus.Configured,
                ),
                aiConfigured = true,
                aiModelName = "Chat Model",
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_status_configured))
            .assertIsDisplayed()
        compose.onAllNodesWithText(app.getString(R.string.global_read_aloud_status_not_configured))
            .assertCountEquals(0)
        val list = compose.onNodeWithTag("global_read_aloud_list")
        list.performScrollToNode(hasTestTag("global_model_custom"))
        compose.onNodeWithTag("global_model_free").assertIsSelected()
        compose.onNodeWithTag("global_model_custom").assertIsNotSelected()
    }

    @Test
    fun `emotion switch is disabled when ai multi role master is off`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<GlobalReadAloudSettingsIntent>()
        setContent(
            state = GlobalReadAloudSettingsUiState(useMultiSpeaker = false),
            onIntent = { intents += it },
        )
        val list = compose.onNodeWithTag("global_read_aloud_list")
        list.performScrollToNode(hasText(app.getString(R.string.global_read_aloud_ai_emotion)))
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_ai_emotion))
            .assertIsNotEnabled()
        compose.onNodeWithText(app.getString(R.string.global_read_aloud_ai_emotion))
            .performClick()
        assertTrue(intents.none { it is GlobalReadAloudSettingsIntent.SetEnableSpeechEmotion })
    }

    @Test
    fun `focus gateway request focuses gateway address field`() {
        setContent(
            state = GlobalReadAloudSettingsUiState(),
            focusGatewayRequest = 1,
        )
        compose.waitForIdle()
        compose.onNodeWithTag("global_gateway_field").assertIsFocused()
    }

    @Test
    fun `general behavior exposes legacy switches cache clean days and banner action`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<GlobalReadAloudSettingsIntent>()
        setContent(
            state = GlobalReadAloudSettingsUiState(
                showUpgradeBanner = true,
                generalExpanded = true,
                cacheKeepChapters = 30,
                cacheSizeBytes = 2048L,
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithTag("global_upgrade_banner_action").performClick()
        assertTrue(intents.contains(GlobalReadAloudSettingsIntent.FocusGatewayConfig))
        val list = compose.onNodeWithTag("global_read_aloud_list")
        list.performScrollToNode(hasText(app.getString(R.string.audio_cache_clean_time)))
        compose.onNodeWithText(app.getString(R.string.audio_cache_clean_time)).performClick()
        assertTrue(intents.contains(GlobalReadAloudSettingsIntent.OpenCacheKeepChaptersPicker))
        // 保留章数规则说明挂在保留章数行自身，不再错挂到「缓存管理与清理」行
        val summaryText = app.getString(R.string.audio_cache_clean_time_summary, 30)
        val keepSummary = androidx.compose.ui.test.hasText(summaryText) and
            hasAnyAncestor(hasTestTag("global_settings_cache_keep_row"))
        val keepTrailing = androidx.compose.ui.test.hasText(
            app.getString(R.string.global_read_aloud_cache_clean_value, 30)
        ) and hasAnyAncestor(hasTestTag("global_settings_cache_keep_row"))
        list.performScrollToNode(hasText(summaryText))
        compose.onNode(keepSummary, useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        compose.onNode(keepTrailing, useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        list.performScrollToNode(hasText(app.getString(R.string.global_read_aloud_cache_manage)))
        compose.onNode(
            androidx.compose.ui.test.hasText(
                app.getString(R.string.global_read_aloud_cache_manage_summary)
            ) and hasAnyAncestor(hasTestTag("global_settings_cache_manage_row")),
            useUnmergedTree = true,
        ).performScrollTo().assertIsDisplayed()
        val keepSummaryBounds = compose.onNode(keepSummary, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val keepTrailingBounds = compose.onNode(keepTrailing, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "summary overlaps trailing: $keepSummaryBounds vs $keepTrailingBounds",
            keepSummaryBounds.right <= keepTrailingBounds.left,
        )
        compose.onAllNodesWithText(summaryText).assertCountEquals(1)
        compose.onNode(
            androidx.compose.ui.test.hasText(TtsCacheViewModel.formatSize(2048L)) and
                hasAnyAncestor(hasTestTag("global_settings_cache_manage_row")),
            useUnmergedTree = true,
        ).performScrollTo().assertIsDisplayed()
        list.performScrollToNode(hasText(app.getString(R.string.read_aloud_player_background)))
        compose.onNodeWithText(app.getString(R.string.read_aloud_player_background))
            .assertIsDisplayed()
        list.performScrollToNode(hasText(app.getString(R.string.ignore_audio_focus_title)))
        compose.onNodeWithText(app.getString(R.string.ignore_audio_focus_title)).performClick()
        assertTrue(intents.contains(GlobalReadAloudSettingsIntent.SetIgnoreAudioFocus(true)))
        list.performScrollToNode(hasText(app.getString(R.string.background_battery_optimization_title)))
        compose.onNodeWithText(app.getString(R.string.background_battery_optimization_title))
            .assertIsDisplayed()
        list.performScrollToNode(hasText(app.getString(R.string.read_aloud_android_media_control)))
        compose.onNodeWithText(app.getString(R.string.read_aloud_android_media_control)).assertIsDisplayed()
    }

    @Test
    fun `card one shows gateway guidance when not configured without upgrade banner`() {
        val app = RuntimeEnvironment.getApplication()
        setContent(
            state = GlobalReadAloudSettingsUiState(
                fish = FishAudioQuickConfigUi(status = FishAudioQuickStatus.NotConfigured),
                showUpgradeBanner = false,
            ),
        )
        compose.onNodeWithTag("global_gateway_guidance").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.read_aloud_gateway_guidance))
            .assertIsDisplayed()
    }

    @Test
    fun `card one hides gateway guidance while upgrade banner is shown`() {
        setContent(
            state = GlobalReadAloudSettingsUiState(
                fish = FishAudioQuickConfigUi(status = FishAudioQuickStatus.NotConfigured),
                showUpgradeBanner = true,
            ),
        )
        compose.onAllNodesWithTag("global_gateway_guidance").assertCountEquals(0)
    }

    @Test
    fun `min concurrency disables decrease`() {
        val app = RuntimeEnvironment.getApplication()
        setContent(
            state = GlobalReadAloudSettingsUiState(
                concurrency = ReadAloudSettings.TTS_CONCURRENCY_MIN,
            ),
        )
        val list = compose.onNodeWithTag("global_read_aloud_list")
        list.performScrollToNode(hasContentDescription(app.getString(R.string.a11y_decrease)))
        compose.onNodeWithContentDescription(app.getString(R.string.a11y_decrease))
            .assertIsNotEnabled()
    }

    @Test
    fun `global default casting entry shows summary and dispatches open intent`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<GlobalReadAloudSettingsIntent>()
        setContent(
            state = GlobalReadAloudSettingsUiState(
                defaultCastingConfiguredCount = 3,
            ),
            onIntent = { intents += it },
        )
        compose.onNodeWithTag("global_read_aloud_list")
            .performScrollToNode(hasTestTag("global_default_casting_entry"))
        compose.onNodeWithTag("global_default_casting_entry")
            .assertIsDisplayed()
            .performClick()
        assertTrue(GlobalReadAloudSettingsIntent.OpenGlobalDefaultCasting in intents)
        compose.onNodeWithText(app.getString(R.string.global_default_casting_title)).assertIsDisplayed()
        compose.onNodeWithText(
            app.getString(R.string.global_default_casting_configured_count, 3)
        ).assertIsDisplayed()
    }
}

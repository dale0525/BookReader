package io.legado.app.ui.book.read.sheet

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.legado.app.R
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.ui.book.read.ReadBookIntent
import io.legado.app.ui.book.read.ReadBookUiState
import io.legado.app.ui.book.readaloud.cloudtts.CloudTtsTab
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerUiState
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
class ReadAloudConfigContentAiPanelTest {

    @get:Rule
    val compose = createComposeRule()

    private fun setUpApp(): Application {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        return app
    }

    private fun setContent(content: @androidx.compose.runtime.Composable () -> Unit) {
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
    fun `master off disables and greys emotion switch`() {
        val app = setUpApp()
        var masterChanges: List<Boolean> = emptyList()
        var emotionChanges: List<Boolean> = emptyList()
        setContent {
            ReadAloudAiToggleCard(
                useMultiSpeaker = false,
                enableSpeechEmotion = true,
                onUseMultiSpeakerChange = { masterChanges = masterChanges + it },
                onEnableSpeechEmotionChange = { emotionChanges = emotionChanges + it },
            )
        }
        val emotionTitle = app.getString(R.string.read_aloud_ai_emotion_title)
        compose.onNode(hasText(emotionTitle) and isToggleable())
            .assertIsOn()
            .assertIsNotEnabled()
            .performClick()
        compose.waitForIdle()
        assertTrue(emotionChanges.isEmpty())

        compose.onNode(
            hasText(app.getString(R.string.read_aloud_ai_master_title)) and isToggleable()
        ).performClick()
        compose.waitForIdle()
        assertEquals(listOf(true), masterChanges)
    }

    @Test
    fun `master on keeps emotion switch clickable`() {
        val app = setUpApp()
        var masterChanges: List<Boolean> = emptyList()
        var emotionChanges: List<Boolean> = emptyList()
        setContent {
            ReadAloudAiToggleCard(
                useMultiSpeaker = true,
                enableSpeechEmotion = true,
                onUseMultiSpeakerChange = { masterChanges = masterChanges + it },
                onEnableSpeechEmotionChange = { emotionChanges = emotionChanges + it },
            )
        }
        val emotion = compose.onNode(
            hasText(app.getString(R.string.read_aloud_ai_emotion_title)) and isToggleable()
        )
            .assertIsOn()
            .assertIsEnabled()
        emotion.performClick()
        compose.waitForIdle()
        assertEquals(listOf(false), emotionChanges)

        compose.onNode(
            hasText(app.getString(R.string.read_aloud_ai_master_title)) and isToggleable()
        ).performClick()
        compose.waitForIdle()
        assertEquals(listOf(false), masterChanges)
    }

    @Test
    fun `readiness card shows all ready state`() {
        val app = setUpApp()
        var fishClicks = 0
        var voiceClicks = 0
        var aiClicks = 0
        setContent {
            ReadAloudAiReadinessCard(
                readiness = ReadAloudAiReadiness(
                    fishReady = true,
                    fishModelName = "s3-pro-free",
                    narratorVoiceName = "清朗少年音",
                    aiConfigured = true,
                    aiModelName = "GPT-4o",
                ),
                onConfigureFish = { fishClicks++ },
                onSelectNarratorVoice = { voiceClicks++ },
                onConfigureAi = { aiClicks++ },
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_fish_ready, "s3-pro-free"))
            .assertExists()
        compose.onNodeWithText("清朗少年音").assertExists()
        compose.onNodeWithText("GPT-4o").assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_action_configure))
            .assertDoesNotExist()

        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_fish))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_narrator))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_model))
            .performClick()
        compose.waitForIdle()
        assertEquals(1, fishClicks)
        assertEquals(1, voiceClicks)
        assertEquals(1, aiClicks)
    }

    @Test
    fun `readiness card shows all unconfigured state with actions`() {
        val app = setUpApp()
        var fishClicks = 0
        var voiceClicks = 0
        var aiClicks = 0
        setContent {
            ReadAloudAiReadinessCard(
                readiness = ReadAloudAiReadiness(),
                onConfigureFish = { fishClicks++ },
                onSelectNarratorVoice = { voiceClicks++ },
                onConfigureAi = { aiClicks++ },
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_fish_not_ready))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_narrator_not_selected))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_model_not_configured))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_action_select_voice))
            .assertExists()

        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_fish))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_narrator))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_model))
            .performClick()
        compose.waitForIdle()
        assertEquals(1, fishClicks)
        assertEquals(1, voiceClicks)
        assertEquals(1, aiClicks)
    }

    @Test
    fun `readiness card shows fish ready with ai unconfigured`() {
        val app = setUpApp()
        var fishClicks = 0
        var voiceClicks = 0
        var aiClicks = 0
        setContent {
            ReadAloudAiReadinessCard(
                readiness = ReadAloudAiReadiness(
                    fishReady = true,
                    fishModelName = "s3-pro",
                    narratorVoiceName = "",
                    aiConfigured = false,
                    aiModelName = "",
                ),
                onConfigureFish = { fishClicks++ },
                onSelectNarratorVoice = { voiceClicks++ },
                onConfigureAi = { aiClicks++ },
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_fish_ready, "s3-pro"))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_narrator_not_selected))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_model_not_configured))
            .assertExists()

        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_model))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_narrator))
            .performClick()
        compose.waitForIdle()
        assertEquals(1, aiClicks)
        assertEquals(1, voiceClicks)
        assertEquals(0, fishClicks)
    }

    @Test
    fun `readiness card shows invalid fish key state instead of ready`() {
        val app = setUpApp()
        setContent {
            ReadAloudAiReadinessCard(
                readiness = ReadAloudAiReadiness(
                    fishReady = true,
                    fishKeyInvalid = true,
                    fishModelName = "s3-pro",
                    narratorVoiceName = "",
                    aiConfigured = false,
                ),
                onConfigureFish = {},
                onSelectNarratorVoice = {},
                onConfigureAi = {},
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_fish_invalid_key))
            .assertExists()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_fish_ready, "s3-pro"))
            .assertDoesNotExist()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_fish))
            .assertExists()
    }

    @Test
    fun `quick entries invoke callbacks`() {
        val app = setUpApp()
        var castingClicks = 0
        var previewClicks = 0
        setContent {
            ReadAloudAiQuickEntriesCard(
                onOpenVoiceCasting = { castingClicks++ },
                onOpenSpeechPreview = { previewClicks++ },
            )
        }
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_quick_casting_title))
            .performClick()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_quick_preview_title))
            .performClick()
        compose.waitForIdle()
        assertEquals(1, castingClicks)
        assertEquals(1, previewClicks)
    }

    @Test
    fun `readiness actions open engines and ai settings directly`() {
        val app = setUpApp()
        val intents = mutableListOf<ReadBookIntent>()
        setContent {
            ReadAloudConfigContent(
                state = ReadBookUiState(
                    useMultiSpeaker = true,
                    enableSpeechEmotion = true,
                ),
                playerState = ReadAloudPlayerUiState(),
                onIntent = { intents += it },
                onPlayerIntent = {},
                selectedTab = 2,
                bgmSceneActionsEnabled = false,
                aiReadiness = ReadAloudAiReadiness(),
            )
        }
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_fish))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_narrator))
            .performClick()
        compose.onNodeWithContentDescription(app.getString(R.string.read_aloud_ai_cd_configure_model))
            .performClick()
        compose.waitForIdle()
        assertEquals(
            listOf(
                ReadBookIntent.OpenTtsEnginesAndVoices(initialTab = CloudTtsTab.Engines.ordinal),
                ReadBookIntent.OpenTtsEnginesAndVoices(initialTab = CloudTtsTab.Voices.ordinal),
                ReadBookIntent.OpenAiSettings,
            ),
            intents,
        )
        assertTrue(
            "Fish 配置直达 Engines Tab，音色选择直达 Voices Tab",
            CloudTtsTab.Engines.ordinal != CloudTtsTab.Voices.ordinal,
        )
    }

    @Test
    fun `multi role cast stays independent from ai master switch`() {
        val app = setUpApp()
        val intents = mutableListOf<ReadBookIntent>()
        setContent {
            ReadAloudConfigContent(
                state = ReadBookUiState(
                    useMultiSpeaker = true,
                    enableSpeechEmotion = true,
                    multiRoleCast = false,
                ),
                playerState = ReadAloudPlayerUiState(),
                onIntent = { intents += it },
                onPlayerIntent = {},
                selectedTab = 2,
                bgmSceneActionsEnabled = false,
                aiReadiness = ReadAloudAiReadiness(),
            )
        }
        compose.onNode(
            hasText(app.getString(R.string.read_aloud_ai_master_title)) and isToggleable()
        ).assertIsOn()
        compose.onNode(
            hasText(app.getString(R.string.multi_role_cast)) and isToggleable()
        )
            .assertIsOff()
            .performClick()
        compose.waitForIdle()
        assertEquals(listOf<ReadBookIntent>(ReadBookIntent.SetMultiRoleCast(true)), intents)

        // 快捷入口在整面板里同样发出预期意图。
        intents.clear()
        compose.onNodeWithText(app.getString(R.string.read_aloud_ai_quick_preview_title))
            .performClick()
        compose.waitForIdle()
        assertTrue(intents.contains(ReadBookIntent.OpenChapterSpeechPreview))
    }
}

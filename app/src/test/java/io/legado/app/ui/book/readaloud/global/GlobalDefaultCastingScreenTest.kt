package io.legado.app.ui.book.readaloud.global

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.legado.app.R
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.ui.book.readaloud.casting.CastingSubjectKind
import io.legado.app.ui.book.readaloud.casting.VoiceOptionUi
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.emptyFlow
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
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class GlobalDefaultCastingScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        state: GlobalDefaultCastingUiState,
        onIntent: (GlobalDefaultCastingIntent) -> Unit = {},
    ) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    GlobalDefaultCastingScreen(
                        state = state,
                        onIntent = onIntent,
                        effects = emptyFlow(),
                        onBack = {},
                    )
                }
            }
        }
    }

    @Test
    fun `four slots render long names wrapped and clear only bound generic slots`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<GlobalDefaultCastingIntent>()
        val longVoiceName = "超长云端音色名称测试语音包甲（zh-CN-Yunfan:DragonHDLatestNeural）"
        setContent(
            state = GlobalDefaultCastingUiState(
                isLoading = false,
                slots = persistentListOf(
                    GlobalDefaultCastingSlotUi(
                        subject = GlobalVoiceBinding.SUBJECT_NARRATOR,
                        kind = CastingSubjectKind.Narrator,
                        hasBinding = true,
                        voiceId = "v-n",
                        voiceName = "全局默认旁白音色超长名称完整展示不截断",
                        voiceAvailable = true,
                    ),
                    GlobalDefaultCastingSlotUi(
                        subject = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                        kind = CastingSubjectKind.UnknownMale,
                        hasBinding = true,
                        voiceId = "v-m",
                        voiceName = longVoiceName,
                        voiceAvailable = true,
                    ),
                    GlobalDefaultCastingSlotUi(
                        subject = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                        kind = CastingSubjectKind.UnknownFemale,
                        hasBinding = true,
                        voiceId = "v-f",
                        voiceName = "通用女声",
                        voiceAvailable = true,
                    ),
                    GlobalDefaultCastingSlotUi(
                        subject = GlobalVoiceBinding.SUBJECT_UNKNOWN,
                        kind = CastingSubjectKind.Unknown,
                        hasBinding = false,
                    ),
                ),
                voices = persistentListOf(
                    VoiceOptionUi(
                        id = "v-m",
                        name = longVoiceName,
                        engineType = "cloud_tts",
                        engineName = "Fish Audio",
                        selectable = true,
                    ),
                ),
            ),
            onIntent = { intents += it },
        )

        compose.onNodeWithText(app.getString(R.string.global_default_casting_title)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.global_default_casting_slot_narrator)).assertIsDisplayed()
        compose.onNodeWithText(longVoiceName).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.global_default_casting_slot_unknown)).assertIsDisplayed()

        compose.onNodeWithTag("clear_global_slot_unknown_male").assertIsDisplayed().performClick()
        assertTrue(
            GlobalDefaultCastingIntent.ClearSlotVoice(GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE) in intents,
        )
        // 未绑定的通用槽位不显示清除按钮
        compose.onNodeWithTag("clear_global_slot_unknown").assertDoesNotExist()

        // 点击槽位卡派发打开选择器意图
        compose.onNodeWithTag("global_casting_slot_unknown_female").performClick()
        assertEquals(
            GlobalDefaultCastingIntent.OpenPicker(GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE),
            intents.last(),
        )
    }

    @Test
    fun `voice picker dialog opens for editing slot`() {
        val app = RuntimeEnvironment.getApplication()
        val maleTitle = app.getString(R.string.global_default_casting_slot_male)
        setContent(
            state = GlobalDefaultCastingUiState(
                isLoading = false,
                editingSubject = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                slots = persistentListOf(
                    GlobalDefaultCastingSlotUi(
                        subject = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                        kind = CastingSubjectKind.UnknownMale,
                    ),
                ),
            ),
        )
        compose.waitForIdle()
        compose.onAllNodesWithText(maleTitle).assertCountEquals(2)
    }
}

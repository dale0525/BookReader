package io.legado.app.ui.book.readaloud.casting

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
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
class BookVoiceCastingInheritanceMergeScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        initial: BookVoiceCastingUiState,
        onIntent: (BookVoiceCastingIntent) -> Unit = {},
    ): MutableState<BookVoiceCastingUiState> {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        val holder = mutableStateOf(initial)
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    BookVoiceCastingScreen(
                        state = holder.value,
                        onIntent = onIntent,
                        effects = emptyFlow(),
                        onBack = {},
                        onManageCloudTts = {},
                        onOpenCharacterDetail = {},
                    )
                }
            }
        }
        return holder
    }

    private fun baseItems() = persistentListOf(
        VoiceCastingItemUi(
            subjectType = "narrator",
            subjectId = "narrator",
            kind = CastingSubjectKind.Narrator,
            name = "",
            hasBinding = true,
            voiceId = "v-book-n",
            voiceName = "本书旁白音色（超长模型参数名 DragonHDLatestNeural）",
            voiceAvailable = true,
            globalVoiceName = "全局默认旁白音色",
        ),
        VoiceCastingItemUi(
            subjectType = "unknown_male",
            subjectId = "unknown_male",
            kind = CastingSubjectKind.UnknownMale,
            name = "",
            hasBinding = false,
            globalVoiceName = "全局通用男声音色",
        ),
        VoiceCastingItemUi(
            subjectType = "character",
            subjectId = "c1",
            kind = CastingSubjectKind.Character,
            name = "源角色甲",
            canMerge = true,
        ),
        VoiceCastingItemUi(
            subjectType = "character",
            subjectId = "c2",
            kind = CastingSubjectKind.Character,
            name = "目标角色乙",
            canMerge = true,
        ),
    )

    @Test
    fun `book only label follow global override tags and restore follow global`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookVoiceCastingIntent>()
        val items = baseItems()
        setContent(
            initial = BookVoiceCastingUiState(
                bookUrl = "book://scope",
                isLoading = false,
                items = items,
                canMergeCharacters = true,
            ),
            onIntent = { intents += it },
        )

        compose.onNodeWithText(app.getString(R.string.book_voice_casting_scope_only))
            .assertIsDisplayed()
        compose.onNodeWithTag("casting_slot_status_narrator", useUnmergedTree = true)
            .assertTextEquals(app.getString(R.string.book_casting_book_override))
        compose.onNodeWithTag("casting_slot_status_unknown_male", useUnmergedTree = true)
            .assertTextEquals(app.getString(R.string.book_casting_follow_global))
        compose.onNodeWithText(
            app.getString(R.string.book_casting_follow_global_voice, "全局通用男声音色")
        ).assertIsDisplayed()

        val list = compose.onNodeWithTag("book_voice_casting_list")
        list.performScrollToNode(hasTestTag("restore_follow_global_narrator"))
        compose.onNodeWithTag("restore_follow_global_narrator", useUnmergedTree = true)
            .assertIsDisplayed()
            .performClick()
        assertTrue(
            BookVoiceCastingIntent.RestoreFollowGlobal("narrator", "narrator") in intents,
        )
        compose.onNodeWithTag("restore_follow_global_unknown_male").assertDoesNotExist()
    }

    @Test
    fun `merge button disabled when fewer than two mergeable characters`() {
        val singleCharItems = baseItems().take(3)
        setContent(
            initial = BookVoiceCastingUiState(
                bookUrl = "book://merge-entry",
                isLoading = false,
                items = persistentListOf(singleCharItems[0], singleCharItems[1], singleCharItems[2]),
                canMergeCharacters = false,
            ),
        )
        compose.onNodeWithTag("book_voice_casting_list")
            .performScrollToNode(hasTestTag("merge_characters_entry"))
        compose.onNodeWithTag("merge_characters_entry").assertIsNotEnabled()
    }

    @Test
    fun `merge entry enabled and selection dialog target excludes source`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookVoiceCastingIntent>()
        val holder = setContent(
            initial = BookVoiceCastingUiState(
                bookUrl = "book://merge-select",
                isLoading = false,
                items = baseItems(),
                canMergeCharacters = true,
            ),
            onIntent = { intents += it },
        )
        val list = compose.onNodeWithTag("book_voice_casting_list")
        list.performScrollToNode(hasTestTag("merge_characters_entry"))
        compose.onNodeWithTag("merge_characters_entry")
            .assertIsEnabled()
            .performClick()
        assertTrue(BookVoiceCastingIntent.OpenMergeCharacters in intents)

        holder.value = holder.value.copy(
            mergeFlow = MergeCharactersFlowUi(sourceId = "c1", targetId = ""),
        )
        compose.waitForIdle()
        compose.onNodeWithTag("merge_source_c1").assertIsSelected()
        compose.onAllNodesWithTag("merge_target_c1").assertCountEquals(0)
        compose.onNodeWithTag("merge_target_c2").performClick()
        assertTrue(BookVoiceCastingIntent.SelectMergeTarget("c2") in intents)

        // 下一步进入确认弹窗意图
        holder.value = holder.value.copy(
            mergeFlow = MergeCharactersFlowUi(sourceId = "c1", targetId = "c2"),
        )
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.next)).performClick()
        assertTrue(BookVoiceCastingIntent.ProceedToMergeConfirm in intents)
    }

    @Test
    fun `confirm dialog lists all four consequences and keeps buttons visible and clickable with long names`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookVoiceCastingIntent>()
        val longName = "超长角色名字用来验证确认弹窗在大字号换行时按钮依然无遮挡不被挤出屏幕甲乙丙丁"
        val items = baseItems().map { item ->
            when (item.subjectId) {
                "c1" -> item.copy(name = longName)
                "c2" -> item.copy(name = longName + "目标")
                else -> item
            }
        }
        setContent(
            initial = BookVoiceCastingUiState(
                bookUrl = "book://merge-confirm",
                isLoading = false,
                items = persistentListOf(items[0], items[1], items[2], items[3]),
                canMergeCharacters = true,
                mergeFlow = MergeCharactersFlowUi(
                    sourceId = "c1",
                    targetId = "c2",
                    confirming = true,
                ),
            ),
            onIntent = { intents += it },
        )
        compose.waitForIdle()
        (1..4).forEach { index ->
            val resId = when (index) {
                1 -> R.string.merge_characters_consequence_1
                2 -> R.string.merge_characters_consequence_2
                3 -> R.string.merge_characters_consequence_3
                else -> R.string.merge_characters_consequence_4
            }
            compose.onNodeWithText(app.getString(resId)).assertIsDisplayed()
        }
        // 不可撤销文案明示
        assertTrue(
            app.getString(R.string.merge_characters_consequence_4).contains("不可撤销") ||
                app.getString(R.string.merge_characters_consequence_4).contains("undone")
        )

        val rootBottom = compose.onAllNodes(androidx.compose.ui.test.isRoot())
            .fetchSemanticsNodes().maxOf { it.boundsInRoot.bottom }
        val confirmButton = compose.onNodeWithText(
            app.getString(R.string.merge_characters_confirm_action)
        )
        confirmButton.assertIsDisplayed().assertIsEnabled()
        assertTrue(confirmButton.fetchSemanticsNode().boundsInRoot.bottom <= rootBottom)
        confirmButton.performClick()
        assertTrue(BookVoiceCastingIntent.ConfirmMergeCharacters in intents)

        val cancelButton = compose.onNodeWithText(app.getString(R.string.cancel))
        cancelButton.assertIsDisplayed()
        assertTrue(cancelButton.fetchSemanticsNode().boundsInRoot.bottom <= rootBottom)
    }
}

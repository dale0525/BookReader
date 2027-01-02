package io.legado.app.ui.book.readaloud.casting

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.compose.ui.unit.height
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.performScrollToNode
import io.legado.app.R
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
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
class BookVoiceCastingInheritanceMergeScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        initial: BookVoiceCastingUiState,
        fontScale: Float = 1f,
        onManageCloudTts: () -> Unit = {},
        onIntent: (BookVoiceCastingIntent) -> Unit = {},
    ): MutableState<BookVoiceCastingUiState> {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        val holder = mutableStateOf(initial)
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                val baseDensity = LocalDensity.current.density
                CompositionLocalProvider(
                    LocalDensity provides Density(density = baseDensity, fontScale = fontScale)
                ) {
                    AppTheme(materialConfiguration, applyBackground = false) {
                        BookVoiceCastingScreen(
                            state = holder.value,
                            onIntent = onIntent,
                            effects = emptyFlow(),
                            onBack = {},
                            onManageCloudTts = onManageCloudTts,
                            onOpenCharacterDetail = {},
                        )
                    }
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
        // 不可撤销文案完整渲染在屏幕上
        compose.onNodeWithTag("merge_consequence_4", useUnmergedTree = true)
            .assertTextEquals(app.getString(R.string.merge_characters_consequence_4))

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

    @Test
    fun `book override unavailable voice renders named and generic unavailable hints`() {
        val app = RuntimeEnvironment.getApplication()
        val items = persistentListOf(
            VoiceCastingItemUi(
                subjectType = "unknown_male",
                subjectId = "unknown_male",
                kind = CastingSubjectKind.UnknownMale,
                name = "",
                hasBinding = true,
                voiceId = "v-disabled",
                voiceName = "被禁用的男声甲",
                voiceAvailable = false,
                globalVoiceName = "全局男声",
            ),
            VoiceCastingItemUi(
                subjectType = "unknown_female",
                subjectId = "unknown_female",
                kind = CastingSubjectKind.UnknownFemale,
                name = "",
                hasBinding = true,
                voiceId = "",
                voiceName = "",
                voiceAvailable = false,
                globalVoiceName = "全局女声",
            ),
        )
        setContent(
            initial = BookVoiceCastingUiState(
                bookUrl = "book://unavailable",
                isLoading = false,
                items = items,
            )
        )
        compose.onNodeWithText(
            app.getString(R.string.voice_unavailable_named, "被禁用的男声甲")
        ).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.voice_unavailable))
            .assertIsDisplayed()
        compose.onNodeWithTag("restore_follow_global_unknown_male", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithTag("restore_follow_global_unknown_female", useUnmergedTree = true)
            .assertIsDisplayed()
    }

    @Test
    fun `isMerging confirm disables confirm and removes cancel even at large fontScale`() {
        val app = RuntimeEnvironment.getApplication()
        val intents = mutableListOf<BookVoiceCastingIntent>()
        val longName = "大字号下的超长角色名称甲乙丙丁戊己庚辛壬癸用来检验按钮不被挤出屏幕"
        val base = baseItems().map { item ->
            when (item.subjectId) {
                "c1" -> item.copy(name = longName)
                "c2" -> item.copy(name = longName + "目标")
                else -> item
            }
        }
        val holder = setContent(
            initial = BookVoiceCastingUiState(
                bookUrl = "book://merging",
                isLoading = false,
                items = persistentListOf(base[0], base[1], base[2], base[3]),
                canMergeCharacters = true,
                mergeFlow = MergeCharactersFlowUi(
                    sourceId = "c1",
                    targetId = "c2",
                    confirming = true,
                    isMerging = false,
                ),
            ),
            fontScale = 2f,
            onIntent = { intents += it },
        )
        compose.waitForIdle()
        val rootBottom = compose.onAllNodes(androidx.compose.ui.test.isRoot())
            .fetchSemanticsNodes().maxOf { it.boundsInRoot.bottom }
        val confirmText = app.getString(R.string.merge_characters_confirm_action)
        val confirmNode = compose.onNodeWithText(confirmText)
        confirmNode.assertIsDisplayed().assertIsEnabled()
        assertTrue(confirmNode.fetchSemanticsNode().boundsInRoot.bottom <= rootBottom)
        confirmNode.performClick()
        assertTrue(BookVoiceCastingIntent.ConfirmMergeCharacters in intents)

        holder.value = holder.value.copy(
            mergeFlow = holder.value.mergeFlow!!.copy(isMerging = true)
        )
        compose.waitForIdle()

        val mergingNode = compose.onNodeWithText(
            app.getString(R.string.merge_characters_merging)
        )
        mergingNode.assertIsDisplayed().assertIsNotEnabled()
        assertTrue(mergingNode.fetchSemanticsNode().boundsInRoot.bottom <= rootBottom)
        mergingNode.performClick()
        assertEquals(
            1,
            intents.count { it is BookVoiceCastingIntent.ConfirmMergeCharacters },
        )
        // isMerging 时取消按钮不渲染
        compose.onAllNodesWithText(app.getString(R.string.cancel)).assertCountEquals(0)

        // 长后果文案在大字号下仍可滚动查看
        compose.onNodeWithTag("merge_consequence_4", useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun `top bar voice engines action has at least 48dp touch target and responds to click`() {
        val app = RuntimeEnvironment.getApplication()
        var manageClicks = 0
        setContent(
            initial = BookVoiceCastingUiState(
                bookUrl = "book://topbar-touch",
                isLoading = false,
                items = baseItems(),
            ),
            onManageCloudTts = { manageClicks++ },
        )
        compose.waitForIdle()
        val manageDesc = app.getString(R.string.read_aloud_engines_and_voices)
        val manageButton = compose.onNode(hasContentDescription(manageDesc) and hasClickAction())
        manageButton.assertIsDisplayed()
        val manageBounds = manageButton.getUnclippedBoundsInRoot()
        assertTrue("manage width=${manageBounds.width}", manageBounds.width >= 48.dp)
        assertTrue("manage height=${manageBounds.height}", manageBounds.height >= 48.dp)
        manageButton.performClick()
        assertEquals(1, manageClicks)

        val refreshButton = compose.onNode(
            hasContentDescription(app.getString(R.string.refresh)) and hasClickAction()
        )
        val refreshBounds = refreshButton.getUnclippedBoundsInRoot()
        assertTrue("refresh width=${refreshBounds.width}", refreshBounds.width >= 48.dp)
        assertTrue("refresh height=${refreshBounds.height}", refreshBounds.height >= 48.dp)
    }
}

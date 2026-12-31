package io.legado.app.ui.book.readaloud.cloudtts

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.ui.theme.AppTheme
import io.legado.app.utils.GSON
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w800dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FishAudioQuickConfigUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    @Before
    fun setUp() {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
    }

    @Test
    fun quickConfigCardShowsGuidanceModelsAndEmitsIntents() {
        val intents = mutableListOf<CloudTtsIntent>()
        val state = mutableStateOf(FishAudioQuickConfigUi())
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioQuickConfigCard(
                    fish = state.value,
                    onIntent = { intent ->
                        intents += intent
                        when (intent) {
                            is CloudTtsIntent.UpdateFishAudioApiKey ->
                                state.value = state.value.copy(apiKey = intent.value, dirty = true)
                            is CloudTtsIntent.SelectFishAudioModel ->
                                state.value = state.value.copy(model = intent.model, dirty = true)
                            else -> Unit
                        }
                    },
                )
            }
        }
        // 头部与状态徽章
        compose.onNodeWithText("Fish Audio").assertIsDisplayed()
        compose.onNodeWithText("S3-Pro 多角色与情绪演绎").assertIsDisplayed()
        compose.onNodeWithText("未配置").assertIsDisplayed()
        // 双模型卡：默认免费推荐 + 付费高 SLA
        compose.onNodeWithText("免费推荐").assertIsDisplayed()
        compose.onNodeWithText("免费额度 · 本地变速").assertIsDisplayed()
        compose.onNodeWithText("付费高 SLA").assertIsDisplayed()
        compose.onNodeWithTag("fish_model_free").assertIsSelected()
        compose.onNodeWithText("切换至 s3-pro 将按 Fish Audio 账户余额计费").assertIsDisplayed()
        // 隐私提示与 Key 引导
        compose.onNodeWithText("在 fish.audio 控制台获取，本地加密保存").assertIsDisplayed()
        compose.onNodeWithText("使用免费模型时，朗读文本将经 Fish 服务器合成，不承诺用完即焚")
            .assertIsDisplayed()

        // 密钥明文/密文切换
        compose.onNodeWithContentDescription("显示密钥").performClick()
        compose.onNodeWithContentDescription("隐藏密钥").assertIsDisplayed()

        // 输入 Key 触发 UpdateFishAudioApiKey
        compose.onNode(hasSetTextAction()).performTextInput("sk-fish-test")
        assertEquals(CloudTtsIntent.UpdateFishAudioApiKey("sk-fish-test"), intents.last())

        // 切换付费模型
        compose.onNodeWithTag("fish_model_paid").performClick()
        compose.onNodeWithTag("fish_model_paid").assertIsSelected()
        assertEquals(
            CloudTtsIntent.SelectFishAudioModel(CloudTtsFishAudio.PAID_MODEL),
            intents.last(),
        )

        // 两个动作按钮
        compose.onNodeWithTag("fish_test_connection").performClick()
        assertEquals(CloudTtsIntent.TestFishAudioConnection, intents.last())
        compose.onNodeWithTag("fish_browse_voices").performClick()
        assertEquals(CloudTtsIntent.OpenFishAudioVoiceBrowser, intents.last())
    }

    @Test
    fun quickConfigCardSwitchesConnectedAndInvalidKeyBadges() {
        val state = mutableStateOf(
            FishAudioQuickConfigUi(
                apiKey = "sk-saved",
                model = CloudTtsFishAudio.FREE_MODEL,
                status = FishAudioQuickStatus.Connected,
            )
        )
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioQuickConfigCard(fish = state.value, onIntent = {})
            }
        }
        compose.onNodeWithText("已连接").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(
                model = CloudTtsFishAudio.PAID_MODEL,
                status = FishAudioQuickStatus.InvalidKey,
            )
        }
        compose.onNodeWithText("密钥异常").assertIsDisplayed()
        compose.onNodeWithTag("fish_model_paid").assertIsSelected()
        compose.onNodeWithTag("fish_billing_hint").assertIsDisplayed()
    }

    @Test
    fun quickConfigCardShowsPendingVerificationUntilConnectionTestSucceeds() {
        val state = mutableStateOf(
            FishAudioQuickConfigUi(
                apiKey = "sk-fish-pending",
                status = FishAudioQuickStatus.Configured,
            )
        )
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioQuickConfigCard(fish = state.value, onIntent = {})
            }
        }
        compose.onNodeWithText("已配置 · 待验证").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(status = FishAudioQuickStatus.Connected)
        }
        compose.onNodeWithText("已连接").assertIsDisplayed()
    }

    @Test
    fun fishAudioStatusRequiresSuccessfulTestAndResetsOnConfigChange() {
        val fishEngine = CloudTtsEngine(
            id = "fish-1",
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = CloudTtsFishAudio.DEFAULT_BASE_URL,
            apiKey = "sk-a",
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        // 仅填 Key（未测试）：待验证，不冒充已连接。
        var state = FishAudioQuickConfigUi(engineId = "fish-1").withApiKey("sk-a")
        assertEquals(FishAudioQuickStatus.Configured, state.status)
        assertNull(state.statusFingerprint)
        // 测试成功后：已连接，并绑定当前配置指纹。
        state = state.afterConnectionTestSuccess(fishEngine)
        assertEquals(FishAudioQuickStatus.Connected, state.status)
        assertNotNull(state.statusFingerprint)
        // 改 Key 后自动复位为待验证。
        val changedKey = state.withApiKey("sk-b")
        assertEquals(FishAudioQuickStatus.Configured, changedKey.status)
        assertNull(changedKey.statusFingerprint)
        // 改模型后同样复位。
        val changedModel = state.withModel(CloudTtsFishAudio.PAID_MODEL)
        assertEquals(FishAudioQuickStatus.Configured, changedModel.status)
        assertNull(changedModel.statusFingerprint)
        // 测试失败（401）：密钥异常；改 Key 后回到待验证。
        val invalid = state.afterConnectionTestFailure(fishEngine, invalidKey = true)
        assertEquals(FishAudioQuickStatus.InvalidKey, invalid.status)
        assertEquals(FishAudioQuickStatus.Configured, invalid.withApiKey("sk-c").status)
        // 清空 Key：未配置。
        assertEquals(FishAudioQuickStatus.NotConfigured, invalid.withApiKey("").status)
        // 配置指纹不匹配的测试结果不能把当前状态置为已连接。
        val mismatched = FishAudioQuickConfigUi(
            apiKey = "sk-a",
            model = CloudTtsFishAudio.PAID_MODEL,
            status = FishAudioQuickStatus.Configured,
        ).afterConnectionTestSuccess(fishEngine)
        assertEquals(FishAudioQuickStatus.Configured, mismatched.status)
    }

    @Test
    fun clearingApiKeySkipsDebounceWhileNormalInputKeeps600ms() {
        assertEquals(0L, fishAudioSaveDelayMillis(""))
        assertEquals(0L, fishAudioSaveDelayMillis("   "))
        assertEquals(600L, fishAudioSaveDelayMillis("sk-abc"))
    }

    @Test
    fun legacyEngineTestAlignsQuickCardBadgeForSuccessAndFailure() {
        val base = FishAudioQuickConfigUi(
            engineId = "fish-1",
            apiKey = "sk-old",
            model = CloudTtsFishAudio.FREE_MODEL,
            status = FishAudioQuickStatus.Configured,
        )
        val testedEngine = CloudTtsEngine(
            id = "fish-1",
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = CloudTtsFishAudio.DEFAULT_BASE_URL,
            apiKey = "sk-new",
            model = CloudTtsFishAudio.PAID_MODEL,
        )
        // 旧引擎卡测试刚编辑的 Fish 引擎：快捷卡先对齐被测配置，再写入同一套验证状态。
        val connected = base
            .alignToTestedFishEngine(testedEngine)
            .afterConnectionTestSuccess(testedEngine)
        assertEquals("sk-new", connected.apiKey)
        assertEquals(CloudTtsFishAudio.PAID_MODEL, connected.model)
        assertEquals(FishAudioQuickStatus.Connected, connected.status)
        assertEquals(
            fishAudioConfigFingerprint(
                testedEngine.apiKey,
                testedEngine.model,
                testedEngine.baseUrl,
            ),
            connected.statusFingerprint,
        )
        val invalid = connected
            .alignToTestedFishEngine(testedEngine)
            .afterConnectionTestFailure(testedEngine, invalidKey = true)
        assertEquals(FishAudioQuickStatus.InvalidKey, invalid.status)
        // 改 Key 即复位为待验证。
        assertEquals(FishAudioQuickStatus.Configured, connected.withApiKey("sk-other").status)
        assertNull(connected.withApiKey("sk-other").statusFingerprint)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
    fun englishQuickConfigCardStacksModelLinesAndKeepsActionsCompact() {
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioQuickConfigCard(fish = FishAudioQuickConfigUi(), onIntent = {})
            }
        }
        val titleBounds = compose.onNodeWithText("s3-pro-free", useUnmergedTree = true)
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val badgeBounds = compose.onNodeWithText("Free pick", useUnmergedTree = true)
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val descBounds = compose.onNodeWithText("Free quota · local speed", useUnmergedTree = true)
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue("badge should be on its own line", badgeBounds.top >= titleBounds.bottom)
        assertTrue("description should be below badge", descBounds.top >= badgeBounds.bottom)
        val freeBounds = compose.onNodeWithTag("fish_model_free").getUnclippedBoundsInRoot()
        val paidBounds = compose.onNodeWithTag("fish_model_paid").getUnclippedBoundsInRoot()
        assertEquals(freeBounds.height, paidBounds.height)
        compose.onNodeWithText("Test", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Browse voices", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun quickConfigInteractiveTargetsMeetMinimumTouchSize() {
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioQuickConfigCard(fish = FishAudioQuickConfigUi(), onIntent = {})
            }
        }
        listOf(
            "fish_test_connection",
            "fish_browse_voices",
            "fish_api_key_visibility",
            "fish_model_free",
            "fish_model_paid",
        ).forEach { tag ->
            val bounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue("$tag width=${bounds.width}", bounds.width >= 48.dp)
            assertTrue("$tag height=${bounds.height}", bounds.height >= 48.dp)
        }
    }

    @Test
    fun browserContentCoversSkeletonEmptyErrorAndRowActions() {
        val ui = mutableStateOf(FishAudioVoiceBrowserUi(visible = true, loading = true))
        val intents = mutableListOf<FishAudioVoiceBrowserIntent>()
        val primaryActions = mutableListOf<FishAudioVoiceItemUi>()
        var configureClicks = 0
        var switchFreeClicks = 0
        var closeClicks = 0
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioVoiceBrowserContent(
                    state = ui.value,
                    onIntent = { intents += it },
                    onPrimaryAction = { primaryActions += it },
                    onConfigure = { configureClicks++ },
                    onClose = { closeClicks++ },
                    onSwitchToFreeModel = { switchFreeClicks++ },
                )
            }
        }
        // 骨架态
        compose.onNodeWithContentDescription("正在加载音色…").assertExists()

        // 空态 + 清空筛选
        compose.runOnIdle {
            ui.value = FishAudioVoiceBrowserUi(visible = true, loading = false)
        }
        compose.onNodeWithText("未找到匹配的音色").assertIsDisplayed()
        compose.onNodeWithText("清空筛选").performClick()
        assertEquals(FishAudioVoiceBrowserIntent.ClearFilters, intents.last())

        // 错误态：401 -> 去检查配置
        compose.runOnIdle {
            ui.value = FishAudioVoiceBrowserUi(
                visible = true,
                loading = false,
                error = FishAudioVoiceError(FishAudioVoiceErrorKind.InvalidApiKey),
            )
        }
        compose.onNodeWithText("加载失败").assertIsDisplayed()
        compose.onNodeWithText("API Key 无效或已过期：请到云语音引擎页重新检查 Fish Audio API Key 是否填对，保存后再试。")
            .assertIsDisplayed()
        compose.onNodeWithText("去检查配置").performClick()
        assertEquals(1, configureClicks)

        // 429 -> 重试
        compose.runOnIdle {
            ui.value = FishAudioVoiceBrowserUi(
                visible = true,
                loading = false,
                error = FishAudioVoiceError(FishAudioVoiceErrorKind.RateLimited),
            )
        }
        compose.onNodeWithText("请求太快了：请稍等几秒后再试。").assertIsDisplayed()
        compose.onNodeWithText("重试").performClick()
        assertEquals(FishAudioVoiceBrowserIntent.Retry, intents.last())

        // 402 -> 切回 s3-pro-free
        compose.runOnIdle {
            ui.value = FishAudioVoiceBrowserUi(
                visible = true,
                loading = false,
                error = FishAudioVoiceError(FishAudioVoiceErrorKind.InsufficientBalance),
            )
        }
        compose.onNodeWithText(
            "Fish Audio 账户余额不足：请切回免费模型 s3-pro-free，或先到 Fish Audio 充值后再试。"
        ).assertIsDisplayed()
        compose.onNodeWithText("切回 s3-pro-free").performClick()
        assertEquals(1, switchFreeClicks)

        // 单层分割线列表：人设特征行 + 来源行 + 已加入态 + 试听三态入口
        val item = FishAudioVoiceItemUi(
            id = "v1",
            displayName = "青松",
            voiceGender = "male",
            ageBand = "youth",
            timbreTags = persistentListOf("沉稳"),
            narratorScore = 85,
            sampleAudioUrl = "https://cdn.example.test/v1.mp3",
            fromMine = false,
            descriptor = CloudTtsVoiceDescriptor(id = "v1", displayName = "青松"),
        )
        compose.runOnIdle {
            ui.value = FishAudioVoiceBrowserUi(
                visible = true,
                mode = FishAudioVoiceBrowserMode.AddToPool,
                loading = false,
                items = persistentListOf(item),
                addedVoiceIds = persistentSetOf("v1"),
            )
        }
        compose.onNodeWithText("浏览 Fish 在线音色").assertIsDisplayed()
        compose.onNodeWithText("试听官方样本不消耗合成额度").assertIsDisplayed()
        compose.onNodeWithText("青松").assertIsDisplayed()
        compose.onNodeWithText("男声 · 青年 · 沉稳 · 旁白适用").assertIsDisplayed()
        compose.onNodeWithText("Fish 在线音色").assertIsDisplayed()
        compose.onNodeWithText("已加入").assertIsDisplayed()
        compose.onNodeWithContentDescription("试听").performClick()
        assertEquals(FishAudioVoiceBrowserIntent.TogglePreview("v1"), intents.last())

        // SelectAndLock 模式 + 试听中变暂停
        compose.runOnIdle {
            ui.value = FishAudioVoiceBrowserUi(
                visible = true,
                mode = FishAudioVoiceBrowserMode.SelectAndLock,
                loading = false,
                items = persistentListOf(item),
                previewVoiceId = "v1",
                previewState = FishAudioPreviewState.Playing,
            )
        }
        compose.onNodeWithText("选用并锁定").assertIsDisplayed()
        compose.onNodeWithContentDescription("暂停试听").assertIsDisplayed()
        compose.onNodeWithText("选用并锁定").performClick()
        assertEquals(item, primaryActions.single())

        compose.onNodeWithContentDescription("关闭").performClick()
        assertEquals(1, closeClicks)
    }

    @Test
    fun browserPersonaLineDropsPersonaTagsWithoutDuplicatesOrContradiction() {
        fun item(
            id: String,
            name: String,
            gender: String,
            age: String,
            tags: List<String>,
            narratorScore: Int = 0,
        ) = FishAudioVoiceItemUi(
            id = id,
            displayName = name,
            voiceGender = gender,
            ageBand = age,
            timbreTags = persistentListOf(*tags.toTypedArray()),
            narratorScore = narratorScore,
            descriptor = CloudTtsVoiceDescriptor(id = id, displayName = name),
        )
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioVoiceBrowserContent(
                    state = FishAudioVoiceBrowserUi(
                        visible = true,
                        loading = false,
                        items = persistentListOf(
                            item(
                                id = "chiang",
                                name = "蒋介石",
                                gender = "male",
                                age = "middle",
                                tags = listOf("male", "middle-aged"),
                            ),
                            item(
                                id = "wangkun",
                                name = "王琨声音模型10.17t1",
                                gender = "female",
                                age = "middle",
                                tags = listOf("male", "middle-aged"),
                            ),
                            item(
                                id = "ad",
                                name = "AD学姐",
                                gender = "female",
                                age = "middle",
                                tags = listOf("female", "young"),
                                narratorScore = 85,
                            ),
                        ),
                    ),
                    onIntent = {},
                    onPrimaryAction = {},
                    onConfigure = {},
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("蒋介石").assertIsDisplayed()
        compose.onNodeWithText("王琨声音模型10.17t1").assertIsDisplayed()
        compose.onNodeWithText("AD学姐").assertIsDisplayed()
        compose.onNodeWithText("男声 · 中年").assertIsDisplayed()
        compose.onNodeWithText("女声 · 中年").assertIsDisplayed()
        compose.onNodeWithText("女声 · 中年 · 旁白适用").assertIsDisplayed()
        listOf("男声 · male", "女声 · male", "女声 · female").forEach { bad ->
            compose.onNodeWithText(bad).assertDoesNotExist()
        }
    }

    @Test
    fun browserCoversUserProvidedTraitsAndMineSource() {
        val item = FishAudioVoiceItemUi(
            id = "mine-1",
            displayName = "我的自建音色",
            voiceGender = "female",
            ageBand = "unknown",
            timbreTags = persistentListOf("温柔"),
            narratorScore = 0,
            sampleAudioUrl = null,
            fromMine = true,
            descriptor = CloudTtsVoiceDescriptor(
                id = "mine-1",
                displayName = "我的自建音色",
                traitsJson = GSON.toJson(
                    CloudTtsVoiceConfig(
                        voiceGender = "female",
                        timbreTags = listOf("温柔"),
                    )
                ),
            ),
        )
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioVoiceBrowserContent(
                    state = FishAudioVoiceBrowserUi(
                        visible = true,
                        loading = false,
                        items = persistentListOf(item),
                    ),
                    onIntent = {},
                    onPrimaryAction = {},
                    onConfigure = {},
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("女声 · 温柔").assertIsDisplayed()
        compose.onNodeWithText("个人自建").assertIsDisplayed()
        compose.onNodeWithText("加入音色池").assertIsDisplayed()
        compose.onNodeWithContentDescription("暂无官方试听样本").assertExists()
    }
}

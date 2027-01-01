package io.legado.app.ui.book.readaloud.cloudtts

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import io.legado.app.R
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
import io.legado.app.ui.book.read.sheet.ReadAloudAiReadiness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val app = RuntimeEnvironment.getApplication()
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    FishAudioQuickConfigCard(
                        fish = state.value,
                        onIntent = { intent ->
                            intents += intent
                            when (intent) {
                                is CloudTtsIntent.UpdateFishAudioBaseUrl ->
                                    state.value = state.value.withBaseUrl(intent.value)
                                is CloudTtsIntent.UpdateFishAudioApiKey ->
                                    state.value = state.value.copy(apiKey = intent.value, dirty = true)
                                is CloudTtsIntent.SelectFishAudioModel ->
                                    state.value = state.value.withModel(intent.model)
                                is CloudTtsIntent.SetFishAudioCustomModelExpanded ->
                                    state.value = state.value.copy(
                                        customModelExpanded = intent.expanded,
                                        dirty = true,
                                    )
                                else -> Unit
                            }
                        },
                    )
                }
            }
        }
        fun nodeWithText(text: String) = compose.onNodeWithText(text).performScrollTo()
        fun nodeWithTag(tag: String) = compose.onNodeWithTag(tag).performScrollTo()
        // 头部与状态徽章
        compose.onNodeWithText("Fish Audio").assertIsDisplayed()
        compose.onNodeWithText("S3-Pro 多角色与情绪演绎").assertIsDisplayed()
        compose.onNodeWithText("未配置").assertIsDisplayed()
        // 网关地址输入框 + 占位示例
        nodeWithText(app.getString(R.string.fish_tts_base_url_label)).assertIsDisplayed()
        // M3 带浮动标签的输入框聚焦后才显示占位示例。
        nodeWithTag("fish_base_url_field").performClick()
        nodeWithText(CloudTtsFishAudio.GATEWAY_BASE_URL_PLACEHOLDER).assertIsDisplayed()
        // 预设模型卡：免费推荐 + 免费备选 + 付费高 SLA + 自定义
        nodeWithText("免费推荐").assertIsDisplayed()
        nodeWithText("免费额度 · 本地变速").assertIsDisplayed()
        nodeWithText("免费备选").assertIsDisplayed()
        // 预设模型名分两行完整展示（命名空间 + 模型本体），窄屏不省略截断。
        nodeWithText("s3-pro-free").assertIsDisplayed()
        nodeWithText("s2.1-pro-free").assertIsDisplayed()
        nodeWithText("s3-pro").assertIsDisplayed()
        nodeWithText("付费高 SLA").assertIsDisplayed()
        nodeWithText("自定义模型").assertIsDisplayed()
        nodeWithTag("fish_model_free").assertIsSelected()
        compose.onNodeWithTag("fish_billing_hint").assertDoesNotExist()
        // 隐私提示与 Key 引导
        nodeWithText(app.getString(R.string.fish_tts_api_key_hint)).assertIsDisplayed()
        nodeWithText("使用免费模型时，朗读文本将经 Fish 服务器合成，不承诺用完即焚")
            .assertIsDisplayed()

        // 密钥明文/密文切换
        compose.onNodeWithContentDescription("显示密钥").performScrollTo().performClick()
        compose.onNodeWithContentDescription("隐藏密钥").performScrollTo().assertIsDisplayed()

        // 输入网关地址触发 UpdateFishAudioBaseUrl（第一个输入框）
        compose.onAllNodes(hasSetTextAction())[0].performScrollTo()
            .performTextInput("https://gw.example.com/v1")
        assertEquals(
            CloudTtsIntent.UpdateFishAudioBaseUrl("https://gw.example.com/v1"),
            intents.last(),
        )

        // 输入 Key 触发 UpdateFishAudioApiKey（第二个输入框）
        compose.onAllNodes(hasSetTextAction())[1].performScrollTo()
            .performTextInput("sk-fish-test")
        assertEquals(CloudTtsIntent.UpdateFishAudioApiKey("sk-fish-test"), intents.last())

        // 切换免费备选模型
        nodeWithTag("fish_model_secondary").performClick()
        nodeWithTag("fish_model_secondary").assertIsSelected()
        assertEquals(
            CloudTtsIntent.SelectFishAudioModel(CloudTtsFishAudio.SECONDARY_FREE_MODEL),
            intents.last(),
        )

        // 切换付费模型
        nodeWithTag("fish_model_paid").performClick()
        nodeWithTag("fish_model_paid").assertIsSelected()
        assertEquals(
            CloudTtsIntent.SelectFishAudioModel(CloudTtsFishAudio.PAID_MODEL),
            intents.last(),
        )

        // 自定义模型：展开后输入任意网关模型名
        nodeWithTag("fish_model_custom").performClick()
        assertEquals(CloudTtsIntent.SetFishAudioCustomModelExpanded(true), intents.last())
        nodeWithTag("fish_custom_model_field").assertExists()
        compose.onAllNodes(hasSetTextAction()).let { nodes ->
            nodes[nodes.fetchSemanticsNodes().lastIndex].performScrollTo()
                .performTextInput("my/custom-model")
        }
        assertEquals(CloudTtsIntent.SelectFishAudioModel("my/custom-model"), intents.last())
        nodeWithTag("fish_model_custom").assertIsSelected()

        // 两个动作按钮
        nodeWithTag("fish_test_connection").performClick()
        assertEquals(CloudTtsIntent.TestFishAudioConnection, intents.last())
        nodeWithTag("fish_browse_voices").performClick()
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
    fun billingHintOnlyShowsForPaidOrCustomNonFreeModel() {
        val state = mutableStateOf(
            FishAudioQuickConfigUi(model = CloudTtsFishAudio.FREE_MODEL)
        )
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    FishAudioQuickConfigCard(fish = state.value, onIntent = {})
                }
            }
        }
        // 两个免费模型都不显示付费计费提示条。
        compose.onNodeWithTag("fish_billing_hint").assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(model = CloudTtsFishAudio.SECONDARY_FREE_MODEL)
        }
        compose.onNodeWithTag("fish_billing_hint").assertDoesNotExist()
        // 付费模型展示。
        compose.runOnIdle {
            state.value = state.value.copy(model = CloudTtsFishAudio.PAID_MODEL)
        }
        compose.onNodeWithTag("fish_billing_hint").performScrollTo().assertIsDisplayed()
        // 自定义非免费模型展示。
        compose.runOnIdle {
            state.value = state.value.copy(model = "my/custom-model")
        }
        compose.onNodeWithTag("fish_billing_hint").performScrollTo().assertIsDisplayed()
        // 自定义 -free 后缀模型仍属免费，隐藏提示。
        compose.runOnIdle {
            state.value = state.value.copy(model = "my/custom-free")
        }
        compose.onNodeWithTag("fish_billing_hint").assertDoesNotExist()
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
        // 仅填Key（未测试）：待验证，不冒充已连接。
        var state = FishAudioQuickConfigUi(engineId = "fish-1")
            .withBaseUrl(fishEngine.baseUrl)
            .withApiKey("sk-a")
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
        // 修改网关地址同样复位为待验证。
        val changedBaseUrl = state.withBaseUrl("https://other.example.com/v1")
        assertEquals(FishAudioQuickStatus.Configured, changedBaseUrl.status)
        assertNull(changedBaseUrl.statusFingerprint)
        // 配置指纹不匹配的测试结果不能把当前状态置为已连接。
        val mismatched = FishAudioQuickConfigUi(
            apiKey = "sk-a",
            baseUrl = fishEngine.baseUrl,
            model = CloudTtsFishAudio.PAID_MODEL,
            status = FishAudioQuickStatus.Configured,
        ).afterConnectionTestSuccess(fishEngine)
        assertEquals(FishAudioQuickStatus.Configured, mismatched.status)
    }

    @Test
    fun changingGatewayOriginClearsBoundKeyWhileSameOriginPathEditsKeepIt() {
        val gatewayA = "https://gw-a.example.com/v1"
        val fishEngine = CloudTtsEngine(
            id = "fish-1",
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = gatewayA,
            apiKey = "sk-a",
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        val bound = FishAudioQuickConfigUi(engineId = "fish-1")
            .withBaseUrl(gatewayA)
            .withApiKey("sk-a")
            .afterConnectionTestSuccess(fishEngine)
        assertEquals(FishAudioQuickStatus.Connected, bound.status)

        // 同 origin 的写法变化（去 /v1、补末尾 /、补 /v1）：保留原 Key，不误清。
        val removedV1 = bound.withBaseUrlForGateway("https://gw-a.example.com/")
        assertEquals("sk-a", removedV1.apiKey)
        assertEquals(FishAudioQuickStatus.Configured, removedV1.status)
        assertNull(removedV1.statusFingerprint)
        assertEquals("sk-a", removedV1.withBaseUrlForGateway("https://gw-a.example.com/v1").apiKey)
        assertEquals(
            "sk-a",
            bound.withBaseUrlForGateway("https://gw-a.example.com:443/v1").apiKey,
        )

        // 跨 origin（域名 / 端口不同）：立即清空旧 Key，回到未配置。
        val otherHost = bound.withBaseUrlForGateway("https://gw-b.example.com/v1")
        assertEquals("", otherHost.apiKey)
        assertEquals(FishAudioQuickStatus.NotConfigured, otherHost.status)
        assertNull(otherHost.statusFingerprint)
        assertTrue(otherHost.dirty)
        val otherPort = bound.withBaseUrlForGateway("https://gw-a.example.com:8443/v1")
        assertEquals("", otherPort.apiKey)
        assertEquals(FishAudioQuickStatus.NotConfigured, otherPort.status)

        // 先清空草稿地址再输入不同网关：以原网关地址作参照，同样清空旧 Key。
        val clearedThenNew = bound.withBaseUrlForGateway(
            value = "https://gw-b.example.com/v1",
            previousGatewayBaseUrl = gatewayA,
        )
        assertEquals("", clearedThenNew.apiKey)
        assertEquals(FishAudioQuickStatus.NotConfigured, clearedThenNew.status)
    }

    @Test
    fun generalEngineEditorClearsStaleKeyAndBlocksItAcrossFishGatewayOrInvalidUrl() {
        val gatewayA = "https://gw-a.example.com/v1"
        val gatewayB = "https://gw-b.example.com/v1"
        val existing = CloudTtsEngine(
            id = "fish-1",
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = gatewayA,
            apiKey = "sk-a",
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        val editor = CloudTtsEngineEditorUi(
            editingEngineId = existing.id,
            name = existing.name,
            provider = CloudTtsProviderType.FishAudio.storageValue,
            baseUrl = gatewayB,
            apiKey = "sk-a",
            model = existing.model,
        )
        // 通用编辑器把 FishAudio 从网关 A 改到 B（未重新填 Key）：旧 Key 立即被清空。
        assertFalse(editor.fishAudioGatewayKeyAllowed(existing))
        val cleared = editor.withFishAudioGatewayKeyGuard(existing)
        assertEquals("", cleared.apiKey)
        // 保存与测试入口的纵深校验同样拒绝旧 Key 发往 B / 无效地址（即使绕过草稿清空）。
        assertFalse(editor.fishAudioGatewayEditAllowed(existing))
        assertFalse(
            editor.copy(baseUrl = "https://").fishAudioGatewayEditAllowed(existing)
        )
        // 旧 Key 被清空后仍未重新输入新 Key：保存与测试继续被拦截。
        assertFalse(cleared.fishAudioGatewayEditAllowed(existing))
        assertNull(fishOriginOf("https://"))
        // 同 origin 改路径保留旧 Key；重新输入新 Key 放行。
        assertTrue(
            editor.copy(baseUrl = "https://gw-a.example.com/").fishAudioGatewayKeyAllowed(existing)
        )
        assertTrue(editor.copy(apiKey = "sk-new").fishAudioGatewayKeyAllowed(existing))
        // 非 Fish 引擎编辑器不受影响。
        assertTrue(
            editor.copy(provider = CloudTtsProviderType.Mimo.storageValue)
                .fishAudioGatewayKeyAllowed(existing)
        )
    }

    @Test
    fun generalEngineEditorUnsavedKeyBoundToOriginClearedWhenMovingToThirdGateway() {
        val gatewayA = "https://gw-a.example.com/v1"
        val gatewayB = "https://gw-b.example.com/v1"
        val gatewayC = "https://gw-c.example.com/v1"
        val existing = CloudTtsEngine(
            id = "fish-1",
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = gatewayA,
            apiKey = "sk-a",
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        var editor = CloudTtsEngineEditorUi(
            editingEngineId = existing.id,
            name = existing.name,
            provider = CloudTtsProviderType.FishAudio.storageValue,
            baseUrl = existing.baseUrl,
            apiKey = existing.apiKey,
            apiKeyBoundOrigin = initialApiKeyBoundOrigin(existing.apiKey, existing.baseUrl),
            model = existing.model,
        )
        // A -> B：旧 Key 清空；填入新的 keyB（未保存）并绑定 origin B。
        editor = editor.copy(baseUrl = gatewayB)
            .withFishAudioGatewayKeyGuard(existing, previous = editor)
        assertEquals("", editor.apiKey)
        assertNull(editor.apiKeyBoundOrigin)
        editor = editor.copy(apiKey = "sk-b")
            .withFishAudioGatewayKeyGuard(existing, previous = editor)
        assertEquals("sk-b", editor.apiKey)
        assertEquals(fishOriginOf(gatewayB), editor.apiKeyBoundOrigin)
        assertTrue(editor.fishAudioGatewayEditAllowed(existing))

        // B -> C（未保存）：keyB 立即清空，保存/测试入口持续拦截，绝不把 keyB 发往 C。
        val movedToC = editor.copy(baseUrl = gatewayC)
            .withFishAudioGatewayKeyGuard(existing, previous = editor)
        assertEquals("", movedToC.apiKey)
        assertNull(movedToC.apiKeyBoundOrigin)
        assertFalse(movedToC.fishAudioGatewayEditAllowed(existing))
        assertFalse(editor.copy(baseUrl = gatewayC).fishAudioGatewayKeyAllowed(existing))
        assertFalse(editor.copy(baseUrl = gatewayC).fishAudioGatewayEditAllowed(existing))
    }

    @Test
    fun quickConfigUnsavedKeyBoundToOriginClearedWhenMovingToThirdGateway() {
        val gatewayA = "https://gw-a.example.com/v1"
        val gatewayB = "https://gw-b.example.com/v1"
        val gatewayC = "https://gw-c.example.com/v1"
        val existing = CloudTtsEngine(
            id = "fish-1",
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = gatewayA,
            apiKey = "sk-a",
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        var draft = FishAudioQuickConfigUi(
            engineId = existing.id,
            apiKey = existing.apiKey,
            apiKeyBoundOrigin = initialApiKeyBoundOrigin(existing.apiKey, existing.baseUrl),
            baseUrl = existing.baseUrl,
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        // A -> B（未落盘）：旧 Key 清空；填入新的 keyB 绑定 origin B。
        draft = draft.withBaseUrlForGateway(gatewayB)
        assertEquals("", draft.apiKey)
        assertNull(draft.apiKeyBoundOrigin)
        draft = draft.withApiKey("sk-b")
        assertEquals("sk-b", draft.apiKey)
        assertEquals(fishOriginOf(gatewayB), draft.apiKeyBoundOrigin)
        // 无效中间态保留最后一个可信 origin，随后输入 C 同样清掉 keyB。
        val invalid = draft.withBaseUrlForGateway("https://", previousGatewayBaseUrl = gatewayB)
        assertEquals("sk-b", invalid.apiKey)
        assertEquals(fishOriginOf(gatewayB), invalid.apiKeyBoundOrigin)
        val toC = invalid.withBaseUrlForGateway(gatewayC, previousGatewayBaseUrl = "https://")
        assertEquals("", toC.apiKey)
        assertNull(toC.apiKeyBoundOrigin)
        assertEquals(FishAudioQuickStatus.NotConfigured, toC.status)
        // 直接切到 C（未落盘）同样清空草稿 Key。
        val directToC = draft.withBaseUrlForGateway(gatewayC)
        assertEquals("", directToC.apiKey)
        assertNull(directToC.apiKeyBoundOrigin)
    }

    @Test
    fun fishModelAcceptsPresetsAndCustomNamesWithoutWhitelist() {
        val base = FishAudioQuickConfigUi(
            apiKey = "sk-a",
            baseUrl = "https://gw.example.com/v1",
        )
        // 三个预设模型都可用。
        CloudTtsFishAudio.MODELS.forEach { preset ->
            val selected = base.withModel(preset)
            assertEquals(preset, selected.model)
            assertTrue(selected.customModelExpanded.not())
        }
        assertEquals(
            CloudTtsFishAudio.SECONDARY_FREE_MODEL,
            base.withModel("fishaudio/s2.1-pro-free").model,
        )
        // 任意非空模型名放行，并自动展开自定义输入。
        val custom = base.withModel("my/custom-gateway-model")
        assertEquals("my/custom-gateway-model", custom.model)
        assertTrue(custom.customModelExpanded)
        // 空白名保持原值，不把模型清空。
        assertEquals(base.model, base.withModel("   ").model)
    }

    @Test
    fun connectionTestBlockerChecksBaseUrlAndKeyLocally() {
        val ready = FishAudioQuickConfigUi(
            apiKey = "sk-a",
            baseUrl = "https://gw.example.com/v1",
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        assertEquals(
            FishAudioConnectionTestBlocker.MissingBaseUrl,
            FishAudioQuickConfigUi(apiKey = "sk-a").connectionTestBlocker(),
        )
        assertEquals(
            FishAudioConnectionTestBlocker.InvalidBaseUrl,
            FishAudioQuickConfigUi(apiKey = "sk-a", baseUrl = "ftp://bad").connectionTestBlocker(),
        )
        assertEquals(
            FishAudioConnectionTestBlocker.MissingApiKey,
            FishAudioQuickConfigUi(baseUrl = "https://gw.example.com/v1").connectionTestBlocker(),
        )
        assertEquals(FishAudioConnectionTestBlocker.None, ready.connectionTestBlocker())
    }

    @Test
    fun fishReadinessRequiresGatewayBaseUrlAndAcceptsCustomModel() {
        val engine = CloudTtsEngine(
            id = "fish-1",
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = "https://gw.example.com/v1",
            apiKey = "sk-a",
            model = "my/custom-model",
        )
        assertTrue(ReadAloudAiReadiness.isFishReady(engine))
        assertTrue(
            ReadAloudAiReadiness.isFishReady(
                engine.copy(model = CloudTtsFishAudio.SECONDARY_FREE_MODEL)
            )
        )
        assertFalse(ReadAloudAiReadiness.isFishReady(engine.copy(baseUrl = "")))
        assertFalse(ReadAloudAiReadiness.isFishReady(engine.copy(baseUrl = "not-a-url")))
        assertFalse(ReadAloudAiReadiness.isFishReady(engine.copy(apiKey = "")))
        assertFalse(ReadAloudAiReadiness.isFishReady(engine.copy(model = " ")))
        assertFalse(ReadAloudAiReadiness.isFishReady(engine.copy(enabled = false)))
        assertFalse(ReadAloudAiReadiness.isFishReady(null))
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
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    FishAudioQuickConfigCard(fish = FishAudioQuickConfigUi(), onIntent = {})
                }
            }
        }
        val titleBounds = compose.onNodeWithText("s3-pro-free", substring = true, useUnmergedTree = true)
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
        val secondaryBounds = compose.onNodeWithTag("fish_model_secondary").getUnclippedBoundsInRoot()
        val paidBounds = compose.onNodeWithTag("fish_model_paid").getUnclippedBoundsInRoot()
        val customBounds = compose.onNodeWithTag("fish_model_custom").getUnclippedBoundsInRoot()
        assertEquals(freeBounds.height, secondaryBounds.height)
        assertEquals(paidBounds.height, customBounds.height)
        compose.onNodeWithText("Test", substring = true, useUnmergedTree = true).performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Browse voices", substring = true, useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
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
            "fish_base_url_field",
            "fish_model_free",
            "fish_model_secondary",
            "fish_model_paid",
            "fish_model_custom",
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
    fun browserAnonymousCatalogAuthErrorsShowUnavailableAndRetryNotConfigure() {
        val ui = mutableStateOf(
            FishAudioVoiceBrowserUi(
                visible = true,
                loading = false,
                error = FishAudioVoiceError(
                    kind = FishAudioVoiceErrorKind.InvalidApiKey,
                    fromPublicCatalog = true,
                ),
            )
        )
        val intents = mutableListOf<FishAudioVoiceBrowserIntent>()
        var configureClicks = 0
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioVoiceBrowserContent(
                    state = ui.value,
                    onIntent = { intents += it },
                    onPrimaryAction = {},
                    onConfigure = { configureClicks++ },
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("Fish Audio 服务暂时不可用：请稍后重试。", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText("粘贴 32 位十六进制音色 ID", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText("去检查配置").assertDoesNotExist()
        compose.onNodeWithText("重试").performClick()
        assertEquals(FishAudioVoiceBrowserIntent.Retry, intents.last())
        assertEquals(0, configureClicks)

        // 匿名 403 同样按服务不可用处理，不引导改网关 Key。
        compose.runOnIdle {
            ui.value = ui.value.copy(
                error = FishAudioVoiceError(
                    kind = FishAudioVoiceErrorKind.PermissionDenied,
                    fromPublicCatalog = true,
                )
            )
        }
        compose.onNodeWithText("去检查配置").assertDoesNotExist()
        compose.onNodeWithText("重试").performClick()
        assertEquals(FishAudioVoiceBrowserIntent.Retry, intents.last())
        assertEquals(0, configureClicks)
    }

    @Test
    fun browserAnonymousOnlineErrorsNeverMarkKeyInvalid() {
        assertFalse(fishAudioBrowserErrorMarksKeyInvalid(FishAudioVoiceErrorKind.InvalidApiKey))
        assertFalse(fishAudioBrowserErrorMarksKeyInvalid(FishAudioVoiceErrorKind.PermissionDenied))
        assertFalse(fishAudioBrowserErrorMarksKeyInvalid(FishAudioVoiceErrorKind.InsufficientBalance))
        assertFalse(fishAudioBrowserErrorMarksKeyInvalid(null))
    }

    @Test
    fun browserShowsRoleFilterAndManualVoiceIdEntry() {
        val ui = mutableStateOf(
            FishAudioVoiceBrowserUi(
                visible = true,
                loading = false,
                mode = FishAudioVoiceBrowserMode.AddToPool,
            )
        )
        val primaryActions = mutableListOf<FishAudioVoiceItemUi>()
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioVoiceBrowserContent(
                    state = ui.value,
                    onIntent = {},
                    onPrimaryAction = { primaryActions += it },
                    onConfigure = {},
                    onClose = {},
                )
            }
        }
        // 筛选行保留中文热门/角色音/旁白/男声/女声，个人自建已替换为角色音。
        compose.onNodeWithText("中文热门").assertIsDisplayed()
        compose.onNodeWithText("角色音").assertIsDisplayed()
        compose.onNodeWithText("我的音色").assertDoesNotExist()

        // 非法音色 ID：给出格式提示且不触发主操作。
        compose.onNodeWithTag("fish_manual_voice_toggle").performClick()
        compose.onNodeWithTag("fish_manual_voice_id_field").performTextInput("short")
        compose.onNodeWithTag("fish_manual_voice_confirm").performClick()
        compose.onNodeWithText(
            "音色 ID 格式不对：应为 32 位十六进制字符，请检查是否复制完整"
        ).assertIsDisplayed()
        assertTrue(primaryActions.isEmpty())

        // 合法 32 位十六进制 ID：构造行数据并从既有主操作出口回传。
        compose.onNodeWithTag("fish_manual_voice_cancel").performClick()
        compose.onNodeWithTag("fish_manual_voice_toggle").performClick()
        val valid = "abcdef0123456789abcdef0123456789"
        compose.onNodeWithTag("fish_manual_voice_id_field").performTextInput(valid)
        compose.onNodeWithTag("fish_manual_voice_name_field").performTextInput("手动音色")
        compose.onNodeWithTag("fish_manual_voice_confirm").performClick()
        assertEquals(1, primaryActions.size)
        val action = primaryActions.single()
        assertEquals(valid, action.id)
        assertEquals("手动音色", action.displayName)
        assertEquals(valid, action.descriptor.id)
        assertEquals("手动音色", action.descriptor.displayName)
    }

    @Test
    fun browserManualVoiceControlsMeetMinimumTouchSize() {
        compose.setContent {
            AppTheme(materialConfiguration, applyBackground = false) {
                FishAudioVoiceBrowserContent(
                    state = FishAudioVoiceBrowserUi(
                        visible = true,
                        loading = false,
                        mode = FishAudioVoiceBrowserMode.AddToPool,
                    ),
                    onIntent = {},
                    onPrimaryAction = {},
                    onConfigure = {},
                    onClose = {},
                )
            }
        }
        compose.onNodeWithTag("fish_manual_voice_toggle").performClick()
        listOf(
            "fish_manual_voice_toggle",
            "fish_manual_voice_cancel",
            "fish_manual_voice_confirm",
        ).forEach { tag ->
            val bounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue("$tag width=${bounds.width}", bounds.width >= 48.dp)
            assertTrue("$tag height=${bounds.height}", bounds.height >= 48.dp)
        }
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
        // 无样本音色行渲染禁用态试听占位按钮（48dp、不可点击、带无障碍文案）。
        val unavailable = compose.onNodeWithContentDescription("暂无官方试听样本")
        unavailable.assertExists()
        unavailable.assertIsNotEnabled()
        val bounds = unavailable.getUnclippedBoundsInRoot()
        assertTrue("preview width=${bounds.width}", bounds.width >= 48.dp)
        assertTrue("preview height=${bounds.height}", bounds.height >= 48.dp)
    }
}

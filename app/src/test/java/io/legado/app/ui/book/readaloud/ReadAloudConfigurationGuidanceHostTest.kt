package io.legado.app.ui.book.readaloud

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation3.runtime.NavKey
import io.legado.app.R
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.model.ReadAloudConfigurationIssue
import io.legado.app.ui.main.MainNavigator
import io.legado.app.ui.main.MainRouteGlobalReadAloudSettings
import io.legado.app.ui.main.MainRouteHome
import io.legado.app.ui.theme.AppTheme
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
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
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ReadAloudConfigurationGuidanceHostTest {
    @get:Rule
    val compose = createComposeRule()

    private val materialConfiguration = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = "material"),
    )

    private fun setContent(
        guidance: MutableSharedFlow<ReadAloudConfigurationIssue>,
        backStack: MutableList<NavKey>,
    ) {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        compose.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppTheme(materialConfiguration, applyBackground = false) {
                    Box(Modifier.fillMaxSize()) {
                        ReadAloudConfigurationGuidanceHost(
                            guidance = guidance,
                            onOpenGatewaySettings = {
                                MainNavigator.navigateToRoute(
                                    backStack,
                                    MainRouteGlobalReadAloudSettings,
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `gateway not configured shows guidance and configure action opens gateway settings`() {
        val app = RuntimeEnvironment.getApplication()
        val guidance = MutableSharedFlow<ReadAloudConfigurationIssue>(extraBufferCapacity = 1)
        val backStack = mutableListOf<NavKey>(MainRouteHome)
        setContent(guidance, backStack)
        compose.runOnIdle {
            guidance.tryEmit(ReadAloudConfigurationIssue.GatewayNotConfigured)
        }
        val message = app.getString(R.string.read_aloud_gateway_guidance)
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.read_aloud_guidance_configure))
            .performClick()
        compose.waitForIdle()
        assertEquals(MainRouteGlobalReadAloudSettings, backStack.last())
    }

    @Test
    fun `invalid api key shows update guidance`() {
        val app = RuntimeEnvironment.getApplication()
        val guidance = MutableSharedFlow<ReadAloudConfigurationIssue>(extraBufferCapacity = 1)
        setContent(guidance, mutableListOf<NavKey>(MainRouteHome))
        compose.runOnIdle {
            guidance.tryEmit(ReadAloudConfigurationIssue.ApiKeyInvalid)
        }
        val message = app.getString(R.string.read_aloud_api_key_invalid_guidance)
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.read_aloud_guidance_configure))
            .assertIsDisplayed()
    }

    @Test
    fun `rapid guidance keeps only latest prompt`() {
        val app = RuntimeEnvironment.getApplication()
        val guidance = MutableSharedFlow<ReadAloudConfigurationIssue>(extraBufferCapacity = 1)
        setContent(guidance, mutableListOf<NavKey>(MainRouteHome))
        val first = app.getString(R.string.read_aloud_gateway_guidance)
        val latest = app.getString(R.string.read_aloud_api_key_invalid_guidance)
        compose.runOnIdle {
            guidance.tryEmit(ReadAloudConfigurationIssue.GatewayNotConfigured)
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(first).fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle {
            guidance.tryEmit(ReadAloudConfigurationIssue.ApiKeyInvalid)
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(latest).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(latest).assertIsDisplayed()
        compose.onAllNodesWithText(first).assertCountEquals(0)
    }

    @Test
    fun `same frame guidance burst keeps only latest event`() {
        val app = RuntimeEnvironment.getApplication()
        val guidance = MutableSharedFlow<ReadAloudConfigurationIssue>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        setContent(guidance, mutableListOf<NavKey>(MainRouteHome))
        val first = app.getString(R.string.read_aloud_gateway_guidance)
        val latest = app.getString(R.string.read_aloud_api_key_invalid_guidance)
        compose.runOnIdle {
            guidance.tryEmit(ReadAloudConfigurationIssue.GatewayNotConfigured)
            guidance.tryEmit(ReadAloudConfigurationIssue.ApiKeyInvalid)
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(latest).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(latest).assertIsDisplayed()
        compose.onAllNodesWithText(first).assertCountEquals(0)
    }
}

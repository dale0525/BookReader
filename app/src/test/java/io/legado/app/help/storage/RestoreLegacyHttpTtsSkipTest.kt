package io.legado.app.help.storage

import android.app.Application
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.DictRule
import io.legado.app.data.repository.SettingsRepository
import io.legado.app.domain.gateway.AppLocaleGateway
import io.legado.app.domain.gateway.AppShellSettingsGateway
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.help.config.AppConfigStore
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RestoreLegacyHttpTtsSkipTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var backupDir: File
    private var previousIgnoreReadConfig: Boolean? = null
    private var previousDbIgnoreReadRecord: Boolean? = null

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        fixture = InMemoryAppDatabaseFixture(app)
        backupDir = Files.createTempDirectory("restore-legacy-http-tts").toFile()
        // 只验证旧 HTTP TTS 文件被跳过且后续恢复继续；跳过依赖真实配置/记录仓库的分支。
        previousIgnoreReadConfig = BackupConfig.ignoreConfig["readConfig"]
        previousDbIgnoreReadRecord = BackupConfig.dbIgnoreConfig["readRecord"]
        BackupConfig.ignoreConfig["readConfig"] = true
        BackupConfig.dbIgnoreConfig["readRecord"] = true
        stopKoin()
        startKoin {
            modules(module {
                single { SettingsRepository() }
                single<AppLocaleGateway> { FakeAppLocaleGateway() }
                single<AppShellSettingsGateway> { FakeAppShellSettingsGateway() }
            })
        }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        previousIgnoreReadConfig?.let { BackupConfig.ignoreConfig["readConfig"] = it }
            ?: BackupConfig.ignoreConfig.remove("readConfig")
        previousDbIgnoreReadRecord?.let { BackupConfig.dbIgnoreConfig["readRecord"] = it }
            ?: BackupConfig.dbIgnoreConfig.remove("readRecord")
        fixture.close()
        backupDir.deleteRecursively()
        stopKoin()
    }

    @Test
    fun `malformed legacy http tts files are skipped and data after skip restores`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        AppLog.clear()
        File(backupDir, "httpTTS.json").writeText("{ not valid json")
        File(backupDir, "httpTtsVoices.json").writeText("[{\"broken\":")
        // dictRule.json 在 Restore 跳过旧 HTTP TTS 文件之后恢复，证明跳过不会中断后续恢复流程。
        File(backupDir, "dictRule.json").writeText(
            GSON.toJson(
                listOf(
                    DictRule(
                        name = "restored-after-legacy",
                        urlRule = "https://example.test/dict",
                        showRule = "",
                    )
                )
            )
        )

        Restore.restoreUnzipped(backupDir.absolutePath)

        assertTrue(appDb.dictRuleDao.all.any { it.name == "restored-after-legacy" })
        assertTrue(
            AppLog.logs.any { (_, message, _) ->
                message.contains("httpTTS.json") && message.contains("跳过")
            }
        )
        assertTrue(
            AppLog.logs.any { (_, message, _) ->
                message.contains("httpTtsVoices.json") && message.contains("跳过")
            }
        )
    }

    private class FakeAppLocaleGateway : AppLocaleGateway {
        private val state = MutableStateFlow("auto")
        override val currentLanguage get() = state.value
        override val language: StateFlow<String> = state.asStateFlow()
        override fun setLanguage(language: String) { state.value = language }
        override fun synchronizeFromPlatform() = Unit
        override fun migrateLegacyLanguage(language: String) { setLanguage(language) }
    }

    private class FakeAppShellSettingsGateway : AppShellSettingsGateway {
        private val state = MutableStateFlow(AppShellSettings())
        override val currentSettings get() = state.value
        override val settings = state
        override suspend fun update(transform: (AppShellSettings) -> AppShellSettings) {
            state.value = transform(state.value)
        }
    }
}

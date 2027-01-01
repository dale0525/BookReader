package io.legado.app.data.repository

import android.app.Application
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfigStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AudioPreDownloadNumPersistenceTest {

    private lateinit var repository: ReadAloudSettingsRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        repository = ReadAloudSettingsRepository()
    }

    @Test
    fun `migration atomically persists new key and marker once and ignores regular setting later`() =
        runBlocking {
            AppConfigStore.putAllAndAwait(
                mapOf(
                    PreferKey.audioPreDownloadNum to null,
                    PreferKey.preDownloadNum to 42,
                    ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY to null,
                    PreferKey.useMultiSpeaker to false,
                )
            )

            repository.ensureAudioPreDownloadNumMigrated()

            assertEquals(42, AppConfigStore.getInt(PreferKey.audioPreDownloadNum))
            assertTrue(
                AppConfigStore.getBoolean(
                    ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY
                ) == true
            )
            // 并发/其他设置写入不被迁移覆盖
            assertEquals(false, AppConfigStore.getBoolean(PreferKey.useMultiSpeaker))

            // 常规阅读设置 preDownloadNum 之后改动不再影响听书预下载
            AppConfigStore.putInt(PreferKey.preDownloadNum, 99)
            repository.ensureAudioPreDownloadNumMigrated()
            assertEquals(42, AppConfigStore.getInt(PreferKey.audioPreDownloadNum))
            assertEquals(42, repository.currentSettings.audioPreDownloadNum)

            repository.setAudioPreDownloadNum(150)
            assertEquals(100, AppConfigStore.getInt(PreferKey.audioPreDownloadNum))
            AppConfigStore.putInt(PreferKey.preDownloadNum, 1)
            assertEquals(100, repository.currentSettings.audioPreDownloadNum)
        }

    @Test
    fun `ensure does not clobber pending concurrent write to another key`() = runBlocking {
        AppConfigStore.putAllAndAwait(
            mapOf(
                PreferKey.audioPreDownloadNum to null,
                PreferKey.preDownloadNum to 15,
                ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY to null,
                PreferKey.useMultiSpeaker to true,
            )
        )
        // 不 await：模拟与迁移并发的设置写入
        AppConfigStore.putBoolean(PreferKey.useMultiSpeaker, false)

        repository.ensureAudioPreDownloadNumMigrated()

        assertEquals(15, AppConfigStore.getInt(PreferKey.audioPreDownloadNum))
        assertEquals(false, AppConfigStore.getBoolean(PreferKey.useMultiSpeaker))
        assertFalse(
            AppConfigStore.getBoolean(PreferKey.useMultiSpeaker) ?: true
        )
    }
}

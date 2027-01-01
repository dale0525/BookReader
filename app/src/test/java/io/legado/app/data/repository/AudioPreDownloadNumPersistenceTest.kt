package io.legado.app.data.repository

import android.app.Application
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.config.PendingOverlayCore
import io.legado.app.help.config.setPrefValue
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
import java.io.IOException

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
    fun `failed migration persistence keeps fallback and retries successfully on next call`() =
        runBlocking {
            val initial = mutablePreferencesOf(intPreferencesKey(PreferKey.preDownloadNum) to 42)
            var persisted: Preferences = initial
            var failWrites = true
            var attempts = 0
            val core = PendingOverlayCore(
                initial = initial,
                launchWrite = { block -> runBlocking { block() } },
                persist = { _, _ -> error("unexpected single-key write") },
                persistAll = { values ->
                    attempts++
                    if (failWrites) throw IOException("simulated persistence failure")
                    val mutable = persisted.toMutablePreferences()
                    values.forEach { (key, value) -> mutable.setPrefValue(key, value) }
                    persisted = mutable.toPreferences()
                    persisted
                },
            )
            val coreField = AppConfigStore::class.java.getDeclaredField("core").apply {
                isAccessible = true
            }
            val previousCore = coreField.get(null)
            coreField.set(null, core)
            try {
                repository.ensureAudioPreDownloadNumMigrated()

                assertEquals(1, attempts)
                assertEquals(null, AppConfigStore.getInt(PreferKey.audioPreDownloadNum))
                assertEquals(null, AppConfigStore.getBoolean(
                    ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY
                ))
                assertEquals(42, AppConfigStore.getInt(PreferKey.preDownloadNum))
                assertEquals(42, repository.currentSettings.audioPreDownloadNum)
                assertEquals(null, persisted[intPreferencesKey(PreferKey.audioPreDownloadNum)])
                assertEquals(
                    null,
                    persisted[booleanPreferencesKey(
                        ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY
                    )],
                )

                failWrites = false
                repository.ensureAudioPreDownloadNumMigrated()

                assertEquals(2, attempts)
                assertEquals(42, AppConfigStore.getInt(PreferKey.audioPreDownloadNum))
                assertTrue(
                    AppConfigStore.getBoolean(
                        ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY
                    ) == true
                )
                assertEquals(42, repository.currentSettings.audioPreDownloadNum)
                assertEquals(42, persisted[intPreferencesKey(PreferKey.audioPreDownloadNum)])
                assertEquals(
                    true,
                    persisted[booleanPreferencesKey(
                        ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY
                    )],
                )
            } finally {
                coreField.set(null, previousCore)
            }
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

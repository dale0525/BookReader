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
import org.junit.Assert.assertNull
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
class AudioCacheKeepChaptersPersistenceTest {

    private lateinit var repository: ReadAloudSettingsRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        repository = ReadAloudSettingsRepository()
    }

    @Test
    fun `migration atomically persists legacy zero as zero and marker once`() = runBlocking {
        AppConfigStore.putAllAndAwait(
            mapOf(
                PreferKey.audioCacheKeepChapters to null,
                PreferKey.audioCacheCleanTime to 0,
                ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY to null,
                PreferKey.useMultiSpeaker to false,
            )
        )

        repository.ensureAudioCacheKeepChaptersMigrated()

        assertEquals(0, AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
        assertEquals(
            true,
            AppConfigStore.getBoolean(
                ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
            ),
        )
        assertFalse(AppConfigStore.getBoolean(PreferKey.useMultiSpeaker) ?: true)

        // 迁移完成后旧分钟值再变化也不影响新键
        AppConfigStore.putInt(PreferKey.audioCacheCleanTime, 30)
        repository.ensureAudioCacheKeepChaptersMigrated()
        assertEquals(0, AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
        assertEquals(0, repository.currentSettings.audioCacheKeepChapters)
    }

    @Test
    fun `migration maps legacy positive clean time to default ten and preserves existing new key`() =
        runBlocking {
            AppConfigStore.putAllAndAwait(
                mapOf(
                    PreferKey.audioCacheKeepChapters to null,
                    PreferKey.audioCacheCleanTime to 45,
                    ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY to null,
                )
            )
            repository.ensureAudioCacheKeepChaptersMigrated()
            assertEquals(10, AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
            assertEquals(10, repository.currentSettings.audioCacheKeepChapters)

            AppConfigStore.putAllAndAwait(
                mapOf(
                    PreferKey.audioCacheKeepChapters to 7,
                    PreferKey.audioCacheCleanTime to 60,
                    ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY to null,
                )
            )
            repository.ensureAudioCacheKeepChaptersMigrated()
            assertEquals(7, AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
            assertEquals(7, repository.currentSettings.audioCacheKeepChapters)
            assertEquals(
                true,
                AppConfigStore.getBoolean(
                    ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
                ),
            )
        }

    @Test
    fun `setAudioCacheKeepChapters clamps value and marks migrated`() = runBlocking {
        repository.setAudioCacheKeepChapters(999)
        assertEquals(100, AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
        assertEquals(
            true,
            AppConfigStore.getBoolean(
                ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
            ),
        )
        repository.setAudioCacheKeepChapters(-5)
        assertEquals(0, AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
        assertEquals(0, repository.currentSettings.audioCacheKeepChapters)
    }

    @Test
    fun `last read aloud position saves atomically and clears to defaults`() = runBlocking {
        repository.saveLastReadAloudPosition("book-a", 12, -3)

        assertEquals("book-a", repository.currentSettings.lastReadAloudBookUrl)
        assertEquals(12, repository.currentSettings.lastReadAloudChapterIndex)
        assertEquals(0, repository.currentSettings.lastReadAloudChapterPosition)

        repository.saveLastReadAloudPosition("book-b", 4, 256)
        assertEquals("book-b", AppConfigStore.getString(PreferKey.lastReadAloudBookUrl))
        assertEquals(4, AppConfigStore.getInt(PreferKey.lastReadAloudChapterIndex))
        assertEquals(256, AppConfigStore.getInt(PreferKey.lastReadAloudChapterPosition))

        repository.clearLastReadAloudPosition()
        assertNull(repository.currentSettings.lastReadAloudBookUrl)
        assertEquals(-1, repository.currentSettings.lastReadAloudChapterIndex)
        assertEquals(0, repository.currentSettings.lastReadAloudChapterPosition)
    }

    @Test
    fun `failed migration persistence keeps legacy fallback and retries successfully`() =
        runBlocking {
            val initial = mutablePreferencesOf(intPreferencesKey(PreferKey.audioCacheCleanTime) to 45)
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
                repository.ensureAudioCacheKeepChaptersMigrated()

                assertEquals(1, attempts)
                assertNull(AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
                assertEquals(45, AppConfigStore.getInt(PreferKey.audioCacheCleanTime))
                assertEquals(10, repository.currentSettings.audioCacheKeepChapters)
                assertNull(persisted[intPreferencesKey(PreferKey.audioCacheKeepChapters)])
                assertNull(
                    persisted[booleanPreferencesKey(
                        ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
                    )],
                )

                failWrites = false
                repository.ensureAudioCacheKeepChaptersMigrated()

                assertEquals(2, attempts)
                assertEquals(10, AppConfigStore.getInt(PreferKey.audioCacheKeepChapters))
                assertTrue(
                    AppConfigStore.getBoolean(
                        ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
                    ) == true,
                )
                assertEquals(10, persisted[intPreferencesKey(PreferKey.audioCacheKeepChapters)])
                assertEquals(
                    true,
                    persisted[booleanPreferencesKey(
                        ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
                    )],
                )
            } finally {
                coreField.set(null, previousCore)
            }
        }
}

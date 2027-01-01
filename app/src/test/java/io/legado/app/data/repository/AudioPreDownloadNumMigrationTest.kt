package io.legado.app.data.repository

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.legado.app.constant.PreferKey
import io.legado.app.domain.model.settings.ReadAloudSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioPreDownloadNumMigrationTest {

    @Test
    fun `new key is clamped to 0 through 100`() {
        assertEquals(0, read(audio = -5))
        assertEquals(0, read(audio = 0))
        assertEquals(42, read(audio = 42))
        assertEquals(100, read(audio = 100))
        assertEquals(100, read(audio = 150))
    }

    @Test
    fun `missing new key falls back to legacy read settings pre download num`() {
        assertEquals(42, read(legacy = 42))
        assertEquals(100, read(legacy = 150))
        assertEquals(0, read(legacy = -1))
    }

    @Test
    fun `new key wins over legacy key when both exist`() {
        assertEquals(7, read(audio = 7, legacy = 42))
        assertEquals(0, read(audio = 0, legacy = 42))
    }

    @Test
    fun `migration marker prevents repeated legacy fallback`() {
        assertEquals(10, read(legacy = 42, migrated = true))
    }

    @Test
    fun `defaults to 10 when neither key exists`() {
        assertEquals(10, read())
        assertEquals(10, read(migrated = true))
    }

    @Test
    fun `write map clamps audio pre download num`() {
        assertEquals(
            100,
            ReadAloudSettings(audioPreDownloadNum = 999)
                .toPrefMap()[PreferKey.audioPreDownloadNum],
        )
        assertEquals(
            0,
            ReadAloudSettings(audioPreDownloadNum = -10)
                .toPrefMap()[PreferKey.audioPreDownloadNum],
        )
    }

    private fun read(
        audio: Int? = null,
        legacy: Int? = null,
        migrated: Boolean = false,
    ): Int {
        val prefs = mutablePreferencesOf()
        if (audio != null) prefs[intPreferencesKey(PreferKey.audioPreDownloadNum)] = audio
        if (legacy != null) prefs[intPreferencesKey(PreferKey.preDownloadNum)] = legacy
        if (migrated) {
            prefs[booleanPreferencesKey(ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY)] = true
        }
        return prefs.toReadAloudSettings().audioPreDownloadNum
    }
}

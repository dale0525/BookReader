package io.legado.app.data.repository

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.legado.app.constant.PreferKey
import io.legado.app.domain.model.settings.ReadAloudSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioCacheKeepChaptersMigrationTest {

    @Test
    fun `new keep chapters key is clamped to 0 through 100`() {
        assertEquals(0, read(keep = -5))
        assertEquals(0, read(keep = 0))
        assertEquals(42, read(keep = 42))
        assertEquals(100, read(keep = 100))
        assertEquals(100, read(keep = 150))
    }

    @Test
    fun `legacy clean time migrates zero to zero and positive to default ten`() {
        assertEquals(0, read(legacy = 0))
        assertEquals(0, read(legacy = -1))
        assertEquals(10, read(legacy = 1))
        assertEquals(10, read(legacy = 30))
        assertEquals(10, read(legacy = 60))
    }

    @Test
    fun `new key wins over legacy key when both exist`() {
        assertEquals(7, read(keep = 7, legacy = 30))
        assertEquals(0, read(keep = 0, legacy = 30))
        assertEquals(100, read(keep = 120, legacy = 0))
    }

    @Test
    fun `migration marker prevents repeated legacy fallback`() {
        assertEquals(10, read(legacy = 0, migrated = true))
        assertEquals(10, read(legacy = 30, migrated = true))
    }

    @Test
    fun `defaults to ten when neither key exists`() {
        assertEquals(10, read())
        assertEquals(10, read(migrated = true))
    }

    @Test
    fun `write map clamps keep chapters and includes last read aloud position`() {
        val settings = ReadAloudSettings(
            audioCacheKeepChapters = 999,
            lastReadAloudBookUrl = "book",
            lastReadAloudChapterIndex = 4,
            lastReadAloudChapterPosition = -9,
        )
        val map = settings.toPrefMap()
        assertEquals(100, map[PreferKey.audioCacheKeepChapters])
        assertEquals("book", map[PreferKey.lastReadAloudBookUrl])
        assertEquals(4, map[PreferKey.lastReadAloudChapterIndex])
        assertEquals(0, map[PreferKey.lastReadAloudChapterPosition])

        assertEquals(
            0,
            ReadAloudSettings(audioCacheKeepChapters = -3)
                .toPrefMap()[PreferKey.audioCacheKeepChapters],
        )
    }

    @Test
    fun `last read aloud position defaults are empty and cleared values`() {
        val defaults = ReadAloudSettings()
        assertEquals(null, defaults.lastReadAloudBookUrl)
        assertEquals(-1, defaults.lastReadAloudChapterIndex)
        assertEquals(0, defaults.lastReadAloudChapterPosition)
    }

    private fun read(
        keep: Int? = null,
        legacy: Int? = null,
        migrated: Boolean = false,
    ): Int {
        val prefs = mutablePreferencesOf()
        if (keep != null) prefs[intPreferencesKey(PreferKey.audioCacheKeepChapters)] = keep
        if (legacy != null) prefs[intPreferencesKey(PreferKey.audioCacheCleanTime)] = legacy
        if (migrated) {
            prefs[booleanPreferencesKey(
                ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
            )] = true
        }
        return prefs.toReadAloudSettings().audioCacheKeepChapters
    }
}

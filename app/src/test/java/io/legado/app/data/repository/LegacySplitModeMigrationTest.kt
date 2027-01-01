package io.legado.app.data.repository

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.legado.app.constant.PreferKey
import io.legado.app.domain.model.readaloud.ReadAloudContentSplitSetting
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacySplitModeMigrationTest {

    @Test
    fun `split mode enum collapsed to exactly two r2 modes`() {
        assertEquals(
            listOf(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.Sentence),
            ReadAloudContentSplitMode.entries,
        )
        assertEquals("smart_merge", ReadAloudContentSplitMode.SmartMerge.storageValue)
        assertEquals("sentence", ReadAloudContentSplitMode.Sentence.storageValue)
    }

    @Test
    fun `legacy stored values map to smart merge except symbols to sentence`() {
        mapOf(
            null to ReadAloudContentSplitMode.SmartMerge,
            "" to ReadAloudContentSplitMode.SmartMerge,
            "   " to ReadAloudContentSplitMode.SmartMerge,
            "default" to ReadAloudContentSplitMode.SmartMerge,
            "paragraph" to ReadAloudContentSplitMode.SmartMerge,
            "page" to ReadAloudContentSplitMode.SmartMerge,
            "smart_merge" to ReadAloudContentSplitMode.SmartMerge,
            "unknown" to ReadAloudContentSplitMode.SmartMerge,
            "symbols" to ReadAloudContentSplitMode.Sentence,
            "sentence" to ReadAloudContentSplitMode.Sentence,
        ).forEach { (stored, expected) ->
            assertEquals("stored=$stored", expected, ReadAloudContentSplitMode.fromStorage(stored))
            assertEquals("stored=$stored", expected.storageValue, readMode(stored).storageValue)
        }
    }

    @Test
    fun `legacy read aloud by page true maps to smart merge`() {
        val prefs = mutablePreferencesOf(
            booleanPreferencesKey(PreferKey.readAloudByPage) to true,
        )
        val settings = prefs.toReadAloudSettings()

        assertEquals(ReadAloudContentSplitMode.SmartMerge.storageValue, settings.contentSplitMode)
        assertEquals(true, settings.readAloudByPage)
    }

    @Test
    fun `legacy symbols string payload maps to sentence and drops symbols`() {
        val mode = readMode("symbols|，。")
        assertEquals(ReadAloudContentSplitMode.Sentence, mode)

        val decoded = ReadAloudContentSplitSetting.decode("symbols|，。")
        assertEquals(ReadAloudContentSplitMode.Sentence, decoded.first)
        assertTrue(decoded.second.isEmpty())
    }

    @Test
    fun `stored sentence survives mapping and migration marker is idempotent`() {
        val prefs = mutablePreferencesOf(
            stringPreferencesKey(PreferKey.readAloudContentSplitMode) to "sentence",
            booleanPreferencesKey(ReadAloudSettingsRepository.CONTENT_SPLIT_MIGRATION_KEY) to true,
        )
        assertEquals("sentence", prefs.toReadAloudSettings().contentSplitMode)
    }

    private fun readMode(stored: String?): ReadAloudContentSplitMode {
        val prefs: Preferences = if (stored == null) {
            mutablePreferencesOf()
        } else {
            mutablePreferencesOf(
                stringPreferencesKey(PreferKey.readAloudContentSplitMode) to stored,
            )
        }
        return ReadAloudContentSplitMode.fromStorage(prefs.toReadAloudSettings().contentSplitMode)
    }
}

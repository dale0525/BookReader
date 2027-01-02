package io.legado.app

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.data.AppDatabase
import io.legado.app.data.DatabaseMigrations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class MigrationTest {

    private val TEST_DB = "migration-test"

    private val ALL_MIGRATIONS = DatabaseMigrations.migrations

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory()
    )


    @Test
    @Throws(IOException::class)
    fun migrate136To137PreservesOldDataAndCreatesNewTables() {
        helper.createDatabase(TEST_DB, 136).apply {
            execSQL(
                "INSERT INTO books(bookUrl, name, author) VALUES('book-1', '旧书', '作者')"
            )
            execSQL(
                "INSERT INTO read_aloud_voices(id, engineType, engineId, speakerId, displayName, createdAt, updatedAt) " +
                    "VALUES('voice-1', 'cloud_tts', 'engine-1', 'speaker-1', '音色', 1, 1)"
            )
            execSQL(
                "INSERT INTO book_voice_bindings(bookUrl, subjectType, subjectId, voiceId, locked, source, confidence, createdAt, updatedAt) " +
                    "VALUES('book-1', 'narrator', 'narrator', 'voice-1', 1, 'user', 1.0, 1, 1)"
            )
            execSQL(
                "INSERT INTO chapter_speech_analysis(id, bookUrl, chapterIndex, contentHash, resolverVersion, " +
                    "characterRevision, status, error, createdAt, updatedAt) " +
                    "VALUES('analysis-1', 'book-1', 2, 'hash', 'v1', 'rev1', 'success', '', 100, 200)"
            )
            execSQL(
                "INSERT INTO chapter_speech_segments(id, analysisId, bookUrl, chapterIndex, paragraphIndex, " +
                    "start, end, chapterPosition, text, roleType, characterId, characterName, emotion, confidence, " +
                    "source, userLocked, createdAt, updatedAt) " +
                    "VALUES('seg-1', 'analysis-1', 'book-1', 2, 0, 0, 4, 0, '台词', 'character', 'c1', '张三', " +
                    "'sad', 0.9, 'ai', 1, 100, 200)"
            )
            close()
        }

        val database = Room.databaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
            TEST_DB,
        ).addMigrations(*DatabaseMigrations.migrations).build()
        try {
            val db = database.openHelper.writableDatabase
            db.query("PRAGMA user_version").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(137, cursor.getInt(0))
            }
            db.query(
                "SELECT analysisKind, aiCompletedAt, characterRevision, status " +
                    "FROM chapter_speech_analysis WHERE id = 'analysis-1'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("rule", cursor.getString(0))
                assertTrue(cursor.isNull(1))
                assertEquals("rev1", cursor.getString(2))
                assertEquals("success", cursor.getString(3))
            }
            db.query(
                "SELECT text, userLocked FROM chapter_speech_segments WHERE id = 'seg-1'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("台词", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
            }
            db.query("SELECT name FROM books WHERE bookUrl = 'book-1'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("旧书", cursor.getString(0))
            }
            db.query(
                "SELECT voiceId, locked FROM book_voice_bindings " +
                    "WHERE bookUrl = 'book-1' AND subjectType = 'narrator' AND subjectId = 'narrator'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("voice-1", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
            }

            db.execSQL(
                "INSERT INTO global_voice_bindings(subjectType, subjectId, voiceId) " +
                    "VALUES('narrator', 'narrator', 'voice-1')"
            )
            db.execSQL(
                "INSERT INTO chapter_cache_access(bookUrl, chapterIndex, lastAccessedAt) " +
                    "VALUES('book-1', 2, 300)"
            )
            db.execSQL(
                "INSERT INTO chapter_audio_cache(fileName, bookUrl, chapterIndex) " +
                    "VALUES('file-1', 'book-1', 2)"
            )
            db.execSQL(
                "INSERT INTO chapter_speech_analysis(id, bookUrl, chapterIndex, contentHash, resolverVersion, " +
                    "analysisKind, aiCompletedAt, status, createdAt, updatedAt) " +
                    "VALUES('analysis-2', 'book-1', 2, 'hash', 'v2', 'rule_with_ai', 123, 'success', 300, 300)"
            )
            db.query(
                "SELECT analysisKind, aiCompletedAt FROM chapter_speech_analysis WHERE id = 'analysis-2'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("rule_with_ai", cursor.getString(0))
                assertEquals(123L, cursor.getLong(1))
            }
            db.query("SELECT count(*) FROM global_voice_bindings").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            db.query("SELECT count(*) FROM chapter_cache_access").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            db.query("SELECT count(*) FROM chapter_audio_cache").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            assertNull(
                db.query("SELECT aiCompletedAt FROM chapter_speech_analysis WHERE id = 'analysis-1'")
                    .use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        if (cursor.isNull(0)) null else cursor.getLong(0)
                    },
            )
        } finally {
            database.close()
        }
    }

    @Test
    @Throws(IOException::class)
    fun migrateAll() {
        // Create earliest version of the database.
        helper.createDatabase(TEST_DB, 50).apply {
            close()
        }

        // Open latest version of the database. Room will validate the schema
        // once all migrations execute.
        Room.databaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
            TEST_DB
        ).addMigrations(*ALL_MIGRATIONS)
            .build().apply {
                openHelper.writableDatabase
                close()
            }
    }
}
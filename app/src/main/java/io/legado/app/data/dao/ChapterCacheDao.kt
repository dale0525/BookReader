package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.ChapterAudioCacheEntity
import io.legado.app.data.entities.ChapterCacheAccessEntity

@Dao
interface ChapterCacheDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAccess(access: ChapterCacheAccessEntity)

    @Query(
        "select * from chapter_cache_access where bookUrl = :bookUrl " +
            "order by lastAccessedAt desc, chapterIndex desc"
    )
    suspend fun getAccessForBook(bookUrl: String): List<ChapterCacheAccessEntity>

    @Query("select * from chapter_cache_access")
    suspend fun getAllAccess(): List<ChapterCacheAccessEntity>

    @Query("delete from chapter_cache_access where bookUrl = :bookUrl and chapterIndex = :chapterIndex")
    suspend fun deleteAccess(bookUrl: String, chapterIndex: Int)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAudioCache(entry: ChapterAudioCacheEntity)

    @Query("select * from chapter_audio_cache where fileName = :fileName limit 1")
    suspend fun getAudioCache(fileName: String): ChapterAudioCacheEntity?

    @Query(
        "select * from chapter_audio_cache where bookUrl = :bookUrl " +
            "order by lastAccessedAt desc, chapterIndex desc, fileName asc"
    )
    suspend fun getAudioCacheForBook(bookUrl: String): List<ChapterAudioCacheEntity>

    @Query(
        "select * from chapter_audio_cache where bookUrl = :bookUrl and chapterIndex = :chapterIndex " +
            "order by fileName asc"
    )
    suspend fun getAudioCacheForChapter(bookUrl: String, chapterIndex: Int): List<ChapterAudioCacheEntity>

    @Query("select * from chapter_audio_cache")
    suspend fun getAllAudioCache(): List<ChapterAudioCacheEntity>

    @Query("update chapter_audio_cache set lastAccessedAt = :now where fileName = :fileName")
    suspend fun touchAudioCache(fileName: String, now: Long)

    @Query("delete from chapter_audio_cache where fileName = :fileName")
    suspend fun deleteAudioCache(fileName: String)

    @Query("delete from chapter_audio_cache where bookUrl = :bookUrl and chapterIndex = :chapterIndex")
    suspend fun deleteAudioCacheForChapter(bookUrl: String, chapterIndex: Int)
}

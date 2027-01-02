package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.legado.app.data.entities.ChapterSpeechAnalysisEntity
import io.legado.app.data.entities.ChapterSpeechSegmentEntity

@Dao
interface ChapterSpeechDao {

    @Query(
        "select * from chapter_speech_analysis where bookUrl = :bookUrl " +
            "and chapterIndex = :chapterIndex and contentHash = :contentHash " +
            "and resolverVersion = :resolverVersion limit 1"
    )
    suspend fun getAnalysis(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): ChapterSpeechAnalysisEntity?

    @Query(
        "select * from chapter_speech_analysis where bookUrl = :bookUrl " +
            "and chapterIndex = :chapterIndex and contentHash = :contentHash " +
            "order by updatedAt desc"
    )
    suspend fun getAnalyses(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
    ): List<ChapterSpeechAnalysisEntity>

    /**
     * 按章一次性查出所有 userLocked 段（不限 contentHash / resolverVersion）。
     * 旧划分方式与当前划分方式 contentHash 不同，锁投影必须以绝对正文区间为准跨哈希查找。
     */
    @Query(
        "select * from chapter_speech_segments where bookUrl = :bookUrl " +
            "and chapterIndex = :chapterIndex and userLocked = 1 " +
            "order by chapterPosition asc, updatedAt desc, createdAt desc"
    )
    suspend fun getUserLockedSegments(
        bookUrl: String,
        chapterIndex: Int,
    ): List<ChapterSpeechSegmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysisEntity)

    @Query(
        "select * from chapter_speech_segments where analysisId = :analysisId " +
            "order by paragraphIndex, start, end"
    )
    suspend fun getSegments(analysisId: String): List<ChapterSpeechSegmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegments(segments: List<ChapterSpeechSegmentEntity>)

    @Query("delete from chapter_speech_segments where analysisId = :analysisId")
    suspend fun deleteSegments(analysisId: String)

    /** 角色合并：把源角色名下的台词段整体迁给目标角色，保留 userLocked 等用户锁定字段。 */
    @Query(
        "update chapter_speech_segments set characterId = :targetId, characterName = :targetName, " +
            "updatedAt = :now where bookUrl = :bookUrl and characterId in (:sourceIds)"
    )
    suspend fun migrateCharacter(
        bookUrl: String,
        sourceIds: List<String>,
        targetId: String,
        targetName: String,
        now: Long,
    ): Int

    @Transaction
    suspend fun replaceSegments(
        analysisId: String,
        segments: List<ChapterSpeechSegmentEntity>,
    ) {
        deleteSegments(analysisId)
        if (segments.isNotEmpty()) upsertSegments(segments)
    }

    @Transaction
    suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysisEntity,
        segments: List<ChapterSpeechSegmentEntity>,
    ) {
        upsertAnalysis(analysis)
        replaceSegments(analysis.id, segments)
    }

    @Query("delete from chapter_speech_segments where bookUrl = :bookUrl and chapterIndex = :chapterIndex")
    suspend fun deleteChapterSegments(bookUrl: String, chapterIndex: Int)

    @Query("delete from chapter_speech_analysis where bookUrl = :bookUrl and chapterIndex = :chapterIndex")
    suspend fun deleteChapterAnalyses(bookUrl: String, chapterIndex: Int)

    @Query(
        "select chapterIndex, max(updatedAt) as lastUpdatedAt from chapter_speech_analysis " +
            "where bookUrl = :bookUrl group by chapterIndex"
    )
    suspend fun getChapterAnalysisTimestamps(bookUrl: String): List<ChapterAnalysisTimestamp>

    @Query(
        "select count(*) from chapter_speech_segments where bookUrl = :bookUrl " +
            "and chapterIndex = :chapterIndex and userLocked = 1"
    )
    suspend fun countUserLockedSegments(bookUrl: String, chapterIndex: Int): Int

    @Query("select distinct bookUrl from chapter_speech_analysis")
    suspend fun getBookUrlsWithAnalysis(): List<String>

    @Transaction
    suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) {
        deleteChapterSegments(bookUrl, chapterIndex)
        deleteChapterAnalyses(bookUrl, chapterIndex)
    }
}

data class ChapterAnalysisTimestamp(
    val chapterIndex: Int,
    val lastUpdatedAt: Long,
)

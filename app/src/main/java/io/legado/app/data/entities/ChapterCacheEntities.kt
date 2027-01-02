package io.legado.app.data.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

@Entity(
    tableName = "chapter_cache_access",
    primaryKeys = ["bookUrl", "chapterIndex"],
    indices = [
        Index(value = ["lastAccessedAt"]),
    ],
)
data class ChapterCacheAccessEntity(
    val bookUrl: String,
    val chapterIndex: Int,
    @ColumnInfo(defaultValue = "0")
    val lastAccessedAt: Long = 0L,
)

@Entity(
    tableName = "chapter_audio_cache",
    primaryKeys = ["fileName"],
    indices = [
        Index(value = ["bookUrl", "chapterIndex"]),
        Index(value = ["lastAccessedAt"]),
    ],
)
data class ChapterAudioCacheEntity(
    val fileName: String,
    val bookUrl: String,
    val chapterIndex: Int,
    @ColumnInfo(defaultValue = "0")
    val sizeBytes: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val createdAt: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val lastAccessedAt: Long = 0L,
    @ColumnInfo(defaultValue = "http_tts")
    val kind: String = KIND_HTTP_TTS,
) {
    companion object {
        const val KIND_HTTP_TTS = "http_tts"
    }
}

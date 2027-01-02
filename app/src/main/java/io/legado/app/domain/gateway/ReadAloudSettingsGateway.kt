package io.legado.app.domain.gateway

import io.legado.app.domain.model.settings.ReadAloudSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

interface ReadAloudSettingsGateway {
    val currentSettings: ReadAloudSettings
    val settings: Flow<ReadAloudSettings>
    suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings)

    /** 朗读播放器背景模式（0..3）。 */
    val playerBgMode: Flow<Int>
        get() = flowOf(0)

    suspend fun setPlayerBgMode(value: Int) {}

    /** 首次读取/打开朗读入口时执行一次性的旧 preDownloadNum 迁移。 */
    suspend fun ensureAudioPreDownloadNumMigrated() {}

    /** 听书预下载章节数统一写入入口（0..100），并落迁移标记。 */
    suspend fun setAudioPreDownloadNum(value: Int) {
        update {
            it.copy(
                audioPreDownloadNum = value.coerceIn(
                    ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
                    ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
                )
            )
        }
    }

    /** 一次性把旧 audioCacheCleanTime 迁移为 audioCacheKeepChapters（0→0，>0→10）。 */
    suspend fun ensureAudioCacheKeepChaptersMigrated() {}

    /** 普通缓存保留章节数统一写入入口（0..100），并落迁移标记。 */
    suspend fun setAudioCacheKeepChapters(value: Int) {
        update {
            it.copy(
                audioCacheKeepChapters = value.coerceIn(
                    ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN,
                    ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX,
                )
            )
        }
    }

    /** 仅在显式停止朗读时写入一次；不参与播放中的逐句写入。 */
    suspend fun saveLastReadAloudPosition(
        bookUrl: String,
        chapterIndex: Int,
        chapterPosition: Int,
    ) {
        update {
            it.copy(
                lastReadAloudBookUrl = bookUrl,
                lastReadAloudChapterIndex = chapterIndex,
                lastReadAloudChapterPosition = chapterPosition.coerceAtLeast(0),
            )
        }
    }

    suspend fun clearLastReadAloudPosition() {
        update {
            it.copy(
                lastReadAloudBookUrl = null,
                lastReadAloudChapterIndex = -1,
                lastReadAloudChapterPosition = 0,
            )
        }
    }
}

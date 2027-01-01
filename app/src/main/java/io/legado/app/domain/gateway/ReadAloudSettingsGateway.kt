package io.legado.app.domain.gateway

import io.legado.app.domain.model.settings.ReadAloudSettings
import kotlinx.coroutines.flow.Flow

interface ReadAloudSettingsGateway {
    val currentSettings: ReadAloudSettings
    val settings: Flow<ReadAloudSettings>
    suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings)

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
}

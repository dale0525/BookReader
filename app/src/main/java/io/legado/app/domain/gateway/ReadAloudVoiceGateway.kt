package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import kotlinx.coroutines.flow.Flow

interface ReadAloudVoiceGateway {
    /** 在一致的存储事务中同步目录，与引擎的导入/删除共用事务边界。 */
    suspend fun <T> withTransaction(block: suspend () -> T): T
    suspend fun countExcludedVoices(): Int
    fun observeVoices(): Flow<List<ReadAloudVoice>>
    suspend fun getVoices(): List<ReadAloudVoice>
    suspend fun getEnabledVoices(): List<ReadAloudVoice>
    suspend fun getVoice(id: String): ReadAloudVoice?
    suspend fun upsertVoice(voice: ReadAloudVoice)
    suspend fun deleteVoice(voice: ReadAloudVoice)

    /**
     * 原子删除某云引擎名下的音色及引用它们的单书绑定。
     *
     * 仅允许在用户显式删除引擎时调用；默认实现为测试替身提供事务内逐条删除，
     * 生产实现由 Room 事务内按 engineId 批量清理音色与绑定。
     */
    suspend fun deleteCloudEngineVoices(engineId: String) {
        withTransaction {
            getVoices()
                .filter { it.engineType == ReadAloudVoice.ENGINE_CLOUD && it.engineId == engineId }
                .forEach { deleteVoice(it) }
        }
    }

    fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>>
    suspend fun getBindings(bookUrl: String): List<BookVoiceBinding>
    suspend fun getBinding(
        bookUrl: String,
        subjectType: String,
        subjectId: String,
    ): BookVoiceBinding?

    suspend fun upsertBinding(binding: BookVoiceBinding)
    suspend fun deleteBinding(binding: BookVoiceBinding)
}

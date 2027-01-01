package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.ReadAloudVoiceDao
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class ReadAloudVoiceRepository(
    private val dao: ReadAloudVoiceDao,
    private val database: AppDatabase,
) : ReadAloudVoiceGateway {

    override suspend fun <T> withTransaction(block: suspend () -> T): T = database.withTransaction(block)

    override suspend fun countExcludedVoices(): Int = dao.countExcludedVoices()

    override fun observeVoices(): Flow<List<ReadAloudVoice>> =
        dao.observeVoices().map { voices -> voices.map(ReadAloudVoiceEntity::toDomain) }

    // 不使用 withContext(Dispatchers.IO)：这些 suspend DAO 方法会直接在 Room 事务上下文里执行，
    // 否则在 withTransaction 内切换线程会触发 Room 的 assertNotSuspendingTransaction 回滚。
    override suspend fun getVoices(): List<ReadAloudVoice> =
        dao.getVoices().map(ReadAloudVoiceEntity::toDomain)

    override suspend fun getEnabledVoices(): List<ReadAloudVoice> =
        dao.getEnabledVoices().map(ReadAloudVoiceEntity::toDomain)

    override suspend fun getVoice(id: String): ReadAloudVoice? =
        dao.getVoice(id)?.toDomain()

    override suspend fun upsertVoice(voice: ReadAloudVoice) =
        dao.upsertVoice(voice.toEntity())

    override suspend fun deleteVoice(voice: ReadAloudVoice) =
        dao.deleteVoice(voice.toEntity())

    override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> =
        dao.observeBindings(bookUrl).map { bindings ->
            bindings.map(BookVoiceBindingEntity::toDomain)
        }

    override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> =
        dao.getBindings(bookUrl).map(BookVoiceBindingEntity::toDomain)

    override suspend fun getBinding(
        bookUrl: String,
        subjectType: String,
        subjectId: String,
    ): BookVoiceBinding? = dao.getBinding(bookUrl, subjectType, subjectId)?.toDomain()

    override suspend fun upsertBinding(binding: BookVoiceBinding) =
        dao.upsertBinding(binding.toEntity())

    override suspend fun deleteBinding(binding: BookVoiceBinding) =
        dao.deleteBinding(binding.toEntity())
}

internal fun ReadAloudVoiceEntity.toDomain() = ReadAloudVoice(
    id = id,
    engineType = engineType,
    engineId = engineId,
    speakerId = speakerId,
    displayName = displayName,
    traitsJson = traitsJson,
    emotionCatalogJson = emotionCatalogJson,
    managedBy = managedBy,
    enabled = enabled,
    available = available,
    excluded = excluded,
    revision = revision,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun ReadAloudVoice.toEntity() = ReadAloudVoiceEntity(
    id = id,
    engineType = engineType,
    engineId = engineId,
    speakerId = speakerId,
    displayName = displayName,
    traitsJson = traitsJson,
    emotionCatalogJson = emotionCatalogJson,
    managedBy = managedBy,
    enabled = enabled,
    available = available,
    excluded = excluded,
    revision = revision,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun BookVoiceBindingEntity.toDomain() = BookVoiceBinding(
    bookUrl = bookUrl,
    subjectType = subjectType,
    subjectId = subjectId,
    voiceId = voiceId,
    locked = locked,
    source = source,
    confidence = confidence,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun BookVoiceBinding.toEntity() = BookVoiceBindingEntity(
    bookUrl = bookUrl,
    subjectType = subjectType,
    subjectId = subjectId,
    voiceId = voiceId,
    locked = locked,
    source = source,
    confidence = confidence,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

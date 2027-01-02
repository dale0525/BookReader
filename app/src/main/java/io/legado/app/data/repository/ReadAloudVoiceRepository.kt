package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.ReadAloudVoiceDao
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.GlobalVoiceBindingEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class ReadAloudVoiceRepository(
    private val dao: ReadAloudVoiceDao,
    private val database: AppDatabase,
    private val settingsGateway: ReadAloudSettingsGateway? = null,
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

    override fun observeGlobalBindings(): Flow<List<GlobalVoiceBinding>> {
        val gateway = settingsGateway ?: return dao.observeGlobalBindings()
            .map { bindings -> bindings.map(GlobalVoiceBindingEntity::toDomain) }
        return combine(
            dao.observeGlobalBindings(),
            gateway.settings,
            dao.observeVoices(),
        ) { bindings, settings, voices ->
            overlayNarratorBinding(
                bindings = bindings.map(GlobalVoiceBindingEntity::toDomain),
                ttsEngine = settings.ttsEngine,
                voices = voices.map(ReadAloudVoiceEntity::toDomain),
            )
        }
    }

    override suspend fun getGlobalBindings(): List<GlobalVoiceBinding> {
        val stored = dao.getGlobalBindings().map(GlobalVoiceBindingEntity::toDomain)
        val gateway = settingsGateway ?: return stored
        return overlayNarratorBinding(
            bindings = stored,
            ttsEngine = gateway.currentSettings.ttsEngine,
            voices = dao.getVoices().map(ReadAloudVoiceEntity::toDomain),
        )
    }

    override suspend fun getGlobalBinding(
        subjectType: String,
        subjectId: String,
    ): GlobalVoiceBinding? {
        if (subjectType == GlobalVoiceBinding.SUBJECT_NARRATOR &&
            subjectId == GlobalVoiceBinding.SUBJECT_NARRATOR &&
            settingsGateway != null
        ) {
            return effectiveNarratorBinding(
                ttsEngine = settingsGateway.currentSettings.ttsEngine,
                voices = dao.getVoices().map(ReadAloudVoiceEntity::toDomain),
            )
        }
        return dao.getGlobalBinding(subjectType, subjectId)?.toDomain()
    }

    override suspend fun upsertGlobalBinding(binding: GlobalVoiceBinding) {
        if (isGlobalNarrator(binding)) {
            val voice = dao.getVoice(binding.voiceId)?.toDomain()
                ?: dao.getVoices().map(ReadAloudVoiceEntity::toDomain)
                    .firstOrNull { it.id == binding.voiceId }
                ?: error("全局旁白音色不存在：${binding.voiceId}")
            // 全局默认旁白以 ReadAloudSettings.ttsEngine 为单一真源：先更新权威设置，再镜像到
            // global_voice_bindings，读取时也始终以 ttsEngine 覆盖投影，绝不出现两套旁白。
            settingsGateway?.update { settings ->
                settings.copy(ttsEngine = voice.toEngineSelectionJson())
            }
        }
        dao.upsertGlobalBinding(binding.toEntity())
    }

    override suspend fun deleteGlobalBinding(binding: GlobalVoiceBinding) {
        if (isGlobalNarrator(binding)) {
            settingsGateway?.update { it.copy(ttsEngine = null) }
        }
        dao.deleteGlobalBinding(binding.toEntity())
    }

    override suspend fun clearGlobalBindings() {
        settingsGateway?.update { it.copy(ttsEngine = null) }
        dao.clearGlobalBindings()
    }

    private fun isGlobalNarrator(binding: GlobalVoiceBinding): Boolean =
        binding.subjectType == GlobalVoiceBinding.SUBJECT_NARRATOR &&
            binding.subjectId == GlobalVoiceBinding.SUBJECT_NARRATOR

    private fun overlayNarratorBinding(
        bindings: List<GlobalVoiceBinding>,
        ttsEngine: String?,
        voices: List<ReadAloudVoice>,
    ): List<GlobalVoiceBinding> {
        val withoutNarrator = bindings.filterNot(::isGlobalNarrator)
        val narrator = effectiveNarratorBinding(ttsEngine, voices) ?: return withoutNarrator
        return (withoutNarrator + narrator).sortedWith(
            compareBy<GlobalVoiceBinding> { it.subjectType }.thenBy { it.subjectId },
        )
    }

    private fun effectiveNarratorBinding(
        ttsEngine: String?,
        voices: List<ReadAloudVoice>,
    ): GlobalVoiceBinding? {
        val selection = ttsEngine
            ?.takeIf { it.isNotBlank() }
            ?.let { GSON.fromJsonObject<ReadAloudEngineSelection>(it).getOrNull() }
            ?: return null
        val speakerId = selection.speakerId.takeIf { it.isNotBlank() } ?: return null
        val voice = voices.firstOrNull {
            it.engineType == selection.engineType &&
                it.engineId == selection.engineId &&
                it.speakerId == speakerId
        } ?: return null
        return GlobalVoiceBinding(
            subjectType = GlobalVoiceBinding.SUBJECT_NARRATOR,
            subjectId = GlobalVoiceBinding.SUBJECT_NARRATOR,
            voiceId = voice.id,
            locked = true,
            source = BookVoiceBinding.SOURCE_USER,
        )
    }

    private fun ReadAloudVoice.toEngineSelectionJson(): String = GSON.toJson(
        ReadAloudEngineSelection(
            engineType = engineType,
            engineId = engineId,
            speakerId = speakerId,
            displayName = displayName,
        ),
    )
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

private fun GlobalVoiceBindingEntity.toDomain() = GlobalVoiceBinding(
    subjectType = subjectType,
    subjectId = subjectId,
    voiceId = voiceId,
    locked = locked,
    source = source,
    confidence = confidence,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun GlobalVoiceBinding.toEntity() = GlobalVoiceBindingEntity(
    subjectType = subjectType,
    subjectId = subjectId,
    voiceId = voiceId,
    locked = locked,
    source = source,
    confidence = confidence,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

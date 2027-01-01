package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.dao.CloudTtsEngineDao
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.security.CloudTtsCredentialCipher
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext

class CloudTtsEngineRepository(
    private val dao: CloudTtsEngineDao,
    private val credentialCipher: CloudTtsCredentialCipher,
    private val database: AppDatabase = appDb,
) : CloudTtsEngineGateway {
    override fun observeAll(): Flow<List<CloudTtsEngine>> =
        dao.observeAll()
            .onEach(::encryptLegacyCredentials)
            .map { engines -> engines.mapNotNull(::toDomain) }

    /** 纯只读解密映射：绝不回写数据库，避免 UI 观察准备度时触发隐式写库。 */
    override fun observeAllReadOnly(): Flow<List<CloudTtsEngine>> =
        dao.observeAll().map { engines -> engines.mapNotNull(::toDomain) }

    override suspend fun getAll(): List<CloudTtsEngine> = withContext(Dispatchers.IO) {
        dao.getAll().also { encryptLegacyCredentials(it) }.mapNotNull(::toDomain)
    }

    override suspend fun get(id: String): CloudTtsEngine? = withContext(Dispatchers.IO) {
        dao.get(id)?.let { engine ->
            val encrypted = engine.encryptCredentials(credentialCipher)
            if (encrypted != engine) dao.upsert(encrypted)
            toDomain(engine)
        }
    }

    override suspend fun upsert(engine: CloudTtsEngine) = withContext(Dispatchers.IO) {
        val entity = engine.toEntity(credentialCipher)
        // 读取旧配置、保存引擎、bump 关联云音色 revision 必须在同一个数据库事务里原子完成。
        database.withTransaction {
            val previous = dao.get(engine.id)
            dao.upsert(entity)
            // 模型 / 地址 / 核心配置变了，音色的合成缓存必须失效，否则会命中旧模型或旧地址的音频。
            if (previous != null && previous.coreConfigChanged(entity)) {
                database.readAloudVoiceDao.bumpCloudVoiceRevision(
                    engineId = engine.id,
                    now = System.currentTimeMillis(),
                )
            }
        }
    }

    override suspend fun delete(engine: CloudTtsEngine) = withContext(Dispatchers.IO) {
        // 引擎、名下云音色及单书绑定必须在同一个 Room 事务内原子删除：
        // 先清绑定再清音色，最后删引擎，任一步失败全部回滚。
        database.withTransaction {
            database.readAloudVoiceDao.deleteBindingsByEngine(engine.id)
            database.readAloudVoiceDao.deleteVoicesByEngine(engine.id)
            dao.delete(engine.toEntity(credentialCipher))
        }
    }

    private fun toDomain(entity: CloudTtsEngineEntity) = entity.toDomain(credentialCipher)

    private suspend fun encryptLegacyCredentials(engines: List<CloudTtsEngineEntity>) {
        engines.forEach { engine ->
            val encrypted = engine.encryptCredentials(credentialCipher)
            if (encrypted != engine) dao.upsert(encrypted)
        }
    }
}

private fun CloudTtsEngineEntity.encryptCredentials(cipher: CloudTtsCredentialCipher) = copy(
    apiKey = cipher.encrypt(apiKey),
    secretKey = cipher.encrypt(secretKey),
)

/** 只有影响合成结果的核心配置变化才需要让云音色缓存失效。 */
private fun CloudTtsEngineEntity.coreConfigChanged(other: CloudTtsEngineEntity): Boolean =
    provider != other.provider ||
        baseUrl != other.baseUrl ||
        model != other.model ||
        optionsJson != other.optionsJson ||
        region != other.region ||
        appId != other.appId

private fun CloudTtsEngineEntity.toDomain(cipher: CloudTtsCredentialCipher): CloudTtsEngine? {
    val providerType = CloudTtsProviderType.fromStorage(provider) ?: return null
    return CloudTtsEngine(
        id = id,
        name = name,
        provider = providerType,
        baseUrl = baseUrl,
        apiKey = cipher.decrypt(apiKey),
        secretKey = cipher.decrypt(secretKey),
        region = region,
        appId = appId,
        model = model,
        optionsJson = optionsJson,
        enabled = enabled,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}

private fun CloudTtsEngine.toEntity(cipher: CloudTtsCredentialCipher) = CloudTtsEngineEntity(
    id = id,
    name = name,
    provider = provider.storageValue,
    baseUrl = baseUrl,
    apiKey = cipher.encrypt(apiKey),
    secretKey = cipher.encrypt(secretKey),
    region = region,
    appId = appId,
    model = model,
    optionsJson = optionsJson,
    enabled = enabled,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

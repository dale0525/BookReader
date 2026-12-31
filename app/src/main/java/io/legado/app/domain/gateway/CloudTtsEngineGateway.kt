package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.CloudTtsEngine
import kotlinx.coroutines.flow.Flow

interface CloudTtsEngineGateway {
    fun observeAll(): Flow<List<CloudTtsEngine>>

    /**
     * 纯只读观察：不做旧明文凭据迁移等任何写库，供 UI 渲染/准备度观察使用。
     * 默认回退到 [observeAll] 保持已有实现兼容。
     */
    fun observeAllReadOnly(): Flow<List<CloudTtsEngine>> = observeAll()
    suspend fun getAll(): List<CloudTtsEngine>
    suspend fun get(id: String): CloudTtsEngine?
    suspend fun upsert(engine: CloudTtsEngine)
    suspend fun delete(engine: CloudTtsEngine)
}

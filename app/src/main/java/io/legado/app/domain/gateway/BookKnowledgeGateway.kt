package io.legado.app.domain.gateway

import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookKnowledgeEntry
import io.legado.app.data.entities.BookOutlineNode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** AI 自动发现的新角色候选（来自语音分析同一次响应，尚未落库）。 */
data class DiscoveredCharacterCandidate(
    val tempId: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val voiceGender: String = BookCharacterProfile.VOICE_GENDER_UNKNOWN,
    val voiceAgeBand: String = BookCharacterProfile.VOICE_AGE_UNKNOWN,
    val personality: String = "",
    val voiceSearchKeywords: List<String> = emptyList(),
    val confidence: Float = 0.8f,
)

/** 自动发现角色提交结果：已落库新档案、落库后全量活跃档案（前 200，供 V1 快照）与 tempId 归并映射。 */
data class CharacterDiscoveryResult(
    val newProfiles: List<BookCharacterProfile> = emptyList(),
    val finalProfiles: List<BookCharacterProfile> = emptyList(),
    val tempIdToProfile: Map<String, BookCharacterProfile> = emptyMap(),
    val voiceSearchKeywordsByCharacterId: Map<String, List<String>> = emptyMap(),
)

interface BookKnowledgeGateway {
    suspend fun searchCharacterProfiles(
        bookUrl: String,
        query: String,
        limit: Int = 8,
    ): List<BookCharacterProfile>

    suspend fun getCharacterProfiles(
        bookUrl: String,
        limit: Int = 30,
    ): List<BookCharacterProfile>

    /**
     * 角色去重匹配用：包含 DRAFT/DISABLED/DELETED 全部状态，避免与 `(bookUrl, name)` 唯一索引冲突
     * 或把用户禁用/删除的人复活。默认回退到普通列表，简化测试网关可直接沿用。
     */
    suspend fun getCharacterProfilesForMatching(
        bookUrl: String,
        limit: Int = 500,
    ): List<BookCharacterProfile> = getCharacterProfiles(bookUrl, limit)

    /**
     * 原子提交本轮自动发现的新角色：校验/归一化去重/仅插入不冲突的新档案，返回落库后的全量活跃档案。
     * 生产实现走单书锁 + 单一 Room 事务；默认实现用于简化测试网关。
     */
    suspend fun resolveAndCreateCharacters(
        bookUrl: String,
        candidates: List<DiscoveredCharacterCandidate>,
        referencedTempIds: Set<String>,
        now: Long,
    ): CharacterDiscoveryResult = CharacterDiscoveryResult(
        finalProfiles = getCharacterProfiles(bookUrl, 200)
            .filter { it.status == BookCharacterProfile.STATUS_ACTIVE },
    )

    /**
     * 观察本书档案变化：自动建档/自动选角写入后，配音页无需离开即可刷新出新角色。
     * 默认空流（不发射）保持简化测试网关与旧实现兼容。
     */
    fun observeCharacterProfiles(bookUrl: String): Flow<List<BookCharacterProfile>> = emptyFlow()

    suspend fun getCharacterProfile(
        bookUrl: String,
        idOrName: String,
    ): BookCharacterProfile?

    suspend fun getCharacterEvents(
        bookUrl: String,
        characterId: String?,
        maxChapterIndex: Int?,
        limit: Int = 20,
    ): List<BookCharacterEvent>

    suspend fun getCharacterRelations(
        bookUrl: String,
        characterId: String,
        limit: Int = 20,
    ): List<BookCharacterRelation>

    suspend fun getBookCharacterRelations(
        bookUrl: String,
        limit: Int = 120,
    ): List<BookCharacterRelation>

    suspend fun searchKnowledgeEntries(
        bookUrl: String,
        query: String,
        type: String?,
        chapterIndex: Int?,
        limit: Int = 12,
    ): List<BookKnowledgeEntry>

    suspend fun getOutlineNodes(
        bookUrl: String,
        chapterIndex: Int?,
        nodeType: String?,
        limit: Int = 20,
    ): List<BookOutlineNode>

    suspend fun upsertCharacterProfile(profile: BookCharacterProfile)
    suspend fun upsertCharacterEvent(event: BookCharacterEvent)
    suspend fun upsertCharacterRelation(relation: BookCharacterRelation)
    suspend fun upsertKnowledgeEntry(entry: BookKnowledgeEntry)
    suspend fun upsertOutlineNode(node: BookOutlineNode)
    suspend fun deleteCharacterProfile(
        bookUrl: String,
        characterId: String,
        deleteRelations: Boolean,
        deleteEvents: Boolean,
    )

    suspend fun deleteCharacterRelation(relationId: String)
    suspend fun deleteKnowledgeEntry(entryId: String)
}

package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.dao.BookKnowledgeDao
import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookKnowledgeEntry
import io.legado.app.data.entities.BookOutlineNode
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.CharacterDiscoveryResult
import io.legado.app.domain.gateway.DiscoveredCharacterCandidate
import io.legado.app.domain.usecase.CharacterProfileMatcher
import io.legado.app.help.readaloud.playback.ReadAloudCommitLocks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class BookKnowledgeRepository(
    private val dao: BookKnowledgeDao,
    private val database: AppDatabase = appDb,
) : BookKnowledgeGateway {

    override suspend fun searchCharacterProfiles(
        bookUrl: String,
        query: String,
        limit: Int,
    ): List<BookCharacterProfile> = withContext(Dispatchers.IO) {
        dao.searchCharacterProfiles(bookUrl, query.trim(), limit.coerceIn(1, 30))
    }

    override suspend fun getCharacterProfiles(
        bookUrl: String,
        limit: Int,
    ): List<BookCharacterProfile> = withContext(Dispatchers.IO) {
        // 上限只用来兜住「调用方传了个没边界的数」：夹到 80 会把调用方明确要的量悄悄砍掉
        // （本书人物配音、人物列表、事记与关系图都按 120~500 要人），列出来的人比库里实际少。
        dao.getCharacterProfiles(bookUrl, limit.coerceIn(1, MAX_CHARACTER_PROFILES))
    }

    override suspend fun getCharacterProfilesForMatching(
        bookUrl: String,
        limit: Int,
    ): List<BookCharacterProfile> = withContext(Dispatchers.IO) {
        dao.getCharacterProfilesForMatching(bookUrl, limit.coerceIn(1, MAX_CHARACTER_PROFILES))
    }

    override fun observeCharacterProfiles(bookUrl: String): Flow<List<BookCharacterProfile>> =
        dao.observeCharacterProfiles(bookUrl)

    override suspend fun resolveAndCreateCharacters(
        bookUrl: String,
        candidates: List<DiscoveredCharacterCandidate>,
        referencedTempIds: Set<String>,
        now: Long,
    ): CharacterDiscoveryResult = ReadAloudCommitLocks.withLock(bookUrl) {
        database.withTransaction {
            val existing = dao.getCharacterProfilesForMatching(bookUrl, MAX_CHARACTER_PROFILES)
            val resolution = CharacterProfileMatcher.resolve(
                bookUrl = bookUrl,
                candidates = candidates,
                existingProfiles = existing,
                referencedTempIds = referencedTempIds,
                now = now,
            )
            val insertedProfiles = ArrayList<BookCharacterProfile>()
            // 插入因唯一索引冲突被忽略（rowId == -1）时，记录建档案 id -> 库中真实档案（null=非活跃/不可用）。
            val conflictReplacements = HashMap<String, BookCharacterProfile?>()
            if (resolution.newProfiles.isNotEmpty()) {
                val rowIds = dao.insertCharacterProfilesIgnore(resolution.newProfiles)
                resolution.newProfiles.forEachIndexed { index, profile ->
                    val rowId = rowIds.getOrNull(index) ?: -1L
                    if (rowId != -1L) {
                        insertedProfiles += profile
                    } else {
                        val real = dao.getCharacterProfileByName(bookUrl, profile.name)
                        conflictReplacements[profile.id] = real?.takeIf {
                            it.status == BookCharacterProfile.STATUS_ACTIVE
                        }
                    }
                }
            }
            val tempIdToProfile = LinkedHashMap<String, BookCharacterProfile>()
            resolution.tempIdToProfile.forEach { (tempId, profile) ->
                val resolved = if (conflictReplacements.containsKey(profile.id)) {
                    conflictReplacements[profile.id]
                } else {
                    profile
                }
                if (resolved != null) tempIdToProfile[tempId] = resolved
            }
            val keywords = LinkedHashMap<String, List<String>>()
            resolution.voiceSearchKeywordsByCharacterId.forEach { (profileId, words) ->
                if (conflictReplacements.containsKey(profileId)) {
                    val real = conflictReplacements[profileId] ?: return@forEach
                    val merged = (keywords[real.id].orEmpty() + words)
                        .distinct()
                        .take(CharacterProfileMatcher.MAX_KEYWORDS)
                    keywords[real.id] = merged
                } else {
                    keywords[profileId] = (keywords[profileId].orEmpty() + words).distinct()
                }
            }
            val finalProfiles = dao.getCharacterProfiles(bookUrl, 200)
                .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
            CharacterDiscoveryResult(
                newProfiles = insertedProfiles,
                finalProfiles = finalProfiles,
                tempIdToProfile = tempIdToProfile,
                voiceSearchKeywordsByCharacterId = keywords,
            )
        }
    }

    override suspend fun getCharacterProfile(
        bookUrl: String,
        idOrName: String,
    ): BookCharacterProfile? = withContext(Dispatchers.IO) {
        dao.getCharacterProfile(bookUrl, idOrName.trim())
    }

    override suspend fun getCharacterEvents(
        bookUrl: String,
        characterId: String?,
        maxChapterIndex: Int?,
        limit: Int,
    ): List<BookCharacterEvent> = withContext(Dispatchers.IO) {
        dao.getCharacterEvents(bookUrl, characterId, maxChapterIndex, limit.coerceIn(1, 80))
    }

    override suspend fun getCharacterRelations(
        bookUrl: String,
        characterId: String,
        limit: Int,
    ): List<BookCharacterRelation> = withContext(Dispatchers.IO) {
        dao.getCharacterRelations(bookUrl, characterId, limit.coerceIn(1, 80))
    }

    override suspend fun getBookCharacterRelations(
        bookUrl: String,
        limit: Int,
    ): List<BookCharacterRelation> = withContext(Dispatchers.IO) {
        dao.getBookCharacterRelations(bookUrl, limit.coerceIn(1, 200))
    }

    override suspend fun searchKnowledgeEntries(
        bookUrl: String,
        query: String,
        type: String?,
        chapterIndex: Int?,
        limit: Int,
    ): List<BookKnowledgeEntry> = withContext(Dispatchers.IO) {
        dao.searchKnowledgeEntries(
            bookUrl = bookUrl,
            query = query.trim(),
            type = type?.trim()?.takeIf { it.isNotBlank() },
            chapterIndex = chapterIndex,
            limit = limit.coerceIn(1, 80),
        )
    }

    override suspend fun getOutlineNodes(
        bookUrl: String,
        chapterIndex: Int?,
        nodeType: String?,
        limit: Int,
    ): List<BookOutlineNode> = withContext(Dispatchers.IO) {
        dao.getOutlineNodes(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            nodeType = nodeType?.trim()?.takeIf { it.isNotBlank() },
            limit = limit.coerceIn(1, 80),
        )
    }

    override suspend fun upsertCharacterProfile(profile: BookCharacterProfile) =
        withContext(Dispatchers.IO) {
            dao.upsertCharacterProfile(profile)
        }

    override suspend fun upsertCharacterEvent(event: BookCharacterEvent) =
        withContext(Dispatchers.IO) {
            dao.upsertCharacterEvent(event)
        }

    override suspend fun upsertCharacterRelation(relation: BookCharacterRelation) =
        withContext(Dispatchers.IO) {
            dao.upsertCharacterRelation(relation)
        }

    override suspend fun upsertKnowledgeEntry(entry: BookKnowledgeEntry) =
        withContext(Dispatchers.IO) {
            dao.upsertKnowledgeEntry(entry)
        }

    override suspend fun upsertOutlineNode(node: BookOutlineNode) = withContext(Dispatchers.IO) {
        dao.upsertOutlineNode(node)
    }

    override suspend fun deleteCharacterProfile(
        bookUrl: String,
        characterId: String,
        deleteRelations: Boolean,
        deleteEvents: Boolean,
    ) = withContext(Dispatchers.IO) {
        dao.deleteCharacterProfile(bookUrl, characterId)
        if (deleteRelations) dao.deleteRelationsForCharacter(characterId)
        if (deleteEvents) dao.deleteEventsForCharacter(bookUrl, characterId)
    }

    override suspend fun deleteCharacterRelation(relationId: String) = withContext(Dispatchers.IO) {
        dao.deleteCharacterRelation(relationId)
    }

    override suspend fun deleteKnowledgeEntry(entryId: String) = withContext(Dispatchers.IO) {
        dao.deleteKnowledgeEntry(entryId)
    }

    companion object {
        /** 一本书的人物档案读取上限：与 `appDb.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)` 那批调用方同一口径。 */
        const val MAX_CHARACTER_PROFILES = 500
    }
}

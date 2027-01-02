package io.legado.app.domain.usecase

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.help.readaloud.cast.AiCastPresetStore
import io.legado.app.help.readaloud.cast.CastMemoryMirror
import io.legado.app.help.readaloud.cast.aliasNames
import io.legado.app.help.readaloud.cast.normalizeCastPoolLabel
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

sealed interface MergeBookCharactersResult {
    data object Success : MergeBookCharactersResult
    data class Rejected(val reason: Rejection) : MergeBookCharactersResult
    data class Failed(val error: Throwable) : MergeBookCharactersResult

    enum class Rejection {
        SelfMerge,
        SourceNotFound,
        TargetNotFound,
        TargetNotActive,
        CrossBook,
    }
}

/**
 * 合并本书两个角色：保留目标主角色，把源角色的别名、台词归属与音色绑定并入目标。
 *
 * 全部读写都在 [AiCastPresetStore.memoryMutex] 之后进入单个 Room 事务，顺序与
 * `commitCastPlan` 保持一致；`book_cast_memory` 也在同一个事务里更新，所以事务失败或回滚
 * 不会留下脏记忆镜像。
 */
class MergeBookCharactersUseCase(
    private val database: AppDatabase,
) {

    suspend operator fun invoke(
        bookUrl: String,
        sourceCharacterId: String,
        targetCharacterId: String,
    ): MergeBookCharactersResult {
        val book = bookUrl.trim()
        val sourceId = sourceCharacterId.trim()
        val targetId = targetCharacterId.trim()
        if (sourceId.isNotEmpty() && sourceId == targetId) {
            return MergeBookCharactersResult.Rejected(MergeBookCharactersResult.Rejection.SelfMerge)
        }
        if (book.isEmpty() || sourceId.isEmpty()) {
            return MergeBookCharactersResult.Rejected(
                MergeBookCharactersResult.Rejection.SourceNotFound,
            )
        }
        if (targetId.isEmpty()) {
            return MergeBookCharactersResult.Rejected(
                MergeBookCharactersResult.Rejection.TargetNotFound,
            )
        }
        return try {
            AiCastPresetStore.memoryMutex.withLock {
                database.withTransaction {
                    mergeInTransaction(book, sourceId, targetId)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            MergeBookCharactersResult.Failed(e)
        }
    }

    private suspend fun mergeInTransaction(
        bookUrl: String,
        sourceId: String,
        targetId: String,
    ): MergeBookCharactersResult {
        val now = System.currentTimeMillis()
        val allProfiles = database.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 500)
            .filter { it.bookUrl == bookUrl }
        val sourceLookup = resolveRole(bookUrl, sourceId, allProfiles)
        val source = when (sourceLookup) {
            is RoleLookup.Missing -> return MergeBookCharactersResult.Rejected(
                if (sourceLookup.reason == MergeBookCharactersResult.Rejection.CrossBook) {
                    MergeBookCharactersResult.Rejection.CrossBook
                } else {
                    MergeBookCharactersResult.Rejection.SourceNotFound
                },
            )
            is RoleLookup.Found -> sourceLookup.role
        }
        val targetLookup = resolveRole(bookUrl, targetId, allProfiles, includeInactiveProfile = true)
        val target = when (targetLookup) {
            is RoleLookup.Missing -> return MergeBookCharactersResult.Rejected(
                if (targetLookup.reason == MergeBookCharactersResult.Rejection.CrossBook) {
                    MergeBookCharactersResult.Rejection.CrossBook
                } else {
                    MergeBookCharactersResult.Rejection.TargetNotFound
                },
            )
            is RoleLookup.Found -> targetLookup.role
        }
        if (target.profile != null &&
            target.profile.status != BookCharacterProfile.STATUS_ACTIVE
        ) {
            return MergeBookCharactersResult.Rejected(
                MergeBookCharactersResult.Rejection.TargetNotActive,
            )
        }
        if (source.ids.any { it in target.ids } ||
            (source.profile != null && target.profile != null &&
                source.profile.id == target.profile.id) ||
            (source.cast != null && target.cast != null && source.cast.id == target.cast.id) ||
            (source.profile != null && target.profile != null &&
                source.profile.name == target.profile.name)
        ) {
            return MergeBookCharactersResult.Rejected(
                MergeBookCharactersResult.Rejection.SelfMerge,
            )
        }

        val sourceProfile = source.profile
        val targetProfile = target.profile ?: BookCharacterProfile(
            id = target.cast!!.id,
            bookUrl = bookUrl,
            name = target.cast.name,
            voiceAgeBand = normalizeCastPoolLabel(target.cast.poolLabel),
            source = BookCharacterProfile.SOURCE_USER,
            createdAt = target.cast.createdAt,
            updatedAt = target.cast.updatedAt,
        )
        val sourceName = sourceProfile?.name ?: source.cast!!.name
        val targetName = targetProfile.name
        val canonicalTargetId = targetProfile.id

        val allCastRows = database.castCharacterDao.getByBook(bookUrl)
        val migrationSourceIds = (source.ids - target.ids).filter(String::isNotBlank)
        val sourceCastRows = allCastRows.filter { row ->
            row.id in migrationSourceIds ||
                (sourceProfile != null &&
                    row.name == sourceProfile.name && row.id !in target.ids)
        }
        val effectiveSourceIds = (migrationSourceIds + sourceCastRows.map { it.id })
            .distinct()
            .filter { it !in target.ids }

        val memoryRow = database.bookCastMemoryDao.get(bookUrl)
        val memoryLines = memoryRow?.let { CastMemoryMirror.parse(it.memory) }.orEmpty()
        val memoryTargetLine = memoryLines.firstOrNull { it.name == targetName }
        val memorySourceLine = memoryLines.firstOrNull { it.name == sourceName }
        val sourceAliases = sourceProfile?.aliasNames().orEmpty() + memorySourceLine?.aliases.orEmpty()
        val targetAliases = targetProfile.aliasNames() + memoryTargetLine?.aliases.orEmpty()
        val otherProfiles = allProfiles.filter { profile ->
            profile.id != sourceProfile?.id &&
                profile.id != targetProfile.id &&
                profile.id != source.cast?.id &&
                profile.id != target.cast?.id
        }
        val mergedAliases = mergeAliases(
            targetName = targetName,
            sourceName = sourceName,
            sourceAliases = sourceAliases,
            targetAliases = targetAliases,
            otherProfiles = otherProfiles,
        )

        val targetCast = allCastRows.firstOrNull { it.id in target.ids } ?: target.cast
        val targetPool = targetCast?.poolLabel ?: normalizeCastPoolLabel(targetProfile.voiceAgeBand)

        val updatedTarget = targetProfile.copy(
            aliasesJson = GSON.toJson(mergedAliases),
            updatedAt = now,
        )
        database.bookKnowledgeDao.upsertCharacterProfile(updatedTarget)
        if (sourceProfile != null && sourceProfile.id != updatedTarget.id) {
            // 软删除保留人物关系与事记，不物理删档案；正常查询按状态过滤后不再出现在活跃列表。
            database.bookKnowledgeDao.upsertCharacterProfile(
                sourceProfile.copy(
                    status = BookCharacterProfile.STATUS_DELETED,
                    updatedAt = now,
                ),
            )
        }

        migrateAssignments(
            bookUrl = bookUrl,
            sourceIds = effectiveSourceIds,
            targetId = canonicalTargetId,
            targetName = targetName,
            targetPool = targetPool,
            now = now,
        )
        migrateVoiceBindings(
            bookUrl = bookUrl,
            sourceIds = effectiveSourceIds,
            targetIds = target.ids + canonicalTargetId,
            targetId = canonicalTargetId,
            now = now,
        )
        sourceCastRows.forEach { row ->
            if (row.id !in target.ids) database.castCharacterDao.delete(row.id)
        }
        if (targetCast == null) {
            val voiceId = database.readAloudVoiceDao.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_CHARACTER,
                canonicalTargetId,
            )?.voiceId.orEmpty()
            database.castCharacterDao.insertIgnore(
                CastCharacter(
                    id = canonicalTargetId,
                    bookUrl = bookUrl,
                    name = targetName,
                    poolLabel = targetPool,
                    voiceId = voiceId,
                    createdAt = targetProfile.createdAt,
                    updatedAt = now,
                ),
            )
        } else {
            val authoritativeVoiceId = database.readAloudVoiceDao.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_CHARACTER,
                canonicalTargetId,
            )?.voiceId?.takeIf(String::isNotBlank)
            val nextCast = if (authoritativeVoiceId != null) {
                targetCast.copy(voiceId = authoritativeVoiceId, updatedAt = now)
            } else {
                targetCast.copy(updatedAt = now)
            }
            database.castCharacterDao.update(nextCast)
        }
        if (effectiveSourceIds.isNotEmpty()) {
            database.chapterSpeechDao.migrateCharacter(
                bookUrl = bookUrl,
                sourceIds = effectiveSourceIds,
                targetId = canonicalTargetId,
                targetName = targetName,
                now = now,
            )
        }
        if (memoryRow != null) {
            val targetLine = CastMemoryMirror.Line(
                name = targetName,
                aliases = mergedAliases,
                relation = updatedTarget.summary.ifBlank {
                    memoryTargetLine?.relation?.takeIf { it.isNotBlank() }
                        ?: memorySourceLine?.relation.orEmpty()
                },
                pool = normalizeCastPoolLabel(updatedTarget.voiceAgeBand).ifBlank {
                    memoryTargetLine?.pool.orEmpty()
                },
            )
            val mergedKeys = mergedAliases.mapNotNull(CharacterProfileMatcher::normalizeKey).toSet()
            val sourceAliasKeys =
                (sourceAliases + sourceName).mapNotNull(CharacterProfileMatcher::normalizeKey).toSet()
            val removeNames = buildSet {
                add(sourceName)
                memoryLines.forEach { line ->
                    val key = CharacterProfileMatcher.normalizeKey(line.name) ?: return@forEach
                    if (line.name != targetName && key in sourceAliasKeys && key in mergedKeys) {
                        add(line.name)
                    }
                }
            }
            val nextMemory = CastMemoryMirror.mergeProfileLine(
                memory = memoryRow.memory,
                line = targetLine,
                removeNames = removeNames,
            )
            if (nextMemory != memoryRow.memory) {
                database.bookCastMemoryDao.upsert(
                    memoryRow.copy(memory = nextMemory, updatedAt = now),
                )
            }
        }
        return MergeBookCharactersResult.Success
    }

    private suspend fun migrateAssignments(
        bookUrl: String,
        sourceIds: List<String>,
        targetId: String,
        targetName: String,
        targetPool: String,
        now: Long,
    ) {
        if (sourceIds.isEmpty()) return
        val sourceSet = sourceIds.toSet()
        database.chapterRoleAssignmentDao.getForBook(bookUrl)
            .filter { it.characterId in sourceSet && it.characterId != targetId }
            .forEach { row ->
                database.chapterRoleAssignmentDao.upsert(
                    row.copy(
                        characterId = targetId,
                        characterName = targetName,
                        voicePoolLabel = targetPool,
                        updatedAt = now,
                    ),
                )
            }
    }

    private suspend fun migrateVoiceBindings(
        bookUrl: String,
        sourceIds: List<String>,
        targetIds: Set<String>,
        targetId: String,
        now: Long,
    ) {
        val sourceSet = sourceIds.toSet()
        val characterBindings = database.readAloudVoiceDao.getBindings(bookUrl)
            .filter { it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER }
        val validTargetBindings = characterBindings.filter {
            it.subjectId in targetIds && it.voiceId.isNotBlank()
        }
        val sourceBindings = characterBindings.filter {
            it.subjectId in sourceSet && it.subjectId !in targetIds
        }
        val validSourceBindings = sourceBindings.filter { it.voiceId.isNotBlank() }
        val targetHasCanonicalBinding = validTargetBindings.any { it.subjectId == targetId }
        if (validTargetBindings.isNotEmpty() && !targetHasCanonicalBinding) {
            val authoritative = validTargetBindings.sortedWith(
                compareByDescending<BookVoiceBindingEntity> { it.locked }
                    .thenByDescending { it.updatedAt },
            ).first()
            database.readAloudVoiceDao.upsertBinding(
                authoritative.copy(
                    subjectId = targetId,
                    updatedAt = now,
                ),
            )
        } else if (validTargetBindings.isEmpty() && validSourceBindings.isNotEmpty()) {
            val inherited = validSourceBindings.sortedWith(
                compareByDescending<BookVoiceBindingEntity> { it.locked }
                    .thenByDescending { it.updatedAt },
            ).first()
            database.readAloudVoiceDao.upsertBinding(
                inherited.copy(
                    subjectId = targetId,
                    updatedAt = now,
                ),
            )
        }
        // 目标已有有效绑定（尤其 locked=true）时绝不覆盖；源绑定无论是否继承都清理掉。
        sourceBindings.forEach { database.readAloudVoiceDao.deleteBinding(it) }
    }

    private suspend fun resolveRole(
        bookUrl: String,
        id: String,
        allProfiles: List<BookCharacterProfile>,
        includeInactiveProfile: Boolean = false,
    ): RoleLookup {
        val profileAny = database.bookKnowledgeDao.getCharacterProfileById(id)
        val castAny = database.castCharacterDao.getById(id)
        if (profileAny != null && profileAny.bookUrl != bookUrl) {
            return RoleLookup.Missing(MergeBookCharactersResult.Rejection.CrossBook)
        }
        if (castAny != null && castAny.bookUrl != bookUrl) {
            return RoleLookup.Missing(MergeBookCharactersResult.Rejection.CrossBook)
        }
        var profile = if (includeInactiveProfile) {
            profileAny
        } else {
            profileAny?.takeIf { it.status != BookCharacterProfile.STATUS_DELETED }
        }
        var cast = castAny
        if (profile == null && cast == null) {
            return RoleLookup.Missing(MergeBookCharactersResult.Rejection.SourceNotFound)
        }
        if (profile == null && cast != null) {
            profile = allProfiles.firstOrNull {
                it.name == cast.name &&
                    (includeInactiveProfile || it.status != BookCharacterProfile.STATUS_DELETED)
            }
        }
        if (cast == null && profile != null) {
            val byName = database.castCharacterDao.getByName(bookUrl, profile.name)
            cast = byName.firstOrNull { it.id == profile.id } ?: byName.singleOrNull()
        }
        val ids = buildSet {
            add(id)
            profile?.id?.takeIf(String::isNotBlank)?.let(::add)
            cast?.id?.takeIf(String::isNotBlank)?.let(::add)
        }
        return RoleLookup.Found(ResolvedRole(profile, cast, ids))
    }

    private fun mergeAliases(
        targetName: String,
        sourceName: String,
        sourceAliases: Iterable<String>,
        targetAliases: Iterable<String>,
        otherProfiles: List<BookCharacterProfile>,
    ): List<String> {
        val targetKey = CharacterProfileMatcher.normalizeKey(targetName)
        val blockedKeys = HashSet<String>()
        otherProfiles.filter { it.status == BookCharacterProfile.STATUS_ACTIVE }.forEach { profile ->
            CharacterProfileMatcher.normalizeKey(profile.name)?.let(blockedKeys::add)
            CastMemoryMirror.aliasWords(profile.aliasNames()).forEach { alias ->
                CharacterProfileMatcher.normalizeKey(alias)?.let(blockedKeys::add)
            }
        }
        val result = ArrayList<String>()
        val seen = HashSet<String>()
        val candidates = buildList {
            add(sourceName)
            addAll(targetAliases)
            addAll(sourceAliases)
        }
        for (raw in candidates) {
            val words = CastMemoryMirror.aliasWords(listOf(raw))
            for (word in words) {
                val cleaned = CharacterProfileMatcher.cleanName(word) ?: continue
                if (cleaned.toIntOrNull() != null) continue
                val key = CharacterProfileMatcher.normalizeKey(cleaned) ?: continue
                if (key == targetKey) continue
                if (key in blockedKeys) continue
                if (!seen.add(key)) continue
                result += cleaned
                if (result.size >= MAX_MERGED_ALIASES) return result
            }
        }
        return result
    }

    private data class ResolvedRole(
        val profile: BookCharacterProfile?,
        val cast: CastCharacter?,
        val ids: Set<String>,
    )

    private sealed interface RoleLookup {
        data class Found(val role: ResolvedRole) : RoleLookup
        data class Missing(val reason: MergeBookCharactersResult.Rejection) : RoleLookup
    }

    private companion object {
        const val MAX_MERGED_ALIASES = 16
    }
}

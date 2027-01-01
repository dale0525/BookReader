package io.legado.app.help.readaloud.cast

import io.legado.app.data.appDb
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.ChapterRoleAssignment
import io.legado.app.feature.reader.core.cast.CastMarkers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * 多角色分配数据的读写出口（分配表 `chapter_role_assignments`）。
 *
 * 角色状态权威在 cast_characters 表，分配关系权威在 chapter_role_assignments。
 * UI/ViewModel 一律经本 Store 访问 DAO（架构护栏：ui 层禁止 DAO 直连）。
 */
object CastAssignmentStore {

    /** 候选角色（弹层「角色名」下拉项）。 */
    data class CastCandidate(
        val id: String,
        val name: String,
        val poolLabel: String,
        val voiceId: String,
    )

    /**
     * 幂等导入：把多角色朗读档案转为配音角色，保留原 id，使既有
     * chapter_role_assignments.characterId 链接继续有效。
     */
    suspend fun migrateLegacyProfiles(bookUrl: String) {
        val profiles = appDb.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)
            .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
        var renamed = false
        for (profile in profiles) {
            if (appDb.castCharacterDao.getById(profile.id) == null) {
                val voiceId = appDb.readAloudVoiceDao
                    .getBinding(bookUrl, "character", profile.id)?.voiceId.orEmpty()
                appDb.castCharacterDao.insertIgnore(
                    CastCharacter(
                        id = profile.id,
                        bookUrl = bookUrl,
                        name = profile.name,
                        poolLabel = normalizeCastPoolLabel(profile.voiceAgeBand),
                        voiceId = voiceId,
                        createdAt = profile.createdAt,
                        updatedAt = profile.updatedAt,
                    ),
                )
                continue
            }
            val character = appDb.castCharacterDao.getById(profile.id)
            val pool = normalizeCastPoolLabel(profile.voiceAgeBand)
            val trimmed = profile.name.trim()
            if (character != null && trimmed.isNotEmpty() && CastMarkers.isValidName(trimmed) &&
                (character.name != trimmed || character.poolLabel != pool) &&
                appDb.castCharacterDao.getByName(bookUrl, trimmed)
                    .none { it.id != character.id && it.poolLabel == pool }
            ) {
                val now = System.currentTimeMillis()
                appDb.castCharacterDao.update(
                    character.copy(name = trimmed, poolLabel = pool, updatedAt = now),
                )
                appDb.chapterRoleAssignmentDao.updateForCharacter(
                    bookUrl, character.id, trimmed, pool, now,
                )
                renamed = true
            }
        }
        CastProfileMirror.backfillAll(bookUrl)
        // cast_characters.voiceId 是兼容镜像；book_voice_bindings 是唯一发音权威。
        LegacyVoiceBindingBackfill.backfill(bookUrl)
        if (renamed) {
            BookCastStore.reloadReaderChapter(bookUrl)
        }
    }

    /**
     * 记录一条分配；同键覆盖。调用方负责随后可见的章节刷新。
     */
    suspend fun assign(
        bookUrl: String,
        chapterIndex: Int,
        quoteOrdinal: Int,
        characterId: String,
        characterName: String,
        voicePoolLabel: String,
    ) {
        val now = System.currentTimeMillis()
        val dao = appDb.chapterRoleAssignmentDao
        val existing = dao.getOne(bookUrl, chapterIndex, quoteOrdinal)
        dao.upsert(
            ChapterRoleAssignment(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                quoteOrdinal = quoteOrdinal,
                characterId = characterId,
                characterName = characterName,
                voicePoolLabel = voicePoolLabel,
                voiceEffect = "",
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            ),
        )
    }

    /** 订阅：这本书分配过角色的章节号（目录页那枚多角色图标用）。 */
    fun flowAssignedChapters(bookUrl: String): Flow<Set<Int>> =
        appDb.chapterRoleAssignmentDao.flowAssignedChapters(bookUrl).map { it.toSet() }

    /** 删除整章分配（AI 分配悬浮窗「删除分配」）。 */
    suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) {
        appDb.chapterRoleAssignmentDao.deleteChapter(bookUrl, chapterIndex)
    }
}

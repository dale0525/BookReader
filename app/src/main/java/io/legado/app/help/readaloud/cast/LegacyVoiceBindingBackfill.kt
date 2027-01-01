package io.legado.app.help.readaloud.cast

import androidx.room.withTransaction
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.domain.model.readaloud.BookVoiceBinding

/**
 * 老用户升级：把 `cast_characters.voiceId`（兼容镜像）一次性无损回填到
 * `book_voice_bindings`（唯一发音权威）。
 *
 * 规则：
 * - 只在对应角色绑定首次缺失时补，已有绑定（无论是否锁定）一律不动——绝不覆盖手动锁定；
 * - 别名归并到主名：命中的是别名时，绑定主体落在档案 id（canonical）上；
 * - 不删旧表、不动 `read_aloud_voices` 的 `traitsJson` / `revision`。
 */
object LegacyVoiceBindingBackfill {
    suspend fun backfill(bookUrl: String) {
        if (bookUrl.isBlank()) return
        val characters = appDb.castCharacterDao.getByBook(bookUrl)
        if (characters.isEmpty()) return
        val profiles = appDb.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)
        val existingBindings = appDb.readAloudVoiceDao.getBindings(bookUrl)
            .filter { it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER }
            .associateBy { it.subjectId }
            .toMutableMap()
        val active = profiles.filter {
            it.status == BookCharacterProfile.STATUS_ACTIVE && it.name.isNotBlank()
        }
        val byId = active.groupBy { it.id }
        val byName = active.groupBy { it.name }
        val byAlias = HashMap<String, MutableList<BookCharacterProfile>>()
        for (profile in active) {
            CastVoicePicker.parseTags(profile.aliasesJson).forEach { alias ->
                byAlias.getOrPut(alias) { ArrayList() }.add(profile)
            }
        }
        val now = System.currentTimeMillis()
        val pending = ArrayList<BookVoiceBindingEntity>()
        for (character in characters) {
            val voiceId = character.voiceId
            if (voiceId.isBlank()) continue
            val byIdMatches = byId[character.id].orEmpty()
            val exact = if (byIdMatches.isNotEmpty()) byIdMatches else byName[character.name].orEmpty()
            if (exact.size > 1) continue
            val aliasMatches = if (exact.isEmpty()) byAlias[character.name].orEmpty() else emptyList()
            if (exact.isEmpty() && aliasMatches.size > 1) continue
            val subjectId = exact.singleOrNull()?.id
                ?: aliasMatches.singleOrNull()?.id
                ?: character.id
            if (existingBindings.containsKey(subjectId)) continue
            if (existingBindings.containsKey(character.id) && subjectId != character.id) continue
            val binding = BookVoiceBindingEntity(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = subjectId,
                voiceId = voiceId,
                locked = false,
                source = BookVoiceBinding.SOURCE_IMPORT,
                createdAt = now,
                updatedAt = now,
            )
            pending += binding
            existingBindings[subjectId] = binding
        }
        if (pending.isEmpty()) return
        appDb.withTransaction {
            pending.forEach { binding ->
                val current = appDb.readAloudVoiceDao.getBinding(
                    bookUrl, binding.subjectType, binding.subjectId,
                )
                if (current == null) appDb.readAloudVoiceDao.upsertBinding(binding)
            }
        }
    }
}

/** 兼容旧档案列 voiceAgeBand 里存放的声音池名：年龄枚举不算池名。 */
internal fun normalizeCastPoolLabel(raw: String?): String = raw?.trim()
    ?.takeUnless { it.isEmpty() || it in BookCharacterProfile.ALL_VOICE_AGE_BANDS }
    .orEmpty()

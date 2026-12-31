package io.legado.app.help.readaloud.cast

import androidx.room.withTransaction
import com.google.gson.JsonParser
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.ui.config.readConfig.ReadConfig

/**
 * 角色音色的本地自动选择（不联网、不调 AI）。
 *
 * 选音分两层：
 * 1. **人设打分**（[chooseVoiceId]）：旁白按 `narratorScore` 优先，角色按性别/年龄段/气质标签打分，
 *    反向匹配（异性音色）重罚；**使用次数只在人设分相同时做平局决胜**，再同分用
 *    `stableHash(bookUrl, canonicalName)` 确定性收口，保证同一角色跨章节/跨重启永远同一个音色。
 * 2. **最少使用兜底**（[leastUsedVoices]）：音色没有可解析画像时退回旧的「池内用得最少」策略。
 *
 * 音色画像来自 `ReadAloudVoice.traitsJson` 的 4 个锁定键（`voiceGender`/`ageBand`/`timbreTags`/
 * `narratorScore`，由 T1 写入）。这里只**只读解析**，绝不回写 `traitsJson` 或 `revision`。
 */
object CastVoicePicker {

    /** `traitsJson` 里锁定键的只读解析结果；损坏/旧版/缺键一律落默认值。 */
    data class VoiceTraits(
        val voiceGender: String = GENDER_UNKNOWN,
        val ageBand: String = AGE_UNKNOWN,
        val timbreTags: List<String> = emptyList(),
        val narratorScore: Int = 0,
    ) {
        val known: Boolean
            get() = voiceGender != GENDER_UNKNOWN || ageBand != AGE_UNKNOWN ||
                timbreTags.isNotEmpty() || narratorScore > 0
    }

    /** 角色的画像（来自 [BookCharacterProfile]）。 */
    data class CharacterVoiceProfile(
        val voiceGender: String = GENDER_UNKNOWN,
        val ageBand: String = AGE_UNKNOWN,
        val timbreTags: List<String> = emptyList(),
    )

    /** 一个候选音色：id + 只读解析出来的画像。 */
    data class VoiceCandidate(val id: String, val traits: VoiceTraits)

    /**
     * 只读解析 `traitsJson` 的 4 个锁定键，容错空白、损坏、数组包装与旧版缺键。
     *
     * 只认 `object`（或数组里第一个 object）。`voiceGender`/`ageBand` 只接受白名单字符串值，
     * 其余落 `unknown`；`timbreTags` 仅接受 JSON 字符串 primitive（数字/布尔/对象一律丢弃）；
     * `narratorScore` 仅接受数字并夹到 0..100。
     */
    fun parseTraits(raw: String): VoiceTraits {
        val obj = runCatching {
            val element = JsonParser.parseString(raw.trim())
            when {
                element.isJsonObject -> element.asJsonObject
                element.isJsonArray -> element.asJsonArray
                    .firstOrNull { it.isJsonObject }?.asJsonObject
                else -> null
            }
        }.getOrNull() ?: return VoiceTraits()

        fun stringOrNull(name: String): String? {
            val value = obj.get(name) ?: return null
            if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return null
            return value.asString.trim().takeIf { it.isNotEmpty() }
        }

        val gender = stringOrNull("voiceGender")?.lowercase()
            ?.takeIf { it in VALID_GENDERS } ?: GENDER_UNKNOWN
        val age = stringOrNull("ageBand")?.lowercase()
            ?.takeIf { it in VALID_AGE_BANDS } ?: AGE_UNKNOWN
        val tags = runCatching {
            val array = obj.get("timbreTags")?.takeIf { it.isJsonArray }?.asJsonArray
            array?.mapNotNull { element ->
                if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) return@mapNotNull null
                element.asString.trim().takeIf { it.isNotEmpty() }
            }.orEmpty()
        }.getOrDefault(emptyList())
        val score = runCatching {
            val value = obj.get("narratorScore") ?: return@runCatching null
            if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return@runCatching null
            value.asInt
        }.getOrNull()?.coerceIn(0, 100) ?: 0
        return VoiceTraits(gender, age, tags, score)
    }

    /** 解析角色档案上的气质标签 JSON（`tagsJson`）；坏 JSON 当空列表。 */
    fun parseTags(raw: String?): List<String> = runCatching {
        val element = JsonParser.parseString(raw.orEmpty().trim().ifEmpty { "[]" })
        if (element.isJsonArray) {
            element.asJsonArray.mapNotNull { item ->
                if (item.isJsonPrimitive && item.asJsonPrimitive.isString) {
                    item.asString.trim().takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            }
        } else {
            emptyList()
        }
    }.getOrDefault(emptyList())

    /**
     * 人设打分：分越高越贴合。旁白优先 `narratorScore`；角色优先同性别、近年龄段与气质标签。
     * 反向性别重罚，保证有同性别候选时不串到异性音色。
     * 注意：**使用次数不参与打分**，只在同分时做平局决胜（见 [chooseVoiceId]）。
     */
    fun scoreVoice(
        character: CharacterVoiceProfile,
        traits: VoiceTraits,
        isNarrator: Boolean,
    ): Int {
        return if (isNarrator) {
            traits.narratorScore
        } else {
            var score = 0
            // 旁白倾向越高的音色越不适合配具体角色
            score += (100 - traits.narratorScore) / 4
            score += genderScore(character.voiceGender, traits.voiceGender)
            score += ageScore(character.ageBand, traits.ageBand)
            score += timbreScore(character.timbreTags, traits.timbreTags)
            score
        }
    }

    private fun genderScore(characterGender: String, voiceGender: String): Int {
        if (characterGender !in EXPLICIT_GENDERS || voiceGender !in EXPLICIT_GENDERS) return 0
        return if (characterGender == voiceGender) 40 else -60
    }

    private fun ageScore(characterAge: String, voiceAge: String): Int {
        val a = ageRank(characterAge) ?: return 0
        val b = ageRank(voiceAge) ?: return 0
        return when (kotlin.math.abs(a - b)) {
            0 -> 20
            1 -> 8
            else -> 0
        }
    }

    private fun timbreScore(characterTags: List<String>, voiceTags: List<String>): Int {
        if (characterTags.isEmpty() || voiceTags.isEmpty()) return 0
        val overlap = characterTags.map { it.trim() }.filter { it.isNotEmpty() }
            .count { tag -> voiceTags.any { it.equals(tag, ignoreCase = true) } }
        return (overlap * 10).coerceAtMost(20)
    }

    /** 两个不同来源的年龄段词汇（档案 `young_adult` vs 画像 `youth`）统一到同一序号。 */
    private fun ageRank(age: String): Int? = when (age.trim().lowercase()) {
        "child" -> 0
        "teen" -> 1
        "young_adult", "youth" -> 2
        "adult", "middle" -> 3
        "elderly", "elder" -> 4
        else -> null
    }

    /**
     * 从候选里确定性选一个音色 id。
     *
     * 排序键：`-人设分` → `使用次数升序`（仅同分时平局决胜） → `stableHash(bookUrl|canonicalName|voiceId)`。
     * 高人设分绝对不会输给低人设分；使用次数只在同分时参与。
     * 返回 null = 没有候选。
     */
    fun chooseVoiceId(
        candidates: List<VoiceCandidate>,
        character: CharacterVoiceProfile,
        isNarrator: Boolean,
        usage: Map<String, Int>,
        bookUrl: String,
        canonicalName: String,
    ): String? {
        if (candidates.isEmpty()) return null
        return candidates.minWithOrNull(
            compareBy<VoiceCandidate> { candidate ->
                -scoreVoice(character, candidate.traits, isNarrator)
            }.thenBy { candidate -> usage[candidate.id] ?: 0 }
                .thenBy { candidate -> stableHash(bookUrl, canonicalName, candidate.id) },
        )?.id
    }

    /**
     * 手动锁定保护：角色已有一条 `locked = true` 的绑定，就直接用那条音色，自动选音永不覆盖。
     * 没有锁定时再走人设打分。
     */
    fun selectVoiceForCharacter(
        candidates: List<VoiceCandidate>,
        character: CharacterVoiceProfile,
        isNarrator: Boolean,
        existingBinding: BookVoiceBinding?,
        usage: Map<String, Int>,
        bookUrl: String,
        canonicalName: String,
    ): String? {
        val locked = existingBinding?.takeIf { it.locked && it.voiceId.isNotBlank() }
        if (locked != null) return locked.voiceId
        return chooseVoiceId(candidates, character, isNarrator, usage, bookUrl, canonicalName)
    }

    /**
     * 稳定哈希（64 位 FNV-1a）。不依赖平台/进程随机种子，跨重启、跨 worktree 一致，
     * 供防撞声同分收口使用。
     */
    fun stableHash(bookUrl: String, canonicalName: String, voiceId: String = ""): Long {
        val key = "$bookUrl\u0000$canonicalName\u0000$voiceId"
        var hash = -0x340d631b7bdddcdbL // FNV offset basis 14695981039346656037
        for (byte in key.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xff)
            hash *= 0x100000001b3L // FNV prime 1099511628211
        }
        return hash
    }

    /**
     * 确保角色的音色以权威表 `book_voice_bindings` 为准，并同步 `cast_characters.voiceId` 兼容镜像。
     *
     * 顺序很重要：**先看权威绑定**（`locked = true` 的手动锁定绝不覆盖），再看是否缺音色 / 旧音色失效，
     * 最后才按人设打分自动补选（写 `locked = false`）。检测到 `cast_characters.voiceId` 有值但
     * `book_voice_bindings` 缺失对应角色绑定时，会先触发一次无损回填（不覆盖任何已有绑定）。
     */
    suspend fun ensureVoice(character: CastCharacter): CastCharacter {
        val bookUrl = character.bookUrl
        if (bookUrl.isBlank()) return character
        // 常规选音路径同样触发老用户一次性回填（幂等、缺失才补、不动 locked）
        CastAssignmentStore.backfillVoiceBindings(bookUrl)
        val profiles = appDb.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)
        val profile = resolveCanonicalProfile(character.name, character.id, profiles)
        val subjectId = profile?.id ?: character.id
        val bindings = appDb.readAloudVoiceDao.getBindings(bookUrl)
        val voices = appDb.readAloudVoiceDao.getVoices().associateBy(ReadAloudVoiceEntity::id)
        val existing = bindings.firstOrNull {
            it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER && it.subjectId == subjectId
        } ?: bindings.firstOrNull {
            it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER && it.subjectId == character.id
        }
        val usable = { id: String -> voices[id]?.let(::isUsableVoice) == true }
        // 1) 权威绑定优先（包括 locked = true）：即使 cast 镜像为空/过期也以它为准
        if (existing != null && existing.voiceId.isNotBlank()) {
            if (usable(existing.voiceId)) return mirror(character, existing.voiceId)
            if (existing.locked) {
                // 禁用/失效的手动锁定绝不回退到旧镜像 A：同步镜像为权威 B，
                // 让播放链路识别 B 不可用后走固定降级链，而不是偷偷用 A。
                return mirror(character, existing.voiceId)
            }
        }

        // 只有完全没有权威绑定时才允许沿用旧 cast 镜像；未锁定但失效的旧绑定重新按池选音
        val mirrorCandidate = if (existing == null) {
            character.voiceId.takeIf { it.isNotBlank() && usable(it) }
        } else null
        val picked = mirrorCandidate ?: run {
            val poolVoices = enabledPoolVoiceIds(character.poolLabel).filter(usable)
            if (poolVoices.isEmpty()) return mirror(character, existing?.voiceId ?: character.voiceId)
            val traitsById = poolVoices.associateWith { id ->
                parseTraits(voices.getValue(id).traitsJson)
            }
            val usage = bindings
                .filter {
                    it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER &&
                        it.subjectId != subjectId && it.subjectId != character.id &&
                        it.voiceId.isNotBlank()
                }
                .groupingBy { it.voiceId }
                .eachCount()
            val candidates = poolVoices.map { id ->
                VoiceCandidate(id, traitsById.getValue(id))
            }
            val voiceProfile = CharacterVoiceProfile(
                voiceGender = profile?.voiceGender ?: GENDER_UNKNOWN,
                ageBand = profile?.voiceAgeBand ?: AGE_UNKNOWN,
                timbreTags = parseTags(profile?.tagsJson),
            )
            val canonicalName = profile?.name ?: character.name
            selectVoiceForCharacter(
                candidates = candidates,
                character = voiceProfile,
                isNarrator = false,
                // 这里已处理完权威绑定，剩下的只有缺失或未锁定失效，允许自动重选
                existingBinding = null,
                usage = usage,
                bookUrl = bookUrl,
                canonicalName = canonicalName,
            ) ?: leastUsedVoices(poolVoices, usage)
                .minByOrNull { stableHash(bookUrl, canonicalName, it) }
                ?: return mirror(character, existing?.voiceId ?: character.voiceId)
        }
        // 自动选音只写 locked = false 的权威绑定；事务内先重读，已有绑定（尤其并发手锁）不覆盖
        if (existing?.locked != true) {
            val snapshot = existing
            val winner = appDb.withTransaction {
                val current = appDb.readAloudVoiceDao.getBinding(
                    bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, subjectId,
                ) ?: appDb.readAloudVoiceDao.getBinding(
                    bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, character.id,
                )
                if (current?.locked == true ||
                    (current != null && current != snapshot && current.voiceId.isNotBlank())
                ) {
                    current!!
                } else {
                    val binding = existing?.copy(
                        voiceId = picked,
                        locked = false,
                        source = BookVoiceBinding.SOURCE_AUTO,
                        updatedAt = System.currentTimeMillis(),
                    ) ?: BookVoiceBindingEntity(
                        bookUrl = bookUrl,
                        subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                        subjectId = subjectId,
                        voiceId = picked,
                        locked = false,
                        source = BookVoiceBinding.SOURCE_AUTO,
                    )
                    appDb.readAloudVoiceDao.upsertBinding(binding)
                    binding
                }
            }
            return mirror(character, winner.voiceId)
        }
        return mirror(character, existing?.voiceId ?: picked)
    }

    /** 纯内存版自动选音（不读库、不写库），供 AI 分配先算后替阶段计算待写绑定。 */
    internal fun pickAutoVoiceId(
        bookUrl: String,
        characterId: String,
        canonicalName: String,
        profile: BookCharacterProfile?,
        bindings: Collection<BookVoiceBindingEntity>,
        voices: Map<String, ReadAloudVoiceEntity>,
        poolVoiceIds: List<String>,
    ): String? {
        val usable = { id: String -> voices[id]?.let(::isUsableVoice) == true }
        val poolVoices = poolVoiceIds.filter(usable)
        if (poolVoices.isEmpty()) return null
        val usage = bindings
            .filter {
                it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER &&
                    it.subjectId != characterId && it.voiceId.isNotBlank()
            }
            .groupingBy { it.voiceId }
            .eachCount()
        val candidates = poolVoices.map { id ->
            VoiceCandidate(id, parseTraits(voices.getValue(id).traitsJson))
        }
        val voiceProfile = CharacterVoiceProfile(
            voiceGender = profile?.voiceGender ?: GENDER_UNKNOWN,
            ageBand = profile?.voiceAgeBand ?: AGE_UNKNOWN,
            timbreTags = parseTags(profile?.tagsJson),
        )
        return chooseVoiceId(
            candidates = candidates,
            character = voiceProfile,
            isNarrator = false,
            usage = usage,
            bookUrl = bookUrl,
            canonicalName = canonicalName,
        ) ?: leastUsedVoices(poolVoices, usage)
            .minByOrNull { stableHash(bookUrl, canonicalName, it) }
    }

    /**
     * 池内启用音色：优先复用 [VoicePoolStore]（会做一次出厂池播种），
     * 在其依赖的偏好容器不可用（如 Robolectric 测试环境）时退化为直接读同一张池表，
     * 保证自动选音口径一致且不因测试环境抛异常。
     */
    internal suspend fun enabledPoolVoiceIds(poolName: String): List<String> {
        val fromStore = runCatching {
            VoicePoolStore.enabledVoiceIdsOfPool(poolName)
        }.getOrNull()
        if (fromStore != null) return fromStore
        val pool = appDb.voicePoolDao.getByName(poolName)?.takeIf { it.enabled }
            ?: return emptyList()
        val members = appDb.voicePoolDao.getMembers(pool.id)
            .filter { it.enabled }
            .mapTo(mutableSetOf()) { it.voiceId }
        if (members.isEmpty()) return emptyList()
        return appDb.readAloudVoiceDao.getVoices()
            .filter { isUsableVoice(it) && it.id in members }
            .map { it.id }
    }

    private fun isUsableVoice(voice: ReadAloudVoiceEntity): Boolean =
        voice.enabled && voice.available && !voice.excluded

    private suspend fun mirror(character: CastCharacter, voiceId: String): CastCharacter {
        if (character.voiceId == voiceId) return character
        val updated = character.copy(voiceId = voiceId, updatedAt = System.currentTimeMillis())
        appDb.castCharacterDao.update(updated)
        return updated
    }

    /** 档案解析：按 id → 精确主名 → 唯一别名命中；命中多个别名（歧义）返回 null，绝不广播。 */
    internal fun resolveCanonicalProfile(
        name: String,
        characterId: String,
        profiles: List<BookCharacterProfile>,
    ): BookCharacterProfile? {
        val active = profiles.filter {
            it.status == BookCharacterProfile.STATUS_ACTIVE && it.name.isNotBlank()
        }
        active.firstOrNull { it.id == characterId }?.let { return it }
        val exact = active.filter { it.name == name }
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) return null
        val byAlias = active.filter { profile ->
            parseTags(profile.aliasesJson).contains(name)
        }
        return byAlias.singleOrNull()
    }

    /** 池内启用音色里本书用得最少的那一批（[poolVoices] 非空）；调用方在这一批里随机取。 */
    internal fun leastUsedVoices(poolVoices: List<String>, usage: Map<String, Int>): List<String> {
        val least = poolVoices.minOf { usage[it] ?: 0 }
        return poolVoices.filter { (usage[it] ?: 0) == least }
    }

    private const val GENDER_UNKNOWN = "unknown"
    private const val AGE_UNKNOWN = "unknown"
    private val EXPLICIT_GENDERS = setOf("male", "female")
    private val VALID_GENDERS = setOf("male", "female", "neutral", "unknown")
    private val VALID_AGE_BANDS = setOf("child", "youth", "middle", "elder", "unknown")

    /**
     * 用户亲自给角色挑的音色写进 book_voice_bindings，并标记 `locked = true`。
     *
     * **只有用户显式选择才允许走这里**；自动补声/老用户回填一律写 `locked = false`（见 [ensureVoice]）。
     * 主体只写角色自身 id 与唯一主档 canonical 档案 id，不向多个同名/别名主体广播。
     * 角色这一份没有音色（[CastCharacter.voiceId] 为空）就是清掉绑定。
     */
    suspend fun bindUserVoice(character: CastCharacter) {
        val bookUrl = character.bookUrl
        val voiceId = character.voiceId
        if (bookUrl.isBlank() || character.id.isBlank()) return
        val profiles = appDb.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)
        val profile = resolveCanonicalProfile(character.name, character.id, profiles)
        val subjectIds = listOfNotNull(character.id, profile?.id).distinct()
        val now = System.currentTimeMillis()
        for (subjectId in subjectIds) {
            val existing = appDb.readAloudVoiceDao.getBinding(
                bookUrl,
                BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId,
            )
            if (voiceId.isBlank()) {
                existing?.let { appDb.readAloudVoiceDao.deleteBinding(it) }
                continue
            }
            if (existing?.voiceId == voiceId && existing.locked) continue
            appDb.readAloudVoiceDao.upsertBinding(
                existing?.copy(voiceId = voiceId, locked = true, updatedAt = now)
                    ?: BookVoiceBindingEntity(
                        bookUrl = bookUrl,
                        subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                        subjectId = subjectId,
                        voiceId = voiceId,
                        locked = true,
                        source = BookVoiceBinding.SOURCE_USER,
                    ),
            )
        }
    }
}

package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.DiscoveredCharacterCandidate
import io.legado.app.help.readaloud.cast.CastVoicePicker
import io.legado.app.utils.GSON
import java.util.Locale

/**
 * 纯函数：清洗 AI 新发现角色名、归一化去重，并映射到已有档案或生成待建档实体。
 *
 * 规则：
 * - 丢弃空白、纯标点、超长（> 32 字）与泛称停用词（旁白/众人/路人/代词/未知等）；
 * - 先比已有主名归一化键，再比 `aliasesJson` 归一化别名；
 * - 命中 `STATUS_ACTIVE` 归并到已有档案（不新建、不刷 updatedAt）；
 * - 命中草稿/禁用/已删除档案映射为 null，不复活、不覆盖用户意图；
 * - 同批次内部归一化去重（保留首个规范名，合并别名与检索词）；
 * - 未被任何有效分段引用的孤儿候选不建档。
 */
object CharacterProfileMatcher {
    const val MAX_NAME_LENGTH = 32
    const val MAX_PERSONALITY_LENGTH = 80
    const val MAX_ALIASES = 8
    const val MAX_KEYWORDS = 4

    private val SURROUNDING_CHARS = "\"'“”‘’「」『』()（）[]【】{}<>《》〈〉〔〕" +
        "。，,.!！?？:：;；、~～-—_…·• \t\r\n\u3000"
    private val INNER_PUNCTUATION = Regex(
        "[\\s\\u3000\\\"'“”‘’「」『』()（）\\[\\]【】{}<>《》〈〉〔〕。，,.!！?？:：;；、~～\\-—_…·•]+",
    )
    private val WHITESPACE = Regex("[\\s\\u3000]+")
    private val GENERIC_STOP_WORDS = setOf(
        "旁白", "众人", "路人", "他", "她", "它", "我", "你", "您",
        "咱", "俺", "本人", "自己", "人家",
        "我们", "你们", "他们", "她们", "它们",
        "未知", "说话人", "某人", "有人", "别人", "大家", "所有人", "其他人",
        "人群", "群众", "观众", "读者", "作者", "叙述者", "叙述", "主播", "无",
        "男人", "女人", "男子", "女子", "少年", "少女", "青年", "老者", "老人",
        "小孩", "孩子", "男孩", "女孩", "声音", "系统", "旁白君",
        "narrator", "unknown", "speaker", "voice",
    )
    private val GENERIC_STOP_KEYS = GENERIC_STOP_WORDS.mapNotNull { normalizeKey(it) }.toSet()

    data class Resolution(
        /** 需要新建并落库的档案（id 已生成，aliasesJson 已合并）。 */
        val newProfiles: List<BookCharacterProfile>,
        /** tempId -> 最终档案（归并的已有 ACTIVE 或新建档案）；被拒绝的 tempId 不在表内。 */
        val tempIdToProfile: Map<String, BookCharacterProfile>,
        /** 本轮新发现或归并角色的中文音色检索词（按最终档案 id）。 */
        val voiceSearchKeywordsByCharacterId: Map<String, List<String>>,
    )

    private sealed interface BatchOutcome {
        data class Existing(val profile: BookCharacterProfile) : BatchOutcome
        data class Created(val builder: CreatedBuilder) : BatchOutcome
        data object Dropped : BatchOutcome
    }

    private class CreatedBuilder(
        val profile: BookCharacterProfile,
        val mainKey: String,
        val aliases: MutableList<String>,
        val keywords: MutableList<String>,
    )

    /** 清洗规范角色名；非法（空白/纯标点/超长/泛称）返回 null。 */
    fun cleanName(raw: String?): String? {
        if (raw == null) return null
        var value = raw.replace(WHITESPACE, " ").trim()
        if (value.isEmpty()) return null
        value = value.trim { it in SURROUNDING_CHARS }.trim()
        if (value.isEmpty() || value.length > MAX_NAME_LENGTH) return null
        if (value.none { it.isLetterOrDigit() }) return null
        val key = normalizeKey(value) ?: return null
        if (key in GENERIC_STOP_KEYS) return null
        return value
    }

    /** 归一化键：小写、去空白与常见标点；空白返回 null。 */
    fun normalizeKey(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val key = INNER_PUNCTUATION.replace(value.lowercase(Locale.ROOT), "")
            .replace(WHITESPACE, "")
        return key.takeIf { it.isNotEmpty() }
    }

    fun normalizeGender(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "male", "男", "男性", "男声" -> BookCharacterProfile.VOICE_GENDER_MALE
        "female", "女", "女性", "女声" -> BookCharacterProfile.VOICE_GENDER_FEMALE
        else -> BookCharacterProfile.VOICE_GENDER_UNKNOWN
    }

    fun normalizeAgeBand(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "child", "kid", "儿童", "童声", "幼年", "孩童" -> BookCharacterProfile.VOICE_AGE_CHILD
        "teen", "teenager", "少年", "青少年" -> BookCharacterProfile.VOICE_AGE_TEEN
        "young_adult", "young adult", "youth", "青年", "少女" ->
            BookCharacterProfile.VOICE_AGE_YOUNG_ADULT
        "adult", "middle", "middle-aged", "middle aged", "中年", "成年" ->
            BookCharacterProfile.VOICE_AGE_ADULT
        "elderly", "elder", "old", "老年", "老人" -> BookCharacterProfile.VOICE_AGE_ELDERLY
        else -> BookCharacterProfile.VOICE_AGE_UNKNOWN
    }

    fun resolve(
        bookUrl: String,
        candidates: List<DiscoveredCharacterCandidate>,
        existingProfiles: List<BookCharacterProfile>,
        referencedTempIds: Set<String>,
        now: Long,
        idGenerator: () -> String = { java.util.UUID.randomUUID().toString() },
    ): Resolution {
        val existingIds = existingProfiles.mapTo(HashSet()) { it.id }
        val mainIndex = HashMap<String, BookCharacterProfile>()
        val aliasIndex = HashMap<String, BookCharacterProfile>()
        for (profile in existingProfiles) {
            putIndex(mainIndex, normalizeKey(profile.name), profile)
            CastVoicePicker.parseTags(profile.aliasesJson).forEach { alias ->
                putIndex(aliasIndex, normalizeKey(alias), profile)
            }
        }
        fun lookup(keys: List<String>): BookCharacterProfile? {
            for (key in keys) {
                mainIndex[key]?.takeIf { it.status == BookCharacterProfile.STATUS_ACTIVE }
                    ?.let { return it }
            }
            for (key in keys) {
                aliasIndex[key]?.takeIf { it.status == BookCharacterProfile.STATUS_ACTIVE }
                    ?.let { return it }
            }
            for (key in keys) mainIndex[key]?.let { return it }
            for (key in keys) aliasIndex[key]?.let { return it }
            return null
        }

        val outcomes = LinkedHashMap<String, BatchOutcome>()
        val newAliasToBatchKey = HashMap<String, String>()
        val tempIdToBatchKey = LinkedHashMap<String, String>()
        val keywordsByProfileId = LinkedHashMap<String, MutableList<String>>()
        val seenTempIds = HashSet<String>()

        for (candidate in candidates) {
            val tempId = candidate.tempId.trim()
            if (tempId.isEmpty() || tempId in existingIds) continue
            if (!seenTempIds.add(tempId)) continue
            if (tempId !in referencedTempIds) continue
            val cleaned = cleanName(candidate.name) ?: continue
            val mainKey = normalizeKey(cleaned) ?: continue
            val aliasEntries = candidate.aliases.mapNotNull { rawAlias ->
                val cleanedAlias = cleanName(rawAlias) ?: return@mapNotNull null
                val key = normalizeKey(cleanedAlias) ?: return@mapNotNull null
                if (key == mainKey) null else cleanedAlias to key
            }.distinctBy { it.second }
            val keywordEntries = candidate.voiceSearchKeywords
                .mapNotNull { it.trim().takeIf(String::isNotEmpty) }

            // 同批反向别名去重：主名与别名都要匹配已建批次的主名/别名，
            // 避免 "小张" 先建档后 "张三"（别名="小张"）又建一个人。
            val batchLookupKeys = listOf(mainKey) + aliasEntries.map { it.second }
            val matchedBatchKey = batchLookupKeys.firstNotNullOfOrNull { key ->
                if (key in outcomes) key else newAliasToBatchKey[key]?.takeIf { it in outcomes }
            }
            if (matchedBatchKey != null) {
                val outcome = outcomes.getValue(matchedBatchKey)
                if (outcome is BatchOutcome.Created) {
                    val builder = outcome.builder
                    if (mainKey != builder.mainKey &&
                        builder.aliases.none { normalizeKey(it) == mainKey } &&
                        builder.aliases.size < MAX_ALIASES
                    ) {
                        builder.aliases += cleaned
                    }
                    newAliasToBatchKey.putIfAbsent(mainKey, matchedBatchKey)
                    aliasEntries.forEach { (display, key) ->
                        if (key != builder.mainKey &&
                            builder.aliases.none { normalizeKey(it) == key } &&
                            builder.aliases.size < MAX_ALIASES
                        ) {
                            builder.aliases += display
                        }
                        newAliasToBatchKey.putIfAbsent(key, matchedBatchKey)
                    }
                    keywordEntries.forEach { keyword ->
                        if (keyword !in builder.keywords && builder.keywords.size < MAX_KEYWORDS) {
                            builder.keywords += keyword
                        }
                    }
                }
                tempIdToBatchKey[tempId] = matchedBatchKey
                continue
            }

            val existing = lookup(listOf(mainKey) + aliasEntries.map { it.second })
            when {
                existing == null -> {
                    val profile = BookCharacterProfile(
                        id = idGenerator(),
                        bookUrl = bookUrl,
                        name = cleaned,
                        aliasesJson = "[]",
                        voiceGender = normalizeGender(candidate.voiceGender),
                        voiceAgeBand = normalizeAgeBand(candidate.voiceAgeBand),
                        personality = candidate.personality.trim().take(MAX_PERSONALITY_LENGTH),
                        status = BookCharacterProfile.STATUS_ACTIVE,
                        source = BookCharacterProfile.SOURCE_AI,
                        confidence = candidate.confidence.coerceIn(0f, 1f),
                        schemaVersion = 1,
                        createdAt = now,
                        updatedAt = now,
                    )
                    val builder = CreatedBuilder(
                        profile = profile,
                        mainKey = mainKey,
                        aliases = aliasEntries.map { it.first }.toMutableList(),
                        keywords = keywordEntries.toMutableList(),
                    )
                    outcomes[mainKey] = BatchOutcome.Created(builder)
                    newAliasToBatchKey[mainKey] = mainKey
                    aliasEntries.forEach { (_, key) ->
                        newAliasToBatchKey.putIfAbsent(key, mainKey)
                    }
                    tempIdToBatchKey[tempId] = mainKey
                }
                existing.status == BookCharacterProfile.STATUS_ACTIVE -> {
                    outcomes[mainKey] = BatchOutcome.Existing(existing)
                    val keywords = keywordsByProfileId.getOrPut(existing.id) { mutableListOf() }
                    keywordEntries.forEach { keyword ->
                        if (keyword !in keywords && keywords.size < MAX_KEYWORDS) keywords += keyword
                    }
                    tempIdToBatchKey[tempId] = mainKey
                }
                else -> {
                    outcomes[mainKey] = BatchOutcome.Dropped
                    tempIdToBatchKey[tempId] = mainKey
                }
            }
        }

        val newProfiles = ArrayList<BookCharacterProfile>()
        val newProfileByBatchKey = HashMap<String, BookCharacterProfile>()
        for ((key, outcome) in outcomes) {
            if (outcome !is BatchOutcome.Created) continue
            val builder = outcome.builder
            val aliases = builder.aliases
                .filter { normalizeKey(it) != builder.mainKey }
                .distinctBy { normalizeKey(it) }
                .take(MAX_ALIASES)
            val profile = builder.profile.copy(aliasesJson = GSON.toJson(aliases))
            newProfileByBatchKey[key] = profile
            newProfiles += profile
        }
        val tempIdToProfile = LinkedHashMap<String, BookCharacterProfile>()
        for ((tempId, batchKey) in tempIdToBatchKey) {
            when (val outcome = outcomes[batchKey]) {
                is BatchOutcome.Existing -> tempIdToProfile[tempId] = outcome.profile
                is BatchOutcome.Created ->
                    newProfileByBatchKey[batchKey]?.let { tempIdToProfile[tempId] = it }
                BatchOutcome.Dropped -> Unit
                null -> Unit
            }
        }
        val keywordsByCharacterId = LinkedHashMap<String, List<String>>()
        keywordsByProfileId.forEach { (id, keywords) ->
            val distinct = keywords.distinct().take(MAX_KEYWORDS)
            if (distinct.isNotEmpty()) keywordsByCharacterId[id] = distinct
        }
        for ((key, outcome) in outcomes) {
            if (outcome !is BatchOutcome.Created) continue
            val profile = newProfileByBatchKey[key] ?: continue
            val keywords = outcome.builder.keywords.distinct().take(MAX_KEYWORDS)
            if (keywords.isNotEmpty()) keywordsByCharacterId[profile.id] = keywords
        }
        return Resolution(
            newProfiles = newProfiles,
            tempIdToProfile = tempIdToProfile,
            voiceSearchKeywordsByCharacterId = keywordsByCharacterId,
        )
    }

    private fun putIndex(
        index: MutableMap<String, BookCharacterProfile>,
        key: String?,
        profile: BookCharacterProfile,
    ) {
        if (key == null) return
        val current = index[key]
        if (current == null || prefer(profile, current)) index[key] = profile
    }

    private fun prefer(candidate: BookCharacterProfile, current: BookCharacterProfile): Boolean {
        val candidateActive = candidate.status == BookCharacterProfile.STATUS_ACTIVE
        val currentActive = current.status == BookCharacterProfile.STATUS_ACTIVE
        if (candidateActive != currentActive) return candidateActive
        if (candidate.updatedAt != current.updatedAt) return candidate.updatedAt > current.updatedAt
        return candidate.id < current.id
    }
}

package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig

/**
 * Fish Audio 在线音色画像解析（纯函数，无 IO）。
 *
 * 只根据 Fish `/model` 接口返回的 `tags[]` + `title` + `description` 推断性别、年龄感、
 * 音色气质标签与旁白适用度，写进 [CloudTtsVoiceConfig]（落库为 traitsJson）。
 * 输入是已经抽好的字段，便于单测；网络/JSON 解析留在 provider。
 *
 * 推断是启发式：拿不准就返回 `unknown` / 空列表，不强行猜，避免把男声标成女声。
 */
object FishAudioVoiceFeatureParser {
    const val GENDER_MALE = "male"
    const val GENDER_FEMALE = "female"
    const val GENDER_NEUTRAL = "neutral"
    const val GENDER_UNKNOWN = "unknown"

    const val AGE_CHILD = "child"
    const val AGE_YOUTH = "youth"
    const val AGE_MIDDLE = "middle"
    const val AGE_ELDER = "elder"
    const val AGE_UNKNOWN = "unknown"

    private val FEMALE_HINTS = listOf(
        "女声", "女性", "女生", "妹子", "姐姐", "少女", "御姐", "阿姨", "妈妈", "母亲", "女",
    )
    private val MALE_HINTS = listOf(
        "男声", "男性", "男生", "哥哥", "少年", "大叔", "爸爸", "父亲", "正太", "男",
    )
    private val CHILD_HINTS = listOf("童声", "儿童", "宝宝", "萝莉", "正太", "稚嫩", "小孩", "幼儿", "童")
    private val YOUTH_HINTS = listOf("少女", "少年", "青年", "学生", "小姐姐", "小哥哥")
    private val MIDDLE_HINTS = listOf("中年", "大叔", "阿姨", "成熟", "御姐")
    private val ELDER_HINTS = listOf("老年", "爷爷", "奶奶", "苍老", "沧桑", "老人", "沙哑")

    private val TIMBRE_HINTS = listOf(
        "温柔", "磁性", "低沉", "清亮", "沙哑", "沉稳", "活泼", "甜美",
        "成熟", "治愈", "浑厚", "大气", "干净", "空灵", "亲切", "稳重",
    )
    private val NARRATOR_HINTS = listOf(
        "旁白", "叙述", "有声书", "沉稳", "磁性", "浑厚", "低沉", "大气", "成熟", "稳重", "记录",
    )
    private val NARRATOR_STEADY_TIMBRES = listOf("沉稳", "磁性", "浑厚", "低沉", "稳重", "大气")

    fun parse(
        tags: List<String> = emptyList(),
        title: String = "",
        description: String = "",
        sampleAudioUrl: String? = null,
    ): CloudTtsVoiceConfig {
        val haystack = (listOf(title, description) + tags)
            .filter(String::isNotBlank)
            .joinToString(" ")
            .lowercase()

        val gender = detectGender(haystack)
        val ageBand = detectAgeBand(haystack)
        val timbreTags = detectTimbreTags(tags, haystack)
        val narratorScore = narratorScore(haystack, gender, ageBand, timbreTags)

        return CloudTtsVoiceConfig(
            voiceGender = gender,
            ageBand = ageBand,
            timbreTags = timbreTags,
            narratorScore = narratorScore,
            sampleAudioUrl = sampleAudioUrl?.takeIf(String::isNotBlank),
        )
    }

    private fun detectGender(haystack: String): String = when {
        // 先判 female：英文 "female" 里含 "male"，顺序不能反。
        haystack.contains("female") || FEMALE_HINTS.any(haystack::contains) -> GENDER_FEMALE
        Regex("\\bmale\\b").containsMatchIn(haystack) || MALE_HINTS.any(haystack::contains) ->
            GENDER_MALE
        else -> GENDER_UNKNOWN
    }

    private fun detectAgeBand(haystack: String): String = when {
        CHILD_HINTS.any(haystack::contains) -> AGE_CHILD
        ELDER_HINTS.any(haystack::contains) -> AGE_ELDER
        MIDDLE_HINTS.any(haystack::contains) -> AGE_MIDDLE
        YOUTH_HINTS.any(haystack::contains) -> AGE_YOUTH
        else -> AGE_UNKNOWN
    }

    private fun detectTimbreTags(tags: List<String>, haystack: String): List<String> {
        val matched = TIMBRE_HINTS.filter(haystack::contains).distinct()
        if (matched.isNotEmpty()) return matched
        // 没有已知气质词时，退回去掉性别/年龄词后的原始标签，保留可读性但不过度猜测。
        return tags
            .map(String::trim)
            .filter(String::isNotBlank)
            .filterNot { tag -> (FEMALE_HINTS + MALE_HINTS + CHILD_HINTS + YOUTH_HINTS + MIDDLE_HINTS + ELDER_HINTS).any { tag.lowercase().contains(it) } }
            .distinct()
            .take(MAX_FALLBACK_TAGS)
    }

    private fun narratorScore(
        haystack: String,
        gender: String,
        ageBand: String,
        timbreTags: List<String>,
    ): Int {
        var score = BASE_SCORE
        if (NARRATOR_HINTS.any(haystack::contains)) score += NARRATOR_HINT_BONUS
        if (haystack.contains("旁白") || haystack.contains("narrator")) score += NARRATOR_EXPLICIT_BONUS
        if (ageBand == AGE_MIDDLE || ageBand == AGE_ELDER) score += MATURE_AGE_BONUS
        if (timbreTags.any { it in NARRATOR_STEADY_TIMBRES }) score += STEADY_TIMBRE_BONUS
        if (gender == GENDER_UNKNOWN) score -= UNKNOWN_GENDER_PENALTY
        return score.coerceIn(0, 100)
    }

    private const val BASE_SCORE = 50
    private const val NARRATOR_HINT_BONUS = 25
    private const val NARRATOR_EXPLICIT_BONUS = 15
    private const val MATURE_AGE_BONUS = 5
    private const val STEADY_TIMBRE_BONUS = 10
    private const val UNKNOWN_GENDER_PENALTY = 10
    private const val MAX_FALLBACK_TAGS = 5
}

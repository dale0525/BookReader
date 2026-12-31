package io.legado.app.domain.model.readaloud

import com.google.gson.annotations.SerializedName

/**
 * `traitsJson` 的落盘结构；键名写死在 [SerializedName]，否则 R8 改名后跨版本读不回来。
 */
data class CloudTtsVoiceConfig(
    @SerializedName("locale") val locale: String = "",
    @SerializedName("style") val style: String = "",
    @SerializedName("role") val role: String = "",
    @SerializedName("instructions") val instructions: String = "",
    @SerializedName("automaticEmotion") val automaticEmotion: Boolean? = null,
    @SerializedName("characterPersonality") val characterPersonality: Boolean? = null,
    @SerializedName("thoughtPerformance") val thoughtPerformance: Boolean? = null,
    @SerializedName("speed") val speed: Float = 1f,
    @SerializedName("pitch") val pitch: Float = 1f,
    @SerializedName("volume") val volume: Float = 1f,
    @SerializedName("format") val format: String = "mp3",
    @SerializedName("sampleRate") val sampleRate: Int? = null,
    /**
     * 音色画像字段（Fish Audio 在线拉取时写入，T2 只读）。均为向后兼容可选字段：
     * 缺省时旧 JSON 仍可反序列化。
     */
    @SerializedName("voiceGender") val voiceGender: String = "unknown",
    @SerializedName("ageBand") val ageBand: String = "unknown",
    @SerializedName("timbreTags") val timbreTags: List<String> = emptyList(),
    /** 旁白适用度，解析器内 clamp 到 0..100。 */
    @SerializedName("narratorScore") val narratorScore: Int = 0,
    @SerializedName("sampleAudioUrl") val sampleAudioUrl: String? = null,
)

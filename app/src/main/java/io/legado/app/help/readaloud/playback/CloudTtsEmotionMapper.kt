package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.SpeechEmotion

object CloudTtsEmotionMapper {
    const val VERSION = "emotion-control-v2"

    fun map(provider: CloudTtsProviderType, emotionValue: String): CloudTtsEmotionControl {
        val emotion = SpeechEmotion.fromStorage(emotionValue)
        if (emotion == SpeechEmotion.Neutral) return CloudTtsEmotionControl()
        return when (provider) {
            CloudTtsProviderType.FishAudio -> CloudTtsEmotionControl(
                style = emotion.toFishAudio(),
            )
        }
    }

    /**
     * Fish S3-Pro 原生情绪用内联 `[方括号]` 控制词，不是独立 style 字段。
     * 这里只输出官方白名单内的标签（见 [CloudTtsFishAudio.EMOTION_TAGS]），拿不准的情绪宁可不注入，
     * 也不强塞一个会改变语义的标签。
     */
    private fun SpeechEmotion.toFishAudio(): String = when (this) {
        SpeechEmotion.Cheerful -> "[happy]"
        SpeechEmotion.Sad -> "[sad]"
        SpeechEmotion.Angry -> "[angry]"
        SpeechEmotion.Surprised -> "[surprised]"
        SpeechEmotion.Whispering -> "[whispering]"
        SpeechEmotion.Calm -> "[calm]"
        // 没有可靠对应的原生标签：不注入，保持平读。
        SpeechEmotion.Fearful, SpeechEmotion.Disgusted, SpeechEmotion.Neutral -> ""
    }

    val FISH_AUDIO_TAGS: Set<String> get() = CloudTtsFishAudio.EMOTION_TAGS
}

data class CloudTtsEmotionControl(
    val style: String = "",
    val instruction: String = "",
)

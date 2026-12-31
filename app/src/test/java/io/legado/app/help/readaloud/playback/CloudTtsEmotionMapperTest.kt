package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.SpeechEmotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudTtsEmotionMapperTest {
    @Test
    fun `maps canonical emotion to provider vocabulary`() {
        assertEquals(
            "开心",
            CloudTtsEmotionMapper.map(
                CloudTtsProviderType.Mimo,
                SpeechEmotion.Cheerful.storageValue,
            ).style,
        )
        assertEquals(
            "cheerful",
            CloudTtsEmotionMapper.map(
                CloudTtsProviderType.AzureSpeech,
                SpeechEmotion.Cheerful.storageValue,
            ).style,
        )
        assertEquals(
            "happy",
            CloudTtsEmotionMapper.map(
                CloudTtsProviderType.Volcengine,
                SpeechEmotion.Cheerful.storageValue,
            ).style,
        )
    }

    @Test
    fun `uses instructions for prompt controlled providers`() {
        val openAi = CloudTtsEmotionMapper.map(
            CloudTtsProviderType.OpenAiSpeech,
            SpeechEmotion.Angry.storageValue,
        )
        val alibaba = CloudTtsEmotionMapper.map(
            CloudTtsProviderType.AlibabaCloud,
            SpeechEmotion.Sad.storageValue,
        )

        assertEquals("", openAi.style)
        assertEquals("Speak with controlled anger and intensity.", openAi.instruction)
        assertEquals("", alibaba.style)
        assertEquals("用悲伤、低落的情绪朗读", alibaba.instruction)
    }

    @Test
    fun `falls back when provider has no matching emotion control`() {
        assertEquals(
            CloudTtsEmotionControl(),
            CloudTtsEmotionMapper.map(
                CloudTtsProviderType.AwsPolly,
                SpeechEmotion.Angry.storageValue,
            ),
        )
    }

    @Test
    fun `maps emotion to fish s3 pro bracket tags`() {
        fun fish(emotion: SpeechEmotion) =
            CloudTtsEmotionMapper.map(CloudTtsProviderType.FishAudio, emotion.storageValue).style

        assertEquals("[happy]", fish(SpeechEmotion.Cheerful))
        assertEquals("[sad]", fish(SpeechEmotion.Sad))
        assertEquals("[angry]", fish(SpeechEmotion.Angry))
        assertEquals("[whispering]", fish(SpeechEmotion.Whispering))
        assertEquals("[calm]", fish(SpeechEmotion.Calm))
        // 中性不注入任何标签，关闭情绪时也是零注入。
        assertEquals("", fish(SpeechEmotion.Neutral))
        // 没有可靠原生标签的情绪不强塞，避免改变语义。
        assertEquals("", fish(SpeechEmotion.Disgusted))
        // 所有输出都必须是白名单内的方括号标签。
        SpeechEmotion.entries
            .map(::fish)
            .filter(String::isNotEmpty)
            .forEach { assertTrue(it in CloudTtsEmotionMapper.FISH_AUDIO_TAGS) }
    }
}

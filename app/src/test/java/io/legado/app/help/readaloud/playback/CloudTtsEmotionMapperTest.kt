package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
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

    @Test
    fun `fish saved legacy style is zero-injected when global emotion toggle is off`() = runBlocking {
        val captured = mutableListOf<CloudTtsSynthesisRequest>()
        val fakeProvider = object : CloudTtsProvider {
            override val type = CloudTtsProviderType.FishAudio
            override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> = emptyList()
            override fun synthesize(
                engine: CloudTtsEngine,
                request: CloudTtsSynthesisRequest,
            ): CloudTtsAudio {
                captured += request
                return CloudTtsAudio(byteArrayOf(1), "mp3")
            }
        }
        val engine = CloudTtsEngine(
            id = "fish",
            name = "Fish",
            provider = CloudTtsProviderType.FishAudio,
            model = "s3-pro-free",
        )
        val gateway = object : CloudTtsEngineGateway {
            override fun observeAll(): Flow<List<CloudTtsEngine>> = emptyFlow()
            override suspend fun getAll(): List<CloudTtsEngine> = listOf(engine)
            override suspend fun get(id: String): CloudTtsEngine? = engine.takeIf { it.id == id }
            override suspend fun upsert(engine: CloudTtsEngine) = Unit
            override suspend fun delete(engine: CloudTtsEngine) = Unit
        }
        val synthesizer = CloudTtsAudioSynthesizer(
            gateway,
            CloudTtsProviderRegistry(listOf(fakeProvider)),
        )
        val voice = ReadAloudVoice(
            id = "v",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "fish",
            speakerId = "ref",
            displayName = "Fish Voice",
            traitsJson = "{\"style\":\"[happy]\"}",
        )
        val output = File.createTempFile("fish-emotion-off", ".mp3")
        try {
            assertTrue(
                synthesizer.synthesize(
                    voice = voice,
                    text = "你好",
                    output = output,
                    styleOverride = SpeechEmotion.Cheerful.storageValue,
                    enableSpeechEmotion = false,
                ),
            )
            assertEquals("", captured.last().style)

            assertTrue(
                synthesizer.synthesize(
                    voice = voice,
                    text = "你好",
                    output = output,
                    styleOverride = SpeechEmotion.Cheerful.storageValue,
                    enableSpeechEmotion = true,
                ),
            )
            assertEquals("[happy]", captured.last().style)
        } finally {
            output.delete()
        }
    }

    @Test
    fun `explicit engine snapshot overload synthesizes without querying gateway`() = runBlocking {
        val capturedEngines = mutableListOf<CloudTtsEngine>()
        val provider = object : CloudTtsProvider {
            override val type = CloudTtsProviderType.FishAudio
            override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> = emptyList()
            override fun synthesize(
                engine: CloudTtsEngine,
                request: CloudTtsSynthesisRequest,
            ): CloudTtsAudio {
                capturedEngines += engine
                return CloudTtsAudio(byteArrayOf(1), "mp3")
            }
        }
        val failingGateway = object : CloudTtsEngineGateway {
            override fun observeAll(): Flow<List<CloudTtsEngine>> = emptyFlow()
            override suspend fun getAll(): List<CloudTtsEngine> = error("must not query gateway")
            override suspend fun get(id: String): CloudTtsEngine? = error("must not query gateway")
            override suspend fun upsert(engine: CloudTtsEngine) = error("must not write gateway")
            override suspend fun delete(engine: CloudTtsEngine) = error("must not write gateway")
        }
        val snapshot = CloudTtsEngine(
            id = "fish-snapshot",
            name = "Fish Snapshot",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = "https://api.fish.audio",
            model = "s3-pro-free",
        )
        val voice = ReadAloudVoice(
            id = "v-snapshot",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "fish-snapshot",
            speakerId = "ref",
            displayName = "Fish Voice",
            traitsJson = "{}",
        )
        val synthesizer = CloudTtsAudioSynthesizer(
            failingGateway,
            CloudTtsProviderRegistry(listOf(provider)),
        )
        val output = File.createTempFile("fish-snapshot", ".mp3")
        try {
            assertTrue(
                synthesizer.synthesize(
                    engine = snapshot,
                    voice = voice,
                    text = "你好",
                    output = output,
                    enableSpeechEmotion = false,
                ),
            )
            assertEquals(listOf(snapshot), capturedEngines)
        } finally {
            output.delete()
        }
    }

    @Test
    fun `non fish provider keeps saved legacy style when emotion toggle is off`() = runBlocking {
        val captured = mutableListOf<CloudTtsSynthesisRequest>()
        val provider = object : CloudTtsProvider {
            override val type = CloudTtsProviderType.Mimo
            override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> = emptyList()
            override fun synthesize(
                engine: CloudTtsEngine,
                request: CloudTtsSynthesisRequest,
            ): CloudTtsAudio {
                captured += request
                return CloudTtsAudio(byteArrayOf(1), "mp3")
            }
        }
        val engine = CloudTtsEngine(
            id = "mimo",
            name = "MiMo",
            provider = CloudTtsProviderType.Mimo,
            model = "mimo-v2-tts",
        )
        val gateway = object : CloudTtsEngineGateway {
            override fun observeAll(): Flow<List<CloudTtsEngine>> = emptyFlow()
            override suspend fun getAll(): List<CloudTtsEngine> = listOf(engine)
            override suspend fun get(id: String): CloudTtsEngine? = engine.takeIf { it.id == id }
            override suspend fun upsert(engine: CloudTtsEngine) = Unit
            override suspend fun delete(engine: CloudTtsEngine) = Unit
        }
        val synthesizer = CloudTtsAudioSynthesizer(
            gateway,
            CloudTtsProviderRegistry(listOf(provider)),
        )
        val voice = ReadAloudVoice(
            id = "v-mimo",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "mimo",
            speakerId = "ref",
            displayName = "MiMo Voice",
            traitsJson = "{\"style\":\"cheerful\"}",
        )
        val output = File.createTempFile("mimo-emotion-off", ".mp3")
        try {
            assertTrue(
                synthesizer.synthesize(
                    voice = voice,
                    text = "你好",
                    output = output,
                    styleOverride = SpeechEmotion.Cheerful.storageValue,
                    enableSpeechEmotion = false,
                ),
            )
            assertEquals("cheerful", captured.last().style)
        } finally {
            output.delete()
        }
    }
}

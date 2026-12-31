package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechRoleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudTtsCacheKeyTest {

    private val voice = ReadAloudVoice(
        id = "voice-1",
        engineType = ReadAloudVoice.ENGINE_CLOUD,
        engineId = "engine-1",
        speakerId = "reference-1",
        displayName = "旁白",
        traitsJson = "{\"speed\":1.0}",
        revision = 3L,
    )

    private val engine = CloudTtsEngine(
        id = "engine-1",
        name = "Fish",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = "https://api.fish.audio",
        model = "s3-pro-free",
        optionsJson = "{}",
    )

    private fun key(
        voice: ReadAloudVoice = this.voice,
        engine: CloudTtsEngine = this.engine,
        emotion: String = "cheerful",
        enableSpeechEmotion: Boolean = true,
        roleType: SpeechRoleType = SpeechRoleType.Unknown,
        characterId: String = "",
        characterUpdatedAt: Long = 0L,
    ): String = cloudTtsAudioCacheSourceKey(
        voice = voice,
        engine = engine,
        emotion = emotion,
        enableSpeechEmotion = enableSpeechEmotion,
        roleType = roleType,
        characterId = characterId,
        characterUpdatedAt = characterUpdatedAt,
    )

    @Test
    fun `key is deterministic and cloud scoped`() {
        assertEquals(key(), key())
        // 以 cloud: 前缀收敛，md5SpeakFileName 据此把全局倍速移出缓存键。
        assertTrue(key().startsWith("cloud:"))
    }

    @Test
    fun `revision and traits changes invalidate cache`() {
        assertNotEquals(key(), key(voice = voice.copy(revision = 4L)))
        assertNotEquals(key(), key(voice = voice.copy(traitsJson = "{\"speed\":1.5}")))
    }

    @Test
    fun `engine provider model base url and options feed key even when revision unchanged`() {
        // 固定 revision，逐项变更引擎实际配置仍必须得到不同缓存键。
        assertNotEquals(
            key(),
            key(engine = engine.copy(provider = CloudTtsProviderType.Mimo)),
        )
        assertNotEquals(key(), key(engine = engine.copy(model = "s3-pro")))
        assertNotEquals(
            key(),
            key(engine = engine.copy(baseUrl = "https://proxy.example.com")),
        )
        assertNotEquals(key(), key(engine = engine.copy(optionsJson = "{\"k\":1}")))
        // Fish baseUrl 复用 provider 的结构化规范化：空值默认地址、尾斜杠、重复 /v1 别名同键。
        assertEquals(key(), key(engine = engine.copy(baseUrl = "https://api.fish.audio/")))
        assertEquals(key(), key(engine = engine.copy(baseUrl = "")))
        assertEquals(
            key(engine = engine.copy(baseUrl = "https://api.fish.audio/v1/v1/")),
            key(engine = engine.copy(baseUrl = "https://api.fish.audio")),
        )
    }

    @Test
    fun `emotion toggle and value both feed the key`() {
        assertNotEquals(key(emotion = "cheerful"), key(emotion = "sad"))
        assertNotEquals(key(enableSpeechEmotion = true), key(enableSpeechEmotion = false))
        assertEquals(
            key(emotion = "cheerful", enableSpeechEmotion = false),
            key(emotion = "sad", enableSpeechEmotion = false),
        )
    }

    @Test
    fun `role and character direction feed the key`() {
        assertNotEquals(
            key(roleType = SpeechRoleType.Character),
            key(roleType = SpeechRoleType.Thought),
        )
        assertNotEquals(
            key(characterId = "char-1", characterUpdatedAt = 10L),
            key(characterId = "char-1", characterUpdatedAt = 20L),
        )
        assertNotEquals(key(characterId = "char-1"), key(characterId = "char-2"))
    }

    @Test
    fun `cloud key excludes global speech rate while non cloud keeps legacy rule`() {
        val cloudSource = key()
        assertEquals(
            speakFileKeyMaterial(cloudSource, speechRate = 5, content = "你好"),
            speakFileKeyMaterial(cloudSource, speechRate = 40, content = "你好"),
        )
        val httpSource = "http:voice:3:1:tone:cheerful"
        assertNotEquals(
            speakFileKeyMaterial(httpSource, speechRate = 5, content = "你好"),
            speakFileKeyMaterial(httpSource, speechRate = 40, content = "你好"),
        )
    }
}

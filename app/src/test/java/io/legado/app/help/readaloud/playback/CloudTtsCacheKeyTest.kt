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
        baseUrl = "https://gw.example.com",
        model = "fishaudio/s3-pro-free",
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
    fun `key is deterministic cloud scoped and carries protocol version`() {
        assertEquals(key(), key())
        // 以 cloud: 前缀收敛，md5SpeakFileName 据此把全局倍速移出缓存键。
        assertTrue(key().startsWith("cloud:"))
        assertTrue(key().contains(":proto:chat-completions-v1:"))
    }

    @Test
    fun `revision and traits changes invalidate cache`() {
        assertNotEquals(key(), key(voice = voice.copy(revision = 4L)))
        assertNotEquals(key(), key(voice = voice.copy(traitsJson = "{\"speed\":1.5}")))
    }

    @Test
    fun `engine provider model base url and options feed key even when revision unchanged`() {
        assertNotEquals(
            key(),
            key(engine = engine.copy(provider = CloudTtsProviderType.Mimo)),
        )
        assertNotEquals(key(), key(engine = engine.copy(model = "fishaudio/s3-pro")))
        assertNotEquals(
            key(),
            key(engine = engine.copy(baseUrl = "https://proxy.example.com")),
        )
        assertNotEquals(key(), key(engine = engine.copy(optionsJson = "{\"k\":1}")))
    }

    @Test
    fun `fish base url aliases normalize to the same cache key`() {
        val canonical = key(engine = engine.copy(baseUrl = "https://gw.example.com"))
        assertEquals(canonical, key(engine = engine.copy(baseUrl = "https://gw.example.com/")))
        assertEquals(canonical, key(engine = engine.copy(baseUrl = "https://gw.example.com/v1")))
        assertEquals(canonical, key(engine = engine.copy(baseUrl = "https://gw.example.com/v1/")))
    }

    @Test
    fun `blank fish base url stays blank and never falls back to public host`() {
        val blankKey = key(engine = engine.copy(baseUrl = ""))
        assertTrue(blankKey.contains(":base::"))
        assertNotEquals(blankKey, key(engine = engine.copy(baseUrl = "https://api.fish.audio")))
        assertNotEquals(blankKey, key(engine = engine.copy(baseUrl = "https://gw.example.com")))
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

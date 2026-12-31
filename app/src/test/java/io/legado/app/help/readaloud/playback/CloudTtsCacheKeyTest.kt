package io.legado.app.help.readaloud.playback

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

    private fun key(
        voice: ReadAloudVoice = this.voice,
        emotion: String = "cheerful",
        enableSpeechEmotion: Boolean = true,
        roleType: SpeechRoleType = SpeechRoleType.Unknown,
        characterId: String = "",
        characterUpdatedAt: Long = 0L,
    ): String = cloudTtsAudioCacheSourceKey(
        voice = voice,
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
    fun `engine config change via revision invalidates cache`() {
        // 改模型/地址/核心配置时 CloudTtsEngineRepository 会 bump 音色 revision。
        assertNotEquals(key(), key(voice = voice.copy(revision = 4L)))
        // 核心 traits 变化也要区分（音色级语速/音高/指令）。
        assertNotEquals(key(), key(voice = voice.copy(traitsJson = "{\"speed\":1.5}")))
    }

    @Test
    fun `emotion toggle and value both feed the key`() {
        assertNotEquals(key(emotion = "cheerful"), key(emotion = "sad"))
        assertNotEquals(key(enableSpeechEmotion = true), key(enableSpeechEmotion = false))
        // 关闭情绪后，情绪值不再影响缓存键（零注入，避免同一份音频被拆成两份）。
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
        assertNotEquals(
            key(characterId = "char-1"),
            key(characterId = "char-2"),
        )
    }
}

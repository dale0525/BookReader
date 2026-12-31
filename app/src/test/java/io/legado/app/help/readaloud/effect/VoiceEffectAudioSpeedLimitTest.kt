package io.legado.app.help.readaloud.effect

import io.legado.app.data.entities.VoiceEffectPreset
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 回归：`VoiceEffectAudio.speedOf()` 过去把「全局语速 × 变声器倍率」一起夹到 2.0×，
 * 导致朗读语速超过 2× 全部失效。移植上游 f87a83334 后，预设倍率与最终播放倍率分开限制。
 */
class VoiceEffectAudioSpeedLimitTest {

    @Test
    fun `final playback speed is no longer capped at two times`() {
        val preset = VoiceEffectPreset(name = "double", speed = 2f)

        // 全局 4.0× × 预设 2.0× = 8.0×，旧实现会被夹成 2.0×。
        assertEquals(8.0f, VoiceEffectAudio.speedOf(preset, base = 4f), 0.0001f)
        // 单靠全局语速拉高也要生效。
        assertEquals(6.0f, VoiceEffectAudio.speedOf(null, base = 6f), 0.0001f)
    }

    @Test
    fun `preset factor itself is still bounded`() {
        // 预设自己写的离谱倍率仍需收敛到 0.5..2.0，避免推成噪音。
        assertEquals(2.0f, VoiceEffectAudio.speedOf(VoiceEffectPreset(name = "x", speed = 5f), base = 1f), 0.0001f)
        assertEquals(0.5f, VoiceEffectAudio.speedOf(VoiceEffectPreset(name = "x", speed = 0.01f), base = 1f), 0.0001f)
    }

    @Test
    fun `final speed respects the supplied per link maximum`() {
        // ExoPlayer 链路 8.0× 封顶。
        assertEquals(8.0f, VoiceEffectAudio.speedOf(null, base = 20f, maxSpeed = 8.0f), 0.0001f)
        // 系统 TTS 直读上限 8.5×。
        assertEquals(8.5f, VoiceEffectAudio.speedOf(null, base = 20f, maxSpeed = 8.5f), 0.0001f)
    }

    @Test
    fun `playback parameters carry the updated speed`() {
        val preset = VoiceEffectPreset(name = "double", speed = 2f)
        val params = VoiceEffectAudio.parameters(preset, baseSpeed = 4f, maxSpeed = 8.0f)

        assertEquals(8.0f, params.speed, 0.0001f)
        assertEquals(1.0f, params.pitch, 0.0001f)
    }
}

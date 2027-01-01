package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.settings.ReadAloudSettings
import org.junit.Assert.assertEquals
import org.junit.Test

/** R1b 移除变声器后，本地 ExoPlayer 仍只做无变调倍速（pitch 固定 1）。 */
class ReadAloudPlaybackSpeedPlainTest {

    @Test
    fun `plain playback speed changes speed only and keeps pitch at 1`() {
        val parameters = plainPlaybackParameters(1.75f)

        assertEquals(1.75f, parameters.speed, 0.0001f)
        assertEquals(1f, parameters.pitch, 0.0001f)
    }

    @Test
    fun `legacy follow system true does not lock local speed at 1x`() {
        val legacy = ReadAloudSettings(ttsFollowSys = true, ttsSpeechRate = 25)

        assertEquals(3.0f, readAloudPlaybackSpeed(legacy), 0.0001f)
        assertEquals(30, preCacheSynthesisSpeechRate(legacy))
    }

    @Test
    fun `plain playback speed clamps to supported local range`() {
        assertEquals(MIN_PLAYBACK_SPEED, plainPlaybackParameters(0.1f).speed, 0.0001f)
        assertEquals(PlaybackSpeedLimits.EXOPLAYER_MAX, plainPlaybackParameters(99f).speed, 0.0001f)
        assertEquals(1f, plainPlaybackParameters(0.1f).pitch, 0.0001f)
        assertEquals(1f, plainPlaybackParameters(99f).pitch, 0.0001f)
    }
}

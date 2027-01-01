package io.legado.app.help.readaloud.playback

import androidx.media3.common.PlaybackParameters

/** 本地 ExoPlayer 变速下限，与朗读语速滑杆换算一致。 */
internal const val MIN_PLAYBACK_SPEED = 0.5f

/**
 * 本地 ExoPlayer 原生变速参数：只改 speed，pitch 固定 1，不做变调/变声。
 *
 * R1b 已移除变声器与音效调度，但本地无变调倍速必须保留；所有写入
 * ExoPlayer.playbackParameters 的地方统一走这里，避免再引入 pitch/effect。
 */
internal fun plainPlaybackParameters(speed: Float): PlaybackParameters =
    PlaybackParameters(speed.coerceIn(MIN_PLAYBACK_SPEED, PlaybackSpeedLimits.EXOPLAYER_MAX))

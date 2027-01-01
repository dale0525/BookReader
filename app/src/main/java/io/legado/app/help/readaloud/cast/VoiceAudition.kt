package io.legado.app.help.readaloud.cast

import android.content.Context
import io.legado.app.R
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.help.readaloud.playback.CloudTtsAudioSynthesizer
import org.koin.core.context.GlobalContext
import java.io.File

/**
 * 音色试听：按这条云音色自己的参数合成一句话，返回可直接播放的文件。
 */
object VoiceAudition {

    suspend fun synthesize(context: Context, voiceId: String, text: String): File? {
        if (voiceId.isBlank() || text.isBlank()) return null
        val koin = GlobalContext.get()
        val voice = koin.get<ReadAloudVoiceGateway>().getVoice(voiceId) ?: return null
        val output = File(File(context.cacheDir, "voice_audition"), "${voice.id.hashCode()}.audio")
        val success = if (voice.engineType == ReadAloudVoice.ENGINE_CLOUD) {
            CloudTtsAudioSynthesizer(koin.get<CloudTtsEngineGateway>())
                .synthesize(voice, text, output)
        } else {
            false
        }
        return output.takeIf { success && it.length() > 0 }
    }

    /** 通用试听文本：用户在角色声音池里自定义过就用他的，否则用内置示例句。 */
    fun defaultPreviewText(context: Context): String =
        GlobalContext.get().get<ReadAloudSettingsGateway>().currentSettings.voicePreviewText
            ?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.cloud_tts_voice_preview_text)
}

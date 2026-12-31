package io.legado.app.help.readaloud.playback

import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CharacterPerformanceProfile
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.utils.GSON
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CloudTtsAudioSynthesizer(
    private val engineGateway: CloudTtsEngineGateway,
) {
    private val registry = CloudTtsProviderRegistry()

    suspend fun fetchVoices(engineId: String): List<CloudTtsVoiceDescriptor> =
        withContext(Dispatchers.IO) {
            val engine = engineGateway.get(engineId) ?: error("云 TTS 引擎不存在")
            require(engine.enabled) { "云 TTS 引擎已停用" }
            registry.get(engine.provider).fetchVoices(engine)
        }

    suspend fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> =
        withContext(Dispatchers.IO) {
            registry.get(engine.provider).fetchVoices(engine)
        }

    suspend fun synthesize(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
        output: File,
    ): Boolean = withContext(Dispatchers.IO) {
        val audio = registry.get(engine.provider).synthesize(engine, request)
        output.parentFile?.mkdirs()
        output.writeBytes(audio.bytes)
        output.length() > 0
    }

    suspend fun synthesize(
        voice: ReadAloudVoice,
        text: String,
        output: File,
        styleOverride: String = "",
        characterPerformance: CharacterPerformanceProfile? = null,
        roleType: SpeechRoleType = SpeechRoleType.Unknown,
        enableSpeechEmotion: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        val engine = engineGateway.get(voice.engineId) ?: return@withContext false
        if (!engine.enabled) return@withContext false
        val config = runCatching {
            GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
        }.getOrNull() ?: CloudTtsVoiceConfig()
        val supportedStyles = runCatching {
            GSON.fromJson(voice.emotionCatalogJson, Array<String>::class.java).toSet()
        }.getOrDefault(emptySet())
        val emotionControl = if (enableSpeechEmotion && config.automaticEmotion != false) {
            CloudTtsEmotionMapper.map(engine.provider, styleOverride)
        } else {
            CloudTtsEmotionControl()
        }
        val mappedStyle = when {
            emotionControl.style.isBlank() -> null
            // Fish 的情绪是内联方括号标签，不受音色目录白名单拦截；mapper 只输出官方标签。
            engine.provider == CloudTtsProviderType.FishAudio -> emotionControl.style
            emotionControl.style in supportedStyles -> emotionControl.style
            else -> null
        }
        val characterInstruction = if (config.characterPersonality != false) {
            CharacterPerformanceInstructionBuilder.build(engine.provider, characterPerformance)
        } else ""
        val roleInstruction = if (config.thoughtPerformance != false) {
            CloudTtsRoleInstructionMapper.map(engine.provider, roleType)
        } else ""
        val instructions = listOfNotNull(
            config.instructions.takeIf(String::isNotBlank),
            characterInstruction.takeIf(String::isNotBlank),
            roleInstruction.takeIf(String::isNotBlank),
            emotionControl.instruction.takeIf(String::isNotBlank),
        ).joinToString(" ")
        val audio = registry.get(engine.provider).synthesize(
            engine = engine,
            request = CloudTtsSynthesisRequest(
                text = text,
                voiceId = voice.speakerId,
                locale = config.locale,
                style = mappedStyle ?: config.style,
                role = config.role,
                instructions = instructions,
                speed = config.speed,
                pitch = config.pitch,
                volume = config.volume,
                format = config.format,
                sampleRate = config.sampleRate,
            ),
        )
        output.parentFile?.mkdirs()
        output.writeBytes(audio.bytes)
        output.length() > 0
    }
}

/**
 * 云 TTS 音频缓存键。
 *
 * 引擎的 model / baseUrl / provider / 核心配置发生变化时，
 * [io.legado.app.data.repository.CloudTtsEngineRepository] 会联动 bump 关联音色的 revision，
 * 所以这里的 [ReadAloudVoice.revision] 已代表引擎配置身份，用 revision 即可区分模型与地址。
 * 再叠加核心 traits 哈希与全局情绪开关，保证切模型/改音色/关情绪都不会命中旧缓存。
 */
internal fun cloudTtsAudioCacheSourceKey(
    voice: ReadAloudVoice,
    emotion: String,
    enableSpeechEmotion: Boolean,
    roleType: SpeechRoleType,
    characterId: String,
    characterUpdatedAt: Long,
): String {
    val traitsHash = voice.traitsJson.hashCode().toUInt().toString(16)
    val effectiveEmotion = if (enableSpeechEmotion) emotion else ""
    return "cloud:${voice.id}:${voice.revision}:" +
        "${CloudTtsEmotionMapper.VERSION}:$effectiveEmotion:" +
        "${CharacterPerformanceInstructionBuilder.VERSION}:$characterId:$characterUpdatedAt:" +
        "${CloudTtsRoleInstructionMapper.VERSION}:${roleType.storageValue}:" +
        "traits:$traitsHash:emotion:$enableSpeechEmotion"
}

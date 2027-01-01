package io.legado.app.help.readaloud.playback

import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.CharacterPerformanceProfile
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.utils.GSON
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CloudTtsAudioSynthesizer internal constructor(
    private val engineGateway: CloudTtsEngineGateway,
    private val registry: CloudTtsProviderRegistry,
) {
    constructor(engineGateway: CloudTtsEngineGateway) : this(
        engineGateway,
        CloudTtsProviderRegistry(),
    )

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
        val audio = registry.get(engine.provider).synthesizeAsync(engine, request)
        output.parentFile?.mkdirs()
        output.writeBytes(audio.bytes)
        output.length() > 0
    }

    /**
     * 使用调用方在 suspend 边界一次性读取的权威引擎快照合成，不再二次查库；
     * 供朗读服务保证缓存键、静音判定与实际合成使用同一份配置。
     */
    suspend fun synthesize(
        engine: CloudTtsEngine,
        voice: ReadAloudVoice,
        text: String,
        output: File,
        styleOverride: String = "",
        characterPerformance: CharacterPerformanceProfile? = null,
        roleType: SpeechRoleType = SpeechRoleType.Unknown,
        enableSpeechEmotion: Boolean = true,
    ): Boolean = synthesizeWithEngine(
        engine = engine,
        voice = voice,
        text = text,
        output = output,
        styleOverride = styleOverride,
        characterPerformance = characterPerformance,
        roleType = roleType,
        enableSpeechEmotion = enableSpeechEmotion,
    )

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
        synthesizeWithEngine(
            engine = engine,
            voice = voice,
            text = text,
            output = output,
            styleOverride = styleOverride,
            characterPerformance = characterPerformance,
            roleType = roleType,
            enableSpeechEmotion = enableSpeechEmotion,
        )
    }

    private suspend fun synthesizeWithEngine(
        engine: CloudTtsEngine,
        voice: ReadAloudVoice,
        text: String,
        output: File,
        styleOverride: String,
        characterPerformance: CharacterPerformanceProfile?,
        roleType: SpeechRoleType,
        enableSpeechEmotion: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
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
        // M1：Fish 关闭全局情绪开关时，连用户保存的旧 config.style（如 [happy]）也必须零注入。
        val resolvedStyle = if (engine.provider == CloudTtsProviderType.FishAudio && !enableSpeechEmotion) {
            ""
        } else {
            mappedStyle ?: config.style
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
        val audio = registry.get(engine.provider).synthesizeAsync(
            engine = engine,
            request = CloudTtsSynthesisRequest(
                text = text,
                voiceId = voice.speakerId,
                locale = config.locale,
                style = resolvedStyle,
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
 * Fish 供应商下，剥离方括号标签后为空/纯标点的句子应当无声跳过，而不是抛错暂停朗读。
 * 真实服务端返回的 HTTP 400 仍由 provider 正常抛错。
 */
internal fun shouldSkipCloudSpeech(provider: CloudTtsProviderType?, text: String): Boolean =
    provider == CloudTtsProviderType.FishAudio && fishSpeakableTextOrNull(text) == null

/**
 * 云 TTS 音频缓存键。
 *
 * 不依赖音色 revision 单独判断：直接把实际使用的引擎 `provider` / `model` / 规范化 `baseUrl`、
 * 非敏感核心 `options` 摘要、音色 `traits` 摘要与全局情绪开关纳入键中；即使 revision 未变
 * （旧快照或 bump 失败）也绝不命中旧模型/旧地址缓存。revision 仍保留用于音色级变更。
 */
internal fun cloudTtsAudioCacheSourceKey(
    voice: ReadAloudVoice,
    engine: CloudTtsEngine,
    emotion: String,
    enableSpeechEmotion: Boolean,
    roleType: SpeechRoleType,
    characterId: String,
    characterUpdatedAt: Long,
): String {
    val effectiveEmotion = if (enableSpeechEmotion) emotion else ""
    val engineProvider = engine.provider.storageValue
    val engineModel = engine.model.trim()
    val engineBaseUrl = normalizeCacheBaseUrl(engine)
    val engineOptionsDigest = sha256Hex(engine.optionsJson)
    val traitsDigest = sha256Hex(voice.traitsJson)
    return "cloud:${voice.id}:${voice.revision}:" +
        "proto:chat-completions-v1:provider:$engineProvider:model:$engineModel:base:$engineBaseUrl:" +
        "options:$engineOptionsDigest:" +
        "${CloudTtsEmotionMapper.VERSION}:$effectiveEmotion:emotionEnabled:$enableSpeechEmotion:" +
        "${CharacterPerformanceInstructionBuilder.VERSION}:$characterId:$characterUpdatedAt:" +
        "${CloudTtsRoleInstructionMapper.VERSION}:${roleType.storageValue}:" +
        "traits:$traitsDigest"
}

/** 云合成文件与全局播放倍速无关；非云分支保持原有 `speechRate` 参与规则。 */
internal fun speakFileKeyMaterial(sourceKey: String, speechRate: Int, content: String): String =
    if (sourceKey.startsWith("cloud:")) {
        "$sourceKey-|-$content"
    } else {
        "$sourceKey-|-$speechRate-|-$content"
    }

private fun normalizeCacheBaseUrl(engine: CloudTtsEngine): String =
    if (engine.provider == CloudTtsProviderType.FishAudio) {
        // 与真实请求同一套结构化规范化：尾斜杠、/v1 别名必须命中同一缓存键；空地址保持空串，不回落公共地址。
        val raw = engine.baseUrl.trim()
        if (raw.isEmpty()) "" else FishAudioCloudTtsProvider.fishBaseUrl(raw).toString()
    } else {
        engine.baseUrl.trim().trimEnd('/')
    }

internal fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

package io.legado.app.domain.model.readaloud

/** Fish Audio S3-Pro 的模型与情绪标签唯一来源：provider、profile、情绪映射共用。 */
object CloudTtsFishAudio {
    /** 兼容保留的官方地址；合成必须显式填写网关地址，不会静默回落到这里。 */
    const val DEFAULT_BASE_URL = "https://api.fish.audio"

    /** 匿名公共音色查询固定地址（不携带任何网关 Key）。 */
    const val PUBLIC_MODEL_BASE_URL = "https://api.fish.audio"
    const val GATEWAY_BASE_URL_PLACEHOLDER = "https://your-gateway.example.com/v1"

    const val FREE_MODEL = "fishaudio/s3-pro-free"
    const val SECONDARY_FREE_MODEL = "fishaudio/s2.1-pro-free"
    const val PAID_MODEL = "fishaudio/s3-pro"
    val MODELS: List<String> = listOf(FREE_MODEL, SECONDARY_FREE_MODEL, PAID_MODEL)

    /** 预设模型集合；合成已解封为允许任意 OpenAI 兼容模型名，仅保留供 UI 过渡使用。 */
    val ALLOWED_MODELS: Set<String> = MODELS.toSet()
    val AUDIO_FORMATS: List<String> = listOf("mp3")

    /** 规范化后匹配免费模型或 `-free` 后缀，供慢模型提示与占位判断。 */
    fun isSlowFreeModel(model: String): Boolean {
        val normalized = model.trim().lowercase()
        return normalized == FREE_MODEL.lowercase() ||
            normalized == SECONDARY_FREE_MODEL.lowercase() ||
            normalized.endsWith("-free")
    }

    /** 官方标准情绪方括号标签白名单；不在白名单内的 tag 一律不注入。 */
    val EMOTION_TAGS: Set<String> = setOf(
        "[happy]", "[sad]", "[angry]", "[surprised]", "[calm]",
        "[whispering]", "[laughing]", "[sighing]",
    )
}

data class CloudTtsEngine(
    val id: String,
    val name: String,
    val provider: CloudTtsProviderType,
    val baseUrl: String = "",
    val apiKey: String = "",
    val secretKey: String = "",
    val region: String = "",
    val appId: String = "",
    val model: String = "",
    val optionsJson: String = "{}",
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

enum class CloudTtsProviderType(val storageValue: String) {
    OpenAiSpeech("openai_speech"),
    GeminiTts("gemini_tts"),
    Mimo("mimo"),
    AzureSpeech("azure_speech"),
    AlibabaCloud("alibaba_cloud"),
    AwsPolly("aws_polly"),
    Volcengine("volcengine"),
    FishAudio("fish_audio");

    companion object {
        fun fromStorage(value: String): CloudTtsProviderType =
            entries.firstOrNull { it.storageValue == value } ?: Mimo
    }
}

data class CloudTtsProviderProfile(
    val displayName: String,
    val defaultModel: String = "",
    val apiKeyLabel: String = "API Key",
    val modelLabel: String = "模型",
    val modelOptions: List<String> = emptyList(),
    val regionOptions: List<String> = emptyList(),
    val audioFormats: List<String> = listOf("mp3"),
    val voiceCatalogType: CloudTtsVoiceCatalogType = CloudTtsVoiceCatalogType.BuiltIn,
)

enum class CloudTtsVoiceCatalogType {
    BuiltIn,
    Remote,
    Partial,
}

val CloudTtsProviderType.profile: CloudTtsProviderProfile
    get() = when (this) {
        CloudTtsProviderType.OpenAiSpeech -> CloudTtsProviderProfile(
            displayName = "OpenAI Speech",
            defaultModel = "gpt-4o-mini-tts",
            modelOptions = listOf(
                "gpt-4o-mini-tts",
                "gpt-4o-mini-tts-2025-12-15",
                "tts-1",
                "tts-1-hd",
            ),
            audioFormats = listOf("mp3", "opus", "aac", "flac", "wav", "pcm"),
        )
        CloudTtsProviderType.GeminiTts -> CloudTtsProviderProfile(
            displayName = "Google Gemini TTS",
            defaultModel = "gemini-3.1-flash-tts-preview",
            modelOptions = listOf(
                "gemini-3.1-flash-tts-preview",
                "gemini-2.5-flash-preview-tts",
                "gemini-2.5-pro-preview-tts",
            ),
            audioFormats = listOf("wav"),
        )
        CloudTtsProviderType.Mimo -> CloudTtsProviderProfile(
            displayName = "Xiaomi MiMo",
            defaultModel = "mimo-v2.5-tts",
            audioFormats = listOf("wav"),
        )
        CloudTtsProviderType.AzureSpeech -> CloudTtsProviderProfile(
            displayName = "Microsoft Azure Speech",
            apiKeyLabel = "Speech Key",
            modelLabel = "模型（可选）",
            regionOptions = listOf(
                "eastasia", "southeastasia", "australiaeast", "northeurope", "westeurope",
                "eastus", "eastus2", "southcentralus", "westus2", "westus3",
                "japaneast", "koreacentral", "centralindia",
            ),
            audioFormats = listOf("mp3", "wav", "ogg"),
            voiceCatalogType = CloudTtsVoiceCatalogType.Remote,
        )
        CloudTtsProviderType.AlibabaCloud -> CloudTtsProviderProfile(
            displayName = "Alibaba Cloud Model Studio",
            defaultModel = "qwen3-tts-flash",
            modelOptions = listOf("qwen3-tts-flash", "qwen3-tts-instruct-flash"),
            audioFormats = listOf("wav"),
            voiceCatalogType = CloudTtsVoiceCatalogType.Partial,
        )
        CloudTtsProviderType.AwsPolly -> CloudTtsProviderProfile(
            displayName = "Amazon Polly",
            defaultModel = "neural",
            apiKeyLabel = "Access Key ID",
            modelLabel = "合成引擎",
            modelOptions = listOf("standard", "neural", "long-form", "generative"),
            regionOptions = listOf(
                "us-east-1", "us-east-2", "us-west-2", "ca-central-1",
                "eu-central-1", "eu-west-1", "eu-west-2", "eu-west-3",
                "ap-south-1", "ap-southeast-1", "ap-southeast-2",
                "ap-northeast-1", "ap-northeast-2",
            ),
            audioFormats = listOf("mp3", "ogg_vorbis", "wav"),
            voiceCatalogType = CloudTtsVoiceCatalogType.Remote,
        )
        CloudTtsProviderType.Volcengine -> CloudTtsProviderProfile(
            displayName = "Volcengine Speech",
            apiKeyLabel = "Access Token",
            modelLabel = "模型（可选）",
            audioFormats = listOf("mp3", "ogg_opus", "wav", "pcm"),
            voiceCatalogType = CloudTtsVoiceCatalogType.Partial,
        )
        CloudTtsProviderType.FishAudio -> CloudTtsProviderProfile(
            displayName = "Fish Audio",
            defaultModel = CloudTtsFishAudio.FREE_MODEL,
            modelLabel = "模型（免费 ${CloudTtsFishAudio.FREE_MODEL} / 付费 ${CloudTtsFishAudio.PAID_MODEL}）",
            modelOptions = CloudTtsFishAudio.MODELS,
            audioFormats = CloudTtsFishAudio.AUDIO_FORMATS,
            voiceCatalogType = CloudTtsVoiceCatalogType.Remote,
        )
    }

data class CloudTtsVoiceDescriptor(
    val id: String,
    val displayName: String,
    val locale: String = "",
    val gender: String = "",
    val styles: List<String> = emptyList(),
    val roles: List<String> = emptyList(),
    val supportedModels: List<String> = emptyList(),
    val sampleRate: Int? = null,
    /** 官方试听音频直链（Fish `samples[].audio`）；无则不提供秒出声试听。 */
    val sampleAudioUrl: String? = null,
    /** 拉取时解析出的音色画像 JSON（`CloudTtsVoiceConfig`），供落库到音色 traitsJson。 */
    val traitsJson: String = "",
)

data class CloudTtsSynthesisRequest(
    val text: String,
    val voiceId: String,
    val locale: String = "",
    val style: String = "",
    val role: String = "",
    val instructions: String = "",
    val speed: Float = 1f,
    val pitch: Float = 1f,
    val volume: Float = 1f,
    val format: String = "mp3",
    val sampleRate: Int? = null,
)

data class CloudTtsAudio(
    val bytes: ByteArray,
    val format: String,
    val sampleRate: Int? = null,
)

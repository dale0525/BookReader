package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.utils.GSON
import java.io.IOException
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fish Audio 原生云 TTS（S3-Pro）。
 *
 * 硬约束：
 * - 模型精确锁定在 [DEFAULT_MODEL] / `s3-pro`，请求头 `model` 必须非空，缺失直接硬抛错，
 *   避免被 Fish 端静默按付费模型计费；
 * - 绝不对 `s3-pro-free` 发送 `prosody` / `speed` / `volume`（服务端会 400）；
 * - 供应商级并发上限 [MAX_CONCURRENCY]（免费层 5 路），429/503/瞬态网络错指数退避重试；
 * - 日志与异常提示禁止出现明文 API Key 或用户正文。
 */
internal class FishAudioCloudTtsProvider : CloudTtsProvider {
    override val type = CloudTtsProviderType.FishAudio

    override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        val base = fishNormalizedBase(engine.baseUrl)
        val voices = mutableListOf<CloudTtsVoiceDescriptor>()
        var page = 1
        var offset = 0
        while (offset < MAX_VOICE_OFFSET) {
            val pageResult = fetchModelPage(engine.apiKey, fishModelUrl(base, pageNumber = page))
            val items = pageResult.items
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                voices += parseVoice(item)
            }
            offset += items.length()
            if (!pageResult.hasMore || items.length() == 0) break
            page++
        }
        return voices
    }

    override fun synthesize(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        val model = engine.model.trim()
        if (model.isEmpty()) {
            // 禁止静默回退到付费模型。
            throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 模型不能为空：请在配置里明确选择 s3-pro-free（免费）或 s3-pro（付费），" +
                    "否则会被静默按付费模型扣费。",
            )
        }
        val body = fishRequestBody(engine, request)
        val format = body.optString("format").ifBlank { FORMAT_MP3 }
        val endpoint = fishTtsEndpoint(fishNormalizedBase(engine.baseUrl))
        val httpRequest = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${engine.apiKey}")
            .header("Content-Type", "application/json")
            .header("model", model)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        FISH_CONCURRENCY.acquire()
        try {
            var attempt = 0
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw CancellationException("Fish Audio 合成已取消")
                }
                val response = try {
                    cloudTtsHttpClient.newCall(httpRequest).execute()
                } catch (error: IOException) {
                    if (attempt < MAX_RETRIES) {
                        sleepBackoff(attempt, null)
                        attempt++
                        continue
                    }
                    throw FishAudioException(
                        FishAudioErrorKind.Network,
                        "无法连接 Fish Audio：请检查网络后重试。",
                    )
                }
                try {
                    if (response.isSuccessful) {
                        val bytes = response.body.bytes()
                        require(bytes.isNotEmpty()) { "Fish Audio 没有返回音频数据" }
                        return CloudTtsAudio(bytes, format)
                    }
                    val status = response.code
                    val fishCode = response.header(HEADER_FISH_ERROR_CODE)
                    val reason = parseFishErrorReason(response.body.string())
                    if ((status == 429 || status == 503) && attempt < MAX_RETRIES) {
                        val retryAfter = response.header("Retry-After")?.toLongOrNull()
                        sleepBackoff(attempt, retryAfter)
                        attempt++
                        continue
                    }
                    throw FishAudioError.classify(status, fishCode, reason)
                } finally {
                    response.close()
                }
            }
        } finally {
            FISH_CONCURRENCY.release()
        }
    }

    private fun fetchModelPage(apiKey: String, url: HttpUrl): FishModelPage {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .get()
            .build()
        return cloudTtsHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val fishCode = response.header(HEADER_FISH_ERROR_CODE)
                val reason = parseFishErrorReason(response.body.string())
                throw FishAudioError.classify(response.code, fishCode, reason)
            }
            val json = JSONObject(response.body.string())
            FishModelPage(
                items = json.optJSONArray("items") ?: JSONArray(),
                hasMore = json.optBoolean("has_more", false),
            )
        }
    }

    private fun parseVoice(item: JSONObject): CloudTtsVoiceDescriptor {
        val id = item.optString("_id").ifBlank { item.optString("id") }
        val title = item.optString("title")
        val description = item.optString("description")
        val tags = item.optJSONArray("tags").toStringList()
        val sampleAudioUrl = item.optJSONArray("samples")
            ?.optJSONObject(0)?.optString("audio")?.takeIf(String::isNotBlank)
        val config = FishAudioVoiceFeatureParser.parse(
            tags = tags,
            title = title,
            description = description,
            sampleAudioUrl = sampleAudioUrl,
        )
        return CloudTtsVoiceDescriptor(
            id = id,
            displayName = title.ifBlank { id },
            gender = config.voiceGender,
            styles = CloudTtsEmotionMapper.FISH_AUDIO_TAGS.sorted(),
            sampleAudioUrl = sampleAudioUrl,
            traitsJson = GSON.toJson(config),
        )
    }

    private fun sleepBackoff(attempt: Int, retryAfterSeconds: Long?) {
        val millis = retryAfterSeconds
            ?.let { (it * 1000L).coerceAtMost(MAX_BACKOFF_MS) }
            ?: (BASE_BACKOFF_MS shl attempt).coerceAtMost(MAX_BACKOFF_MS)
        if (Thread.interrupted()) throw CancellationException("Fish Audio 合成已取消")
        Thread.sleep(millis)
        if (Thread.interrupted()) throw CancellationException("Fish Audio 合成已取消")
    }

    /** 从 Fish 错误响应体里只提取安全的错误码/原因，绝不读取可能回显正文的 message。 */
    private fun parseFishErrorReason(body: String): String? {
        if (body.isBlank()) return null
        return runCatching {
            val json = JSONObject(body)
            json.optString("code").ifBlank { json.optString("reason") }.take(MAX_SAFE_CODE_LENGTH)
        }.getOrNull()?.takeIf(String::isNotBlank)
    }

    private fun JSONArray?.toStringList(): List<String> = this?.let { array ->
        buildList {
            for (index in 0 until array.length()) {
                val value = array.optString(index)
                if (value.isNotBlank()) add(value)
            }
        }
    } ?: emptyList()

    private data class FishModelPage(val items: JSONArray, val hasMore: Boolean)

    companion object {
        const val DEFAULT_BASE_URL = "https://api.fish.audio"
        const val DEFAULT_MODEL = "s3-pro-free"
        private const val FORMAT_MP3 = "mp3"
        private const val MAX_CONCURRENCY = 4
        private const val MAX_RETRIES = 2
        private const val BASE_BACKOFF_MS = 500L
        private const val MAX_BACKOFF_MS = 8_000L
        private const val MAX_VOICE_OFFSET = 1_000
        private const val PAGE_SIZE = 100
        private const val MAX_SAFE_CODE_LENGTH = 120
        private const val HEADER_FISH_ERROR_CODE = "x-fish-error-code"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val FISH_CONCURRENCY = Semaphore(MAX_CONCURRENCY, true)

        /** 归一到 `https://api.fish.audio`：去尾斜杠、去重复 `/v1`。 */
        internal fun fishNormalizedBase(baseUrl: String): String {
            var base = baseUrl.trim().ifBlank { DEFAULT_BASE_URL }.trimEnd('/')
            while (base.endsWith("/v1")) base = base.removeSuffix("/v1").trimEnd('/')
            return base
        }

        internal fun fishTtsEndpoint(base: String): String = "${fishNormalizedBase(base)}/v1/tts"

        internal fun fishModelUrl(
            base: String,
            pageSize: Int = PAGE_SIZE,
            pageNumber: Int = 1,
            title: String = "",
            language: String = "",
            tag: String = "",
            self: Boolean = false,
            sortBy: String = "",
        ): HttpUrl {
            val builder = (fishNormalizedBase(base) + "/v1/model").toHttpUrlOrNull()
                ?.newBuilder()
                ?: error("Fish Audio 服务地址无效")
            builder.addQueryParameter("page_size", pageSize.coerceIn(1, 100).toString())
            builder.addQueryParameter("page_number", pageNumber.coerceAtLeast(1).toString())
            if (title.isNotBlank()) builder.addQueryParameter("title", title)
            if (language.isNotBlank()) builder.addQueryParameter("language", language)
            if (tag.isNotBlank()) builder.addQueryParameter("tag", tag)
            if (self) builder.addQueryParameter("self", "true")
            if (sortBy.isNotBlank()) builder.addQueryParameter("sort_by", sortBy)
            return builder.build()
        }
    }
}

/**
 * 请求体构造（纯函数，供单测直接断言）。
 *
 * 关键：`s3-pro-free` 绝不能带 `prosody` / `speed` / `volume`；这里对任何模型都不写这三个字段，
 * 也就是硬忽略 [CloudTtsSynthesisRequest.speed] / [CloudTtsSynthesisRequest.volume]。
 */
internal fun fishRequestBody(
    engine: CloudTtsEngine,
    request: CloudTtsSynthesisRequest,
): JSONObject {
    val speakable = fishSpeakableText(request.text)
    val emotionTag = fishEmotionTag(request.style)
    return JSONObject().apply {
        put("text", emotionTag + speakable)
        request.voiceId.trim().takeIf(String::isNotEmpty)?.let { put("reference_id", it) }
        put("format", fishFormat(request.format))
        put("mp3_bitrate", 128)
        put("latency", "balanced")
        request.locale.trim().takeIf(String::isNotEmpty)?.let { put("language", it) }
        put("normalize", true)
    }
}

/** 剥离 `[方括号]` 标签后返回可朗读文本；为空/纯标点/超长则本地硬抛错（防 400 盲发）。 */
internal fun fishSpeakableText(raw: String): String {
    val stripped = BRACKET_TAG_REGEX.replace(raw, " ").trim()
    if (stripped.none { it.isLetterOrDigit() }) {
        throw FishAudioException(
            FishAudioErrorKind.BadRequest,
            "Fish Audio 朗读文本为空或只有标点：本地已跳过，避免发出无效请求（400）。",
        )
    }
    if (stripped.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
        throw FishAudioException(
            FishAudioErrorKind.BadRequest,
            "Fish Audio 单句文本超过 65536 字节，已拒绝发送，请缩短该段后重试。",
        )
    }
    return stripped
}

/** 只把白名单内的情绪方括号标签内联进文本；其它（含用户自定义 style）一律不注入。 */
internal fun fishEmotionTag(style: String): String {
    val trimmed = style.trim()
    return if (trimmed.isNotEmpty() && trimmed in CloudTtsEmotionMapper.FISH_AUDIO_TAGS) trimmed else ""
}

private fun fishFormat(format: String): String {
    val normalized = format.trim().lowercase()
    return if (normalized in SUPPORTED_FORMATS_FISH) normalized else "mp3"
}

private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]*\\]")
private val SUPPORTED_FORMATS_FISH = setOf("mp3", "wav", "opus", "pcm")
private const val MAX_TEXT_BYTES = 65_536

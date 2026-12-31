package io.legado.app.help.readaloud.playback

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.utils.GSON
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Fish Audio `/model` 列表查询参数。 */
internal data class FishAudioVoiceQuery(
    val pageSize: Int = FishAudioCloudTtsProvider.DEFAULT_PAGE_SIZE,
    val pageNumber: Int = 1,
    val title: String = "",
    val language: String = "",
    val tag: String = "",
    val self: Boolean = false,
    val sortBy: String = "",
)

/** Fish Audio `/model` 单页结果；`offset = (pageNumber - 1) * pageSize`（Long 防溢出）。 */
internal data class FishAudioVoicePage(
    val voices: List<CloudTtsVoiceDescriptor>,
    val hasMore: Boolean,
    val pageSize: Int,
    val pageNumber: Int,
) {
    val offset: Long get() = (pageNumber.toLong() - 1L) * pageSize.toLong()
}

/**
 * Fish Audio 原生云 TTS（S3-Pro）。
 *
 * 硬约束：
 * - 模型严格白名单：仅允许 `s3-pro-free` / `s3-pro`，其他值（含空白、拼写错误）本地直接拒绝且零网络请求；
 *   请求头 `model` 显式设置，否则 Fish 可能静默回退付费模型；
 * - 绝不对 `s3-pro-free` 发送 `prosody` / `speed` / `volume`（服务端会 400）；
 * - 供应商级并发上限 [MAX_CONCURRENCY]（免费层 5 路）；429/500/502/503/504 与瞬态网络错指数退避重试（最多 2 次）；
 * - 日志与异常提示严禁出现明文 API Key 或用户正文；错误响应原文只用于分类，不回显。
 */
internal class FishAudioCloudTtsProvider(
    httpClient: OkHttpClient = fishAudioHttpClient,
) : CloudTtsProvider {
    /**
     * OkHttp 5.5 会在收到 `503 + Retry-After: 0` 时自行重发一次请求，绕过本类的重试上限；
     * 网络拦截器先把该头转到内部字段并移除，由本类统一按退避策略控制最多 2 次重试。
     * 同时关闭连接失败自动重试，避免瞬态网络错误出现未计入退避的隐藏重试。
     */
    private val httpClient: OkHttpClient = httpClient.newBuilder()
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val retryAfter = response.header("Retry-After")
            if (response.code == 503 && retryAfter != null) {
                response.newBuilder()
                    .removeHeader("Retry-After")
                    .header(INTERNAL_RETRY_AFTER_HEADER, retryAfter)
                    .build()
            } else {
                response
            }
        }
        .build()
    override val type = CloudTtsProviderType.FishAudio

    override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> =
        fetchVoices(engine, FishAudioVoiceQuery())

    /** 带筛选参数的分页查询入口；按 `(page - 1) * page_size` 推进，并硬停在 `max_offset=1000` 之前。 */
    internal fun fetchVoices(
        engine: CloudTtsEngine,
        query: FishAudioVoiceQuery,
    ): List<CloudTtsVoiceDescriptor> {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        if (query.pageNumber < 1 || query.pageSize < 1) return emptyList()
        val normalized = query.copy(pageSize = query.pageSize.coerceAtMost(MAX_PAGE_SIZE))
        val voices = mutableListOf<CloudTtsVoiceDescriptor>()
        var page = normalized.pageNumber
        while (true) {
            val offset = (page.toLong() - 1L) * normalized.pageSize.toLong()
            if (offset >= MAX_VOICE_OFFSET.toLong()) break
            val result = fetchVoicePage(engine, normalized.copy(pageNumber = page))
            voices += result.voices
            if (!result.hasMore) break
            // 下一页起始 offset = page * pageSize；必须严格小于 max_offset=1000 才发请求。
            if (page.toLong() * normalized.pageSize.toLong() >= MAX_VOICE_OFFSET.toLong()) break
            page++
        }
        return voices
    }

    /** 单页查询（暴露全部筛选参数，供调用方分页或单测）；越界/非法页在发送前直接返回空页。 */
    internal fun fetchVoicePage(
        engine: CloudTtsEngine,
        query: FishAudioVoiceQuery = FishAudioVoiceQuery(),
    ): FishAudioVoicePage {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        if (query.pageNumber < 1 || query.pageSize < 1) {
            return FishAudioVoicePage(
                voices = emptyList(),
                hasMore = false,
                pageSize = query.pageSize,
                pageNumber = query.pageNumber,
            )
        }
        val pageSize = query.pageSize.coerceAtMost(MAX_PAGE_SIZE)
        val pageNumber = query.pageNumber
        val offset = (pageNumber.toLong() - 1L) * pageSize.toLong()
        if (offset >= MAX_VOICE_OFFSET.toLong()) {
            return FishAudioVoicePage(
                voices = emptyList(),
                hasMore = false,
                pageSize = pageSize,
                pageNumber = pageNumber,
            )
        }
        val page = fetchModelPage(
            apiKey = engine.apiKey,
            url = fishModelUrl(
                engine.baseUrl,
                query.copy(pageSize = pageSize, pageNumber = pageNumber),
            ),
            pageSize = pageSize,
            pageNumber = pageNumber,
        )
        return FishAudioVoicePage(
            voices = page.items.mapNotNull { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseVoice)
            },
            hasMore = page.hasMore && offset + pageSize.toLong() < MAX_VOICE_OFFSET.toLong(),
            pageSize = pageSize,
            pageNumber = pageNumber,
        )
    }

    /**
     * 可取消的异步单页查询（与 [fetchVoicePage] 同参数校验、同错误分类、同偏移截断）：
     * 在 IO 线程发起请求，协程取消时直接取消底层 OkHttp Call，供在线音色浏览器使用。
     */
    internal suspend fun fetchVoicePageAsync(
        engine: CloudTtsEngine,
        query: FishAudioVoiceQuery = FishAudioVoiceQuery(),
    ): FishAudioVoicePage = withContext(Dispatchers.IO) {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        if (query.pageNumber < 1 || query.pageSize < 1) {
            return@withContext FishAudioVoicePage(
                voices = emptyList(),
                hasMore = false,
                pageSize = query.pageSize,
                pageNumber = query.pageNumber,
            )
        }
        val pageSize = query.pageSize.coerceAtMost(MAX_PAGE_SIZE)
        val pageNumber = query.pageNumber
        val offset = (pageNumber.toLong() - 1L) * pageSize.toLong()
        if (offset >= MAX_VOICE_OFFSET.toLong()) {
            return@withContext FishAudioVoicePage(
                voices = emptyList(),
                hasMore = false,
                pageSize = pageSize,
                pageNumber = pageNumber,
            )
        }
        val page = fetchModelPageAsync(
            apiKey = engine.apiKey,
            url = fishModelUrl(
                engine.baseUrl,
                query.copy(pageSize = pageSize, pageNumber = pageNumber),
            ),
            pageSize = pageSize,
            pageNumber = pageNumber,
        )
        FishAudioVoicePage(
            voices = page.items.mapNotNull { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseVoice)
            },
            hasMore = page.hasMore && offset + pageSize.toLong() < MAX_VOICE_OFFSET.toLong(),
            pageSize = pageSize,
            pageNumber = pageNumber,
        )
    }

    override fun synthesize(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio = runBlocking(Dispatchers.IO) { synthesizeAsync(engine, request) }

    override suspend fun synthesizeAsync(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio = withContext(Dispatchers.IO) {
        require(engine.apiKey.isNotBlank()) { "Fish Audio API Key 不能为空" }
        val model = engine.model.trim()
        if (model !in CloudTtsFishAudio.ALLOWED_MODELS) {
            throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 模型不被允许：只能是 s3-pro-free（免费）或 s3-pro（付费），" +
                    "已拒绝发送以免静默按付费模型计费。",
            )
        }
        val body = fishRequestBody(request)
        val format = body.stringOrNull("format") ?: FORMAT_MP3
        val endpoint = fishTtsUrl(engine.baseUrl)
        val httpRequest = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${engine.apiKey}")
            .header("Content-Type", "application/json")
            .header("model", model)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        FISH_SEMAPHORE.withPermit<CloudTtsAudio> {
            var attempt = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val call = httpClient.newCall(httpRequest)
                val outcome = try {
                    awaitCall(call) { response -> parseCallOutcome(response) }
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (attempt < MAX_RETRIES) {
                        delay(backoffMillis(attempt))
                        attempt++
                        continue
                    }
                    throw FishAudioError.network()
                }
                when (outcome) {
                    is CallOutcome.Success -> {
                        if (outcome.bytes.isEmpty()) {
                            throw FishAudioException(
                                FishAudioErrorKind.BadRequest,
                                "Fish Audio 返回了空音频（HTTP 200）：请稍后重试。",
                            )
                        }
                        return@withPermit CloudTtsAudio(outcome.bytes, format)
                    }

                    is CallOutcome.HttpError -> {
                        val retryable = outcome.status in RETRYABLE_STATUSES
                        if (retryable && attempt < MAX_RETRIES) {
                            val retryAfterMs = parseRetryAfterMillis(
                                outcome.retryAfterHeader,
                                System.currentTimeMillis(),
                            )
                            if (retryAfterMs != null && retryAfterMs > MAX_RETRY_AFTER_MS) {
                                // 等待时间超过上限：直接报错，绝不提前重发。
                                throw classifyOutcome(outcome)
                            }
                            val waitMs = retryAfterMs ?: backoffMillis(attempt)
                            if (waitMs > 0L) delay(waitMs)
                            attempt++
                            continue
                        }
                        throw classifyOutcome(outcome)
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    private fun classifyOutcome(outcome: CallOutcome.HttpError): FishAudioException =
        FishAudioError.classify(
            httpStatus = outcome.status,
            fishCode = outcome.fishErrorCode,
            jsonCode = outcome.payload.code,
            reason = outcome.payload.reason,
        )

    /** 用 OkHttp 的异步回调拿到响应并在回调线程读完 body；协程取消时直接 `call.cancel()` 关闭连接。 */
    private suspend fun <T> awaitCall(call: Call, parse: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use(parse)
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.success(result))
                        } else {
                            response.close()
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(error))
                        }
                    }
                }
            })
        }

    private fun parseCallOutcome(response: Response): CallOutcome {
        val status = response.code
        if (response.isSuccessful) {
            return CallOutcome.Success(response.body.bytes())
        }
        val payload = parseFishErrorPayload(response.body.string())
        return CallOutcome.HttpError(
            status = status,
            fishErrorCode = response.header(HEADER_FISH_ERROR_CODE),
            retryAfterHeader = response.header(INTERNAL_RETRY_AFTER_HEADER)
                ?: response.header("Retry-After"),
            payload = payload,
        )
    }

    private fun fetchModelPage(
        apiKey: String,
        url: HttpUrl,
        pageSize: Int,
        pageNumber: Int,
    ): FishModelPage {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .get()
            .build()
        return httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) {
                val payload = parseFishErrorPayload(body)
                throw FishAudioError.classify(
                    httpStatus = response.code,
                    fishCode = response.header(HEADER_FISH_ERROR_CODE),
                    jsonCode = payload.code,
                    reason = payload.reason,
                )
            }
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 音色列表格式异常（HTTP ${response.code}）：请稍后重试。",
                )
            FishModelPage(
                items = json.get("items").arrayOrEmpty().toList(),
                hasMore = json.boolOrNull("has_more") ?: false,
                pageSize = pageSize,
                pageNumber = pageNumber,
            )
        }
    }

    private suspend fun fetchModelPageAsync(
        apiKey: String,
        url: HttpUrl,
        pageSize: Int,
        pageNumber: Int,
    ): FishModelPage {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .get()
            .build()
        val call = httpClient.newCall(request)
        return try {
            awaitCall(call) { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    val payload = parseFishErrorPayload(body)
                    throw FishAudioError.classify(
                        httpStatus = response.code,
                        fishCode = response.header(HEADER_FISH_ERROR_CODE),
                        jsonCode = payload.code,
                        reason = payload.reason,
                    )
                }
                val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                    ?: throw FishAudioException(
                        FishAudioErrorKind.BadRequest,
                        "Fish Audio 音色列表格式异常（HTTP ${response.code}）：请稍后重试。",
                    )
                FishModelPage(
                    items = json.get("items").arrayOrEmpty().toList(),
                    hasMore = json.boolOrNull("has_more") ?: false,
                    pageSize = pageSize,
                    pageNumber = pageNumber,
                )
            }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw FishAudioError.network()
        }
    }

    private fun parseVoice(item: JsonObject): CloudTtsVoiceDescriptor {
        val id = item.stringOrNull("_id")?.takeIf(String::isNotBlank)
            ?: item.stringOrNull("id").orEmpty()
        val title = item.stringOrNull("title").orEmpty()
        val description = item.stringOrNull("description").orEmpty()
        val tags = item.get("tags").arrayOrEmpty().mapNotNull { element ->
            element.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                ?.takeIf(String::isNotBlank)
        }
        val sampleAudioUrl = item.get("samples").arrayOrEmpty()
            .firstOrNull { it.isJsonObject }
            ?.asJsonObject
            ?.stringOrNull("audio")
            ?.takeIf(String::isNotBlank)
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
            styles = CloudTtsFishAudio.EMOTION_TAGS.sorted(),
            sampleAudioUrl = sampleAudioUrl,
            traitsJson = GSON.toJson(config),
        )
    }

    private sealed interface CallOutcome {
        data class Success(val bytes: ByteArray) : CallOutcome
        data class HttpError(
            val status: Int,
            val fishErrorCode: String?,
            val retryAfterHeader: String?,
            val payload: FishErrorPayload,
        ) : CallOutcome
    }

    private data class FishErrorPayload(val code: String?, val reason: String?)

    private data class FishModelPage(
        val items: List<com.google.gson.JsonElement>,
        val hasMore: Boolean,
        val pageSize: Int,
        val pageNumber: Int,
    )

    private fun parseFishErrorPayload(body: String): FishErrorPayload {
        if (body.isBlank()) return FishErrorPayload(null, null)
        return runCatching {
            val json = JsonParser.parseString(body).asJsonObject
            FishErrorPayload(
                code = json.stringOrNull("code"),
                reason = json.stringOrNull("reason"),
            )
        }.getOrDefault(FishErrorPayload(null, null))
    }

    internal companion object {
        const val DEFAULT_BASE_URL = CloudTtsFishAudio.DEFAULT_BASE_URL
        const val DEFAULT_MODEL = CloudTtsFishAudio.FREE_MODEL
        const val DEFAULT_PAGE_SIZE = 100
        const val MAX_PAGE_SIZE = 100
        const val MAX_VOICE_OFFSET = 1_000
        const val MAX_RETRIES = 2
        const val MAX_RETRY_AFTER_MS = 30_000L
        const val MAX_TEXT_BYTES = 65_536

        private const val FORMAT_MP3 = "mp3"
        private const val MAX_CONCURRENCY = 4
        private const val BASE_BACKOFF_MS = 500L
        private const val MAX_BACKOFF_MS = 8_000L
        private const val HEADER_FISH_ERROR_CODE = "x-fish-error-code"
        private const val INTERNAL_RETRY_AFTER_HEADER = "X-Fish-Internal-Retry-After"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val FISH_SEMAPHORE = Semaphore(MAX_CONCURRENCY)
        private val RETRYABLE_STATUSES = setOf(429, 500, 502, 503, 504)

        private fun backoffMillis(attempt: Int): Long =
            (BASE_BACKOFF_MS shl attempt).coerceAtMost(MAX_BACKOFF_MS)

        /** 支持秒数与 HTTP 日期两种 `Retry-After`；非法值返回 null。 */
        internal fun parseRetryAfterMillis(value: String?, nowMillis: Long): Long? {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            trimmed.toLongOrNull()?.let { seconds ->
                if (seconds < 0L) return null
                if (seconds == 0L) return 0L
                if (seconds > MAX_RETRY_AFTER_MS / 1000L) return Long.MAX_VALUE
                return seconds * 1000L
            }
            val millis = runCatching {
                ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull() ?: return null
            return (millis - nowMillis).coerceAtLeast(0L)
        }

        /**
         * 结构化解析并校验 baseUrl：拒绝 userinfo/query/fragment，生产强制 HTTPS
         * （仅 localhost/127.0.0.1/::1 允许 HTTP 供本地环回与单测）。
         */
        internal fun fishBaseUrl(baseUrl: String): HttpUrl {
            val raw = baseUrl.trim().ifBlank { CloudTtsFishAudio.DEFAULT_BASE_URL }
            val parsed = raw.toHttpUrlOrNull() ?: throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 服务地址无效：请填写 https://api.fish.audio 这样的完整地址。",
            )
            val scheme = parsed.scheme.lowercase()
            val host = parsed.host.lowercase().removeSurrounding("[", "]")
            val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
            if (scheme != "https" && !(scheme == "http" && loopback)) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 服务地址必须使用 HTTPS（仅本机环回地址允许 HTTP）。",
                )
            }
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 服务地址不允许包含账号密码。",
                )
            }
            if (parsed.query != null || parsed.fragment != null) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 服务地址不允许包含查询参数或锚点。",
                )
            }
            var path = parsed.encodedPath.trimEnd('/')
            while (path.endsWith("/v1")) path = path.removeSuffix("/v1").trimEnd('/')
            if (path.isEmpty()) path = "/"
            return parsed.newBuilder().encodedPath(path).build()
        }

        internal fun fishTtsUrl(baseUrl: String): HttpUrl =
            fishBaseUrl(baseUrl).newBuilder().addPathSegments("v1/tts").build()

        internal fun fishModelUrl(
            baseUrl: String,
            query: FishAudioVoiceQuery = FishAudioVoiceQuery(),
        ): HttpUrl {
            val builder = fishBaseUrl(baseUrl).newBuilder().addPathSegments("model")
            builder.addQueryParameter("page_size", query.pageSize.coerceIn(1, MAX_PAGE_SIZE).toString())
            builder.addQueryParameter("page_number", query.pageNumber.coerceAtLeast(1).toString())
            if (query.title.isNotBlank()) builder.addQueryParameter("title", query.title)
            if (query.language.isNotBlank()) builder.addQueryParameter("language", query.language)
            if (query.tag.isNotBlank()) builder.addQueryParameter("tag", query.tag)
            if (query.self) builder.addQueryParameter("self", "true")
            if (query.sortBy.isNotBlank()) builder.addQueryParameter("sort_by", query.sortBy)
            return builder.build()
        }
    }
}

/**
 * 请求体构造（纯函数，供单测直接断言）。
 *
 * 关键：任何模型都不写 `prosody` / `speed` / `volume`，即硬忽略 `request.speed` / `request.volume`；
 * UTF-8 字节上限按拼接情绪标签后的最终 `text` 计算。
 */
internal fun fishRequestBody(request: CloudTtsSynthesisRequest): JsonObject {
    val speakable = fishSpeakableText(request.text)
    val emotionTag = fishEmotionTag(request.style)
    val finalText = emotionTag + speakable
    if (finalText.toByteArray(Charsets.UTF_8).size > FishAudioCloudTtsProvider.MAX_TEXT_BYTES) {
        throw FishAudioException(
            FishAudioErrorKind.BadRequest,
            "Fish Audio 单句文本（含情绪标签）超过 65536 字节，已拒绝发送，请缩短该段后重试。",
        )
    }
    return JsonObject().apply {
        addProperty("text", finalText)
        request.voiceId.trim().takeIf(String::isNotEmpty)?.let { addProperty("reference_id", it) }
        addProperty("format", fishFormat(request.format))
        addProperty("mp3_bitrate", 128)
        addProperty("latency", "balanced")
        request.locale.trim().takeIf(String::isNotEmpty)?.let { addProperty("language", it) }
        addProperty("normalize", true)
    }
}

/** 剥离所有 `[方括号]` 标签后返回可朗读文本；为空/纯标点返回 null（调用方转为无声跳过）。 */
internal fun fishSpeakableTextOrNull(raw: String): String? {
    val stripped = BRACKET_TAG_REGEX.replace(raw, " ").trim()
    return stripped.takeIf { value -> value.any(Char::isLetterOrDigit) }
}

/** 仅用于直接调用 provider 的防御性检查；空/纯标点文本在朗读链路里会先被跳过。 */
internal fun fishSpeakableText(raw: String): String =
    fishSpeakableTextOrNull(raw) ?: throw FishAudioException(
        FishAudioErrorKind.BadRequest,
        "Fish Audio 朗读文本为空或只有标点：本地已跳过，避免发出无效请求（400）。",
    )

/** 只把白名单内的情绪方括号标签内联进文本；其它（含用户自定义 style）一律不注入。 */
internal fun fishEmotionTag(style: String): String {
    val trimmed = style.trim()
    return if (trimmed.isNotEmpty() && trimmed in CloudTtsFishAudio.EMOTION_TAGS) trimmed else ""
}

private fun fishFormat(format: String): String {
    val normalized = format.trim().lowercase()
    return if (normalized in SUPPORTED_FORMATS_FISH) normalized else "mp3"
}

private fun JsonObject.stringOrNull(name: String): String? {
    val element = get(name) ?: return null
    if (!element.isJsonPrimitive) return null
    val primitive = element.asJsonPrimitive
    return if (primitive.isString) primitive.asString else null
}

private fun JsonObject.boolOrNull(name: String): Boolean? {
    val element = get(name) ?: return null
    if (!element.isJsonPrimitive) return null
    val primitive = element.asJsonPrimitive
    return if (primitive.isBoolean) primitive.asBoolean else null
}

private fun com.google.gson.JsonElement?.arrayOrEmpty(): JsonArray =
    this?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()

private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]*\\]")
private val SUPPORTED_FORMATS_FISH = setOf("mp3", "wav", "opus", "pcm")

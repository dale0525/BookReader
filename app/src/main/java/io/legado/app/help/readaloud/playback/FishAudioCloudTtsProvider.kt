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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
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
 * Fish Audio 对话式 SSE 流式网关（OpenAI `/v1/chat/completions` 兼容协议）。
 *
 * 硬约束：
 * - 合成必须显式填写网关地址（Base URL），绝不静默回落到 `api.fish.audio`；模型名解封为任意非空自定义名；
 * - 请求只发送 `model` / `messages` / `modalities` / `audio` / `stream`，绝不发送 `prosody` / `speed` / `volume`；
 * - 供应商级并发上限走 [DynamicConcurrencyLimiter]（默认 [DEFAULT_CONCURRENCY]，可由设置动态调整 1..16），
 *   仅对 [RETRYABLE_STATUSES] 做最多 [MAX_RETRIES] 次克制重试；
 * - `/model` 公共音色查询固定匿名访问，忽略 `engine.apiKey` / `engine.baseUrl`，绝不携带 Authorization；
 * - 日志与异常提示严禁出现明文 API Key、用户正文或响应体原文。
 */
internal class FishAudioCloudTtsProvider(
    httpClient: OkHttpClient = fishAudioHttpClient,
    private val publicModelBaseUrl: String = CloudTtsFishAudio.PUBLIC_MODEL_BASE_URL,
    private val modelHttpClient: OkHttpClient = publicModelHttpClient,
) : CloudTtsProvider {
    /**
     * OkHttp 5.5 会在收到 `503 + Retry-After: 0` 时自行重发一次请求，绕过本类的重试上限；
     * 网络拦截器先把该头转到内部字段并移除，由本类统一按退避策略控制重试次数。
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
            url = fishModelUrl(
                publicModelBaseUrl,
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
     * 在 IO 线程发起匿名请求，协程取消时直接取消底层 OkHttp Call，供在线音色浏览器使用。
     */
    internal suspend fun fetchVoicePageAsync(
        engine: CloudTtsEngine,
        query: FishAudioVoiceQuery = FishAudioVoiceQuery(),
    ): FishAudioVoicePage = withContext(Dispatchers.IO) {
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
            url = fishModelUrl(
                publicModelBaseUrl,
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
        if (model.isEmpty()) {
            throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 模型不能为空：请填写网关支持的模型名（如 fishaudio/s3-pro-free）。",
            )
        }
        val endpoint = fishChatCompletionsUrl(engine.baseUrl)
        val body = fishRequestBody(request, model)
        val format = fishFormat(request.format)
        val httpRequest = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${engine.apiKey}")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream, application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        FISH_LIMITER.withPermit {
            var attempt = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val call = httpClient.newCall(httpRequest)
                val outcome = try {
                    withCancellableResponse(call) { response, isCancelled ->
                        parseSynthesisResponse(response, isCancelled)
                    }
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
                        return@withPermit CloudTtsAudio(validateAudio(outcome.bytes), format)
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

    /**
     * 异步发起请求并在 OkHttp 回调线程读取响应；协程取消时立即 `call.cancel()` + `response.close()`，
     * 阻塞读随之中断并清理未完成输出。`block` 的第二个参数用于在读取循环里快速感知取消。
     */
    private suspend fun <T> withCancellableResponse(
        call: Call,
        block: (Response, () -> Boolean) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val responseRef = AtomicReference<Response?>(null)
        continuation.invokeOnCancellation {
            call.cancel()
            responseRef.getAndSet(null)?.let { response -> runCatching { response.close() } }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                responseRef.set(response)
                try {
                    val result = response.use { activeResponse ->
                        block(activeResponse) { continuation.isCancelled }
                    }
                    if (continuation.isActive) continuation.resumeWith(Result.success(result))
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                } finally {
                    responseRef.set(null)
                }
            }
        })
    }

    private fun parseSynthesisResponse(
        response: Response,
        isCancelled: () -> Boolean,
    ): CallOutcome {
        if (!response.isSuccessful) {
            val payload = parseFishErrorPayload(response.body.string())
            return CallOutcome.HttpError(
                status = response.code,
                fishErrorCode = response.header(HEADER_FISH_ERROR_CODE),
                retryAfterHeader = response.header(INTERNAL_RETRY_AFTER_HEADER)
                    ?: response.header("Retry-After"),
                payload = payload,
            )
        }
        val contentType = response.header("Content-Type").orEmpty().lowercase()
        val bytes = when {
            contentType.contains("text/event-stream") -> parseSseAudio(response, isCancelled)
            contentType.contains("application/json") -> parseJsonAudio(response)
            else -> response.body.bytes()
        }
        return CallOutcome.Success(bytes)
    }

    private fun parseSseAudio(response: Response, isCancelled: () -> Boolean = { false }): ByteArray {
        val output = ByteArrayOutputStream()
        val decoder = IncrementalBase64Decoder(output)
        val source = response.body.source()
        var sawDone = false
        var sawFinishReason = false
        while (true) {
            if (isCancelled()) throw CancellationException("Fish Audio SSE cancelled")
            val rawLine = source.readUtf8Line() ?: break
            if (isCancelled()) throw CancellationException("Fish Audio SSE cancelled")
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(":")) continue
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty()) continue
            if (payload == "[DONE]") {
                sawDone = true
                break
            }
            val frame = runCatching { JsonParser.parseString(payload) }
                .getOrNull()
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?: throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 流式响应帧不是有效 JSON。",
                )
            if (frame.has("error") && !frame.get("error").isJsonNull) {
                throw streamError(frame)
            }
            if (frame.hasFinishReason()) sawFinishReason = true
            val audioData = frame.deltaAudioData()
            if (!audioData.isNullOrEmpty()) decoder.feed(audioData)
        }
        if (isCancelled()) throw CancellationException("Fish Audio SSE cancelled")
        if (!sawDone && !sawFinishReason) {
            throw FishAudioException(
                FishAudioErrorKind.ServiceUnavailable,
                "Fish Audio 流式响应提前中断：未收到结束标记，请稍后重试。",
            )
        }
        decoder.finish()
        return output.toByteArray()
    }

    private fun parseJsonAudio(response: Response): ByteArray {
        val text = response.body.string()
        val root = runCatching { JsonParser.parseString(text) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 返回的 JSON 格式异常：请稍后重试。",
            )
        if (root.has("error") && !root.get("error").isJsonNull) throw streamError(root)
        val data = root.firstChoiceMessageAudio()?.dataOrNull()
        if (data.isNullOrBlank()) {
            throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 返回中没有音频数据：请检查网关是否支持 audio 输出。",
            )
        }
        val compact = data.filterNot(Char::isWhitespace)
        return try {
            Base64.getDecoder().decode(compact)
        } catch (error: IllegalArgumentException) {
            throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 返回的音频 Base64 数据无效。",
            )
        }
    }

    private fun streamError(frame: JsonObject): FishAudioException {
        val errorElement = frame.get("error")
        val errorObject = errorElement?.takeIf { it.isJsonObject }?.asJsonObject
        val status = errorObject?.intOrNull("status")
            ?: errorObject?.intOrNull("http_status")
            ?: 0
        val code = errorObject?.stringOrNull("code")
            ?: errorObject?.stringOrNull("type")
            ?: errorElement?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        val reason = errorObject?.stringOrNull("message")
            ?: errorElement?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        return FishAudioError.classify(
            httpStatus = status,
            jsonCode = code,
            reason = reason,
        )
    }

    private fun validateAudio(bytes: ByteArray): ByteArray {
        if (bytes.size < MIN_AUDIO_BYTES) {
            throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 返回了空音频或音频过短（HTTP 200）：请稍后重试。",
            )
        }
        if (!isValidMp3Audio(bytes)) {
            throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "Fish Audio 返回的内容不是有效 MP3 音频（疑似错误文本），请检查网关配置后重试。",
            )
        }
        return bytes
    }

    private fun fetchModelPage(
        url: HttpUrl,
        pageSize: Int,
        pageNumber: Int,
    ): FishModelPage {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        return modelHttpClient.newCall(request).execute().use { response ->
            parseModelPageResponse(response, pageSize, pageNumber)
        }
    }

    private suspend fun fetchModelPageAsync(
        url: HttpUrl,
        pageSize: Int,
        pageNumber: Int,
    ): FishModelPage {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        val call = modelHttpClient.newCall(request)
        return try {
            withCancellableResponse(call) { response, _ ->
                parseModelPageResponse(response, pageSize, pageNumber)
            }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw FishAudioError.network()
        }
    }

    private fun parseModelPageResponse(
        response: Response,
        pageSize: Int,
        pageNumber: Int,
    ): FishModelPage {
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
        return FishModelPage(
            items = json.get("items").arrayOrEmpty().toList(),
            hasMore = json.boolOrNull("has_more") ?: false,
            pageSize = pageSize,
            pageNumber = pageNumber,
        )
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

    private class IncrementalBase64Decoder(
        private val output: ByteArrayOutputStream,
    ) {
        private val pending = StringBuilder()
        private val decoder = Base64.getDecoder()

        fun feed(fragment: String) {
            for (char in fragment) {
                if (!char.isWhitespace()) pending.append(char)
            }
            val decodableLength = (pending.length / 4) * 4
            if (decodableLength > 0) {
                decodeChunk(pending.substring(0, decodableLength))
                pending.delete(0, decodableLength)
            }
        }

        fun finish() {
            if (pending.isEmpty()) return
            val tail = pending.toString()
            pending.clear()
            val padded = when (tail.length % 4) {
                0 -> tail
                2 -> "$tail=="
                3 -> "$tail="
                else -> throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 流式音频 Base64 数据无效。",
                )
            }
            decodeChunk(padded)
        }

        private fun decodeChunk(chunk: String) {
            try {
                output.write(decoder.decode(chunk))
            } catch (error: IllegalArgumentException) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 流式音频 Base64 数据无效。",
                )
            }
        }
    }

    internal companion object {
        const val DEFAULT_BASE_URL = CloudTtsFishAudio.DEFAULT_BASE_URL
        const val DEFAULT_MODEL = CloudTtsFishAudio.FREE_MODEL
        const val DEFAULT_PAGE_SIZE = 100
        const val MAX_PAGE_SIZE = 100
        const val MAX_VOICE_OFFSET = 1_000
        const val MAX_RETRIES = 1
        const val MIN_CONCURRENCY = DynamicConcurrencyLimiter.MIN_LIMIT
        const val MAX_CONCURRENCY = DynamicConcurrencyLimiter.MAX_LIMIT
        const val DEFAULT_CONCURRENCY = DynamicConcurrencyLimiter.DEFAULT_LIMIT
        const val MAX_RETRY_AFTER_MS = 30_000L
        const val MAX_TEXT_BYTES = 65_536

        private const val BASE_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val MIN_AUDIO_BYTES = 4
        private const val HEADER_FISH_ERROR_CODE = "x-fish-error-code"
        private const val INTERNAL_RETRY_AFTER_HEADER = "X-Fish-Internal-Retry-After"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val FISH_LIMITER = DynamicConcurrencyLimiter(DEFAULT_CONCURRENCY)

        /** 运行时更新 Fish Audio 合成并发上限（钳制 1..16），即时唤醒/约束排队请求。 */
        fun updateConcurrency(limit: Int) {
            FISH_LIMITER.setLimit(limit)
        }

        internal val currentConcurrency: Int
            get() = FISH_LIMITER.currentLimit
        internal val RETRYABLE_STATUSES = setOf(429, 502, 503, 504, 524)
        private val MANUAL_VOICE_ID_REGEX = Regex("^[0-9a-fA-F]{32}$")

        internal fun isValidManualVoiceId(raw: String): Boolean =
            MANUAL_VOICE_ID_REGEX.matches(raw.trim())

        /** 校验并返回 trim 后的 32 位十六进制音色 ID；非法时抛强类型 [FishAudioException]。 */
        internal fun validateManualVoiceId(raw: String): String {
            val trimmed = raw.trim()
            if (!MANUAL_VOICE_ID_REGEX.matches(trimmed)) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 音色 ID 必须是 32 位十六进制字符。",
                )
            }
            return trimmed
        }

        internal fun buildManualVoiceDescriptor(
            rawId: String,
            displayName: String? = null,
        ): CloudTtsVoiceDescriptor {
            val id = validateManualVoiceId(rawId)
            val name = displayName?.trim()?.takeIf(String::isNotEmpty) ?: id
            return CloudTtsVoiceDescriptor(
                id = id,
                displayName = name,
                styles = CloudTtsFishAudio.EMOTION_TAGS.sorted(),
            )
        }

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
         * 结构化解析并校验 baseUrl：循环剥离尾部 `/v1` 与 `/`，拒绝 userinfo/query/fragment，
         * 生产强制 HTTPS（仅 localhost/127.0.0.1/::1 允许 HTTP 供本地环回与单测）。
         */
        internal fun fishBaseUrl(baseUrl: String): HttpUrl {
            val raw = baseUrl.trim()
            if (raw.isEmpty()) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "请先填写网关地址（Base URL），例如 https://your-gateway.example.com/v1。",
                )
            }
            val parsed = raw.toHttpUrlOrNull() ?: throw FishAudioException(
                FishAudioErrorKind.BadRequest,
                "请先填写网关地址（Base URL）：地址无效，需要 https://... 这样的完整地址。",
            )
            val scheme = parsed.scheme.lowercase()
            val host = parsed.host.lowercase().removeSurrounding("[", "]")
            val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
            if (scheme != "https" && !(scheme == "http" && loopback)) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "请先填写网关地址（Base URL）：必须使用 HTTPS（仅本机环回地址允许 HTTP）。",
                )
            }
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 网关地址不允许包含账号密码。",
                )
            }
            if (parsed.query != null || parsed.fragment != null) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "Fish Audio 网关地址不允许包含查询参数或锚点。",
                )
            }
            var path = parsed.encodedPath
            while (true) {
                path = path.trimEnd('/')
                if (path.endsWith("/v1")) {
                    path = path.removeSuffix("/v1")
                } else {
                    break
                }
            }
            if (path.isEmpty()) path = "/"
            return parsed.newBuilder().encodedPath(path).build()
        }

        /** 合成端点必须显式填写网关地址；空白或非法时直接报错，绝不回落到公共地址。 */
        internal fun requireFishGatewayBaseUrl(raw: String): HttpUrl {
            if (raw.trim().isEmpty()) {
                throw FishAudioException(
                    FishAudioErrorKind.BadRequest,
                    "请先填写网关地址（Base URL），例如 https://your-gateway.example.com/v1。",
                )
            }
            return fishBaseUrl(raw)
        }

        internal fun fishChatCompletionsUrl(rawBaseUrl: String): HttpUrl =
            requireFishGatewayBaseUrl(rawBaseUrl).newBuilder()
                .addPathSegments("v1/chat/completions")
                .build()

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
            if (query.sortBy.isNotBlank()) builder.addQueryParameter("sort_by", query.sortBy)
            return builder.build()
        }
    }
}

/**
 * 请求体构造（纯函数，供单测直接断言）。
 *
 * 关键：任何模型都不写 `prosody` / `speed` / `volume`，即硬忽略 `request.speed` / `request.volume`；
 * 采用 OpenAI 对话式 `chat/completions` 协议，文本按最终 UTF-8 字节上限校验。
 */
internal fun fishRequestBody(
    request: CloudTtsSynthesisRequest,
    model: String = CloudTtsFishAudio.FREE_MODEL,
): JsonObject {
    val trimmedModel = model.trim()
    if (trimmedModel.isEmpty()) {
        throw FishAudioException(
            FishAudioErrorKind.BadRequest,
            "Fish Audio 模型不能为空：请填写网关支持的模型名（如 fishaudio/s3-pro-free）。",
        )
    }
    val speakable = fishSpeakableText(request.text)
    val emotionTag = fishEmotionTag(request.style)
    val finalText = when {
        emotionTag.isEmpty() -> speakable
        speakable.startsWith(emotionTag) -> speakable
        else -> emotionTag + speakable
    }
    if (finalText.toByteArray(Charsets.UTF_8).size > FishAudioCloudTtsProvider.MAX_TEXT_BYTES) {
        throw FishAudioException(
            FishAudioErrorKind.BadRequest,
            "Fish Audio 单句文本（含情绪标签）超过 65536 字节，已拒绝发送，请缩短该段后重试。",
        )
    }
    return JsonObject().apply {
        addProperty("model", trimmedModel)
        add("messages", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("role", "user")
                addProperty("content", finalText)
            })
        })
        add("modalities", JsonArray().apply {
            add("text")
            add("audio")
        })
        add("audio", JsonObject().apply {
            addProperty("format", fishFormat(request.format))
            request.voiceId.trim().takeIf(String::isNotEmpty)?.let { addProperty("voice", it) }
        })
        addProperty("stream", true)
    }
}

/** 仅剥离已知情绪标签后返回可朗读文本；为空/纯标点返回 null（调用方转为无声跳过），其它方括号原样透传。 */
internal fun fishSpeakableTextOrNull(raw: String): String? {
    var stripped = raw
    for (tag in CloudTtsFishAudio.EMOTION_TAGS) {
        stripped = stripped.replace(tag, " ")
    }
    val trimmed = stripped.trim()
    return trimmed.takeIf { value -> value.any(Char::isLetterOrDigit) }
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
    if (normalized.isEmpty() || normalized == FORMAT_MP3_FISH) return FORMAT_MP3_FISH
    throw FishAudioException(
        FishAudioErrorKind.BadRequest,
        "Fish Audio 仅支持 mp3 输出格式，已拒绝请求。",
    )
}

/** 严格校验 MP3：合法 ID3v2 标签后必须存在有效 MPEG 帧头，裸流则首字节起即是有效帧头。 */
internal fun isValidMp3Audio(bytes: ByteArray): Boolean {
    if (bytes.size < 4) return false
    if (!hasId3Header(bytes)) return isValidMpegFrameHeader(bytes, 0)
    if (bytes.size < 10) return false
    for (index in 6..9) {
        if ((bytes[index].toInt() and 0x80) != 0) return false
    }
    val tagSize = ((bytes[6].toInt() and 0x7F) shl 21) or
        ((bytes[7].toInt() and 0x7F) shl 14) or
        ((bytes[8].toInt() and 0x7F) shl 7) or
        (bytes[9].toInt() and 0x7F)
    val frameStart = 10 + tagSize
    if (frameStart < 0 || frameStart + 4 > bytes.size) return false
    for (index in frameStart..bytes.size - 4) {
        if (isValidMpegFrameHeader(bytes, index)) return true
    }
    return false
}

private fun isValidMpegFrameHeader(bytes: ByteArray, offset: Int): Boolean {
    if (offset < 0 || offset + 4 > bytes.size) return false
    val b0 = bytes[offset].toInt() and 0xFF
    val b1 = bytes[offset + 1].toInt() and 0xFF
    val b2 = bytes[offset + 2].toInt() and 0xFF
    if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return false
    val version = (b1 ushr 3) and 0x03
    val layer = (b1 ushr 1) and 0x03
    // MP3 只能是 Layer III（0b01），拒绝 Layer I/II 随机假帧头。
    if (version == 0b01 || layer != 0b01) return false
    val bitrateIndex = (b2 ushr 4) and 0x0F
    if (bitrateIndex == 0b0000 || bitrateIndex == 0b1111) return false
    val sampleRateIndex = (b2 ushr 2) and 0x03
    return sampleRateIndex != 0b11
}

private fun hasId3Header(bytes: ByteArray): Boolean =
    bytes.size >= 3 &&
        bytes[0] == 'I'.code.toByte() &&
        bytes[1] == 'D'.code.toByte() &&
        bytes[2] == '3'.code.toByte()

private fun JsonObject.hasFinishReason(): Boolean {
    val choices = get("choices")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
    val first = choices.firstOrNull { it.isJsonObject }?.asJsonObject ?: return false
    val reason = first.get("finish_reason") ?: return false
    return !reason.isJsonNull
}

private fun JsonObject.deltaAudioData(): String? {
    val choices = get("choices")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    val first = choices.firstOrNull { it.isJsonObject }?.asJsonObject ?: return null
    val delta = first.get("delta")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    return delta.get("audio")?.takeIf { it.isJsonObject }?.asJsonObject?.dataOrNull()
}

private fun JsonObject.firstChoiceMessageAudio(): JsonObject? {
    val choices = get("choices")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    val first = choices.firstOrNull { it.isJsonObject }?.asJsonObject ?: return null
    val message = first.get("message")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    return message.get("audio")?.takeIf { it.isJsonObject }?.asJsonObject
}

private fun JsonObject.dataOrNull(): String? {
    val element = get("data") ?: return null
    if (!element.isJsonPrimitive) return null
    val primitive = element.asJsonPrimitive
    return if (primitive.isString) primitive.asString else null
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

private fun JsonObject.intOrNull(name: String): Int? {
    val element = get(name) ?: return null
    if (!element.isJsonPrimitive) return null
    val primitive = element.asJsonPrimitive
    return if (primitive.isNumber) runCatching { primitive.asInt }.getOrNull() else null
}

private fun com.google.gson.JsonElement?.arrayOrEmpty(): JsonArray =
    this?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()

private const val FORMAT_MP3_FISH = "mp3"

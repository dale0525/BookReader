package io.legado.app.help.readaloud.playback

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.utils.GSON
import java.io.IOException
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 纯 JUnit 4（无 Robolectric / Koin），通过注入独立 OkHttpClient 与本地环回 HTTP 服务器测入口行为。 */
class FishAudioCloudTtsProviderTest {

    private data class Captured(
        val method: String,
        val uri: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private lateinit var server: HttpServer
    private val executor = Executors.newCachedThreadPool()
    private val captured = LinkedBlockingQueue<Captured>()
    private lateinit var httpClient: OkHttpClient
    private lateinit var provider: FishAudioCloudTtsProvider

    @Volatile
    private var responder: (HttpExchange) -> Unit = { exchange ->
        respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3))
    }

    @Before
    fun setUp() {
        captured.clear()
        httpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        provider = FishAudioCloudTtsProvider(httpClient)
        responder = { exchange -> respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3)) }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val snapshot = Captured(
                method = exchange.requestMethod,
                uri = exchange.requestURI.toString(),
                headers = exchange.requestHeaders.entries.associate {
                    it.key.lowercase() to it.value.first()
                },
                body = body,
            )
            captured.add(snapshot)
            runCatching { responder(exchange) }
                .onFailure { runCatching { exchange.close() } }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.stop(0) }
        executor.shutdownNow()
    }

    private fun engine(
        model: String = "s3-pro-free",
        baseUrl: String = "http://127.0.0.1:${server.address.port}",
        apiKey: String = "secret-key",
    ) = CloudTtsEngine(
        id = "fish-1",
        name = "Fish",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
    )

    private fun request(
        text: String = "你好",
        voiceId: String = "reference-1",
        locale: String = "zh",
        style: String = "",
        format: String = "mp3",
        speed: Float = 1f,
        volume: Float = 1f,
    ) = CloudTtsSynthesisRequest(
        text = text,
        voiceId = voiceId,
        locale = locale,
        style = style,
        format = format,
        speed = speed,
        volume = volume,
    )

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        contentType: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ) {
        exchange.responseHeaders.add("Content-Type", contentType)
        headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun json(value: String) = value.toByteArray(Charsets.UTF_8)

    private fun synthesizeSync(request: CloudTtsSynthesisRequest, engine: CloudTtsEngine = engine()) =
        runBlocking { provider.synthesizeAsync(engine, request) }

    @Test
    fun `sends locked model header exact tts path and never sends prosody speed or volume`() {
        val audio = synthesizeSync(request(speed = 2f, volume = 1.5f))

        assertArrayEquals(byteArrayOf(1, 2, 3), audio.bytes)
        val sent = captured.poll()!!
        assertEquals("POST", sent.method)
        assertEquals("/v1/tts", sent.uri)
        assertEquals("s3-pro-free", sent.headers["model"])
        assertEquals("Bearer secret-key", sent.headers["authorization"])

        val body = JsonParser.parseString(sent.body).asJsonObject
        assertEquals("你好", body.get("text").asString)
        assertEquals("reference-1", body.get("reference_id").asString)
        assertEquals("mp3", body.get("format").asString)
        assertEquals(128, body.get("mp3_bitrate").asInt)
        assertEquals("balanced", body.get("latency").asString)
        assertEquals("zh", body.get("language").asString)
        assertTrue(body.get("normalize").asBoolean)
        assertFalse(body.has("prosody"))
        assertFalse(body.has("speed"))
        assertFalse(body.has("volume"))
    }

    @Test
    fun `accepts only whitelisted paid model when explicitly selected`() {
        synthesizeSync(request(), engine(model = "s3-pro"))
        assertEquals("s3-pro", captured.poll()!!.headers["model"])
    }

    @Test
    fun `rejects blank or unknown model with zero network requests`() {
        for (model in listOf("", "   ", "s3-pro-fre", "S3-PRO-FREE", "s3", "gpt-4o", "other")) {
            captured.clear()
            val error = runCatching { synthesizeSync(request(), engine(model = model)) }.exceptionOrNull()
            assertTrue("model=$model should be rejected", error is FishAudioException)
            assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
            assertTrue("model=$model must not issue requests", captured.isEmpty())
        }
    }

    @Test
    fun `inlines only whitelisted emotion tag and strips other bracket tags`() {
        synthesizeSync(request(text = "[role]你好", style = "[happy]"))
        assertEquals("[happy]你好", JsonParser.parseString(captured.poll()!!.body).asJsonObject.get("text").asString)

        synthesizeSync(request(text = "你好", style = "custom-style"))
        assertEquals("你好", JsonParser.parseString(captured.poll()!!.body).asJsonObject.get("text").asString)
    }

    @Test
    fun `skips empty or punctuation only text after stripping tags without network`() {
        assertNull(fishSpeakableTextOrNull("[happy] ，。！"))
        assertNull(fishSpeakableTextOrNull("……"))
        assertEquals("你好", fishSpeakableTextOrNull("[happy]你好"))
        assertTrue(shouldSkipCloudSpeech(CloudTtsProviderType.FishAudio, "[sad] ……"))
        assertFalse(shouldSkipCloudSpeech(CloudTtsProviderType.FishAudio, "你好"))
        assertFalse(shouldSkipCloudSpeech(CloudTtsProviderType.Mimo, "……"))

        captured.clear()
        val error = runCatching { synthesizeSync(request(text = "[happy] ，。")) }.exceptionOrNull()
        assertTrue(error is FishAudioException)
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `does not swallow real server http 400`() {
        responder = { exchange ->
            respond(
                exchange, 400, "application/json",
                json("""{"code":"invalid_request","reason":"bad text"}"""),
            )
        }
        val error = runCatching { synthesizeSync(request()) }.exceptionOrNull()
        assertTrue(error is FishAudioException)
        assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
        assertEquals(1, captured.size)
    }

    @Test
    fun `enforces final utf8 byte limit including emotion tags and multibyte`() {
        val okAscii = fishRequestBody(request(text = "a".repeat(65_536)))
        assertEquals(65_536, okAscii.get("text").asString.toByteArray().size)

        assertThrowsFishBadRequest { fishRequestBody(request(text = "a".repeat(65_537))) }
        assertThrowsFishBadRequest {
            fishRequestBody(request(text = "a".repeat(65_536), style = "[happy]"))
        }
        // 65536 - 7 = 65529 个 a + [happy] 恰好 65536 字节，允许。
        val okTagged = fishRequestBody(request(text = "a".repeat(65_529), style = "[happy]"))
        assertEquals(65_536, okTagged.get("text").asString.toByteArray().size)

        // 中文 3 字节：21845 字 = 65535 字节允许；21846 字 = 65538 字节拒绝。
        fishRequestBody(request(text = "中".repeat(21_845)))
        assertThrowsFishBadRequest { fishRequestBody(request(text = "中".repeat(21_846))) }
        fishRequestBody(request(text = "中".repeat(21_843), style = "[happy]"))
        assertThrowsFishBadRequest {
            fishRequestBody(request(text = "中".repeat(21_844), style = "[happy]"))
        }

        // 超限在本地直接拒绝，不发网络请求。
        captured.clear()
        assertThrowsFishBadRequest {
            runBlocking { provider.synthesizeAsync(engine(), request(text = "a".repeat(65_536), style = "[happy]")) }
        }
        assertTrue(captured.isEmpty())
    }

    private fun assertThrowsFishBadRequest(block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertTrue("expected FishAudioException but was $error", error is FishAudioException)
        assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
    }

    @Test
    fun `error messages never echo proxy credentials or book text`() {
        val secretKey = "sk-super-secret-key"
        val secretHeader = "SECRET_HEADER_VALUE"
        val bookText = "这是用户书本正文"
        responder = { exchange ->
            respond(
                exchange, 400, "application/json",
                json(
                    """{"code":"unknown_code_$secretKey","reason":"$bookText","message":"$secretKey $bookText"}""",
                ),
                headers = mapOf("x-fish-error-code" to secretHeader),
            )
        }
        val error = runCatching {
            synthesizeSync(request(text = "正常文本"), engine(apiKey = secretKey))
        }.exceptionOrNull() as FishAudioException

        assertEquals(FishAudioErrorKind.BadRequest, error.kind)
        assertTrue(error.message.contains("BadRequest"))
        assertTrue(error.message.contains("400"))
        assertFalse(error.message.contains(secretKey))
        assertFalse(error.message.contains(secretHeader))
        assertFalse(error.message.contains(bookText))
        assertFalse(error.message.contains("unknown_code"))
    }

    @Test
    fun `unknown status echoes neither response text nor header text`() {
        responder = { exchange ->
            respond(
                exchange, 418, "text/plain",
                json("SECRET_BODY_TEXT"),
                headers = mapOf("x-fish-error-code" to "SECRET_HEADER"),
            )
        }
        val error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.Unknown, error.kind)
        assertTrue(error.message.contains("Unknown"))
        assertTrue(error.message.contains("418"))
        assertFalse(error.message.contains("SECRET_BODY_TEXT"))
        assertFalse(error.message.contains("SECRET_HEADER"))
    }

    @Test
    fun `classifies code and reason separately with documented priority`() {
        assertEquals(
            FishAudioErrorKind.InsufficientBalance,
            FishAudioError.classify(418, jsonCode = "weird_unknown", reason = "insufficient_balance").kind,
        )
        assertEquals(
            FishAudioErrorKind.RateLimited,
            FishAudioError.classify(
                httpStatus = 418,
                fishCode = "rate_limit_exceeded",
                jsonCode = "insufficient_balance",
                reason = "invalid_api_key",
            ).kind,
        )
        assertEquals(
            FishAudioErrorKind.InvalidApiKey,
            FishAudioError.classify(
                httpStatus = 401,
                fishCode = "rate_limit",
                jsonCode = "insufficient_balance",
                reason = "any",
            ).kind,
        )
        val unknown = FishAudioError.classify(418, jsonCode = "unknown_x", reason = "unknown_y")
        assertEquals(FishAudioErrorKind.Unknown, unknown.kind)
        assertFalse(unknown.message.contains("unknown_x"))
        assertFalse(unknown.message.contains("unknown_y"))
        assertEquals(FishAudioErrorKind.InvalidApiKey, FishAudioError.classify(401).kind)
        assertEquals(FishAudioErrorKind.InsufficientBalance, FishAudioError.classify(402).kind)
        assertEquals(FishAudioErrorKind.PermissionDenied, FishAudioError.classify(403).kind)
        assertEquals(FishAudioErrorKind.BadRequest, FishAudioError.classify(422).kind)
        assertEquals(FishAudioErrorKind.RateLimited, FishAudioError.classify(429).kind)
        assertEquals(FishAudioErrorKind.ServiceUnavailable, FishAudioError.classify(503).kind)
        assertEquals(
            FishAudioErrorKind.PermissionDenied,
            FishAudioError.classify(418, reason = "forbidden").kind,
        )
    }

    @Test
    fun `fetch error uses json reason fallback without leaking body`() {
        responder = { exchange ->
            respond(
                exchange, 418, "application/json",
                json("""{"code":"unknown_code","reason":"insufficient_balance"}"""),
            )
        }
        val error = runCatching { provider.fetchVoices(engine()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.InsufficientBalance, error.kind)
        assertFalse(error.message.contains("unknown_code"))
    }

    @Test
    fun `retries retryable statuses at most twice then succeeds`() {
        for (status in listOf(429, 500, 502, 503, 504)) {
            captured.clear()
            val attempts = AtomicInteger(0)
            responder = { exchange ->
                if (attempts.incrementAndGet() < 3) {
                    respond(
                        exchange, status, "application/json",
                        json("""{"code":"busy"}"""),
                        headers = mapOf("Retry-After" to "0"),
                    )
                } else {
                    respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3))
                }
            }
            assertArrayEquals(byteArrayOf(1, 2, 3), synthesizeSync(request()).bytes)
            assertEquals(3, captured.size)
        }
    }

    @Test
    fun `persistent retryable status stops after two retries`() {
        responder = { exchange ->
            respond(
                exchange, 503, "application/json",
                json("""{"code":"unavailable"}"""),
                headers = mapOf("Retry-After" to "0"),
            )
        }
        val error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.ServiceUnavailable, error.kind)
        assertEquals(3, captured.size)
    }

    @Test
    fun `parses retry after seconds and http date and refuses over limit without resend`() {
        val now = 1_700_000_000_000L
        assertEquals(2_000L, FishAudioCloudTtsProvider.parseRetryAfterMillis("2", now))
        assertEquals(0L, FishAudioCloudTtsProvider.parseRetryAfterMillis("0", now))
        assertNull(FishAudioCloudTtsProvider.parseRetryAfterMillis("-1", now))
        assertTrue(
            FishAudioCloudTtsProvider.parseRetryAfterMillis("120", now)!! >
                FishAudioCloudTtsProvider.MAX_RETRY_AFTER_MS,
        )
        val dateHeader = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(now + 5_000L))
        assertEquals(5_000L, FishAudioCloudTtsProvider.parseRetryAfterMillis(dateHeader, now))
        val pastDateHeader = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(now - 5_000L))
        assertEquals(0L, FishAudioCloudTtsProvider.parseRetryAfterMillis(pastDateHeader, now))
        assertNull(FishAudioCloudTtsProvider.parseRetryAfterMillis("not-a-date", now))

        captured.clear()
        responder = { exchange ->
            respond(
                exchange, 429, "application/json",
                json("""{"code":"rate_limit"}"""),
                headers = mapOf("Retry-After" to "120"),
            )
        }
        val startedAt = System.currentTimeMillis()
        val error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.RateLimited, error.kind)
        assertEquals("over-limit Retry-After must not resend", 1, captured.size)
        assertTrue(System.currentTimeMillis() - startedAt < 3_000L)
    }

    @Test
    fun `honors retry after seconds delay and http date`() {
        captured.clear()
        val attempts = AtomicInteger(0)
        responder = { exchange ->
            if (attempts.incrementAndGet() == 1) {
                respond(
                    exchange, 429, "application/json",
                    json("""{"code":"rate_limit"}"""),
                    headers = mapOf("Retry-After" to "1"),
                )
            } else {
                respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3))
            }
        }
        val startedAt = System.currentTimeMillis()
        synthesizeSync(request())
        val elapsed = System.currentTimeMillis() - startedAt
        assertEquals(2, captured.size)
        assertTrue("expected to wait for Retry-After seconds, elapsed=$elapsed", elapsed >= 900L)

        captured.clear()
        val dateAttempts = AtomicInteger(0)
        val pastDate = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(System.currentTimeMillis() - 5_000L))
        responder = { exchange ->
            if (dateAttempts.incrementAndGet() == 1) {
                respond(
                    exchange, 429, "application/json",
                    json("""{"code":"rate_limit"}"""),
                    headers = mapOf("Retry-After" to pastDate),
                )
            } else {
                respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3))
            }
        }
        synthesizeSync(request())
        assertEquals(2, captured.size)
    }

    @Test
    fun `retries transient io error at most twice then reports network failure`() {
        val attempts = AtomicInteger(0)
        val failingClient = OkHttpClient.Builder()
            .addInterceptor {
                attempts.incrementAndGet()
                throw IOException("network down")
            }
            .build()
        val failingProvider = FishAudioCloudTtsProvider(failingClient)
        val error = runCatching {
            runBlocking {
                failingProvider.synthesizeAsync(
                    engine(baseUrl = "http://127.0.0.1:1"),
                    request(),
                )
            }
        }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.Network, error.kind)
        assertEquals(3, attempts.get())
    }

    private fun throwingBody(): ResponseBody = object : ResponseBody() {
        override fun contentType() = "audio/mpeg".toMediaType()
        override fun contentLength(): Long = 100L
        override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long =
                throw IOException("response body truncated")

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()
    }

    private fun clientWithBodyFailure(failFirstN: Int): Pair<OkHttpClient, AtomicInteger> {
        val attempts = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (attempts.incrementAndGet() <= failFirstN) {
                    response.newBuilder().body(throwingBody()).build()
                } else {
                    response
                }
            }
            .build()
        return client to attempts
    }

    @Test
    fun `retries transient response body read failure and succeeds on third attempt`() {
        captured.clear()
        responder = { exchange -> respond(exchange, 200, "audio/mpeg", byteArrayOf(4, 5, 6)) }
        val (client, attempts) = clientWithBodyFailure(failFirstN = 2)
        val audio = runBlocking {
            FishAudioCloudTtsProvider(client).synthesizeAsync(engine(), request())
        }
        assertArrayEquals(byteArrayOf(4, 5, 6), audio.bytes)
        assertEquals(3, attempts.get())
        assertEquals(3, captured.size)
    }

    @Test
    fun `persistent response body read failure reports network after two retries`() {
        captured.clear()
        responder = { exchange -> respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3)) }
        val (client, attempts) = clientWithBodyFailure(failFirstN = 10)
        val error = runCatching {
            runBlocking { FishAudioCloudTtsProvider(client).synthesizeAsync(engine(), request()) }
        }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.Network, error.kind)
        assertEquals(3, attempts.get())
        assertEquals(3, captured.size)
    }

    @Test
    fun `cancelling coroutine cancels in-flight call`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        responder = { exchange ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            runCatching { respond(exchange, 200, "audio/mpeg", byteArrayOf(1)) }
        }
        val activeCall = AtomicReference<Call?>()
        val canceledEvent = CountDownLatch(1)
        val cancelClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    canceledEvent.countDown()
                }
            })
            .addNetworkInterceptor { chain ->
                activeCall.set(chain.call())
                chain.proceed(chain.request())
            }
            .build()
        val cancelProvider = FishAudioCloudTtsProvider(cancelClient)
        try {
            val job = async(Dispatchers.Default) {
                cancelProvider.synthesizeAsync(engine(), request())
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val call = activeCall.get()
            assertNotNull(call)
            assertFalse(call!!.isCanceled())
            val cancelAt = System.currentTimeMillis()
            job.cancelAndJoin()
            assertTrue("cancel should not wait for server", System.currentTimeMillis() - cancelAt < 2_000L)
            assertTrue(job.isCancelled)
            assertTrue("in-flight OkHttp Call must be canceled", call.isCanceled())
            assertTrue("OkHttp canceled event must fire", canceledEvent.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `fetch voices uses model endpoint filters and parses pagination`() {
        responder = { exchange ->
            respond(
                exchange, 200, "application/json",
                json(
                    """
                    {"items":[{"_id":"voice-a","title":"温柔男声","description":"磁性低沉",
                    "tags":["男声","磁性"],"samples":[{"audio":"https://cdn.example.com/a.mp3"}]}],
                    "has_more":false}
                    """.trimIndent(),
                ),
            )
        }
        val voices = provider.fetchVoices(
            engine(),
            FishAudioVoiceQuery(
                pageSize = 2,
                pageNumber = 1,
                title = "温柔",
                language = "zh",
                tag = "male",
                self = true,
                sortBy = "score",
            ),
        )

        assertEquals(1, voices.size)
        val voice = voices.single()
        assertEquals("voice-a", voice.id)
        assertEquals("温柔男声", voice.displayName)
        assertEquals("https://cdn.example.com/a.mp3", voice.sampleAudioUrl)
        val config = GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
        assertEquals("male", config.voiceGender)
        assertNotNull(config)

        val sent = captured.poll()!!
        assertEquals("GET", sent.method)
        assertEquals("Bearer secret-key", sent.headers["authorization"])
        val url = "http://localhost${sent.uri}".toHttpUrl()
        assertEquals("/model", url.encodedPath)
        assertEquals("2", url.queryParameter("page_size"))
        assertEquals("1", url.queryParameter("page_number"))
        assertEquals("温柔", url.queryParameter("title"))
        assertEquals("zh", url.queryParameter("language"))
        assertEquals("male", url.queryParameter("tag"))
        assertEquals("true", url.queryParameter("self"))
        assertEquals("score", url.queryParameter("sort_by"))
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `fetch voices short pages use page based offset and stop before max offset`() {
        captured.clear()
        responder = { exchange ->
            respond(
                exchange, 200, "application/json",
                json("""{"items":[{"_id":"v","title":"男声"}],"has_more":true}"""),
            )
        }
        val voices = provider.fetchVoices(engine(), FishAudioVoiceQuery(pageSize = 100))

        // 每页只有 1 条（短页），offset 仍按 (page-1)*page_size，故只请求 page 1..10（offset 0..900），
        // 第 11 页 offset=1000 触发 max_offset=1000 停止。
        assertEquals(10, voices.size)
        assertEquals(10, captured.size)
        val pageNumbers = captured.map {
            "http://localhost${it.uri}".toHttpUrl().queryParameter("page_number")
        }
        assertEquals((1..10).map(Int::toString), pageNumbers)
        assertEquals("/model", "http://localhost${captured.first().uri}".toHttpUrl().encodedPath)
    }

    @Test
    fun `fetch voice page exposes offset and stops on has_more false`() {
        captured.clear()
        responder = { exchange ->
            respond(
                exchange, 200, "application/json",
                json("""{"items":[{"_id":"v","title":"男声"}],"has_more":false}"""),
            )
        }
        val page = provider.fetchVoicePage(
            engine(),
            FishAudioVoiceQuery(pageSize = 100, pageNumber = 3),
        )
        assertEquals(200L, page.offset)
        assertEquals(false, page.hasMore)
        assertEquals("3", "http://localhost${captured.single().uri}".toHttpUrl().queryParameter("page_number"))

        captured.clear()
        val voices = provider.fetchVoices(engine(), FishAudioVoiceQuery(pageSize = 100, pageNumber = 3))
        assertEquals(1, voices.size)
        assertEquals(1, captured.size)
    }

    @Test
    fun `single page rejects offset beyond max offset and invalid pages without requests`() {
        captured.clear()
        responder = { exchange ->
            respond(
                exchange, 200, "application/json",
                json("""{"items":[{"_id":"v","title":"男声"}],"has_more":true}"""),
            )
        }
        val beyond = provider.fetchVoicePage(
            engine(),
            FishAudioVoiceQuery(pageSize = 100, pageNumber = 11),
        )
        assertEquals(1_000L, beyond.offset)
        assertTrue(beyond.voices.isEmpty())
        assertFalse(beyond.hasMore)
        assertTrue(captured.isEmpty())

        for (query in listOf(
            FishAudioVoiceQuery(pageSize = 100, pageNumber = 0),
            FishAudioVoiceQuery(pageSize = 0, pageNumber = 1),
            FishAudioVoiceQuery(pageSize = 100, pageNumber = -1),
        )) {
            val page = provider.fetchVoicePage(engine(), query)
            assertTrue("query=$query must return empty page", page.voices.isEmpty())
            assertFalse(page.hasMore)
            assertTrue("query=$query must not issue requests", captured.isEmpty())
        }
    }

    @Test
    fun `page ten converges hasMore false at max offset boundary`() {
        captured.clear()
        responder = { exchange ->
            respond(
                exchange, 200, "application/json",
                json("""{"items":[{"_id":"v","title":"男声"}],"has_more":true}"""),
            )
        }
        val page = provider.fetchVoicePage(
            engine(),
            FishAudioVoiceQuery(pageSize = 100, pageNumber = 10),
        )
        assertEquals(900L, page.offset)
        assertEquals(1, captured.size)
        assertFalse("offset + pageSize >= 1000 must clamp hasMore=false", page.hasMore)
    }

    @Test
    fun `large page numbers use long offset and never overflow or send requests`() {
        captured.clear()
        val maxPage = Int.MAX_VALUE
        val page = provider.fetchVoicePage(
            engine(),
            FishAudioVoiceQuery(pageSize = 100, pageNumber = maxPage),
        )
        assertEquals((maxPage.toLong() - 1L) * 100L, page.offset)
        assertTrue(page.voices.isEmpty())
        assertFalse(page.hasMore)
        assertTrue(captured.isEmpty())

        val voices = provider.fetchVoices(
            engine(),
            FishAudioVoiceQuery(pageSize = 100, pageNumber = maxPage),
        )
        assertTrue(voices.isEmpty())
        assertTrue(captured.isEmpty())

        val bothMax = provider.fetchVoicePage(
            engine(),
            FishAudioVoiceQuery(pageSize = Int.MAX_VALUE, pageNumber = Int.MAX_VALUE),
        )
        assertTrue(bothMax.voices.isEmpty())
        assertFalse(bothMax.hasMore)
        assertTrue(bothMax.offset > 0L)
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `negative retry after falls back to exponential backoff`() {
        captured.clear()
        val attempts = AtomicInteger(0)
        responder = { exchange ->
            if (attempts.incrementAndGet() == 1) {
                respond(
                    exchange, 429, "application/json",
                    json("""{"code":"rate_limit"}"""),
                    headers = mapOf("Retry-After" to "-1"),
                )
            } else {
                respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3))
            }
        }
        val startedAt = System.currentTimeMillis()
        synthesizeSync(request())
        val elapsed = System.currentTimeMillis() - startedAt
        assertEquals(2, captured.size)
        assertTrue("negative Retry-After must not retry immediately, elapsed=$elapsed", elapsed >= 400L)
    }

    @Test
    fun `503 with http date retry after passes through network interceptor`() {
        captured.clear()
        val attempts = AtomicInteger(0)
        val targetSecond = ((System.currentTimeMillis() / 1000L) + 2L) * 1000L
        val futureDate = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(targetSecond))
        responder = { exchange ->
            if (attempts.incrementAndGet() == 1) {
                respond(
                    exchange, 503, "application/json",
                    json("""{"code":"unavailable"}"""),
                    headers = mapOf("Retry-After" to futureDate),
                )
            } else {
                respond(exchange, 200, "audio/mpeg", byteArrayOf(1, 2, 3))
            }
        }
        val startedAt = System.currentTimeMillis()
        val audio = synthesizeSync(request())
        val elapsed = System.currentTimeMillis() - startedAt
        assertArrayEquals(byteArrayOf(1, 2, 3), audio.bytes)
        assertEquals(2, captured.size)
        // 若网络拦截器没把 503 的 Retry-After 日期传进来，会回退 500ms 指数退避而不是等到目标秒。
        assertTrue("expected HTTP-date wait >= 800ms, elapsed=$elapsed", elapsed >= 800L)
    }

    @Test
    fun `validates base url structure and normalizes v1 suffix`() {
        assertEquals("https://api.fish.audio/", FishAudioCloudTtsProvider.fishBaseUrl("").toString())
        assertEquals(
            "https://api.fish.audio/",
            FishAudioCloudTtsProvider.fishBaseUrl("https://api.fish.audio/v1/v1/").toString(),
        )
        assertEquals(
            "https://api.fish.audio/v1/tts",
            FishAudioCloudTtsProvider.fishTtsUrl("https://api.fish.audio/v1/v1/").toString(),
        )
        assertEquals(
            "/model",
            FishAudioCloudTtsProvider.fishModelUrl("https://api.fish.audio/v1/").encodedPath,
        )
        assertEquals(
            "http://127.0.0.1:8080/",
            FishAudioCloudTtsProvider.fishBaseUrl("http://127.0.0.1:8080").toString(),
        )
        FishAudioCloudTtsProvider.fishBaseUrl("http://localhost:8080")
        FishAudioCloudTtsProvider.fishBaseUrl("http://[::1]:8080")

        for (invalid in listOf(
            "http://api.fish.audio",
            "https://user:pass@api.fish.audio",
            "https://user@api.fish.audio",
            "https://api.fish.audio?x=1",
            "https://api.fish.audio#frag",
            "ftp://api.fish.audio",
            "not a url",
        )) {
            val error = runCatching { FishAudioCloudTtsProvider.fishBaseUrl(invalid) }.exceptionOrNull()
            assertTrue("baseUrl=$invalid should be rejected", error is FishAudioException)
        }

        captured.clear()
        val error = runCatching {
            synthesizeSync(request(), engine(baseUrl = "http://api.fish.audio"))
        }.exceptionOrNull()
        assertTrue(error is FishAudioException)
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `fetch model error does not leak response body`() {
        responder = { exchange ->
            respond(
                exchange, 401, "application/json",
                json("""{"code":"invalid_api_key","message":"sk-leaked-key 用户正文"}"""),
            )
        }
        val error = runCatching { provider.fetchVoices(engine()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.InvalidApiKey, error.kind)
        assertFalse(error.message.contains("sk-leaked-key"))
        assertFalse(error.message.contains("用户正文"))
    }
}

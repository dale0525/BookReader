package io.legado.app.help.readaloud.playback

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.utils.GSON
import java.io.IOException
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.Base64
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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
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

    private val mp3Bytes = byteArrayOf(
        'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
        0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64,
        0x11, 0x22, 0x33, 0x44, 0x55, 0x66,
    )

    @Volatile
    private var responder: (HttpExchange) -> Unit = {}

    private val port: Int get() = server.address.port
    private val localBaseUrl: String get() = "http://127.0.0.1:$port"

    @Before
    fun setUp() {
        captured.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        responder = { exchange -> respondSse(exchange, mp3Bytes) }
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
        httpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        FishAudioCloudTtsProvider.updateConcurrency(FishAudioCloudTtsProvider.DEFAULT_CONCURRENCY)
        provider = FishAudioCloudTtsProvider(
            httpClient = httpClient,
            publicModelBaseUrl = localBaseUrl,
        )
    }

    @After
    fun tearDown() {
        FishAudioCloudTtsProvider.updateConcurrency(FishAudioCloudTtsProvider.DEFAULT_CONCURRENCY)
        runCatching { server.stop(0) }
        executor.shutdownNow()
    }

    private fun engine(
        model: String = CloudTtsFishAudio.FREE_MODEL,
        baseUrl: String = localBaseUrl,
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

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun deltaFrame(base64Data: String): String =
        """{"choices":[{"delta":{"audio":{"data":"$base64Data"}}}]}"""

    private fun messageFrame(base64Data: String): String =
        """{"choices":[{"message":{"audio":{"data":"$base64Data"}}}]}"""

    private fun sseBody(bytes: ByteArray): ByteArray = buildString {
        append("data: ").append(deltaFrame(base64(bytes))).append("\n\n")
        append("data: [DONE]\n\n")
    }.toByteArray(Charsets.UTF_8)

    private fun respondSse(exchange: HttpExchange, bytes: ByteArray, status: Int = 200) {
        respond(exchange, status, "text/event-stream; charset=utf-8", sseBody(bytes))
    }

    private fun respondSseChunks(exchange: HttpExchange, frames: List<String>) {
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.use { out ->
            frames.forEach { frame ->
                out.write(frame.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
    }

    private fun json(value: String) = value.toByteArray(Charsets.UTF_8)

    private fun synthesizeSync(request: CloudTtsSynthesisRequest, engine: CloudTtsEngine = engine()) =
        runBlocking { provider.synthesizeAsync(engine, request) }

    private fun JsonObject.contentText(): String =
        getAsJsonArray("messages")[0].asJsonObject.get("content").asString

    @Test
    fun `sends openai chat completions request with sse accept and no model header`() {
        val audio = synthesizeSync(request(speed = 2f, volume = 1.5f), engine(baseUrl = localBaseUrl + "/v1/"))

        assertArrayEquals(mp3Bytes, audio.bytes)
        val sent = captured.poll()!!
        assertEquals("POST", sent.method)
        assertEquals("/v1/chat/completions", sent.uri)
        assertNull("must not send model http header", sent.headers["model"])
        assertEquals("Bearer secret-key", sent.headers["authorization"])
        assertTrue(sent.headers["content-type"]!!.contains("application/json"))
        assertTrue(sent.headers["accept"]!!.contains("text/event-stream"))
        assertTrue(sent.headers["accept"]!!.contains("application/json"))

        val body = JsonParser.parseString(sent.body).asJsonObject
        assertEquals(CloudTtsFishAudio.FREE_MODEL, body.get("model").asString)
        val messages = body.getAsJsonArray("messages")
        assertEquals(1, messages.size())
        assertEquals("user", messages[0].asJsonObject.get("role").asString)
        assertEquals("你好", messages[0].asJsonObject.get("content").asString)
        assertEquals(listOf("text", "audio"), body.getAsJsonArray("modalities").map { it.asString })
        val audioObject = body.getAsJsonObject("audio")
        assertEquals("mp3", audioObject.get("format").asString)
        assertEquals("reference-1", audioObject.get("voice").asString)
        assertTrue(body.get("stream").asBoolean)
        assertFalse(body.has("prosody"))
        assertFalse(body.has("speed"))
        assertFalse(body.has("volume"))
        assertFalse(body.toString().contains("prosody"))
    }

    @Test
    fun `omits audio voice when voice id is blank and trims model`() {
        synthesizeSync(request(voiceId = "   "), engine(model = "  custom/model  "))
        val body = JsonParser.parseString(captured.poll()!!.body).asJsonObject
        assertEquals("custom/model", body.get("model").asString)
        val audioObject = body.getAsJsonObject("audio")
        assertFalse(audioObject.has("voice"))
        assertEquals("mp3", audioObject.get("format").asString)
    }

    @Test
    fun `streams sse chunks split mid base64 boundary into identical mp3 bytes`() {
        val encoded = base64(mp3Bytes)
        val fragments = encoded.chunked(5)
        val frames = buildList {
            add(": keepalive\n\n")
            fragments.forEach { add("data: ${deltaFrame(it)}\n\n") }
            add("data: [DONE]\n\n")
        }
        responder = { exchange -> respondSseChunks(exchange, frames) }

        val audio = synthesizeSync(request())
        assertArrayEquals(mp3Bytes, audio.bytes)
    }

    @Test
    fun `decodes non streaming application json audio response`() {
        responder = { exchange ->
            val payload = """{"choices":[{"message":{"audio":{"data":"${base64(mp3Bytes)}"}}}]}"""
            respond(exchange, 200, "application/json", json(payload))
        }
        val audio = synthesizeSync(request())
        assertArrayEquals(mp3Bytes, audio.bytes)
    }

    @Test
    fun `rejects non mp3 format without sending request`() {
        captured.clear()
        for (format in listOf("wav", "opus", "pcm", "WAV")) {
            val error = runCatching { synthesizeSync(request(format = format)) }.exceptionOrNull()
            assertTrue("format=$format must be rejected", error is FishAudioException)
            assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
        }
        assertTrue("non-mp3 format must not issue requests", captured.isEmpty())

        val audio = synthesizeSync(request(format = "MP3"))
        assertArrayEquals(mp3Bytes, audio.bytes)
        val body = JsonParser.parseString(captured.poll()!!.body).asJsonObject
        assertEquals("mp3", body.getAsJsonObject("audio").get("format").asString)
    }

    @Test
    fun `rejects truncated sse without done or finish reason and accepts stop finish reason`() {
        responder = { exchange ->
            val body = "data: ${deltaFrame(base64(mp3Bytes))}\n\n"
            respond(exchange, 200, "text/event-stream", json(body))
        }
        var error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.ServiceUnavailable, error.kind)

        responder = { exchange ->
            val body = "data: ${deltaFrame(base64(mp3Bytes))}\n\n" +
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":null}]}\n\n"
            respond(exchange, 200, "text/event-stream", json(body))
        }
        error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.ServiceUnavailable, error.kind)

        responder = { exchange ->
            val body = "data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\"" +
                base64(mp3Bytes) +
                "\"}},\"finish_reason\":\"stop\"}]}\n\n"
            respond(exchange, 200, "text/event-stream", json(body))
        }
        val audio = synthesizeSync(request())
        assertArrayEquals(mp3Bytes, audio.bytes)
    }

    @Test
    fun `strictly validates mp3 id3 and mpeg frame headers and rejects arbitrary bytes`() {
        assertTrue(isValidMp3Audio(mp3Bytes))
        assertTrue(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64)))
        assertTrue(
            isValidMp3Audio(
                byteArrayOf(
                    'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
                    0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x05,
                    0x00, 0x00, 0x00, 0x00, 0x00,
                    0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64,
                ),
            ),
        )
        assertFalse(isValidMp3Audio("not an mp3".toByteArray()))
        assertFalse(isValidMp3Audio(byteArrayOf(0x7B, 0x22, 0x61, 0x22)))

        // ID3 synchsafe size byte has high bit set.
        assertFalse(
            isValidMp3Audio(
                byteArrayOf(
                    'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
                    0x04, 0x00, 0x00, 0x80.toByte(), 0x00, 0x00, 0x00,
                    0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64,
                ),
            ),
        )
        // ID3 tag without any following MPEG frame.
        assertFalse(
            isValidMp3Audio(
                byteArrayOf(
                    'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
                    0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                    0x01, 0x02, 0x03, 0x04,
                ),
            ),
        )
        // Reserved version, reserved layer, invalid bitrate and sample-rate indexes.
        assertFalse(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xEB.toByte(), 0x90.toByte(), 0x64)))
        assertFalse(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xF9.toByte(), 0x90.toByte(), 0x64)))
        // MP3 只能是 Layer III（0b01）：Layer I / Layer II 假帧头一律拒绝。
        assertFalse(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xFC.toByte(), 0x90.toByte(), 0x64)))
        assertFalse(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x90.toByte(), 0x64)))
        assertFalse(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x04, 0x64)))
        assertFalse(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0xF0.toByte(), 0x64)))
        assertFalse(isValidMp3Audio(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x9C.toByte(), 0x64)))

        responder = { exchange ->
            val body = "data: ${deltaFrame(base64("abcd".toByteArray()))}\n\ndata: [DONE]\n\n"
            respond(exchange, 200, "text/event-stream", json(body))
        }
        val error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.BadRequest, error.kind)
    }

    @Test
    fun `rejects sse error frame empty stream invalid base64 and non audio payload`() {
        responder = { exchange ->
            val body = "data: " +
                """{"error":{"code":"invalid_api_key","message":"secret-key"}}""" +
                "\n\ndata: [DONE]\n\n"
            respond(exchange, 200, "text/event-stream", json(body))
        }
        var error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.InvalidApiKey, error.kind)
        assertFalse(error.message.contains("secret-key"))

        responder = { exchange ->
            respond(exchange, 200, "text/event-stream", json("data: [DONE]\n\n"))
        }
        error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.BadRequest, error.kind)

        responder = { exchange ->
            val body = "data: ${deltaFrame("!!!!")}\n\ndata: [DONE]\n\n"
            respond(exchange, 200, "text/event-stream", json(body))
        }
        error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.BadRequest, error.kind)

        val jsonText = "{\"error\":\"not audio\"}".toByteArray(Charsets.UTF_8)
        responder = { exchange ->
            val body = "data: ${deltaFrame(base64(jsonText))}\n\ndata: [DONE]\n\n"
            respond(exchange, 200, "text/event-stream", json(body))
        }
        error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.BadRequest, error.kind)

        responder = { exchange ->
            respond(
                exchange, 200, "application/json",
                json("""{"error":{"code":"rate_limit","message":"secret-key"}}"""),
            )
        }
        error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.RateLimited, error.kind)
        assertFalse(error.message.contains("secret-key"))
    }

    @Test
    fun `accepts custom and preset models and rejects blank model without network`() {
        for (model in listOf(
            CloudTtsFishAudio.FREE_MODEL,
            CloudTtsFishAudio.SECONDARY_FREE_MODEL,
            CloudTtsFishAudio.PAID_MODEL,
            "custom/my-voice-model",
        )) {
            captured.clear()
            synthesizeSync(request(), engine(model = "  $model  "))
            val sent = captured.poll()!!
            val body = JsonParser.parseString(sent.body).asJsonObject
            assertEquals(model, body.get("model").asString)
        }

        captured.clear()
        for (blank in listOf("", "   ")) {
            val error = runCatching { synthesizeSync(request(), engine(model = blank)) }.exceptionOrNull()
            assertTrue("blank model must be rejected", error is FishAudioException || error is IllegalArgumentException)
            if (error is FishAudioException) {
                assertEquals(FishAudioErrorKind.BadRequest, error.kind)
            }
            assertTrue("blank model=$blank must not issue requests", captured.isEmpty())
        }
    }

    @Test
    fun `rejects blank or invalid gateway base url without falling back to api fish audio`() {
        captured.clear()
        for (blank in listOf("", "   ")) {
            val error = runCatching { synthesizeSync(request(), engine(baseUrl = blank)) }.exceptionOrNull()
            assertTrue("baseUrl=$blank must be rejected", error is FishAudioException)
            assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
            assertTrue(error.message.contains("网关地址"))
            assertTrue(error.message.contains("Base URL"))
            assertTrue("baseUrl=$blank must not issue requests", captured.isEmpty())
        }
        for (invalid in listOf(
            "http://api.fish.audio",
            "https://user:pass@api.fish.audio",
            "https://user@api.fish.audio",
            "https://api.fish.audio?x=1",
            "https://api.fish.audio#frag",
            "ftp://api.fish.audio",
            "not a url",
        )) {
            val error = runCatching { synthesizeSync(request(), engine(baseUrl = invalid)) }.exceptionOrNull()
            assertTrue("baseUrl=$invalid must be rejected", error is FishAudioException)
            assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
            assertTrue(captured.isEmpty())
        }
    }

    @Test
    fun `passes through non emotion brackets and injects only whitelisted emotion tag`() {
        assertNull(fishSpeakableTextOrNull("[happy] ，。！"))
        assertNull(fishSpeakableTextOrNull("……"))
        assertEquals("你好", fishSpeakableTextOrNull("[happy]你好"))
        assertEquals("[注：回忆]他笑了", fishSpeakableTextOrNull("[注：回忆]他笑了"))
        assertTrue(shouldSkipCloudSpeech(CloudTtsProviderType.FishAudio, "[sad] ……"))
        assertFalse(shouldSkipCloudSpeech(CloudTtsProviderType.FishAudio, "[注：回忆]他笑了"))
        assertFalse(shouldSkipCloudSpeech(CloudTtsProviderType.Mimo, "……"))

        synthesizeSync(request(text = "[注：回忆]他笑了", style = "[whispering]"))
        var content = JsonParser.parseString(captured.poll()!!.body).asJsonObject.contentText()
        assertEquals("[whispering][注：回忆]他笑了", content)

        synthesizeSync(request(text = "[whispering]你好", style = "[whispering]"))
        content = JsonParser.parseString(captured.poll()!!.body).asJsonObject.contentText()
        assertEquals("[whispering]你好", content)

        synthesizeSync(request(text = "你好", style = "custom-style"))
        content = JsonParser.parseString(captured.poll()!!.body).asJsonObject.contentText()
        assertEquals("你好", content)

        synthesizeSync(request(text = "[role]你好", style = ""))
        content = JsonParser.parseString(captured.poll()!!.body).asJsonObject.contentText()
        assertEquals("[role]你好", content)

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
        val model = CloudTtsFishAudio.FREE_MODEL
        val okAscii = fishRequestBody(request(text = "a".repeat(65_536)), model)
        assertEquals(65_536, okAscii.contentText().toByteArray().size)

        assertThrowsFishBadRequest { fishRequestBody(request(text = "a".repeat(65_537)), model) }
        assertThrowsFishBadRequest {
            fishRequestBody(request(text = "a".repeat(65_536), style = "[happy]"), model)
        }
        val okTagged = fishRequestBody(request(text = "a".repeat(65_529), style = "[happy]"), model)
        assertEquals(65_536, okTagged.contentText().toByteArray().size)

        fishRequestBody(request(text = "中".repeat(21_845)), model)
        assertThrowsFishBadRequest { fishRequestBody(request(text = "中".repeat(21_846)), model) }
        fishRequestBody(request(text = "中".repeat(21_843), style = "[happy]"), model)
        assertThrowsFishBadRequest {
            fishRequestBody(request(text = "中".repeat(21_844), style = "[happy]"), model)
        }

        captured.clear()
        assertThrowsFishBadRequest {
            runBlocking {
                provider.synthesizeAsync(
                    engine(),
                    request(text = "a".repeat(65_536), style = "[happy]"),
                )
            }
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
        val secretKey = "sk-leaked-secret-key"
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
    fun `classifies gateway errors precisely without legacy wording`() {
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
        assertEquals(FishAudioErrorKind.BadRequest, FishAudioError.classify(400).kind)
        assertEquals(FishAudioErrorKind.BadRequest, FishAudioError.classify(422).kind)
        assertEquals(FishAudioErrorKind.RateLimited, FishAudioError.classify(429).kind)
        for (status in listOf(502, 503, 504, 524)) {
            val classified = FishAudioError.classify(status)
            assertEquals(FishAudioErrorKind.ServiceUnavailable, classified.kind)
            assertTrue(classified.message.contains(status.toString()))
        }
        val timeout524 = FishAudioError.classify(524)
        assertTrue(timeout524.message.contains("Cloudflare"))
        assertTrue(timeout524.message.contains("524"))
        assertTrue(timeout524.message.contains("缓存本章"))
        assertFalse(FishAudioError.classify(402).message.contains("s3-pro"))
        assertFalse(FishAudioError.classify(429).message.contains("5 路"))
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
    fun `retries retryable statuses at most once and succeeds on second attempt`() {
        for (status in listOf(429, 502, 503, 504, 524)) {
            captured.clear()
            val attempts = AtomicInteger(0)
            responder = { exchange ->
                if (attempts.incrementAndGet() == 1) {
                    respond(
                        exchange, status, "application/json",
                        json("""{"code":"busy"}"""),
                        headers = mapOf("Retry-After" to "0"),
                    )
                } else {
                    respondSse(exchange, mp3Bytes)
                }
            }
            val audio = synthesizeSync(request())
            assertArrayEquals(mp3Bytes, audio.bytes)
            assertEquals("status=$status should be tried twice", 2, captured.size)
        }
    }

    @Test
    fun `non retryable statuses issue exactly one attempt and every retryable status stops at two`() {
        val nonRetryable = listOf(
            400 to FishAudioErrorKind.BadRequest,
            401 to FishAudioErrorKind.InvalidApiKey,
            402 to FishAudioErrorKind.InsufficientBalance,
            403 to FishAudioErrorKind.PermissionDenied,
        )
        for ((status, expectedKind) in nonRetryable) {
            captured.clear()
            responder = { exchange ->
                respond(
                    exchange, status, "application/json",
                    json("""{"code":"error"}"""),
                    headers = mapOf("Retry-After" to "0"),
                )
            }
            val error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
            assertEquals("status=$status", expectedKind, error.kind)
            assertEquals("status=$status must issue exactly one attempt", 1, captured.size)
        }

        for (status in listOf(429, 502, 503, 504, 524)) {
            captured.clear()
            responder = { exchange ->
                respond(
                    exchange, status, "application/json",
                    json("""{"code":"busy"}"""),
                    headers = mapOf("Retry-After" to "0"),
                )
            }
            val error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
            assertEquals(
                "status=$status",
                if (status == 429) FishAudioErrorKind.RateLimited else FishAudioErrorKind.ServiceUnavailable,
                error.kind,
            )
            assertEquals("status=$status must stop after one retry", 2, captured.size)
        }
    }

    @Test
    fun `persistent retryable status stops after single retry and 500 is not retried`() {
        responder = { exchange ->
            respond(
                exchange, 503, "application/json",
                json("""{"code":"unavailable"}"""),
                headers = mapOf("Retry-After" to "0"),
            )
        }
        val error = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.ServiceUnavailable, error.kind)
        assertEquals(2, captured.size)

        captured.clear()
        responder = { exchange ->
            respond(
                exchange, 500, "application/json",
                json("""{"code":"internal"}"""),
                headers = mapOf("Retry-After" to "0"),
            )
        }
        val error500 = runCatching { synthesizeSync(request()) }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.ServiceUnavailable, error500.kind)
        assertEquals("500 must not be retried", 1, captured.size)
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
                respondSse(exchange, mp3Bytes)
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
                respondSse(exchange, mp3Bytes)
            }
        }
        synthesizeSync(request())
        assertEquals(2, captured.size)
    }

    @Test
    fun `retries transient io error once then reports network failure`() {
        val attempts = AtomicInteger(0)
        val failingClient = OkHttpClient.Builder()
            .addInterceptor {
                attempts.incrementAndGet()
                throw IOException("network down")
            }
            .build()
        val failingProvider = FishAudioCloudTtsProvider(
            httpClient = failingClient,
            publicModelBaseUrl = localBaseUrl,
        )
        val error = runCatching {
            runBlocking {
                failingProvider.synthesizeAsync(
                    engine(baseUrl = "http://127.0.0.1:1"),
                    request(),
                )
            }
        }.exceptionOrNull() as FishAudioException
        assertEquals(FishAudioErrorKind.Network, error.kind)
        assertEquals(2, attempts.get())
    }

    @Test
    fun `cancelling coroutine cancels in-flight streaming call and closes partial output`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        responder = { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            out.write("data: ${deltaFrame(base64(mp3Bytes).take(4))}\n\n".toByteArray(Charsets.UTF_8))
            out.flush()
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            runCatching { out.close() }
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
        val cancelProvider = FishAudioCloudTtsProvider(
            httpClient = cancelClient,
            publicModelBaseUrl = localBaseUrl,
        )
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
    fun `defaults to five concurrent synthesis requests`() = runBlocking {
        assertEquals(5, FishAudioCloudTtsProvider.currentConcurrency)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val started = CountDownLatch(5)
        val release = CountDownLatch(1)
        responder = { exchange ->
            val current = active.incrementAndGet()
            maxActive.accumulateAndGet(current, ::maxOf)
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            active.decrementAndGet()
            respondSse(exchange, mp3Bytes)
        }
        val jobs = List(7) {
            async(Dispatchers.Default) { provider.synthesizeAsync(engine(), request()) }
        }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals("only five requests may enter server concurrently", 5, captureCount())
        release.countDown()
        val audios = jobs.awaitAll()
        assertEquals(7, audios.size)
        audios.forEach { assertArrayEquals(mp3Bytes, it.bytes) }
        assertEquals(5, maxActive.get())
        assertEquals(7, captured.size)
    }

    @Test
    fun `dynamic concurrency change caps peak at new limit`() = runBlocking {
        FishAudioCloudTtsProvider.updateConcurrency(2)
        assertEquals(2, FishAudioCloudTtsProvider.currentConcurrency)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        responder = { exchange ->
            val current = active.incrementAndGet()
            maxActive.accumulateAndGet(current, ::maxOf)
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            active.decrementAndGet()
            respondSse(exchange, mp3Bytes)
        }
        val jobs = List(4) {
            async(Dispatchers.Default) { provider.synthesizeAsync(engine(), request()) }
        }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals("only two requests may enter server concurrently", 2, captureCount())
        release.countDown()
        val audios = jobs.awaitAll()
        assertEquals(4, audios.size)
        audios.forEach { assertArrayEquals(mp3Bytes, it.bytes) }
        assertEquals(2, maxActive.get())
        assertEquals(4, captured.size)
    }

    @Test
    fun `real fish audio http client reaches concurrency above five`() = runBlocking {
        FishAudioCloudTtsProvider.updateConcurrency(8)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val started = CountDownLatch(6)
        val release = CountDownLatch(1)
        responder = { exchange ->
            val current = active.incrementAndGet()
            maxActive.accumulateAndGet(current, ::maxOf)
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            active.decrementAndGet()
            respondSse(exchange, mp3Bytes)
        }
        val realProvider = FishAudioCloudTtsProvider(publicModelBaseUrl = localBaseUrl)
        val jobs = List(8) {
            async(Dispatchers.Default) { realProvider.synthesizeAsync(engine(), request()) }
        }
        val allStarted = try {
            started.await(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
        }
        val audios = jobs.awaitAll()
        assertTrue("at least six requests should reach server concurrently", allStarted)
        assertEquals(8, audios.size)
        val peak = maxActive.get()
        assertTrue("peak concurrency $peak must be >= 6", peak >= 6)
        assertTrue("peak concurrency $peak must be <= 8", peak <= 8)
        assertEquals(8, captured.size)
    }

    private fun captureCount(): Int = captured.size

    @Test
    fun `fetch voices uses anonymous public model endpoint and never sends authorization or self`() {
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
        val secretKey = "sk-gateway-secret-key"
        val isolatedProvider = FishAudioCloudTtsProvider(
            httpClient = httpClient,
            publicModelBaseUrl = localBaseUrl,
        )
        val voices = isolatedProvider.fetchVoices(
            CloudTtsEngine(
                id = "fish-1",
                name = "Fish",
                provider = CloudTtsProviderType.FishAudio,
                baseUrl = "http://127.0.0.1:1",
                apiKey = secretKey,
                model = CloudTtsFishAudio.FREE_MODEL,
            ),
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
        assertNull("public model query must never send authorization", sent.headers["authorization"])
        assertNull(sent.headers["cookie"])
        assertNull(sent.headers["x-api-key"])
        val url = "http://localhost${sent.uri}".toHttpUrl()
        assertEquals("/model", url.encodedPath)
        assertEquals("2", url.queryParameter("page_size"))
        assertEquals("1", url.queryParameter("page_number"))
        assertEquals("温柔", url.queryParameter("title"))
        assertEquals("zh", url.queryParameter("language"))
        assertEquals("male", url.queryParameter("tag"))
        assertNull("public model query must not send self=true", url.queryParameter("self"))
        assertEquals("score", url.queryParameter("sort_by"))
        assertTrue(captured.isEmpty())

        val page = runBlocking {
            isolatedProvider.fetchVoicePageAsync(
                engine().copy(apiKey = "", baseUrl = "http://127.0.0.1:1"),
                FishAudioVoiceQuery(pageSize = 2, pageNumber = 1, self = true),
            )
        }
        assertEquals(1, page.voices.size)
        val asyncSent = captured.poll()!!
        assertNull(asyncSent.headers["authorization"])
        assertNull("http://localhost${asyncSent.uri}".toHttpUrl().queryParameter("self"))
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

        assertEquals(10, voices.size)
        assertEquals(10, captured.size)
        val pageNumbers = captured.map {
            "http://localhost${it.uri}".toHttpUrl().queryParameter("page_number")
        }
        assertEquals((1..10).map(Int::toString), pageNumbers)
        assertEquals("/model", "http://localhost${captured.first().uri}".toHttpUrl().encodedPath)
        captured.forEach { assertNull(it.headers["authorization"]) }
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
    fun `negative retry after falls back to restrained backoff`() {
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
                respondSse(exchange, mp3Bytes)
            }
        }
        val startedAt = System.currentTimeMillis()
        synthesizeSync(request())
        val elapsed = System.currentTimeMillis() - startedAt
        assertEquals(2, captured.size)
        assertTrue("negative Retry-After must not retry immediately, elapsed=$elapsed", elapsed >= 800L)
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
                respondSse(exchange, mp3Bytes)
            }
        }
        val startedAt = System.currentTimeMillis()
        val audio = synthesizeSync(request())
        val elapsed = System.currentTimeMillis() - startedAt
        assertArrayEquals(mp3Bytes, audio.bytes)
        assertEquals(2, captured.size)
        assertTrue("expected HTTP-date wait >= 800ms, elapsed=$elapsed", elapsed >= 800L)
    }

    @Test
    fun `validates base url structure and normalizes v1 suffix`() {
        assertEquals("https://gw.example.com/", FishAudioCloudTtsProvider.fishBaseUrl("https://gw.example.com").toString())
        assertEquals("https://gw.example.com/", FishAudioCloudTtsProvider.fishBaseUrl("https://gw.example.com/").toString())
        assertEquals("https://gw.example.com/", FishAudioCloudTtsProvider.fishBaseUrl("https://gw.example.com/v1").toString())
        assertEquals("https://gw.example.com/", FishAudioCloudTtsProvider.fishBaseUrl("https://gw.example.com/v1/").toString())
        assertEquals(
            "https://gw.example.com/",
            FishAudioCloudTtsProvider.fishBaseUrl("https://gw.example.com/v1/v1/").toString(),
        )
        assertEquals(
            "https://gw.example.com/v1/chat/completions",
            FishAudioCloudTtsProvider.fishChatCompletionsUrl("https://gw.example.com/v1/").toString(),
        )
        assertEquals(
            "/model",
            FishAudioCloudTtsProvider.fishModelUrl("https://api.fish.audio/v1/").encodedPath,
        )
        val modelUrl = FishAudioCloudTtsProvider.fishModelUrl(
            "https://api.fish.audio/v1/",
            FishAudioVoiceQuery(self = true),
        )
        assertNull(modelUrl.queryParameter("self"))
        assertEquals(
            "http://127.0.0.1:8080/",
            FishAudioCloudTtsProvider.fishBaseUrl("http://127.0.0.1:8080").toString(),
        )
        FishAudioCloudTtsProvider.fishBaseUrl("http://localhost:8080")
        FishAudioCloudTtsProvider.fishBaseUrl("http://[::1]:8080")

        for (invalid in listOf(
            "",
            "   ",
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
            assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
        }
        val error = runCatching { FishAudioCloudTtsProvider.requireFishGatewayBaseUrl("   ") }.exceptionOrNull()
        assertTrue(error is FishAudioException)
        assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
        assertTrue(error.message.contains("网关地址"))
        assertTrue(error.message.contains("Base URL"))
    }

    @Test
    fun `validates manual 32 hex voice ids and builds descriptors`() {
        val id = "0123456789abcdef0123456789ABCDEF"
        assertTrue(FishAudioCloudTtsProvider.isValidManualVoiceId(id))
        assertTrue(FishAudioCloudTtsProvider.isValidManualVoiceId("  $id  "))
        assertFalse(FishAudioCloudTtsProvider.isValidManualVoiceId(id.dropLast(1)))
        assertFalse(FishAudioCloudTtsProvider.isValidManualVoiceId(id + "0"))
        assertFalse(FishAudioCloudTtsProvider.isValidManualVoiceId("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"))
        assertFalse(FishAudioCloudTtsProvider.isValidManualVoiceId(""))
        assertEquals(id, FishAudioCloudTtsProvider.validateManualVoiceId("  $id  "))

        val named = FishAudioCloudTtsProvider.buildManualVoiceDescriptor(" $id ", "我的音色")
        assertEquals(id, named.id)
        assertEquals("我的音色", named.displayName)
        val unnamed = FishAudioCloudTtsProvider.buildManualVoiceDescriptor(id)
        assertEquals(id, unnamed.id)
        assertEquals(id, unnamed.displayName)
        val error = runCatching {
            FishAudioCloudTtsProvider.buildManualVoiceDescriptor("not-a-voice")
        }.exceptionOrNull()
        assertTrue(error is FishAudioException)
        assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
    }

    @Test
    fun `recognizes slow free models`() {
        assertTrue(CloudTtsFishAudio.isSlowFreeModel(CloudTtsFishAudio.FREE_MODEL))
        assertTrue(CloudTtsFishAudio.isSlowFreeModel(CloudTtsFishAudio.SECONDARY_FREE_MODEL))
        assertTrue(CloudTtsFishAudio.isSlowFreeModel("custom/anything-FREE"))
        assertFalse(CloudTtsFishAudio.isSlowFreeModel(CloudTtsFishAudio.PAID_MODEL))
        assertFalse(CloudTtsFishAudio.isSlowFreeModel(""))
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

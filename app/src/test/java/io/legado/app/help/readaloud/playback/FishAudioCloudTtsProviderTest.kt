package io.legado.app.help.readaloud.playback

import io.legado.app.domain.gateway.DownloadCacheSettingsGateway
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.utils.GSON
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class FishAudioCloudTtsProviderTest {

    private data class Captured(
        val method: String,
        val uri: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private lateinit var server: HttpServer
    private val captured = LinkedBlockingQueue<Captured>()

    @Volatile private var respondStatus: Int = 200
    @Volatile private var respondBody: ByteArray = byteArrayOf(1, 2, 3)
    @Volatile private var respondContentType: String = "audio/mpeg"

    private val provider = FishAudioCloudTtsProvider()

    @Before
    fun setUp() {
        stopKoin()
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        startKoin {
            modules(module {
                single<DownloadCacheSettingsGateway> {
                    object : DownloadCacheSettingsGateway {
                        override val settings =
                            MutableStateFlow(io.legado.app.domain.model.settings.DownloadCacheSettings())
                        override val currentSettings get() = settings.value
                        override suspend fun update(transform: (io.legado.app.domain.model.settings.DownloadCacheSettings) -> io.legado.app.domain.model.settings.DownloadCacheSettings) {
                            settings.value = transform(settings.value)
                        }
                    }
                }
            })
        }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            captured.add(
                Captured(
                    method = exchange.requestMethod,
                    uri = exchange.requestURI.toString(),
                    headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() },
                    body = body,
                )
            )
            exchange.responseHeaders.add("Content-Type", respondContentType)
            exchange.sendResponseHeaders(respondStatus, respondBody.size.toLong())
            exchange.responseBody.use { it.write(respondBody) }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.stop(0) }
        stopKoin()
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

    @Test
    fun `sends locked model header and never sends prosody speed or volume`() {
        val audio = provider.synthesize(
            engine(),
            CloudTtsSynthesisRequest(
                text = "你好",
                voiceId = "reference-1",
                locale = "zh",
                speed = 2f,
                volume = 1.5f,
            ),
        )

        assertArrayEquals(byteArrayOf(1, 2, 3), audio.bytes)
        val request = captured.poll()!!
        assertEquals("POST", request.method)
        assertTrue(request.uri.startsWith("/v1/tts"))
        assertEquals("s3-pro-free", request.headers["model"])
        assertEquals("Bearer secret-key", request.headers["authorization"])

        val body = JSONObject(request.body)
        assertEquals("你好", body.getString("text"))
        assertEquals("reference-1", body.getString("reference_id"))
        assertEquals("mp3", body.getString("format"))
        assertEquals(128, body.getInt("mp3_bitrate"))
        assertEquals("balanced", body.getString("latency"))
        assertEquals("zh", body.getString("language"))
        assertTrue(body.getBoolean("normalize"))
        assertFalse(body.has("prosody"))
        assertFalse(body.has("speed"))
        assertFalse(body.has("volume"))
    }

    @Test
    fun `inlines only whitelisted emotion bracket tag as text prefix`() {
        provider.synthesize(
            engine(),
            CloudTtsSynthesisRequest(text = "你好", voiceId = "r1", style = "[happy]"),
        )
        assertEquals("[happy]你好", JSONObject(captured.poll()!!.body).getString("text"))
    }

    @Test
    fun `strips non emotion bracket content before sending`() {
        provider.synthesize(
            engine(),
            CloudTtsSynthesisRequest(text = "[role]你好", voiceId = "r1", style = "[sad]"),
        )
        assertEquals("[sad]你好", JSONObject(captured.poll()!!.body).getString("text"))
    }

    @Test(expected = FishAudioException::class)
    fun `blank model is rejected before any request`() {
        try {
            provider.synthesize(
                engine(model = "  "),
                CloudTtsSynthesisRequest(text = "你好", voiceId = "r1"),
            )
        } finally {
            assertTrue(captured.isEmpty())
        }
    }

    @Test
    fun `blank or punctuation only text is filtered locally`() {
        val error = runCatching { fishSpeakableText("[happy] ，。！") }.exceptionOrNull()
        assertTrue(error is FishAudioException)
        assertEquals(FishAudioErrorKind.BadRequest, (error as FishAudioException).kind)
        // 剥离标签后仍有正文则正常保留。
        assertEquals("你好", fishSpeakableText("[happy]你好"))
    }

    @Test
    fun `classifies 401 as invalid api key`() {
        respondStatus = 401
        respondBody = """{"code":"invalid_api_key"}""".toByteArray()
        respondContentType = "application/json"

        val error = runCatching {
            provider.synthesize(engine(), CloudTtsSynthesisRequest(text = "你好", voiceId = "r1"))
        }.exceptionOrNull()

        assertTrue(error is FishAudioException)
        assertEquals(FishAudioErrorKind.InvalidApiKey, (error as FishAudioException).kind)
    }

    @Test
    fun `fetch voices parses pagination and writes voice portrait into traits json`() {
        respondContentType = "application/json"
        respondBody = """
            {"items":[{"_id":"voice-a","title":"温柔男声","description":"磁性低沉",
            "tags":["男声","磁性"],"samples":[{"audio":"https://cdn.example.com/a.mp3"}]}],
            "has_more":false}
        """.trimIndent().toByteArray()

        val voices = provider.fetchVoices(engine())

        assertEquals(1, voices.size)
        val voice = voices.single()
        assertEquals("voice-a", voice.id)
        assertEquals("温柔男声", voice.displayName)
        assertEquals("https://cdn.example.com/a.mp3", voice.sampleAudioUrl)
        val config = GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
        assertEquals("male", config.voiceGender)
        assertNotNull(config)
        assertTrue(captured.poll()!!.uri.startsWith("/v1/model"))
    }
}

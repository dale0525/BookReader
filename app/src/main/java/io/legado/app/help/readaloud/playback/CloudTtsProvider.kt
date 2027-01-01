package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

internal interface CloudTtsProvider {
    val type: CloudTtsProviderType
    fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor>
    fun synthesize(engine: CloudTtsEngine, request: CloudTtsSynthesisRequest): CloudTtsAudio

    /** 需要响应协程取消的 provider 覆盖它；默认保持阻塞实现不变，避免影响已有供应商。 */
    suspend fun synthesizeAsync(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio = synthesize(engine, request)
}

internal class CloudTtsProviderRegistry(
    providers: List<CloudTtsProvider> = listOf(FishAudioCloudTtsProvider()),
) {
    private val providersByType = providers.associateBy(CloudTtsProvider::type)

    fun get(type: CloudTtsProviderType): CloudTtsProvider =
        providersByType[type] ?: error("不支持的云 TTS 引擎：${type.storageValue}")
}

/**
 * Fish Audio 与音色试听专用客户端：不继承 HttpHelper 的 trust-all SSL / permissive hostnameVerifier，
 * 沿用 OkHttp 平台默认的 SSLSocketFactory、X509TrustManager 与 hostnameVerifier，
 * 并禁止 HTTPS 与明文 HTTP 之间跨协议重定向。
 */
private fun secureTtsHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

internal val fishAudioHttpClient: OkHttpClient by lazy {
    secureTtsHttpClient().newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .dispatcher(Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = DynamicConcurrencyLimiter.MAX_LIMIT
        })
        .build()
}

/** 匿名公共音色查询客户端：绝不带 Authorization/Cookie，也不跟随重定向携带任何敏感头。 */
internal val publicModelHttpClient: OkHttpClient by lazy {
    secureTtsHttpClient().newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()
}

internal val previewAudioHttpClient: OkHttpClient by lazy { secureTtsHttpClient() }

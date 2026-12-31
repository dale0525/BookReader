package io.legado.app.help.readaloud.playback

import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 最小可测的 Android MediaPlayer 薄封装，便于纯 JVM 单测验证 `start()` 与错误释放次序。 */
internal interface PreviewMediaPlayer {
    var onPrepared: (() -> Unit)?
    var onCompletion: (() -> Unit)?
    var onError: (() -> Unit)?
    fun setDataSource(path: String)
    fun prepareAsync()
    fun start()
    fun stop()
    fun release()
}

internal fun interface PreviewMediaPlayerFactory {
    fun create(): PreviewMediaPlayer
}

internal fun interface PreviewMainDispatcher {
    fun post(action: () -> Unit)
}

private class AndroidPreviewMediaPlayer : PreviewMediaPlayer {
    private val player = MediaPlayer()
    override var onPrepared: (() -> Unit)? = null
    override var onCompletion: (() -> Unit)? = null
    override var onError: (() -> Unit)? = null

    init {
        player.setOnPreparedListener { onPrepared?.invoke() }
        player.setOnCompletionListener { onCompletion?.invoke() }
        player.setOnErrorListener { _, _, _ ->
            onError?.invoke()
            true
        }
    }

    override fun setDataSource(path: String) {
        player.setDataSource(path)
    }

    override fun prepareAsync() {
        player.prepareAsync()
    }

    override fun start() {
        player.start()
    }

    override fun stop() {
        runCatching { player.stop() }
    }

    override fun release() {
        runCatching { player.release() }
    }
}

private class HandlerPreviewDispatcher : PreviewMainDispatcher {
    private val handler = Handler(Looper.getMainLooper())
    override fun post(action: () -> Unit) {
        handler.post(action)
    }
}

internal sealed interface PreviewAudioSource {
    data class Remote(val url: HttpUrl) : PreviewAudioSource
    data class Local(val file: File) : PreviewAudioSource
}

internal class PreviewAudioCancelledException : Exception("试听音频下载已取消")

/**
 * 按代际 token 串行化试听下载 Call 的注册/取消。
 *
 * 旧代线程即使在首次取消检查后被抢占，也会在 [register] 因 token 过期被拒绝，
 * 只取消自己的 Call，绝不会覆盖或误取消新代请求。
 */
internal class PreviewCallSlot {
    private val lock = Any()
    private var latestToken = Int.MIN_VALUE
    private var currentCall: Call? = null

    fun invalidate(token: Int) {
        synchronized(lock) {
            if (token > latestToken) latestToken = token
            currentCall?.cancel()
            currentCall = null
        }
    }

    fun register(token: Int, call: Call): Boolean = synchronized(lock) {
        if (token < latestToken) {
            call.cancel()
            false
        } else {
            currentCall?.cancel()
            latestToken = token
            currentCall = call
            true
        }
    }

    fun release(call: Call) {
        synchronized(lock) {
            if (currentCall === call) currentCall = null
        }
    }
}

private val PREVIEW_ANY_SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

/**
 * 严格区分远端音频与本地文件：
 * - 远端只允许 `https://`（本机环回 `localhost`/`127.0.0.1`/`[::1]` 允许 `http://` 供本地测试）；
 * - 其他 scheme（file/content/data 等）一律拒绝；
 * - 本地路径必须是绝对路径，且禁止任何 `..` 越界段。
 */
internal fun resolvePreviewAudioSource(raw: String): PreviewAudioSource {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "试听音频地址不能为空" }
    val hasScheme = trimmed.contains("://") ||
        (!trimmed.startsWith("/") && PREVIEW_ANY_SCHEME_REGEX.containsMatchIn(trimmed))
    if (hasScheme) {
        val url = trimmed.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("不支持的试听音频地址")
        val scheme = url.scheme.lowercase()
        val host = url.host.lowercase().removeSurrounding("[", "]")
        val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
        if (scheme != "https" && !(scheme == "http" && loopback)) {
            throw IllegalArgumentException("试听音频只允许 HTTPS（本机环回地址可用 HTTP）")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IllegalArgumentException("试听音频地址不允许包含账号密码")
        }
        return PreviewAudioSource.Remote(url)
    }
    if (!trimmed.startsWith("/")) {
        throw IllegalArgumentException("试听音频本地路径必须是绝对路径")
    }
    val segments = trimmed.split('/', '\\')
    if (segments.any { it == ".." }) {
        throw IllegalArgumentException("试听音频本地路径不允许包含 ..")
    }
    val file = File(trimmed)
    require(file.isAbsolute) { "试听音频本地路径必须是绝对路径" }
    return PreviewAudioSource.Local(file)
}

/** 缓存文件名用 SHA-256 摘要，避免 hashCode 撞名导致不同音色共用一份试听音频。 */
internal fun previewCacheFileName(url: String): String =
    "preview_audio_${sha256Hex(url.trim())}.cache"

/** 全部字节写完后原子 rename 发布；任何失败/取消都由调用方删掉临时文件并保证目标不出现半包。 */
internal fun publishPreviewCache(temp: File, target: File) {
    if (!temp.isFile || temp.length() <= 0L) throw IOException("试听音频为空")
    try {
        Files.move(
            temp.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun downloadPreviewAudioCore(
    url: HttpUrl,
    cacheDir: File,
    httpClient: OkHttpClient,
    registerCall: (Call) -> Boolean,
    releaseCall: (Call) -> Unit,
    isCancelled: () -> Boolean,
): File {
    cacheDir.mkdirs()
    val target = File(cacheDir, previewCacheFileName(url.toString()))
    if (target.isFile && target.length() > 0L) return target
    if (isCancelled()) throw PreviewAudioCancelledException()
    val temp = File.createTempFile("preview_audio_", ".part", cacheDir)
    val call = httpClient.newCall(Request.Builder().url(url).get().build())
    if (!registerCall(call)) {
        call.cancel()
        temp.delete()
        throw PreviewAudioCancelledException()
    }
    if (isCancelled()) {
        releaseCall(call)
        call.cancel()
        temp.delete()
        throw PreviewAudioCancelledException()
    }
    try {
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("试听音频下载失败：HTTP ${response.code}")
            }
            response.body.byteStream().use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
        }
        if (isCancelled() || call.isCanceled()) throw PreviewAudioCancelledException()
        if (temp.length() <= 0L) throw IOException("试听音频为空")
        publishPreviewCache(temp, target)
        return target
    } finally {
        releaseCall(call)
        if (temp.exists()) temp.delete()
    }
}

internal fun downloadPreviewAudio(
    url: HttpUrl,
    cacheDir: File,
    httpClient: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    isCancelled: () -> Boolean,
): File = downloadPreviewAudioCore(
    url = url,
    cacheDir = cacheDir,
    httpClient = httpClient,
    registerCall = { call ->
        !isCancelled() && activeCall.compareAndSet(null, call)
    },
    releaseCall = { call -> activeCall.compareAndSet(call, null) },
    isCancelled = isCancelled,
)

internal fun downloadPreviewAudio(
    url: HttpUrl,
    cacheDir: File,
    httpClient: OkHttpClient,
    callSlot: PreviewCallSlot,
    token: Int,
    isCancelled: () -> Boolean,
): File = downloadPreviewAudioCore(
    url = url,
    cacheDir = cacheDir,
    httpClient = httpClient,
    registerCall = { call -> callSlot.register(token, call) },
    releaseCall = { call -> callSlot.release(call) },
    isCancelled = isCancelled,
)

/**
 * 朗读音色试听用的轻量播放器。
 *
 * 支持本地文件与 Fish `samples[].audio` 这类 HTTPS 直链：
 * - 网络音频先异步下载到缓存文件（先写唯一 `.part`，完整校验后原子 rename；听过一次后下次零额度、秒出声），
 *   再用 `MediaPlayer.prepareAsync` 播放；
 * - `prepareAsync` 回调里先校验 token 与当前实例，成功 `start()` 后才通知 `onStarted`；
 * - `play` 会取消上一次未完成的下载 Call 并释放旧播放器，连点试听不会串音；
 * - `stop`/`release` 取消下载 Call、释放 MediaPlayer。
 */
class PreviewAudioPlayer internal constructor(
    private val cacheDir: File,
    private val httpClient: OkHttpClient,
    private val playerFactory: PreviewMediaPlayerFactory,
    private val dispatcher: PreviewMainDispatcher,
) {
    constructor(cacheDir: File) : this(
        cacheDir = cacheDir,
        httpClient = previewAudioHttpClient,
        playerFactory = PreviewMediaPlayerFactory { AndroidPreviewMediaPlayer() },
        dispatcher = HandlerPreviewDispatcher(),
    )

    var onStarted: (() -> Unit)? = null
    var onCompleted: (() -> Unit)? = null
    var onError: ((Throwable) -> Unit)? = null

    private val generation = AtomicInteger(0)
    private val callSlot = PreviewCallSlot()
    private var player: PreviewMediaPlayer? = null

    fun play(rawUrl: String) {
        val token = generation.incrementAndGet()
        callSlot.invalidate(token)
        releasePlayer()
        thread(name = "preview-audio", isDaemon = true) {
            val source = try {
                resolvePlaybackSource(rawUrl, token)
            } catch (error: Throwable) {
                if (token == generation.get()) {
                    dispatcher.post { if (token == generation.get()) onError?.invoke(error) }
                }
                return@thread
            }
            dispatcher.post {
                if (token == generation.get()) startPlayback(token, source)
            }
        }
    }

    fun stop() {
        val token = generation.incrementAndGet()
        callSlot.invalidate(token)
        releasePlayer()
    }

    fun release() {
        stop()
    }

    private fun resolvePlaybackSource(rawUrl: String, token: Int): String =
        when (val source = resolvePreviewAudioSource(rawUrl)) {
            is PreviewAudioSource.Local -> source.file.absolutePath
            is PreviewAudioSource.Remote -> downloadPreviewAudio(
                url = source.url,
                cacheDir = cacheDir,
                httpClient = httpClient,
                callSlot = callSlot,
                token = token,
                isCancelled = { token != generation.get() },
            ).absolutePath
        }

    private fun startPlayback(token: Int, source: String) {
        if (token != generation.get()) return
        releasePlayer()
        val mediaPlayer = playerFactory.create()
        player = mediaPlayer
        mediaPlayer.onPrepared = {
            if (token == generation.get() && player === mediaPlayer) {
                try {
                    mediaPlayer.start()
                    onStarted?.invoke()
                } catch (error: Throwable) {
                    if (player === mediaPlayer) releasePlayer()
                    if (token == generation.get()) onError?.invoke(error)
                }
            }
        }
        mediaPlayer.onCompletion = {
            if (player === mediaPlayer) releasePlayer()
            if (token == generation.get()) onCompleted?.invoke()
        }
        mediaPlayer.onError = {
            if (player === mediaPlayer) releasePlayer()
            if (token == generation.get()) {
                onError?.invoke(IllegalStateException("试听音频播放失败"))
            }
        }
        try {
            mediaPlayer.setDataSource(source)
            mediaPlayer.prepareAsync()
        } catch (error: Throwable) {
            if (player === mediaPlayer) releasePlayer()
            if (token == generation.get()) onError?.invoke(error)
        }
    }

    private fun releasePlayer() {
        val current = player ?: return
        player = null
        current.onPrepared = null
        current.onCompletion = null
        current.onError = null
        runCatching { current.stop() }
        runCatching { current.release() }
    }
}

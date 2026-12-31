package io.legado.app.help.readaloud.playback

import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import io.legado.app.help.http.okHttpClient
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import okhttp3.Request

/**
 * 朗读音色试听用的轻量播放器。
 *
 * 支持本地文件与 Fish `samples[].audio` 这类 HTTPS 直链：
 * - 网络音频先异步下载到缓存文件（听过一次后下次零额度、秒出声），再用
 *   [MediaPlayer.prepareAsync] 播放，避免在主线程同步下载/解码造成卡顿；
 * - [play] 会先取消上一次未完成的下载与播放，连点试听不会串音；
 * - [stop] / [release] 释放 [MediaPlayer] 与正在下载的线程资源。
 */
class PreviewAudioPlayer(private val cacheDir: File) {

    var onStarted: (() -> Unit)? = null
    var onCompleted: (() -> Unit)? = null
    var onError: ((Throwable) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)
    private var player: MediaPlayer? = null

    fun play(url: String) {
        val token = generation.incrementAndGet()
        releasePlayer()
        thread(name = "preview-audio", isDaemon = true) {
            val source = try {
                resolveSource(url)
            } catch (error: Throwable) {
                mainHandler.post { if (token == generation.get()) onError?.invoke(error) }
                return@thread
            }
            mainHandler.post {
                if (token == generation.get()) startPlayback(token, source)
            }
        }
    }

    fun stop() {
        generation.incrementAndGet()
        releasePlayer()
    }

    fun release() {
        stop()
    }

    private fun startPlayback(token: Int, source: String) {
        releasePlayer()
        val mediaPlayer = MediaPlayer()
        player = mediaPlayer
        mediaPlayer.setOnPreparedListener { if (token == generation.get()) onStarted?.invoke() }
        mediaPlayer.setOnCompletionListener {
            if (token == generation.get()) onCompleted?.invoke()
            if (token == generation.get()) releasePlayer()
        }
        mediaPlayer.setOnErrorListener { _, _, _ ->
            if (token == generation.get()) {
                onError?.invoke(IllegalStateException("试听音频播放失败"))
            }
            true
        }
        runCatching {
            mediaPlayer.setDataSource(source)
            mediaPlayer.prepareAsync()
        }.onFailure { error ->
            if (token == generation.get()) onError?.invoke(error)
            releasePlayer()
        }
    }

    /** 网络直链下载到缓存文件后返回本地路径；本地路径原样返回。 */
    private fun resolveSource(url: String): String {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return trimmed
        }
        val cacheFile = File(cacheDir, "preview_audio_${trimmed.hashCode()}.bin").apply {
            parentFile?.mkdirs()
        }
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            return cacheFile.absolutePath
        }
        val request = Request.Builder().url(trimmed).get().build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("试听音频下载失败：HTTP ${response.code}")
            response.body.byteStream().use { input ->
                cacheFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        if (cacheFile.length() == 0L) error("试听音频为空")
        return cacheFile.absolutePath
    }

    private fun releasePlayer() {
        val current = player ?: return
        player = null
        runCatching { current.stop() }
        runCatching { current.release() }
    }
}

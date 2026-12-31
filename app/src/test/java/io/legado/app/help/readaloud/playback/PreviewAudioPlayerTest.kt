package io.legado.app.help.readaloud.playback

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.legado.app.help.http.SSLHelper
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PreviewAudioPlayerTest {

    private lateinit var server: HttpServer
    private val executor = Executors.newCachedThreadPool()
    private val tempDir: File = Files.createTempDirectory("preview-test").toFile()

    @Volatile
    private var responder: (HttpExchange) -> Unit = { exchange ->
        respond(exchange, 200, byteArrayOf(1, 2, 3))
    }

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { exchange ->
            runCatching { responder(exchange) }
                .onFailure { runCatching { exchange.close() } }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.stop(0) }
        executor.shutdownNow()
        tempDir.deleteRecursively()
    }

    private fun respond(exchange: HttpExchange, status: Int, body: ByteArray) {
        exchange.responseHeaders.add("Content-Type", "audio/mpeg")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun loopbackUrl(path: String = "/a.mp3") =
        "http://127.0.0.1:${server.address.port}$path"

    private fun newClient() = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    @Test
    fun `resolve accepts https loopback http and absolute local path`() {
        assertTrue(
            resolvePreviewAudioSource("https://cdn.example.com/voice.mp3") is PreviewAudioSource.Remote,
        )
        assertTrue(resolvePreviewAudioSource("http://localhost:8080/a.mp3") is PreviewAudioSource.Remote)
        assertTrue(resolvePreviewAudioSource("http://127.0.0.1:8080/a.mp3") is PreviewAudioSource.Remote)
        assertTrue(resolvePreviewAudioSource("http://[::1]:8080/a.mp3") is PreviewAudioSource.Remote)
        assertTrue(resolvePreviewAudioSource("/data/user/0/app/cache/a.mp3") is PreviewAudioSource.Local)
    }

    @Test
    fun `resolve rejects non https remote schemes credentials and traversal paths`() {
        val invalid = listOf(
            "",
            "   ",
            "http://cdn.example.com/voice.mp3",
            "https://user:pass@cdn.example.com/voice.mp3",
            "https://user@cdn.example.com/voice.mp3",
            "file:///sdcard/a.mp3",
            "content://media/external/audio/1",
            "data:audio/mpeg;base64,AAAA",
            "ftp://cdn.example.com/a.mp3",
            "relative/a.mp3",
            "/data/../etc/passwd",
            "/data\\..\\secret.mp3",
            "https://",
        )
        for (raw in invalid) {
            val error = runCatching { resolvePreviewAudioSource(raw) }.exceptionOrNull()
            assertTrue("raw=$raw should be rejected", error is IllegalArgumentException)
        }
    }

    @Test
    fun `cache file name is sha256 of url`() {
        val url = "https://cdn.example.com/voice.mp3"
        val name = previewCacheFileName(url)
        assertEquals("preview_audio_${sha256Hex(url)}.cache", name)
        assertTrue(name.length > 64)
        assertNotEquals(name, previewCacheFileName("https://cdn.example.com/other.mp3"))
    }

    @Test
    fun `publish moves temp to target and rejects empty temp without touching target`() {
        val target = File(tempDir, "target.cache")
        val temp = File(tempDir, "target.part")
        temp.writeBytes(byteArrayOf(4, 5, 6))
        publishPreviewCache(temp, target)
        assertEquals(listOf<Byte>(4, 5, 6), target.readBytes().toList())
        assertFalse(temp.exists())

        val emptyTemp = File(tempDir, "empty.part")
        emptyTemp.writeBytes(ByteArray(0))
        val error = runCatching { publishPreviewCache(emptyTemp, target) }.exceptionOrNull()
        assertTrue(error is IOException)
        // 原目标内容必须保持完整，不能被空临时文件覆盖。
        assertEquals(listOf<Byte>(4, 5, 6), target.readBytes().toList())
        emptyTemp.delete()
    }

    @Test
    fun `download caches atomically reuses target and cleans temp on failure`() {
        val requests = AtomicInteger(0)
        responder = { exchange ->
            requests.incrementAndGet()
            respond(exchange, 200, byteArrayOf(7, 8, 9))
        }
        val cacheDir = File(tempDir, "cache")
        val client = newClient()
        val url = loopbackUrl("/ok.mp3").toHttpUrl()

        val file = downloadPreviewAudio(url, cacheDir, client, AtomicReference(), { false })
        assertTrue(file.isFile)
        assertEquals(listOf<Byte>(7, 8, 9), file.readBytes().toList())
        assertEquals(previewCacheFileName(url.toString()), file.name)
        assertTrue(cacheDir.listFiles()!!.none { it.name.endsWith(".part") })

        // 再次请求直接复用缓存文件，不再打网络。
        val again = downloadPreviewAudio(url, cacheDir, client, AtomicReference(), { false })
        assertEquals(file.absolutePath, again.absolutePath)
        assertEquals(1, requests.get())

        // 失败响应不产生目标文件、不残留 .part。
        responder = { exchange -> respond(exchange, 500, byteArrayOf(1)) }
        val failUrl = loopbackUrl("/fail.mp3").toHttpUrl()
        val error = runCatching {
            downloadPreviewAudio(failUrl, cacheDir, client, AtomicReference(), { false })
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertFalse(File(cacheDir, previewCacheFileName(failUrl.toString())).exists())
        assertTrue(cacheDir.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test
    fun `download cancelled before start makes no request and leaves no temp`() {
        val requests = AtomicInteger(0)
        responder = { exchange ->
            requests.incrementAndGet()
            respond(exchange, 200, byteArrayOf(1))
        }
        val cacheDir = File(tempDir, "cancel-cache")
        val url = loopbackUrl("/cancelled.mp3").toHttpUrl()
        val error = runCatching {
            downloadPreviewAudio(url, cacheDir, newClient(), AtomicReference(), { true })
        }.exceptionOrNull()
        assertTrue(error is PreviewAudioCancelledException)
        assertEquals(0, requests.get())
        assertTrue(cacheDir.listFiles()!!.none { it.name.endsWith(".part") })
        assertFalse(File(cacheDir, previewCacheFileName(url.toString())).exists())
    }

    @Test
    fun `player starts media after prepared and ignores stale callback`() {
        val players = mutableListOf<FakePreviewMediaPlayer>()
        val factory = PreviewMediaPlayerFactory {
            FakePreviewMediaPlayer().also { players += it }
        }
        val player = PreviewAudioPlayer(
            cacheDir = File(tempDir, "player-cache"),
            httpClient = newClient(),
            playerFactory = factory,
            dispatcher = PreviewMainDispatcher { it() },
        )
        val file1 = File(tempDir, "one.mp3").apply { writeBytes(byteArrayOf(1)) }
        val file2 = File(tempDir, "two.mp3").apply { writeBytes(byteArrayOf(2)) }
        val started = CountDownLatch(1)
        val startOrder = mutableListOf<String>()
        val startCount = AtomicInteger(0)
        player.onStarted = {
            startCount.incrementAndGet()
            players.lastOrNull()?.callOrder?.add("started")
            startOrder += "started"
            started.countDown()
        }

        player.play(file1.absolutePath)
        waitUntil { players.size == 1 }
        val first = players[0]
        assertTrue(first.preparedCalled.await(2, TimeUnit.SECONDS))
        // play 第二次会释放第一个播放器，旧 prepared 回调必须失效。
        player.play(file2.absolutePath)
        waitUntil { players.size == 2 }
        val second = players[1]
        assertTrue(second.preparedCalled.await(2, TimeUnit.SECONDS))
        second.savedPrepared!!.invoke()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertEquals(1, startCount.get())
        assertTrue(second.startCalled)
        assertEquals(listOf("start", "started"), second.callOrder)

        // 旧实例的过期回调不能再次 start 或通知 onStarted。
        first.savedPrepared!!.invoke()
        assertFalse(first.startCalled)
        assertEquals(1, startCount.get())
        // 第二次 play 时旧播放器已释放。
        assertTrue(first.released)
    }

    @Test
    fun `player error releases player before callback returns`() {
        val players = mutableListOf<FakePreviewMediaPlayer>()
        val player = PreviewAudioPlayer(
            cacheDir = File(tempDir, "error-cache"),
            httpClient = newClient(),
            playerFactory = PreviewMediaPlayerFactory {
                FakePreviewMediaPlayer().also { players += it }
            },
            dispatcher = PreviewMainDispatcher { it() },
        )
        val file = File(tempDir, "error.mp3").apply { writeBytes(byteArrayOf(1)) }
        val errored = CountDownLatch(1)
        val errorCount = AtomicInteger(0)
        player.onError = {
            errorCount.incrementAndGet()
            errored.countDown()
        }
        player.play(file.absolutePath)
        waitUntil { players.size == 1 }
        val fake = players[0]
        assertTrue(fake.preparedCalled.await(2, TimeUnit.SECONDS))
        val onError = fake.savedError!!
        onError.invoke()
        assertTrue(errored.await(2, TimeUnit.SECONDS))
        assertTrue("release must happen before onError returns", fake.released)
        assertEquals(1, errorCount.get())
    }

    @Test
    fun `stop cancels in-flight download and cleans temp`() {
        val requestStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        responder = { exchange ->
            requestStarted.countDown()
            releaseServer.await(5, TimeUnit.SECONDS)
            runCatching { respond(exchange, 200, byteArrayOf(1, 2, 3)) }
        }
        val cacheDir = File(tempDir, "stop-cache")
        val players = mutableListOf<FakePreviewMediaPlayer>()
        val player = PreviewAudioPlayer(
            cacheDir = cacheDir,
            httpClient = newClient(),
            playerFactory = PreviewMediaPlayerFactory {
                FakePreviewMediaPlayer().also { players += it }
            },
            dispatcher = PreviewMainDispatcher { it() },
        )
        val errorEvents = AtomicInteger(0)
        player.onError = { errorEvents.incrementAndGet() }
        try {
            player.play(loopbackUrl("/slow.mp3"))
            assertTrue(requestStarted.await(3, TimeUnit.SECONDS))
            val stopAt = System.currentTimeMillis()
            player.stop()
            assertTrue(System.currentTimeMillis() - stopAt < 2_000L)
            // 取消后 worker 退出并清理临时文件，目标缓存文件不产生。
            waitUntil(3_000L) {
                cacheDir.listFiles()?.any { it.name.endsWith(".part") } != true
            }
            val target = File(cacheDir, previewCacheFileName(loopbackUrl("/slow.mp3")))
            assertFalse(target.exists())
            // stop 递增 generation，旧任务取消不应上报错误，也不创建播放器。
            assertEquals(0, errorEvents.get())
            assertTrue(players.isEmpty())
        } finally {
            releaseServer.countDown()
        }
    }

    @Test
    fun `fish and preview clients use secure platform defaults and disable ssl redirects`() {
        val defaultClient = OkHttpClient()
        for (safe in listOf(fishAudioHttpClient, previewAudioHttpClient)) {
            assertFalse(safe.followSslRedirects)
            assertEquals(
                defaultClient.hostnameVerifier.javaClass,
                safe.hostnameVerifier.javaClass,
            )
            assertNotSame(SSLHelper.unsafeHostnameVerifier, safe.hostnameVerifier)
            assertNotSame(SSLHelper.unsafeSSLSocketFactory, safe.sslSocketFactory)
        }
        assertNotSame(fishAudioHttpClient, previewAudioHttpClient)
    }

    @Test
    fun `stale generation late registration cannot cancel newer download call`() {
        val client = OkHttpClient()
        val slot = PreviewCallSlot()

        // 新代已开始后旧代线程才注册：必须被拒并只取消旧 Call，绝不能误杀新 Call。
        val staleCall: Call = client.newCall(
            Request.Builder().url("http://127.0.0.1:1/stale").build(),
        )
        val newCall: Call = client.newCall(
            Request.Builder().url("http://127.0.0.1:1/new").build(),
        )
        slot.invalidate(2)
        assertTrue(slot.register(2, newCall))
        assertFalse(slot.register(1, staleCall))
        assertTrue(staleCall.isCanceled())
        assertFalse("stale late registration must not cancel newer call", newCall.isCanceled())
        slot.release(staleCall)
        assertFalse(newCall.isCanceled())

        // 旧代先占槽、随后新代 invalidate 时只取消旧 Call，新代注册不受旧代释放影响。
        val slot2 = PreviewCallSlot()
        val oldCall2: Call = client.newCall(
            Request.Builder().url("http://127.0.0.1:1/old").build(),
        )
        val newCall2: Call = client.newCall(
            Request.Builder().url("http://127.0.0.1:1/newer").build(),
        )
        slot2.invalidate(1)
        assertTrue(slot2.register(1, oldCall2))
        slot2.invalidate(2)
        assertTrue(oldCall2.isCanceled())
        assertTrue(slot2.register(2, newCall2))
        slot2.release(oldCall2)
        assertFalse(newCall2.isCanceled())
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private class FakePreviewMediaPlayer : PreviewMediaPlayer {
        override var onPrepared: (() -> Unit)? = null
        override var onCompletion: (() -> Unit)? = null
        override var onError: (() -> Unit)? = null
        var savedPrepared: (() -> Unit)? = null
        var savedError: (() -> Unit)? = null
        val preparedCalled = CountDownLatch(1)
        val callOrder = mutableListOf<String>()
        var startCalled = false
        var released = false

        override fun setDataSource(path: String) = Unit

        override fun prepareAsync() {
            savedPrepared = onPrepared
            savedError = onError
            preparedCalled.countDown()
        }

        override fun start() {
            startCalled = true
            callOrder += "start"
        }

        override fun stop() = Unit

        override fun release() {
            released = true
            callOrder += "release"
        }
    }
}

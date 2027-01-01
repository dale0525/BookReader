package io.legado.app.help.readaloud.playback

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class DynamicConcurrencyLimiterTest {

    @Test
    fun `default limit is five and clamps to one through sixteen`() {
        val limiter = DynamicConcurrencyLimiter()
        assertEquals(5, limiter.currentLimit)
        limiter.setLimit(0)
        assertEquals(1, limiter.currentLimit)
        limiter.setLimit(-10)
        assertEquals(1, limiter.currentLimit)
        limiter.setLimit(17)
        assertEquals(16, limiter.currentLimit)
        limiter.setLimit(99)
        assertEquals(16, limiter.currentLimit)
        assertEquals(0, limiter.inFlightCount)
    }

    @Test
    fun `default limiter runs at most five tasks concurrently`() = runBlocking {
        val limiter = DynamicConcurrencyLimiter()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val fiveStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val jobs = (0 until 7).map {
            async(Dispatchers.Default) {
                limiter.withPermit {
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    if (now == 5) fiveStarted.complete(Unit)
                    release.await()
                    active.decrementAndGet()
                }
            }
        }
        withTimeout(5_000) { fiveStarted.await() }
        delay(150)
        assertEquals(5, peak.get())
        assertEquals(5, limiter.inFlightCount)
        release.complete(Unit)
        jobs.awaitAll()
        assertEquals(0, limiter.inFlightCount)
    }

    @Test
    fun `lowering limit keeps in-flight tasks and constrains later tasks`() = runBlocking {
        val limiter = DynamicConcurrencyLimiter(3)
        val active = AtomicInteger(0)
        val threeStarted = CompletableDeferred<Unit>()
        val releaseFirstWave = CompletableDeferred<Unit>()
        val firstWave = (0 until 3).map {
            async(Dispatchers.Default) {
                limiter.withPermit {
                    val now = active.incrementAndGet()
                    if (now == 3) threeStarted.complete(Unit)
                    releaseFirstWave.await()
                    active.decrementAndGet()
                }
            }
        }
        withTimeout(5_000) { threeStarted.await() }
        limiter.setLimit(1)
        assertEquals(1, limiter.currentLimit)

        val secondWaveStarted = AtomicInteger(0)
        val secondWaveActive = AtomicInteger(0)
        val secondWavePeak = AtomicInteger(0)
        val secondWave = (0 until 2).map {
            async(Dispatchers.Default) {
                limiter.withPermit {
                    secondWaveStarted.incrementAndGet()
                    val now = secondWaveActive.incrementAndGet()
                    secondWavePeak.updateAndGet { maxOf(it, now) }
                    delay(50)
                    secondWaveActive.decrementAndGet()
                }
            }
        }
        delay(150)
        // 在途的 3 个不被杀、不被阻塞
        assertEquals(3, active.get())
        assertEquals(0, secondWaveStarted.get())

        releaseFirstWave.complete(Unit)
        firstWave.awaitAll()
        secondWave.awaitAll()
        assertEquals(2, secondWaveStarted.get())
        assertEquals(1, secondWavePeak.get())
        assertEquals(0, limiter.inFlightCount)
    }

    @Test
    fun `raising limit wakes queued tasks immediately`() = runBlocking {
        val limiter = DynamicConcurrencyLimiter(1)
        val gate = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val started = AtomicInteger(0)
        val jobs = (0 until 3).map {
            async(Dispatchers.Default) {
                limiter.withPermit {
                    if (started.incrementAndGet() == 1) firstStarted.complete(Unit)
                    gate.await()
                }
            }
        }
        withTimeout(5_000) { firstStarted.await() }
        delay(100)
        assertEquals(1, started.get())

        limiter.setLimit(3)
        withTimeout(5_000) {
            while (started.get() < 3) delay(5)
        }
        assertEquals(3, started.get())
        assertEquals(3, limiter.inFlightCount)

        gate.complete(Unit)
        jobs.awaitAll()
        assertEquals(0, limiter.inFlightCount)
    }

    @Test
    fun `cancelling a queued waiter does not leak a permit`() = runBlocking {
        val limiter = DynamicConcurrencyLimiter(1)
        val gate = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val first = launch(Dispatchers.Default) {
            limiter.withPermit {
                firstStarted.complete(Unit)
                gate.await()
            }
        }
        withTimeout(5_000) { firstStarted.await() }
        val queued = launch(Dispatchers.Default) {
            limiter.withPermit { error("cancelled waiter must never run") }
        }
        delay(100)
        queued.cancelAndJoin()
        gate.complete(Unit)
        first.join()
        assertEquals(0, limiter.inFlightCount)

        val ran = CompletableDeferred<Unit>()
        val next = launch(Dispatchers.Default) {
            limiter.withPermit { ran.complete(Unit) }
        }
        withTimeout(5_000) { ran.await() }
        next.join()
        assertEquals(0, limiter.inFlightCount)
    }

    @Test
    fun `cancelling a waiter after permit grant releases the permit`() = runBlocking {
        val limiter = DynamicConcurrencyLimiter(1)
        val gate = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val first = launch {
            limiter.withPermit {
                firstStarted.complete(Unit)
                gate.await()
            }
        }
        firstStarted.await()

        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit { error("cancelled waiter must never run") }
        }
        // second 已在队列中等待；调大上限会立即把 permit 授给它。
        limiter.setLimit(2)
        // 续体尚未调度执行前取消：必须归还已授出的 permit。
        second.cancel()
        gate.complete(Unit)
        first.join()
        second.join()
        assertEquals(0, limiter.inFlightCount)

        limiter.setLimit(1)
        val ran = CompletableDeferred<Unit>()
        val third = launch {
            limiter.withPermit { ran.complete(Unit) }
        }
        withTimeout(5_000) { ran.await() }
        third.join()
        assertEquals(0, limiter.inFlightCount)
    }
}

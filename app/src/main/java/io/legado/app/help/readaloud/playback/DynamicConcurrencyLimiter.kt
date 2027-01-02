package io.legado.app.help.readaloud.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * 可运行时调整上限的协程并发限制器（默认 5，钳制 1..16）。
 *
 * - 调大上限立即唤醒排队者；调小不打断在途任务，等 inFlight 降到新上限以下再放行后续请求。
 * - 取消安全：排队中被取消的 waiter 会从队列移除；已获 permit 但尚未进入 block 就被取消的
 *   waiter 会归还 permit，绝不泄漏。
 */
class DynamicConcurrencyLimiter(
    initialLimit: Int = DEFAULT_LIMIT,
) {
    private class Waiter {
        val signal = CompletableDeferred<Unit>()
        var granted = false
    }

    private val lock = Any()
    private var limit = initialLimit.coerceIn(MIN_LIMIT, MAX_LIMIT)
    private var inFlight = 0
    private val highPriorityWaiters = ArrayDeque<Waiter>()
    private val lowPriorityWaiters = ArrayDeque<Waiter>()

    val currentLimit: Int
        get() = synchronized(lock) { limit }

    val inFlightCount: Int
        get() = synchronized(lock) { inFlight }

    fun setLimit(newLimit: Int) {
        val clamped = newLimit.coerceIn(MIN_LIMIT, MAX_LIMIT)
        val toWake = synchronized(lock) {
            if (clamped == limit) return
            limit = clamped
            drainWaitersLocked()
        }
        toWake.forEach { it.signal.complete(Unit) }
    }

    suspend fun <T> withPermit(block: suspend () -> T): T =
        withPermitInternal(lowPriority = false, block = block)

    /**
     * 低优先级许可：仅当没有高优先级（实时播放）等待者时才占用许可或排队；
     * 预下载/预合成使用该入口，避免整章排队把当前章实时 cue 饿死。
     */
    suspend fun <T> withLowPriorityPermit(block: suspend () -> T): T =
        withPermitInternal(lowPriority = true, block = block)

    private suspend fun <T> withPermitInternal(
        lowPriority: Boolean,
        block: suspend () -> T,
    ): T {
        acquire(lowPriority)
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire(lowPriority: Boolean) {
        val waiter: Waiter? = synchronized(lock) {
            if (inFlight < limit && (!lowPriority || highPriorityWaiters.isEmpty())) {
                inFlight++
                null
            } else {
                Waiter().also { waiter ->
                    if (lowPriority) lowPriorityWaiters.addLast(waiter)
                    else highPriorityWaiters.addLast(waiter)
                }
            }
        }
        if (waiter == null) return
        try {
            waiter.signal.await()
        } catch (e: CancellationException) {
            var releaseNeeded = false
            synchronized(lock) {
                if (waiter.granted) {
                    releaseNeeded = true
                } else if (lowPriority) {
                    lowPriorityWaiters.remove(waiter)
                } else {
                    highPriorityWaiters.remove(waiter)
                }
            }
            if (releaseNeeded) release()
            throw e
        }
    }

    private fun release() {
        val toWake = synchronized(lock) {
            if (inFlight > 0) inFlight--
            drainWaitersLocked()
        }
        toWake.forEach { it.signal.complete(Unit) }
    }

    private fun drainWaitersLocked(): List<Waiter> {
        var woken: MutableList<Waiter>? = null
        while (inFlight < limit) {
            val waiter = highPriorityWaiters.removeFirstOrNull()
                ?: lowPriorityWaiters.removeFirstOrNull()
                ?: break
            waiter.granted = true
            inFlight++
            (woken ?: ArrayList<Waiter>().also { woken = it }).add(waiter)
        }
        return woken.orEmpty()
    }

    companion object {
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 16
        const val DEFAULT_LIMIT = 5
    }
}

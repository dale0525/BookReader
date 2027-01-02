package io.legado.app.help.readaloud.playback

import io.legado.app.utils.MD5Utils
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChapterAudioPreCacheCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun testScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun item(
        bookUrl: String = "book",
        chapterIndex: Int = 0,
        chapterTitle: String = "第${chapterIndex + 1}章",
        cueIndex: Int = 0,
    ): PreCacheCueItem {
        val content = "${chapterTitle}第${cueIndex + 1}句"
        val sourceKey = "http:voice-1:1:10:speaker:neutral:v1:[]:5:0::https://example.test/tts"
        return PreCacheCueItem(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            chapterTitle = chapterTitle,
            cueIndex = cueIndex,
            content = content,
            fileName = preCacheSpeakFileName(content, chapterTitle, sourceKey, speechRate = 15),
            sourceKey = sourceKey,
        )
    }

    private fun plan(
        bookUrl: String = "book",
        chapterIndex: Int = 0,
        count: Int = 4,
    ): PreCacheChapterPlan {
        val title = "第${chapterIndex + 1}章"
        return PreCacheChapterPlan(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            chapterTitle = title,
            items = (0 until count).map { cueIndex ->
                item(bookUrl, chapterIndex, title, cueIndex)
            },
        )
    }

    private suspend fun awaitState(
        coordinator: ChapterAudioPreCacheCoordinator,
        timeoutMs: Long = 5_000L,
        predicate: (ChapterPreCacheState) -> Boolean,
    ): ChapterPreCacheState {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = coordinator.state.value
        while (System.currentTimeMillis() < deadline) {
            last = coordinator.state.value
            if (predicate(last)) return last
            delay(5)
        }
        throw AssertionError("状态未满足条件，最后状态=$last")
    }

    @Test
    fun `cache file name matches md5SpeakFileName contract`() {
        val content = "你好，世界"
        val chapterTitle = "第一章 启程"
        val sourceKey = "http:voice-1:2:10:spk:cheerful:v1:[]:5:0::https://example.test/tts"
        val speechRate = 15
        val expected = MD5Utils.md5Encode16(chapterTitle) + "_" +
            MD5Utils.md5Encode16(speakFileKeyMaterial(sourceKey, speechRate, content))
        assertEquals(expected, preCacheSpeakFileName(content, chapterTitle, sourceKey, speechRate))

        val item = PreCacheCueItem(
            bookUrl = "book",
            chapterIndex = 0,
            chapterTitle = chapterTitle,
            cueIndex = 0,
            content = content,
            fileName = preCacheSpeakFileName(content, chapterTitle, sourceKey, speechRate),
        )
        assertEquals(expected, item.fileName)
        assertNotEquals(
            expected,
            preCacheSpeakFileName(content, chapterTitle, sourceKey, speechRate + 10),
        )
        // 云端源键不含全局语速，与 speakFileKeyMaterial 的 cloud 分支一致
        val cloudSource = "cloud:voice-1:2:provider:fish:model:free:base::options:x"
        assertEquals(
            preCacheSpeakFileName(content, chapterTitle, cloudSource, 5),
            preCacheSpeakFileName(content, chapterTitle, cloudSource, 40),
        )
    }

    @Test
    fun `synthesis concurrency never exceeds maxConcurrency`() = runBlocking {
        val scope = testScope()
        try {
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val synthesized = AtomicInteger(0)
            val chapterPlan = plan(count = 8)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { false },
                synthesize = {
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    try {
                        delay(30)
                        synthesized.incrementAndGet()
                        Result.success(Unit)
                    } finally {
                        active.decrementAndGet()
                    }
                },
                maxConcurrency = 2,
                retryDelayMs = 0L,
            )
            coordinator.start("book", 0)
            val state = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Completed }
            assertEquals(8, synthesized.get())
            assertTrue("并发峰值应 <= 2，实际 ${peak.get()}", peak.get() <= 2)
            assertEquals(8, state.cachedCount)
            assertEquals(8, state.totalCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `already cached items are skipped and progress starts from hits`() = runBlocking {
        val scope = testScope()
        try {
            val chapterPlan = plan(count = 4)
            val synthesized = CopyOnWriteArrayList<Int>()
            val observed = CopyOnWriteArrayList<ChapterPreCacheState>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { it.cueIndex == 0 || it.cueIndex == 2 },
                synthesize = { item ->
                    synthesized += item.cueIndex
                    delay(20)
                    Result.success(Unit)
                },
                maxConcurrency = 2,
                retryDelayMs = 0L,
                onStateChanged = { observed += it },
            )
            coordinator.start("book", 0)
            val state = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Completed }
            assertEquals(listOf(1, 3), synthesized.sorted())
            assertEquals(4, state.cachedCount)
            assertEquals(4, state.totalCount)
            assertEquals(0, state.failedCount)
            assertTrue(state.isAllCached)
            assertTrue(
                observed.any {
                    it.status == ChapterPreCacheStatus.Running &&
                        it.totalCount == 4 && it.cachedCount == 2
                }
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancel keeps committed mp3 files and marks Cancelled`() = runBlocking {
        val scope = testScope()
        val gate = CompletableDeferred<Unit>()
        try {
            val dir = tempFolder.newFolder("cancel")
            val chapterPlan = plan(chapterIndex = 0, count = 4)
            val firstFileWritten = CompletableDeferred<File>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { item ->
                    File(dir, "${item.fileName}.mp3").let { it.isFile && it.length() > 0 }
                },
                synthesize = { item ->
                    val file = File(dir, "${item.fileName}.mp3")
                    file.writeBytes(byteArrayOf(1, 2, 3))
                    firstFileWritten.complete(file)
                    gate.await()
                    Result.success(Unit)
                },
                maxConcurrency = 2,
                retryDelayMs = 0L,
            )
            coordinator.start("book", 0)
            val keptFile = withTimeout(5_000) { firstFileWritten.await() }
            assertTrue(keptFile.isFile && keptFile.length() > 0)

            coordinator.cancel()
            val cancelled = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Cancelled }
            assertEquals(ChapterPreCacheStatus.Cancelled, cancelled.status)
            // 取消只停协程，已落盘 .mp3 保留
            assertTrue(keptFile.isFile && keptFile.length() > 0)
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `new chapter start isolates old generation and keeps previous files`() = runBlocking {
        val scope = testScope()
        val gate = CompletableDeferred<Unit>()
        try {
            val dir = tempFolder.newFolder("generation")
            val chapter0 = plan(chapterIndex = 0, count = 4)
            val chapter1 = plan(chapterIndex = 1, count = 2)
            val firstFileWritten = CompletableDeferred<File>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, chapterIndex ->
                    when (chapterIndex) {
                        0 -> chapter0
                        1 -> chapter1
                        else -> null
                    }
                },
                isCached = { item ->
                    File(dir, "${item.fileName}.mp3").let { it.isFile && it.length() > 0 }
                },
                synthesize = { item ->
                    val file = File(dir, "${item.fileName}.mp3")
                    if (item.chapterIndex == 0) {
                        file.writeBytes(byteArrayOf(1, 2, 3))
                        firstFileWritten.complete(file)
                        gate.await()
                        Result.success(Unit)
                    } else {
                        file.writeBytes(byteArrayOf(4, 5))
                        Result.success(Unit)
                    }
                },
                maxConcurrency = 2,
                retryDelayMs = 0L,
            )
            coordinator.start("book", 0)
            val oldFile = withTimeout(5_000) { firstFileWritten.await() }
            assertTrue(oldFile.isFile)

            // 不等待旧任务收尾，直接启动新章：代际递增使旧回调无法污染新章状态
            coordinator.start("book", 1)
            val completed = awaitState(coordinator) {
                it.status == ChapterPreCacheStatus.Completed && it.chapterIndex == 1
            }
            assertEquals(1, completed.chapterIndex)
            assertEquals(2, completed.cachedCount)
            assertEquals(2, completed.totalCount)
            assertEquals(0, completed.failedCount)
            assertTrue(oldFile.isFile)

            delay(80)
            val finalState = coordinator.state.value
            assertEquals(ChapterPreCacheStatus.Completed, finalState.status)
            assertEquals(1, finalState.chapterIndex)
            assertEquals(2, finalState.cachedCount)
            assertEquals(2, finalState.totalCount)
            assertEquals(0, finalState.failedCount)
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `precache only caches current chapter and never silently loads next chapter`() = runBlocking {
        val scope = testScope()
        try {
            val loadedChapters = CopyOnWriteArrayList<Int>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, chapterIndex ->
                    loadedChapters += chapterIndex
                    plan(chapterIndex = chapterIndex, count = 2)
                },
                isCached = { false },
                synthesize = { Result.success(Unit) },
                maxConcurrency = 2,
                retryDelayMs = 0L,
            )
            coordinator.start("book", 0)
            val state = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Completed }
            assertEquals(listOf(0), loadedChapters)
            assertEquals(2, state.cachedCount)
            assertEquals(2, state.totalCount)
            assertTrue(state.isAllCached)
            assertTrue(state.isChapterAudioCached)
            assertEquals(0, state.stateFor("book", 1).totalCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `running with all blocks present is not reported as cached`() {
        val running = ChapterPreCacheState(
            bookUrl = "book",
            chapterIndex = 0,
            status = ChapterPreCacheStatus.Running,
            cachedCount = 4,
            totalCount = 4,
        )
        assertFalse(running.isAllCached)
        assertFalse(running.isChapterAudioCached)
        assertTrue(
            running.copy(status = ChapterPreCacheStatus.Completed).isChapterAudioCached
        )
        assertFalse(
            running.copy(
                status = ChapterPreCacheStatus.Completed,
                cachedCount = 0,
                totalCount = 0,
            ).isChapterAudioCached
        )
    }

    @Test
    fun `single sentence failure is counted while remaining sentences continue`() = runBlocking {
        val scope = testScope()
        try {
            val chapterPlan = plan(count = 4)
            val calls = CopyOnWriteArrayList<Int>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { false },
                synthesize = { item ->
                    calls += item.cueIndex
                    if (item.cueIndex == 1) {
                        Result.failure(IllegalStateException("boom"))
                    } else {
                        delay(10)
                        Result.success(Unit)
                    }
                },
                maxConcurrency = 2,
                retryDelayMs = 0L,
            )
            coordinator.start("book", 0)
            val state = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Failed }
            assertEquals(3, state.cachedCount)
            assertEquals(4, state.totalCount)
            assertEquals(1, state.failedCount)
            assertNotNull(state.errorMessage)
            assertFalse(state.isAllCached)
            assertEquals(setOf(0, 1, 2, 3), calls.toSet())
            // 单句失败会重试一次后计入 failedCount
            assertEquals(2, calls.count { it == 1 })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `probeChapter reflects disk cache in idle and does not disturb running task`() = runBlocking {
        val scope = testScope()
        try {
            val dir = tempFolder.newFolder("probe")
            val chapter0 = plan(bookUrl = "book", chapterIndex = 0, count = 4)
            val chapter1 = plan(bookUrl = "book", chapterIndex = 1, count = 2)
            File(dir, "${chapter0.items[0].fileName}.mp3").writeBytes(byteArrayOf(1))
            File(dir, "${chapter0.items[2].fileName}.mp3").writeBytes(byteArrayOf(1))
            val synthesizeCalls = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, chapterIndex ->
                    when (chapterIndex) {
                        0 -> chapter0
                        1 -> chapter1
                        else -> null
                    }
                },
                isCached = { item ->
                    File(dir, "${item.fileName}.mp3").let { it.isFile && it.length() > 0 }
                },
                synthesize = {
                    synthesizeCalls.incrementAndGet()
                    gate.await()
                    Result.success(Unit)
                },
                maxConcurrency = 2,
                retryDelayMs = 0L,
            )
            val idle = coordinator.probeChapter("book", 0)
            assertEquals(ChapterPreCacheStatus.Idle, idle.status)
            assertEquals(2, idle.cachedCount)
            assertEquals(4, idle.totalCount)
            assertEquals(0, synthesizeCalls.get())
            assertEquals(idle, coordinator.state.value)

            coordinator.start("book", 1)
            awaitState(coordinator) {
                it.status == ChapterPreCacheStatus.Running && it.chapterIndex == 1
            }
            val snapshot = coordinator.probeChapter("book", 0)
            assertEquals(2, snapshot.cachedCount)
            assertEquals(4, snapshot.totalCount)
            val running = coordinator.state.value
            assertEquals(ChapterPreCacheStatus.Running, running.status)
            assertEquals(1, running.chapterIndex)
            coordinator.cancel()
            awaitState(coordinator) { it.status == ChapterPreCacheStatus.Cancelled }
            Unit
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `default concurrency is five`() = runBlocking {
        val scope = testScope()
        try {
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val fiveStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val chapterPlan = plan(count = 10)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { false },
                synthesize = {
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    if (now == 5) fiveStarted.complete(Unit)
                    release.await()
                    active.decrementAndGet()
                    Result.success(Unit)
                },
                retryDelayMs = 0L,
            )
            assertEquals(5, coordinator.currentMaxConcurrency)
            coordinator.start("book", 0)
            withTimeout(5_000) { fiveStarted.await() }
            delay(150)
            assertEquals(5, peak.get())
            release.complete(Unit)
            val state = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Completed }
            assertEquals(10, state.cachedCount)
            assertEquals(10, state.totalCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `dynamic concurrency change takes effect immediately and clamps to range`() = runBlocking {
        val scope = testScope()
        try {
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val threeStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val chapterPlan = plan(count = 8)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { false },
                synthesize = {
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    if (now == 3) threeStarted.complete(Unit)
                    release.await()
                    active.decrementAndGet()
                    Result.success(Unit)
                },
                maxConcurrency = 1,
                retryDelayMs = 0L,
            )
            coordinator.start("book", 0)
            val deadline = System.currentTimeMillis() + 3_000L
            while (active.get() < 1 && System.currentTimeMillis() < deadline) delay(5)
            delay(100)
            assertEquals(1, peak.get())
            assertEquals(1, coordinator.currentMaxConcurrency)

            coordinator.updateMaxConcurrency(3)
            assertEquals(3, coordinator.currentMaxConcurrency)
            withTimeout(5_000) { threeStarted.await() }
            assertEquals(3, active.get())

            release.complete(Unit)
            val state = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Completed }
            assertEquals(8, state.cachedCount)
            assertEquals(3, peak.get())

            coordinator.updateMaxConcurrency(99)
            assertEquals(16, coordinator.currentMaxConcurrency)
            coordinator.updateMaxConcurrency(0)
            assertEquals(1, coordinator.currentMaxConcurrency)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `fish audio typed errors are not retried by coordinator`() = runBlocking {
        val scope = testScope()
        try {
            listOf(FishAudioError.classify(401), FishAudioError.classify(503)).forEach { error ->
                val attempts = AtomicInteger(0)
                val coordinator = ChapterAudioPreCacheCoordinator(
                    scope = scope,
                    loadChapterItems = { _, _ -> plan(count = 1) },
                    isCached = { false },
                    synthesize = {
                        attempts.incrementAndGet()
                        Result.failure(error)
                    },
                    maxConcurrency = 1,
                    retryDelayMs = 0L,
                )
                coordinator.start("book", 0)
                val state = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Failed }
                assertEquals("强类型错误不能二次重试: $error", 1, attempts.get())
                assertEquals(1, state.failedCount)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelled waiter keeps lock for others and existing mp3 stays intact`() = runBlocking {
        val registry = KeyedMutexRegistry()
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            registry.withLock("sentence") {
                holderEntered.complete(Unit)
                releaseHolder.await()
            }
        }
        withTimeout(5_000) { holderEntered.await() }
        val waiter = launch(Dispatchers.Default) {
            registry.withLock("sentence") { }
        }
        delay(80)
        waiter.cancelAndJoin()
        assertTrue("等待者取消不能移除他人持有的锁", registry.containsKey("sentence"))
        val nextRan = CompletableDeferred<Unit>()
        val next = launch(Dispatchers.Default) {
            registry.withLock("sentence") { nextRan.complete(Unit) }
        }
        delay(50)
        assertFalse(nextRan.isCompleted)
        releaseHolder.complete(Unit)
        holder.join()
        withTimeout(5_000) { nextRan.await() }
        next.join()
        assertFalse(registry.containsKey("sentence"))

        val dir = tempFolder.newFolder("part-files")
        val target = File(dir, "sentence.mp3").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val part1 = createUniqueSpeakPartFile(dir, "sentence.mp3")
        val part2 = createUniqueSpeakPartFile(dir, "sentence.mp3")
        assertNotEquals(part1, part2)
        assertTrue(part1.name.endsWith(".part"))
        part1.writeBytes(byteArrayOf(1))
        // 模拟取消：只删自己的 .part，既有正式 .mp3 不被触碰
        part1.delete()
        assertTrue(target.readBytes().contentEquals(byteArrayOf(9, 9, 9)))
        val emptyPart = createUniqueSpeakPartFile(dir, "sentence.mp3")
        assertFalse(commitSpeakPartFile(emptyPart, target))
        assertTrue(target.readBytes().contentEquals(byteArrayOf(9, 9, 9)))
        val completePart = createUniqueSpeakPartFile(dir, "sentence.mp3")
        completePart.writeBytes(byteArrayOf(4, 5))
        assertTrue(commitSpeakPartFile(completePart, target))
        assertTrue(target.readBytes().contentEquals(byteArrayOf(4, 5)))
        part2.delete()
        Unit
    }

    @Test
    fun `task touch flag is captured per run and cached hits register once`() = runBlocking {
        val scope = testScope()
        try {
            val dir = tempFolder.newFolder("touch-flag")
            val chapterPlan = plan(chapterIndex = 0, count = 2)
            val hitTouches = CopyOnWriteArrayList<Boolean>()
            val synthTouches = CopyOnWriteArrayList<Boolean>()
            val cachedCallbacks = AtomicInteger(0)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { item ->
                    File(dir, "${item.fileName}.mp3").let { it.isFile && it.length() > 0 }
                },
                synthesize = { error("应使用带任务标记的 synthesizeWithTouch") },
                synthesizeWithTouch = { item, touch ->
                    synthTouches += touch
                    File(dir, "${item.fileName}.mp3").writeBytes(byteArrayOf(1, 2))
                    Result.success(Unit)
                },
                maxConcurrency = 1,
                retryDelayMs = 0L,
                onItemCached = { cachedCallbacks.incrementAndGet() },
                onCacheHit = { _, touch -> hitTouches += touch },
            )
            File(dir, "${chapterPlan.items[0].fileName}.mp3").writeBytes(byteArrayOf(1))

            val generation = coordinator.prepareStart("book", 0)
            coordinator.run(
                bookUrl = "book",
                chapterIndex = 0,
                preparedGeneration = generation,
                touchChapterAccess = true,
            )
            awaitState(coordinator) { it.status == ChapterPreCacheStatus.Completed }

            assertEquals(listOf(true), hitTouches)
            assertEquals(listOf(true), synthTouches)
            assertEquals(2, cachedCallbacks.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `exemption matches exact cached mp3 and probe does not register`() = runBlocking {
        val title = "第一章 启程"
        val fileNameA = preCacheSpeakFileName("你好", title, "http:key-a", 15) + ".mp3"
        val fileNameB = preCacheSpeakFileName("你好", title, "http:key-b", 15) + ".mp3"
        assertNotEquals(fileNameA, fileNameB)
        val store = PreCacheExemptionStore(maxEntries = 2, ttlMs = 1_000L, now = { 0L })
        store.remember(fileNameA)
        assertTrue(store.isExempt(fileNameA))
        // 同标题不同文件（同名异章/不同句）不得被误豁免
        assertFalse(store.isExempt(fileNameB))
        assertFalse(store.isExempt("$fileNameA.part"))
        assertFalse(store.isExempt("tts_cache_index.json"))
        store.remember("b.mp3")
        store.remember("c.mp3")
        assertEquals(2, store.size())
        assertFalse(store.isExempt(fileNameA))

        val scope = testScope()
        try {
            val dir = tempFolder.newFolder("probe-no-exempt")
            val chapterPlan = plan(chapterIndex = 0, count = 2)
            val registered = AtomicInteger(0)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { item ->
                    File(dir, "${item.fileName}.mp3").let { it.isFile && it.length() > 0 }
                },
                synthesize = { Result.success(Unit) },
                maxConcurrency = 1,
                retryDelayMs = 0L,
                onItemCached = { registered.incrementAndGet() },
            )
            File(dir, "${chapterPlan.items[0].fileName}.mp3").writeBytes(byteArrayOf(1))
            val probed = coordinator.probeChapter("book", 0)
            assertEquals(1, probed.cachedCount)
            assertEquals("只读探测不得登记豁免", 0, registered.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `commit failure keeps existing mp3 and deletes part file`() {
        val dir = tempFolder.newFolder("atomic-fail")
        val target = File(dir, "sentence.mp3").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val part = createUniqueSpeakPartFile(dir, "sentence.mp3")
        part.writeBytes(byteArrayOf(4, 5))
        val committed = commitSpeakPartFile(
            part = part,
            target = target,
            atomicMove = { _, _ ->
                throw AtomicMoveNotSupportedException(null, null, "unsupported")
            },
            renameFallback = { _, _ -> false },
        )
        assertFalse(committed)
        assertFalse("失败后必须删除唯一 .part", part.exists())
        assertTrue("既有正式 .mp3 不能被破坏", target.readBytes().contentEquals(byteArrayOf(9, 9, 9)))
    }

    @Test
    fun `atomic move unsupported falls back to same directory rename`() {
        val dir = tempFolder.newFolder("atomic-fallback")
        val target = File(dir, "sentence.mp3").apply { writeBytes(byteArrayOf(9)) }
        val part = createUniqueSpeakPartFile(dir, "sentence.mp3")
        part.writeBytes(byteArrayOf(4, 5))
        var fallbackCalled = false
        val committed = commitSpeakPartFile(
            part = part,
            target = target,
            atomicMove = { _, _ ->
                throw AtomicMoveNotSupportedException(null, null, "unsupported")
            },
            renameFallback = { source, destination ->
                fallbackCalled = true
                source.renameTo(destination)
            },
        )
        assertTrue(committed)
        assertTrue(fallbackCalled)
        assertFalse(part.exists())
        assertTrue(target.readBytes().contentEquals(byteArrayOf(4, 5)))
    }

    @Test
    fun `completed same chapter probe refreshes back to Idle when cache deleted`() = runBlocking {
        val scope = testScope()
        try {
            val dir = tempFolder.newFolder("completed-refresh")
            val chapterPlan = plan(chapterIndex = 0, count = 3)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ -> chapterPlan },
                isCached = { item ->
                    File(dir, "${item.fileName}.mp3").let { it.isFile && it.length() > 0 }
                },
                synthesize = { item ->
                    File(dir, "${item.fileName}.mp3").writeBytes(byteArrayOf(1, 2))
                    Result.success(Unit)
                },
                maxConcurrency = 2,
                retryDelayMs = 0L,
            )
            coordinator.start("book", 0)
            val completed = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Completed }
            assertEquals(3, completed.cachedCount)
            assertEquals(3, completed.totalCount)

            File(dir, "${chapterPlan.items[0].fileName}.mp3").delete()
            File(dir, "${chapterPlan.items[1].fileName}.mp3").delete()
            val probed = coordinator.probeChapter("book", 0)
            assertEquals(ChapterPreCacheStatus.Idle, probed.status)
            assertEquals(1, probed.cachedCount)
            assertEquals(3, probed.totalCount)
            val current = coordinator.state.value
            assertEquals(ChapterPreCacheStatus.Idle, current.status)
            assertEquals(1, current.cachedCount)
            assertEquals(3, current.totalCount)
            assertEquals(1, current.stateFor("book", 0).cachedCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `concurrent probes publish serialized states without stale overwrite`() = runBlocking {
        val scope = testScope()
        try {
            val plans = mapOf(
                0 to plan(chapterIndex = 0, count = 2),
                1 to plan(chapterIndex = 1, count = 3),
            )
            val entered0 = CompletableDeferred<Unit>()
            val release0 = CompletableDeferred<Unit>()
            val entered1 = CompletableDeferred<Unit>()
            val release1 = CompletableDeferred<Unit>()
            val observed = CopyOnWriteArrayList<ChapterPreCacheState>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, chapterIndex ->
                    when (chapterIndex) {
                        0 -> {
                            entered0.complete(Unit)
                            release0.await()
                            plans[0]
                        }
                        1 -> {
                            entered1.complete(Unit)
                            release1.await()
                            plans[1]
                        }
                        else -> null
                    }
                },
                isCached = { item -> item.chapterIndex == 0 },
                synthesize = { Result.success(Unit) },
                maxConcurrency = 1,
                retryDelayMs = 0L,
                onStateChanged = { observed += it },
            )
            val probe0 = async(Dispatchers.Default) { coordinator.probeChapter("book", 0) }
            withTimeout(5_000) { entered0.await() }
            val probe1 = async(Dispatchers.Default) { coordinator.probeChapter("book", 1) }
            withTimeout(5_000) { entered1.await() }
            release1.complete(Unit)
            val state1 = probe1.await()
            assertEquals(1, state1.chapterIndex)
            assertEquals(0, state1.cachedCount)
            assertEquals(3, state1.totalCount)
            release0.complete(Unit)
            val state0 = probe0.await()
            assertEquals(0, state0.chapterIndex)
            assertEquals(2, state0.cachedCount)

            val finalState = coordinator.state.value
            assertEquals("旧探测不得覆盖后发布的新章状态", 1, finalState.chapterIndex)
            assertEquals(3, finalState.totalCount)
            assertEquals(2, finalState.probedChapters.size)
            assertTrue(observed.isNotEmpty())
            assertEquals(finalState, observed.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `probed chapters are bounded lru to 64 entries`() = runBlocking {
        val scope = testScope()
        try {
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, chapterIndex -> plan(chapterIndex = chapterIndex, count = 1) },
                isCached = { false },
                synthesize = { Result.success(Unit) },
                maxConcurrency = 1,
                retryDelayMs = 0L,
            )
            repeat(70) { chapterIndex ->
                coordinator.probeChapter("book", chapterIndex)
            }
            val probed = coordinator.state.value.probedChapters
            assertEquals(64, probed.size)
            assertTrue(probed.containsKey(ChapterPreCacheKey("book", 69)))
            assertFalse(probed.containsKey(ChapterPreCacheKey("book", 0)))
            val latestProbeField = ChapterAudioPreCacheCoordinator::class.java
                .getDeclaredField("latestProbeByChapter").apply { isAccessible = true }
            val latestProbe = latestProbeField.get(coordinator) as Map<*, *>
            assertEquals(64, latestProbe.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `stale probe keeps new chapter running and other chapter result`() = runBlocking {
        val scope = testScope()
        try {
            val plans = mapOf(
                0 to plan(chapterIndex = 0, count = 2),
                1 to plan(chapterIndex = 1, count = 1),
            )
            val probeEntered = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Unit>()
            val taskSynthEntered = CompletableDeferred<Unit>()
            val releaseTaskSynth = CompletableDeferred<Unit>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, chapterIndex ->
                    if (chapterIndex == 0) {
                        probeEntered.complete(Unit)
                        releaseProbe.await()
                    }
                    plans[chapterIndex]
                },
                isCached = { item -> item.chapterIndex == 0 && item.cueIndex == 0 },
                synthesize = {
                    taskSynthEntered.complete(Unit)
                    releaseTaskSynth.await()
                    Result.success(Unit)
                },
                maxConcurrency = 1,
                retryDelayMs = 0L,
            )
            val probeJob = async(Dispatchers.Default) {
                coordinator.probeChapter("book", 0)
            }
            withTimeout(5_000) { probeEntered.await() }
            coordinator.start("book", 1)
            withTimeout(5_000) { taskSynthEntered.await() }
            releaseProbe.complete(Unit)
            val probed = probeJob.await()
            assertEquals(1, probed.cachedCount)
            assertEquals(2, probed.totalCount)

            val running = coordinator.state.value
            assertEquals(ChapterPreCacheStatus.Running, running.status)
            assertEquals(1, running.chapterIndex)
            val otherChapter = running.stateFor("book", 0)
            assertEquals(1, otherChapter.cachedCount)
            assertEquals(2, otherChapter.totalCount)

            releaseTaskSynth.complete(Unit)
            val completed = awaitState(coordinator) {
                it.status == ChapterPreCacheStatus.Completed && it.chapterIndex == 1
            }
            assertEquals(1, completed.chapterIndex)
            assertEquals(1, completed.cachedCount)
            val stillOther = completed.stateFor("book", 0)
            assertEquals(1, stillOther.cachedCount)
            assertEquals(2, stillOther.totalCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `probeChapter uses dedicated read-only loader and never calls write loader`() = runBlocking {
        val scope = testScope()
        try {
            val writeCalls = AtomicInteger(0)
            val probeCalls = AtomicInteger(0)
            val chapterPlan = plan(chapterIndex = 0, count = 2)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ ->
                    writeCalls.incrementAndGet()
                    chapterPlan
                },
                loadProbeChapterItems = { _, _ ->
                    probeCalls.incrementAndGet()
                    chapterPlan
                },
                isCached = { false },
                synthesize = { Result.success(Unit) },
                maxConcurrency = 1,
                retryDelayMs = 0L,
            )
            val probed = coordinator.probeChapter("book", 0)
            assertEquals(0, probed.cachedCount)
            assertEquals(2, probed.totalCount)
            assertEquals(0, writeCalls.get())
            assertEquals(1, probeCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `prepareStart then immediate cancel stays Cancelled before task body runs`() = runBlocking {
        val scope = testScope()
        try {
            val loadCalls = AtomicInteger(0)
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ ->
                    loadCalls.incrementAndGet()
                    plan(count = 2)
                },
                isCached = { false },
                synthesize = { Result.success(Unit) },
                maxConcurrency = 1,
                retryDelayMs = 0L,
            )
            val generation = coordinator.prepareStart("book", 0)
            assertEquals(ChapterPreCacheStatus.Running, coordinator.state.value.status)
            coordinator.cancel()
            assertEquals(ChapterPreCacheStatus.Cancelled, coordinator.state.value.status)

            val job = launch(Dispatchers.Default) {
                coordinator.run("book", 0, preparedGeneration = generation)
            }
            job.join()
            delay(50)
            assertEquals(ChapterPreCacheStatus.Cancelled, coordinator.state.value.status)
            assertEquals(0, loadCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancel while loadChapterItems is suspended publishes Cancelled and never returns to Running`() = runBlocking {
        val scope = testScope()
        try {
            val loadEntered = CompletableDeferred<Unit>()
            val releaseLoad = CompletableDeferred<Unit>()
            val coordinator = ChapterAudioPreCacheCoordinator(
                scope = scope,
                loadChapterItems = { _, _ ->
                    loadEntered.complete(Unit)
                    releaseLoad.await()
                    plan(count = 2)
                },
                isCached = { false },
                synthesize = { Result.success(Unit) },
                maxConcurrency = 1,
                retryDelayMs = 0L,
            )
            val generation = coordinator.prepareStart("book", 0)
            val job = launch(Dispatchers.Default) {
                coordinator.run("book", 0, preparedGeneration = generation)
            }
            withTimeout(5_000) { loadEntered.await() }
            coordinator.cancel()
            val cancelled = awaitState(coordinator) { it.status == ChapterPreCacheStatus.Cancelled }
            assertEquals(ChapterPreCacheStatus.Cancelled, cancelled.status)
            releaseLoad.complete(Unit)
            job.join()
            delay(50)
            assertEquals(ChapterPreCacheStatus.Cancelled, coordinator.state.value.status)
        } finally {
            scope.cancel()
        }
    }
}

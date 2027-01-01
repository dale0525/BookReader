package io.legado.app.help.readaloud.playback

import androidx.compose.runtime.Immutable
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.utils.MD5Utils
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class ChapterPreCacheStatus { Idle, Running, Completed, Cancelled, Failed }

@Immutable
data class ChapterPreCacheKey(
    val bookUrl: String,
    val chapterIndex: Int,
)

@Immutable
data class ChapterPreCacheState(
    val bookUrl: String = "",
    val chapterIndex: Int = -1,
    val chapterTitle: String = "",
    val status: ChapterPreCacheStatus = ChapterPreCacheStatus.Idle,
    val cachedCount: Int = 0,
    val totalCount: Int = 0,
    val failedCount: Int = 0,
    val includeNextChapter: Boolean = false,
    val nextChapterCachedCount: Int = 0,
    val nextChapterTotalCount: Int = 0,
    val errorMessage: String? = null,
    val probedChapters: Map<ChapterPreCacheKey, ChapterPreCacheState> = emptyMap(),
) {
    val isAllCached: Boolean
        get() = totalCount > 0 && cachedCount >= totalCount &&
            status != ChapterPreCacheStatus.Failed

    fun isActiveFor(bookUrl: String, chapterIndex: Int): Boolean =
        status == ChapterPreCacheStatus.Running &&
            this.bookUrl == bookUrl && this.chapterIndex == chapterIndex

    fun stateFor(bookUrl: String, chapterIndex: Int): ChapterPreCacheState {
        if (this.bookUrl == bookUrl && this.chapterIndex == chapterIndex) return this
        if (includeNextChapter && this.bookUrl == bookUrl &&
            this.chapterIndex >= 0 && chapterIndex == this.chapterIndex + 1
        ) {
            return ChapterPreCacheState(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                status = status,
                cachedCount = nextChapterCachedCount,
                totalCount = nextChapterTotalCount,
                includeNextChapter = false,
            )
        }
        probedChapters[ChapterPreCacheKey(bookUrl, chapterIndex)]?.let { return it }
        return ChapterPreCacheState(bookUrl = bookUrl, chapterIndex = chapterIndex)
    }
}

/**
 * 预缓存一句所需的全部输入。
 *
 * [fileName] 与实时朗读/听书下载共用 [preCacheSpeakFileName] 同一套算法；
 * 其余字段保留构建缓存键时使用的音色/ cue / 云端快照，确保实际合成与缓存键不会脱节。
 */
data class PreCacheCueItem(
    val bookUrl: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val cueIndex: Int,
    val content: String,
    val fileName: String,
    val speakText: String = content,
    val sourceKey: String = "",
    val routedVoice: ReadAloudVoice? = null,
    val cue: ReadAloudPlaybackCue? = null,
    val cloudEngine: CloudTtsEngine? = null,
    val enableSpeechEmotion: Boolean = true,
)

data class PreCacheChapterPlan(
    val bookUrl: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val items: List<PreCacheCueItem>,
)

/** 正式缓存文件名：与 `HttpReadAloudService.md5SpeakFileName` 完全同源。 */
internal fun preCacheSpeakFileName(
    content: String,
    chapterTitle: String,
    sourceKey: String,
    speechRate: Int,
): String = MD5Utils.md5Encode16(chapterTitle) + "_" +
    MD5Utils.md5Encode16(speakFileKeyMaterial(sourceKey, speechRate, content))

internal fun preCacheSynthesisSpeechRate(settings: ReadAloudSettings): Int =
    settings.ttsSpeechRate + 5

/**
 * 朗读播放倍率统一由本地语速设置换算；R3 已移除「跟随系统」开关，
 * 旧设置里残留的 `ttsFollowSys=true` 不得再把倍速锁回 1×。
 */
internal fun readAloudPlaybackSpeed(settings: ReadAloudSettings): Float =
    ((settings.ttsSpeechRate + 5) / 10f).coerceIn(0.5f, PlaybackSpeedLimits.EXOPLAYER_MAX)

/**
 * 即听即焚模式下预缓存音频的豁免集合。
 *
 * 只记录实际成功落盘的正式 `.mp3` 精确文件名；`.part`、同名异章或未成功缓存的文件都不豁免。
 * 有界容量 + TTL，避免跨书误保与无限膨胀。
 */
internal class PreCacheExemptionStore(
    private val maxEntries: Int = 500,
    private val ttlMs: Long = 24 * 60 * 60 * 1000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val entries = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun remember(fileName: String) {
        if (!fileName.endsWith(".mp3")) return
        val timestamp = now()
        pruneExpiredLocked(timestamp)
        entries[fileName] = timestamp
        while (entries.size > maxEntries) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    @Synchronized
    fun isExempt(fileName: String): Boolean {
        pruneExpiredLocked(now())
        return entries.containsKey(fileName)
    }

    @Synchronized
    internal fun size(): Int {
        pruneExpiredLocked(now())
        return entries.size
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        if (ttlMs <= 0L) {
            entries.clear()
            return
        }
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value >= ttlMs) iterator.remove()
        }
    }
}

/** 按 key 维护引用计数锁：等待者取消不会移除他人正持有的锁。 */
internal data class RefCountedLock(
    val mutex: Mutex = Mutex(),
    var refs: Int = 0,
)

internal class KeyedMutexRegistry {
    private val guard = Any()
    private val locks = HashMap<String, RefCountedLock>()

    internal fun containsKey(key: String): Boolean = synchronized(guard) {
        locks.containsKey(key)
    }

    internal fun acquire(key: String): RefCountedLock = synchronized(guard) {
        locks.getOrPut(key) { RefCountedLock() }.also { it.refs++ }
    }

    internal fun release(key: String, entry: RefCountedLock) {
        synchronized(guard) {
            entry.refs--
            if (entry.refs == 0 && locks[key] === entry) {
                locks.remove(key)
            }
        }
    }

    suspend fun <T> withLock(key: String, block: suspend () -> T): T {
        val entry = acquire(key)
        try {
            return entry.mutex.withLock { block() }
        } finally {
            release(key, entry)
        }
    }
}

internal fun createUniqueSpeakPartFile(targetDir: File, fileName: String): File {
    if (!targetDir.isDirectory) targetDir.mkdirs()
    val part = File(targetDir, "$fileName.${UUID.randomUUID()}.part")
    if (!part.exists()) part.createNewFile()
    return part
}

/**
 * 把唯一临时 `.part` 原子替换到正式缓存。
 *
 * 只有完整非空临时文件才会进入替换；失败或取消绝不触碰既有正式 `.mp3`。
 */
internal fun commitSpeakPartFile(
    part: File,
    target: File,
    atomicMove: (File, File) -> Unit = { source, destination ->
        Files.move(
            source.toPath(),
            destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    },
    renameFallback: (File, File) -> Boolean = { source, destination ->
        source.renameTo(destination)
    },
): Boolean {
    if (part.length() <= 0L) {
        part.delete()
        return false
    }
    target.parentFile?.mkdirs()
    val committed = try {
        atomicMove(part, target)
        true
    } catch (_: AtomicMoveNotSupportedException) {
        runCatching { renameFallback(part, target) }.getOrDefault(false)
    } catch (_: Throwable) {
        false
    }
    part.delete()
    return committed && target.length() > 0L
}

/**
 * 整章预缓存协同器：只读计划、并发合成、代际隔离、取消与探测。
 *
 * 严格不触碰实时播放状态：不登记已入队片段、不改降级状态、不取消播放任务。
 * 取消只取消协程，已经落盘的正式 `.mp3` 永不删除。
 */
class ChapterAudioPreCacheCoordinator(
    private val scope: CoroutineScope,
    private val loadChapterItems: suspend (bookUrl: String, chapterIndex: Int) -> PreCacheChapterPlan?,
    private val loadProbeChapterItems: (suspend (String, Int) -> PreCacheChapterPlan?)? = null,
    private val isCached: (item: PreCacheCueItem) -> Boolean,
    private val synthesize: suspend (item: PreCacheCueItem) -> Result<Unit>,
    maxConcurrency: Int = DynamicConcurrencyLimiter.DEFAULT_LIMIT,
    private val concurrencyProvider: (() -> Int)? = null,
    private val retryDelayMs: Long = 500L,
    private val onItemCached: (PreCacheCueItem) -> Unit = {},
    private val onStateChanged: (ChapterPreCacheState) -> Unit = {},
) {
    private val _state = MutableStateFlow(ChapterPreCacheState())
    val state: StateFlow<ChapterPreCacheState> = _state.asStateFlow()

    private val limiter = DynamicConcurrencyLimiter(maxConcurrency)
    private val stateLock = Any()
    private var generation = 0L
    private var taskJob: Job? = null
    private var nextProbeGeneration = 0L
    private val latestProbeByChapter = object : LinkedHashMap<ChapterPreCacheKey, Long>(
        16,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<ChapterPreCacheKey, Long>?,
        ): Boolean = size > MAX_PROBED_CHAPTERS
    }
    private val probedStates = object : LinkedHashMap<ChapterPreCacheKey, ChapterPreCacheState>(
        16,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<ChapterPreCacheKey, ChapterPreCacheState>?,
        ): Boolean = size > MAX_PROBED_CHAPTERS
    }

    /** 运行时调整预缓存并发上限（钳制 1..16），下次调度立即生效。 */
    fun updateMaxConcurrency(limit: Int) {
        limiter.setLimit(limit)
    }

    val currentMaxConcurrency: Int
        get() = limiter.currentLimit

    /** 启动新一章：同步递增代际并取消旧任务，旧章已落盘文件保留。 */
    fun start(bookUrl: String, chapterIndex: Int, includeNextChapter: Boolean = false) {
        val gen = beginTask(bookUrl, chapterIndex, includeNextChapter)
        val job = scope.launch {
            runTask(gen, bookUrl, chapterIndex, includeNextChapter)
        }
        synchronized(stateLock) {
            if (generation == gen) taskJob = job else job.cancel()
        }
    }

    /** 同步登记新代际并发布 Running（不依赖协程调度），返回代际号。 */
    fun prepareStart(
        bookUrl: String,
        chapterIndex: Int,
        includeNextChapter: Boolean = false,
    ): Long = beginTask(bookUrl, chapterIndex, includeNextChapter)

    /** 在调用方协程内执行（服务用独立任务槽 Coroutine 持有并取消）。 */
    suspend fun run(
        bookUrl: String,
        chapterIndex: Int,
        includeNextChapter: Boolean = false,
        preparedGeneration: Long? = null,
    ) {
        val gen = preparedGeneration ?: beginTask(bookUrl, chapterIndex, includeNextChapter)
        val job = currentCoroutineContext()[Job]
        synchronized(stateLock) {
            if (generation != gen) {
                job?.cancel()
                return
            }
            taskJob = job
        }
        runTask(gen, bookUrl, chapterIndex, includeNextChapter)
    }

    /** 取消当前任务：立即取消协程与 in-flight 合成，已落盘 `.mp3` 不删除。 */
    fun cancel() {
        val job: Job?
        synchronized(stateLock) {
            generation++
            job = taskJob
            taskJob = null
            val current = _state.value
            if (current.status == ChapterPreCacheStatus.Running) {
                val next = current.copy(status = ChapterPreCacheStatus.Cancelled)
                _state.value = next
                onStateChanged(next)
            }
        }
        job?.cancel()
    }

    /**
     * 只读探测某章已缓存句数/总句数，不启动合成。
     *
     * - 正在缓存同一章（或其顺带缓存的下一章）：直接返回运行态快照，不打断任务；
     * - 正在缓存其他章：只返回该章快照，绝不覆盖当前运行态；
     * - 空闲：把探测结果发布为当前状态（Idle）。
     */
    suspend fun probeChapter(bookUrl: String, chapterIndex: Int): ChapterPreCacheState {
        val key = ChapterPreCacheKey(bookUrl, chapterIndex)
        val (probeGen, taskGenAtStart) = synchronized(stateLock) {
            val gen = ++nextProbeGeneration
            latestProbeByChapter[key] = gen
            gen to generation
        }
        val active = synchronized(stateLock) {
            _state.value.takeIf { it.status == ChapterPreCacheStatus.Running }
        }
        if (active != null) {
            if (active.bookUrl == bookUrl && active.chapterIndex == chapterIndex) return active
            if (active.includeNextChapter && active.bookUrl == bookUrl &&
                active.chapterIndex >= 0 && chapterIndex == active.chapterIndex + 1
            ) {
                return active.stateFor(bookUrl, chapterIndex)
            }
        }
        val snapshot = buildProbeSnapshot(bookUrl, chapterIndex)
        synchronized(stateLock) {
            if (latestProbeByChapter[key] != probeGen) return snapshot
            val normalized = snapshot.copy(probedChapters = emptyMap())
            probedStates[key] = normalized
            val current = _state.value
            val latestProbe = probeGen == nextProbeGeneration
            val staleForTask = taskGenAtStart != generation
            // 允许刷新同章 Completed，但绝不覆盖正在 Running 的任一章任务。
            val canReplace = latestProbe &&
                !staleForTask &&
                current.status != ChapterPreCacheStatus.Running
            val base = if (canReplace) normalized else current
            val next = base.copy(probedChapters = probedStates.toMap())
            _state.value = next
            onStateChanged(next)
        }
        val probedSnapshot = synchronized(stateLock) { probedStates.toMap() }
        return snapshot.copy(probedChapters = probedSnapshot)
    }

    private fun beginTask(
        bookUrl: String,
        chapterIndex: Int,
        includeNextChapter: Boolean,
    ): Long {
        val previousJob: Job?
        val gen: Long
        val initial = ChapterPreCacheState(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            status = ChapterPreCacheStatus.Running,
            includeNextChapter = includeNextChapter,
        )
        synchronized(stateLock) {
            generation++
            gen = generation
            previousJob = taskJob
            taskJob = null
            val next = initial.copy(probedChapters = probedStates.toMap())
            _state.value = next
            onStateChanged(next)
        }
        previousJob?.cancel()
        return gen
    }

    private fun isCurrent(gen: Long): Boolean = synchronized(stateLock) { generation == gen }

    private fun updateFor(gen: Long, transform: (ChapterPreCacheState) -> ChapterPreCacheState) {
        synchronized(stateLock) {
            if (gen != generation) return
            val next = transform(_state.value)
            _state.value = next
            onStateChanged(next)
        }
    }

    private suspend fun buildProbeSnapshot(
        bookUrl: String,
        chapterIndex: Int,
    ): ChapterPreCacheState {
        val plan = try {
            (loadProbeChapterItems ?: loadChapterItems)(bookUrl, chapterIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return ChapterPreCacheState(bookUrl = bookUrl, chapterIndex = chapterIndex)
        val cached = plan.items.count { item ->
            runCatching { isCached(item) }.getOrDefault(false)
        }
        return ChapterPreCacheState(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            chapterTitle = plan.chapterTitle,
            status = ChapterPreCacheStatus.Idle,
            cachedCount = cached,
            totalCount = plan.items.size,
        )
    }

    private suspend fun runTask(
        gen: Long,
        bookUrl: String,
        chapterIndex: Int,
        includeNextChapter: Boolean,
    ) {
        try {
            if (!isCurrent(gen)) return
            val plan = loadChapterItems(bookUrl, chapterIndex)
            if (plan == null) {
                updateFor(gen) {
                    it.copy(
                        status = ChapterPreCacheStatus.Failed,
                        errorMessage = "无法加载章节内容",
                    )
                }
                return
            }
            updateFor(gen) {
                it.copy(chapterTitle = plan.chapterTitle, totalCount = plan.items.size)
            }
            cachePlan(gen, plan, intoNextChapter = false)
            if (includeNextChapter) {
                currentCoroutineContext().ensureActive()
                val nextPlan = loadChapterItems(bookUrl, chapterIndex + 1)
                if (nextPlan != null) {
                    updateFor(gen) { it.copy(nextChapterTotalCount = nextPlan.items.size) }
                    cachePlan(gen, nextPlan, intoNextChapter = true)
                }
            }
            updateFor(gen) { current ->
                if (current.failedCount > 0) {
                    current.copy(
                        status = ChapterPreCacheStatus.Failed,
                        errorMessage = "${current.failedCount} 句预缓存失败",
                    )
                } else {
                    current.copy(
                        status = ChapterPreCacheStatus.Completed,
                        errorMessage = null,
                    )
                }
            }
        } catch (e: CancellationException) {
            updateFor(gen) { it.copy(status = ChapterPreCacheStatus.Cancelled) }
            throw e
        } catch (e: Throwable) {
            updateFor(gen) {
                it.copy(
                    status = ChapterPreCacheStatus.Failed,
                    errorMessage = e.localizedMessage ?: "预缓存失败",
                )
            }
        }
    }

    private suspend fun cachePlan(
        gen: Long,
        plan: PreCacheChapterPlan,
        intoNextChapter: Boolean,
    ) {
        val cachedFlags = plan.items.map { item ->
            runCatching { isCached(item) }.getOrDefault(false)
        }
        val hits = cachedFlags.count { it }
        updateFor(gen) { current ->
            if (intoNextChapter) current.copy(nextChapterCachedCount = hits)
            else current.copy(cachedCount = hits)
        }
        plan.items.forEachIndexed { index, item ->
            if (cachedFlags[index]) onItemCached(item)
        }
        val pending = plan.items.filterIndexed { index, _ -> !cachedFlags[index] }
        if (pending.isEmpty()) return
        concurrencyProvider?.invoke()?.let(limiter::setLimit)
        coroutineScope {
            pending.map { item ->
                async {
                    limiter.withPermit {
                        currentCoroutineContext().ensureActive()
                        if (synthesizeWithRetry(item)) {
                            onItemCached(item)
                            updateFor(gen) { current ->
                                if (intoNextChapter) {
                                    current.copy(
                                        nextChapterCachedCount = current.nextChapterCachedCount + 1,
                                    )
                                } else {
                                    current.copy(cachedCount = current.cachedCount + 1)
                                }
                            }
                        } else {
                            updateFor(gen) { current ->
                                current.copy(failedCount = current.failedCount + 1)
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun synthesizeWithRetry(item: PreCacheCueItem): Boolean {
        var attempts = 0
        while (true) {
            attempts++
            val result = try {
                synthesize(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
            if (result.isSuccess) return true
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            // Fish Audio 供应商内部已按错误类型自行重试（503/524/429 一次，401/402/403/400 不重试），
            // 协同器绝不再叠加重试，且保留原始强类型错误。
            if (error is FishAudioException) return false
            if (attempts >= MAX_SYNTHESIZE_ATTEMPTS) return false
            if (retryDelayMs > 0L) delay(retryDelayMs)
        }
    }

    private companion object {
        const val MAX_SYNTHESIZE_ATTEMPTS = 2
        const val MAX_PROBED_CHAPTERS = 64
    }
}

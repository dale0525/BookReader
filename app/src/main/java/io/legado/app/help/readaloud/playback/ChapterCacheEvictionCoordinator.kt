package io.legado.app.help.readaloud.playback

import io.legado.app.data.dao.ChapterCacheDao
import io.legado.app.data.dao.ChapterSpeechDao
import io.legado.app.data.entities.ChapterAudioCacheEntity
import io.legado.app.data.entities.ChapterCacheAccessEntity
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.settings.ReadAloudSettings
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import splitties.init.appCtx

/**
 * 普通章节音频缓存与章节分析缓存的共享 LRU 淘汰引擎。
 *
 * 磁盘普通缓存（`httpTTS` 目录下的 mp3 文件）与 DB 中的章节分析共享同一份保留章节预算
 * [ReadAloudSettings.audioCacheKeepChapters]；`chapter_audio_cache` 记录每个普通缓存文件
 * 所属书/章，使章节级淘汰和单章清除不必从内容哈希文件名反推归属。显式下载区
 * [ReadAloudAudioStore] 的文件与记录不在本引擎清理范围内。
 *
 * 保护红线（任何淘汰/退出清理都不得越过）：
 * 1. 当前正在播放的章节；
 * 2. 当前章之后的预下载窗口（`current+1 .. current+audioPreDownloadNum`）；
 * 3. 当前正在执行的预缓存任务章节；
 * 4. 含 `userLocked == 1` 台词段的章节分析 DB 行及其 segments（普通音频仍按 LRU 淘汰）；
 * 5. 文件修改时间在 [gracePeriodMs] 内的宽限期文件与 `.part` 临时文件；
 * 6. 显式下载区/缓存目录之外的路径永远不删除。
 */
class ChapterCacheEvictionCoordinator(
    private val cacheDao: ChapterCacheDao,
    private val speechDao: ChapterSpeechDao,
    private val settingsGateway: ReadAloudSettingsGateway,
    private val cacheDirProvider: () -> File = {
        File(appCtx.externalCacheDir ?: appCtx.cacheDir, "httpTTS")
    },
    private val explicitDownloadRootProvider: () -> File = {
        File(appCtx.filesDir, "readAloudAudio")
    },
    private val nowProvider: () -> Long = System::currentTimeMillis,
    private val gracePeriodMs: Long = DEFAULT_GRACE_PERIOD_MS,
) {

    data class EvictionResult(
        val deletedChapters: Int = 0,
        val deletedFiles: Int = 0,
        val deletedSpeechAnalyses: Int = 0,
    )

    @Volatile
    private var activePlayback: Pair<String, Int>? = null

    @Volatile
    private var activePreCache: Pair<String, Set<Int>>? = null

    private val mutex = Mutex()

    /** 标记当前正在播放的章节；用于保护当前章与后续预下载窗口。 */
    fun setActivePlayback(bookUrl: String?, chapterIndex: Int) {
        activePlayback = bookUrl?.takeIf { it.isNotBlank() && chapterIndex >= 0 }
            ?.let { it to chapterIndex }
    }

    fun clearActivePlayback() {
        activePlayback = null
    }

    /** 标记正在执行的预缓存任务章节。 */
    fun setActivePreCache(bookUrl: String, chapterIndices: Set<Int>) {
        activePreCache = bookUrl.takeIf { it.isNotBlank() }?.let { url ->
            url to chapterIndices.filter { it >= 0 }.toSet()
        }
    }

    fun clearActivePreCache() {
        activePreCache = null
    }

    suspend fun recordChapterAccess(
        bookUrl: String,
        chapterIndex: Int,
        now: Long = nowProvider(),
    ) = mutex.withLock {
        recordChapterAccessLocked(bookUrl, chapterIndex, now)
    }

    private suspend fun recordChapterAccessLocked(
        bookUrl: String,
        chapterIndex: Int,
        now: Long,
    ) {
        if (bookUrl.isBlank() || chapterIndex < 0) return
        cacheDao.upsertAccess(
            ChapterCacheAccessEntity(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                lastAccessedAt = now,
            )
        )
    }

    /**
     * 登记一个普通缓存文件。fileName 与现有朗读缓存同名（不带 `.mp3` 后缀，
     * 传带后缀也会被规范化），保留首次 createdAt，更新时间与所属章节访问时间。
     */
    suspend fun recordAudioCache(
        fileName: String,
        bookUrl: String,
        chapterIndex: Int,
        sizeBytes: Long? = null,
        kind: String = ChapterAudioCacheEntity.KIND_HTTP_TTS,
        now: Long = nowProvider(),
        /** 后台预下载/预缓存不得推进章节 LRU，避免未来章比当前在播章更新。 */
        touchChapterAccess: Boolean = true,
        /** 可选文件校验（在锁内读取真实文件），返回 false 时不写入清单。 */
        fileValidator: ((File?) -> Boolean)? = null,
    ) = mutex.withLock {
        val normalized = normalizeFileName(fileName) ?: return@withLock
        if (bookUrl.isBlank() || chapterIndex < 0) return@withLock
        val existing = cacheDao.getAudioCache(normalized)
        val file = resolveCacheFile(normalized)
        if (fileValidator != null && !fileValidator(file)) return@withLock
        val resolvedSize = sizeBytes ?: file?.takeIf { it.isFile }?.length() ?: 0L
        val accessedAt = if (touchChapterAccess) now else existing?.lastAccessedAt ?: 0L
        cacheDao.upsertAudioCache(
            ChapterAudioCacheEntity(
                fileName = normalized,
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                sizeBytes = resolvedSize,
                createdAt = existing?.createdAt ?: now,
                lastAccessedAt = accessedAt,
                kind = existing?.kind ?: kind,
            )
        )
        if (touchChapterAccess) {
            recordChapterAccessLocked(bookUrl, chapterIndex, now)
        }
    }

    suspend fun recordAudioCacheAccess(
        fileName: String,
        now: Long = nowProvider(),
    ) = mutex.withLock {
        val normalized = normalizeFileName(fileName) ?: return@withLock
        val entry = cacheDao.getAudioCache(normalized) ?: return@withLock
        cacheDao.touchAudioCache(normalized, now)
        recordChapterAccessLocked(entry.bookUrl, entry.chapterIndex, now)
    }

    suspend fun removeAudioCacheRecord(fileName: String) {
        mutex.withLock {
            val normalized = normalizeFileName(fileName) ?: return@withLock
            cacheDao.deleteAudioCache(normalized)
        }
    }

    /**
     * 手动清理单章普通音频缓存：立即删除磁盘普通文件与 `chapter_audio_cache` 记录
     * （不受 10 分钟宽限期影响；绝不触碰 `.part`、章节分析 DB 与显式下载区）。
     */
    suspend fun clearChapterAudioCache(bookUrl: String, chapterIndex: Int): Int = mutex.withLock {
        if (bookUrl.isBlank() || chapterIndex < 0) return@withLock 0
        var deleted = 0
        val entries = cacheDao.getAudioCacheForChapter(bookUrl, chapterIndex)
        for (entry in entries) {
            if (entry.kind != ChapterAudioCacheEntity.KIND_HTTP_TTS) continue
            val file = resolveCacheFile(entry.fileName)
            if (file == null) {
                cacheDao.deleteAudioCache(entry.fileName)
                continue
            }
            if (file.name.endsWith(".part")) continue
            if (!file.exists()) {
                cacheDao.deleteAudioCache(entry.fileName)
                continue
            }
            if (safeDelete(file)) {
                cacheDao.deleteAudioCache(entry.fileName)
                deleted++
            }
        }
        deleted
    }

    /**
     * 按精确 fileName 清除单条普通音频缓存，确保磁盘普通文件与记录同步删除。
     * 接受带或不带 `.mp3` 的 fileName。
     */
    suspend fun clearAudioCacheByFileName(fileName: String): Boolean = mutex.withLock {
        val normalized = normalizeFileName(fileName) ?: return@withLock false
        val entry = cacheDao.getAudioCache(normalized)
        if (entry != null && entry.kind != ChapterAudioCacheEntity.KIND_HTTP_TTS) {
            return@withLock false
        }
        val file = resolveCacheFile(normalized)
        var removed = false
        if (file != null && file.exists()) {
            if (file.name.endsWith(".part")) return@withLock false
            if (!safeDelete(file)) return@withLock false
            removed = true
        }
        if (entry != null) {
            cacheDao.deleteAudioCache(normalized)
            removed = true
        }
        removed
    }

    /** 按当前设置淘汰单本书超出保留章节预算的普通缓存与章节分析。 */
    suspend fun evictBook(
        bookUrl: String,
        ignoreGracePeriod: Boolean = false,
    ): EvictionResult = mutex.withLock {
        if (bookUrl.isBlank()) return@withLock EvictionResult()
        val settings = settingsGateway.currentSettings
        evictBookInternal(
            bookUrl = bookUrl,
            keepChapters = settings.audioCacheKeepChapters.coerceIn(
                ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN,
                ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX,
            ),
            preDownloadNum = settings.audioPreDownloadNum.coerceAtLeast(0),
            now = nowProvider(),
            ignoreGracePeriod = ignoreGracePeriod,
        )
    }

    /** 启动维护 / 退出朗读 / 手动清理：对所有有缓存或分析记录的书执行同一套 LRU 规则。 */
    suspend fun evictAll(ignoreGracePeriod: Boolean = false): EvictionResult = mutex.withLock {
        val settings = settingsGateway.currentSettings
        val keepChapters = settings.audioCacheKeepChapters.coerceIn(
            ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN,
            ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX,
        )
        val preDownloadNum = settings.audioPreDownloadNum.coerceAtLeast(0)
        val now = nowProvider()
        val books = LinkedHashSet<String>()
        cacheDao.getAllAccess().forEach { books += it.bookUrl }
        cacheDao.getAllAudioCache().forEach { books += it.bookUrl }
        speechDao.getBookUrlsWithAnalysis().forEach { books += it }
        var total = EvictionResult()
        for (bookUrl in books) {
            if (bookUrl.isBlank()) continue
            val result = evictBookInternal(
                bookUrl = bookUrl,
                keepChapters = keepChapters,
                preDownloadNum = preDownloadNum,
                now = now,
                ignoreGracePeriod = ignoreGracePeriod,
            )
            total = EvictionResult(
                deletedChapters = total.deletedChapters + result.deletedChapters,
                deletedFiles = total.deletedFiles + result.deletedFiles,
                deletedSpeechAnalyses = total.deletedSpeechAnalyses + result.deletedSpeechAnalyses,
            )
        }
        total
    }

    private suspend fun evictBookInternal(
        bookUrl: String,
        keepChapters: Int,
        preDownloadNum: Int,
        now: Long,
        ignoreGracePeriod: Boolean = false,
    ): EvictionResult {
        val accessRows = cacheDao.getAccessForBook(bookUrl)
        val audioRows = cacheDao.getAudioCacheForBook(bookUrl)
        val analysisRows = speechDao.getChapterAnalysisTimestamps(bookUrl)
        val lastAccess = HashMap<Int, Long>()
        fun mark(chapterIndex: Int, timestamp: Long) {
            if (chapterIndex < 0) return
            val previous = lastAccess[chapterIndex]
            if (previous == null || timestamp > previous) lastAccess[chapterIndex] = timestamp
        }
        accessRows.forEach { mark(it.chapterIndex, it.lastAccessedAt) }
        audioRows.forEach { mark(it.chapterIndex, it.lastAccessedAt) }
        analysisRows.forEach { mark(it.chapterIndex, it.lastUpdatedAt) }

        val candidates = lastAccess.entries.sortedWith(
            compareByDescending<Map.Entry<Int, Long>> { it.value }
                .thenByDescending { it.key }
        ).map { it.key }
        val protectedChapters = candidates.filter {
            isProtected(bookUrl, it, preDownloadNum)
        }.toSet()
        val unprotected = candidates.filterNot { it in protectedChapters }
        val keepUnprotected = (keepChapters - protectedChapters.size).coerceAtLeast(0)
        val evicted = unprotected.drop(keepUnprotected)
        if (evicted.isEmpty()) return EvictionResult()

        var deletedChapters = 0
        var deletedFiles = 0
        var deletedSpeechAnalyses = 0
        for (chapterIndex in evicted) {
            val chapterAudio = audioRows.filter { it.chapterIndex == chapterIndex }
            val normalAudio = chapterAudio.filter { it.kind == ChapterAudioCacheEntity.KIND_HTTP_TTS }
            val hasOtherKind = chapterAudio.any { it.kind != ChapterAudioCacheEntity.KIND_HTTP_TTS }
            var keepChapterData = hasOtherKind
            for (entry in normalAudio) {
                val file = resolveCacheFile(entry.fileName)
                if (file == null) {
                    cacheDao.deleteAudioCache(entry.fileName)
                    continue
                }
                if (!file.exists()) {
                    cacheDao.deleteAudioCache(entry.fileName)
                    continue
                }
                if (file.name.endsWith(".part")) {
                    keepChapterData = true
                    continue
                }
                if (!ignoreGracePeriod && now - file.lastModified() < gracePeriodMs) {
                    // 宽限期文件不删文件也不删记录，保留整章分析与访问记录。
                    keepChapterData = true
                    continue
                }
                if (safeDelete(file)) {
                    cacheDao.deleteAudioCache(entry.fileName)
                    deletedFiles++
                } else {
                    keepChapterData = true
                }
            }
            if (keepChapterData) continue

            val lockedSegments = speechDao.countUserLockedSegments(bookUrl, chapterIndex)
            if (lockedSegments > 0) {
                // 保护含用户锁定台词的分析行与 segments；普通音频已经按 LRU 淘汰。
                continue
            }
            speechDao.deleteChapter(bookUrl, chapterIndex)
            cacheDao.deleteAccess(bookUrl, chapterIndex)
            deletedChapters++
            if (analysisRows.any { it.chapterIndex == chapterIndex }) deletedSpeechAnalyses++
        }
        return EvictionResult(
            deletedChapters = deletedChapters,
            deletedFiles = deletedFiles,
            deletedSpeechAnalyses = deletedSpeechAnalyses,
        )
    }

    private fun isProtected(bookUrl: String, chapterIndex: Int, preDownloadNum: Int): Boolean {
        val playback = activePlayback
        if (playback != null && playback.first == bookUrl) {
            val current = playback.second
            if (chapterIndex == current) return true
            if (preDownloadNum > 0 && chapterIndex in (current + 1)..(current + preDownloadNum)) {
                return true
            }
        }
        val preCache = activePreCache
        if (preCache != null && preCache.first == bookUrl && chapterIndex in preCache.second) {
            return true
        }
        return false
    }

    private fun normalizeFileName(fileName: String): String? {
        val normalized = fileName.trim().removeSuffix(".mp3")
        if (normalized.isBlank()) return null
        if (normalized.contains('/') || normalized.contains('\\') || normalized.contains("..")) {
            return null
        }
        return normalized
    }

    private fun resolveCacheFile(fileName: String): File? {
        val normalized = normalizeFileName(fileName) ?: return null
        val dir = cacheDirProvider()
        val resolvedName = if (normalized.endsWith(".part")) normalized else "$normalized.mp3"
        return File(dir, resolvedName)
    }

    /**
     * 仅在目标规范化后仍严格位于普通缓存目录内、且不在显式下载区时删除普通文件。
     * 显式下载根 canonicalize 失败时 fail-closed 返回 false，绝不退化为跳过保护。
     */
    private fun safeDelete(file: File): Boolean {
        return try {
            val cacheRoot = cacheDirProvider().canonicalFile
            val target = file.canonicalFile
            val cachePrefix = cacheRoot.path + File.separator
            if (!target.path.startsWith(cachePrefix)) return false
            val explicitRoot = explicitDownloadRootProvider().canonicalFile
            val explicitPrefix = explicitRoot.path + File.separator
            if (target.path == explicitRoot.path || target.path.startsWith(explicitPrefix)) {
                return false
            }
            if (target.name.endsWith(".part")) return false
            if (!target.exists()) return true
            if (!target.isFile) return false
            target.delete() || !target.exists()
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        /** 宽限期：最近 10 分钟内修改的文件不参与 LRU 淘汰。 */
        const val DEFAULT_GRACE_PERIOD_MS = 10 * 60 * 1000L
    }
}

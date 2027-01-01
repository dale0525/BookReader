package io.legado.app.ui.book.read

import android.content.Context
import io.legado.app.R
import io.legado.app.data.entities.Book
import io.legado.app.help.readaloud.cast.AiCastAssignUseCase
import io.legado.app.help.readaloud.cast.AiCastPresetStore
import io.legado.app.help.readaloud.cast.AiCastProgress
import io.legado.app.help.readaloud.cast.AiCastStream
import io.legado.app.help.readaloud.cast.CastAssignmentStore
import io.legado.app.help.readaloud.cast.castChapterPlan
import io.legado.app.help.readaloud.cast.failureReason
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.service.BaseReadAloudService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 多角色分配域：AI 批量分配、取消收尾与删除整章分配。
 *
 * DAO 访问收口在 [CastAssignmentStore]；章节重排、关窗与 toast 由 VM 以 lambda 注入。
 */
class ReadAloudCastDelegate(
    private val context: Context,
    private val scope: CoroutineScope,
    private val aiCastUseCase: AiCastAssignUseCase,
    private val reloadChapter: () -> Unit,
    private val sendIntent: (ReadBookIntent) -> Unit,
    private val emitToast: (String) -> Unit,
) {

    /** cast 系意图统一入口。 */
    fun onCastIntent(intent: ReadBookIntent) {
        when (intent) {
            ReadBookIntent.OpenAiCastDialog ->
                sendIntent(ReadBookIntent.ShowSheet(ReadBookSheet.AiCastDialog))
            is ReadBookIntent.StartAiCast -> startAiCast(intent)
            ReadBookIntent.CancelAiCast -> cancelAiCast()
            is ReadBookIntent.DeleteChapterCastAssignments ->
                deleteChapterAssignments(intent.chapterIndex)
            else -> Unit
        }
    }

    private var aiCastJob: Job? = null

    /** 收尾协程（等 worker 退出 → 重排 → 提示）；与 [aiCastJob] 分开存，见 [cancelAiCast]。 */
    private var windDownJob: Job? = null

    /** 最近一次分配请求：取消时要按同一份计划算出停在第几章（见 [snapshotOnCancel]）。 */
    private var lastCastRequest: ReadBookIntent.StartAiCast? = null

    /**
     * 本次分配的编号：每次开始 +1，每次取消也 +1。
     *
     * 取消之后那半截协程可能还挂着（正在等的回包未必立刻断），晚到的回调会把 running 顶回 true、
     * 把已经取消的内容写进进度与失败清单——所有进度写入只认当前编号那一次，见 [isLiveRun]。
     */
    private var castRun = 0

    private fun isLiveRun(run: Int) = run == castRun

    /** AI 分配：跑 [request] 指定的那些章（范围或重试清单）。 */
    fun startAiCast(request: ReadBookIntent.StartAiCast) {
        val book = ReadBook.book ?: return
        if (aiCastJob?.isActive == true) return
        windDownJob?.cancel()
        windDownJob = null
        lastCastRequest = request
        val run = ++castRun
        val planned = when {
            request.onlyChapters.isNotEmpty() -> request.onlyChapters.size
            request.endChapter >= 0 -> request.endChapter - request.startChapter + 1
            else -> request.count
        }
        AiCastProgress.update {
            it.copy(
                running = true,
                done = 0,
                total = planned,
                lastError = null,
                finishedMessage = null,
                failedChapters = emptyList(),
                failureText = "",
                reasoning = "",
                reasoningFolded = 0,
                reasoningSeconds = 0,
                reasoningStartedAt = 0L,
                answer = "",
                answerFolded = 0,
            )
        }
        aiCastJob = scope.launch(Dispatchers.IO) {
            val failed = sortedSetOf<Int>()
            val result = aiCastUseCase.execute(
                book = book,
                startChapter = request.startChapter,
                chapterCount = request.count,
                reassign = request.reassign,
                presetId = request.presetId,
                temporaryInstruction = request.temporaryInstruction,
                reasoningLevel = request.reasoningLevel,
                endChapter = request.endChapter,
                onlyChapters = request.onlyChapters,
                onProgress = { index, title, done, total, error ->
                    reportChapter(run, index, title, done, total, error, failed)
                },
                onStream = { event -> applyStreamEvent(run, event) },
            )
            if (!isLiveRun(run)) return@launch
            val message = result.fold(
                onSuccess = { context.getString(R.string.ai_cast_finished, it) },
                onFailure = {
                    if (it is CancellationException) null
                    else it.message?.takeIf { text -> text.isNotBlank() }
                        ?: failureReason(it)
                },
            )
            val finished = message.orEmpty()
            AiCastProgress.update {
                it.copy(
                    running = false,
                    finishedMessage = finished.takeIf { text -> text.isNotBlank() },
                )
            }
            val toast = if (failed.isEmpty()) {
                finished.takeIf { text -> text.isNotBlank() }
            } else {
                (
                    context.getString(R.string.ai_cast_run_failed, failed.size) + "：" +
                        AiCastProgress.state.value.failureText
                            .lines().filter { line -> line.isNotBlank() }.joinToString("；")
                    ).take(MAX_TOAST_CHARS)
            }
            withContext(Dispatchers.IO) {
                val stored = AiCastPresetStore.loadCastRunState(book.bookUrl)
                AiCastPresetStore.saveCastRunState(
                    book.bookUrl,
                    stored.copy(
                        resumeChapter = AiCastPresetStore.NO_RESUME_CHAPTER,
                        failedChapters = failed.toList(),
                    ),
                )
            }
            withContext(Dispatchers.Main) {
                refreshAfterCast()
                toast?.let { emitToast(it) }
            }
        }
    }

    private fun reportChapter(
        run: Int,
        chapterIndex: Int,
        title: String,
        done: Int,
        total: Int,
        error: String?,
        failed: MutableSet<Int>,
    ) {
        if (!isLiveRun(run)) return
        val line = error?.let {
            context.getString(R.string.ai_cast_chapter_failed, chapterIndex + 1, title, it)
        }
        if (error != null) failed += chapterIndex
        AiCastProgress.update { state ->
            state.copy(
                chapterTitle = title,
                done = done,
                total = total,
                lastError = line,
                failedChapters = failed.toList(),
                failureText = if (line == null) {
                    state.failureText
                } else {
                    (state.failureText.lines() + line)
                        .filter { text -> text.isNotBlank() }
                        .takeLast(MAX_FAILURE_LINES)
                        .joinToString("\n")
                },
            )
        }
    }

    /** 流式回显：换章清空，reasoning/answer 各自累加。过期那一次的尾巴直接丢。 */
    private fun applyStreamEvent(run: Int, event: AiCastStream) {
        if (!isLiveRun(run)) return
        when (event) {
            is AiCastStream.ChapterStart -> AiCastProgress.update {
                it.copy(
                    reasoning = "",
                    reasoningFolded = 0,
                    answer = "",
                    answerFolded = 0,
                    reasoningSeconds = 0,
                    reasoningStartedAt = 0L,
                )
            }

            is AiCastStream.Reasoning -> AiCastProgress.update {
                val (text, folded) = AiCastProgress.append(it.reasoning, it.reasoningFolded, event.delta)
                it.copy(
                    reasoning = text,
                    reasoningFolded = folded,
                    reasoningStartedAt = if (it.reasoningStartedAt > 0L) {
                        it.reasoningStartedAt
                    } else {
                        System.currentTimeMillis()
                    },
                )
            }

            is AiCastStream.Answer -> AiCastProgress.update {
                val (text, folded) = AiCastProgress.append(it.answer, it.answerFolded, event.delta)
                it.copy(
                    answer = text,
                    answerFolded = folded,
                    reasoningSeconds = if (it.reasoningSeconds > 0 || it.reasoningStartedAt == 0L) {
                        it.reasoningSeconds
                    } else {
                        ((System.currentTimeMillis() - it.reasoningStartedAt) / 1000L)
                            .toInt()
                            .coerceAtLeast(1)
                    },
                )
            }
        }
    }

    /** 取消进行中的 AI 分配。 */
    fun cancelAiCast() {
        val worker = aiCastJob
        aiCastJob = null
        if (worker == null) {
            if (windDownJob?.isActive != true) AiCastProgress.update { it.copy(running = false) }
            return
        }
        castRun++
        val snapshot = snapshotOnCancel(ReadBook.book)
        val resume = snapshot?.resumeChapter ?: AiCastPresetStore.NO_RESUME_CHAPTER
        val cancelledMessage = if (resume >= 0) {
            context.getString(R.string.ai_cast_cancelled, resume + 1)
        } else {
            null
        }
        AiCastProgress.update {
            it.copy(running = false, finishedMessage = cancelledMessage)
        }
        worker.cancel()
        windDownJob?.cancel()
        windDownJob = scope.launch {
            worker.join()
            if (snapshot != null) persistCancelSnapshot(snapshot)
            withContext(Dispatchers.Main) {
                refreshAfterCast()
                cancelledMessage?.let { emitToast(it) }
            }
        }
    }

    private fun snapshotOnCancel(book: Book?): CancelSnapshot? {
        val request = lastCastRequest ?: return null
        val tocSize = book?.totalChapterNum ?: return null
        val plan = castChapterPlan(
            tocSize = tocSize,
            startChapter = request.startChapter,
            requestedCount = request.count,
            endChapter = request.endChapter,
            onlyChapters = request.onlyChapters,
        )
        val state = AiCastProgress.state.value
        return CancelSnapshot(
            bookUrl = book.bookUrl,
            startChapter = plan.firstOrNull(),
            endChapter = plan.lastOrNull(),
            resumeChapter = plan.getOrNull(state.done) ?: AiCastPresetStore.NO_RESUME_CHAPTER,
            failedChapters = state.failedChapters,
        )
    }

    private suspend fun persistCancelSnapshot(snapshot: CancelSnapshot) {
        withContext(Dispatchers.IO) {
            val stored = AiCastPresetStore.loadCastRunState(snapshot.bookUrl)
            AiCastPresetStore.saveCastRunState(
                snapshot.bookUrl,
                stored.copy(
                    startChapter = snapshot.startChapter ?: stored.startChapter,
                    endChapter = snapshot.endChapter ?: stored.endChapter,
                    resumeChapter = snapshot.resumeChapter,
                    failedChapters = snapshot.failedChapters.ifEmpty { stored.failedChapters },
                ),
            )
        }
    }

    private data class CancelSnapshot(
        val bookUrl: String,
        val startChapter: Int?,
        val endChapter: Int?,
        val resumeChapter: Int,
        val failedChapters: List<Int>,
    )

    private fun refreshAfterCast() {
        reloadChapter()
        refreshAloudCast()
    }

    /** 删除整章分配（AI 分配悬浮窗「删除分配」），随后重排。 */
    fun deleteChapterAssignments(chapterIndex: Int) {
        val book = ReadBook.book ?: return
        scope.launch(Dispatchers.IO) {
            CastAssignmentStore.deleteChapter(book.bookUrl, chapterIndex)
            withContext(Dispatchers.Main) {
                reloadChapter()
                refreshAloudCast()
            }
        }
    }

    /** 让改动出声：正在朗读时按当前朗读位置重排本章的朗读队列。 */
    private fun refreshAloudCast() {
        if (BaseReadAloudService.isRun) ReadAloud.refreshCastQueue(context)
    }
}

/** 失败明细在悬浮窗里最多留几行（一章一行，再多就把卡片顶到状态栏）。 */
private const val MAX_FAILURE_LINES = 12

/** 失败汇总 toast 的字数上限：toast 太长会被系统截断，剩下的在悬浮窗里逐章看。 */
private const val MAX_TOAST_CHARS = 400

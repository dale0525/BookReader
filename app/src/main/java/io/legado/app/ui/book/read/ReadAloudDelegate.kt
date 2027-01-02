package io.legado.app.ui.book.read

import android.content.Context
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.repository.ReadAloudSettingsRepository
import io.legado.app.data.repository.ReadSettingsRepository
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.PlaybackTimer
import io.legado.app.domain.model.readaloud.ReadAloudContentSplitSetting
import io.legado.app.domain.model.readaloud.ReadAloudProgress
import io.legado.app.domain.model.readaloud.ReadAloudSessionStatus
import io.legado.app.domain.model.readaloud.ReadAloudSplitSymbol
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadAloudTimerMode
import io.legado.app.help.readaloud.playback.FishAudioCloudTtsProvider
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudSessionStore
import io.legado.app.model.ReadBook
import io.legado.app.model.activeReadAloudProgress
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.book.readaloud.ReadAloudPlayerOverlayBus
import io.legado.app.utils.TTSCacheUtils
import io.legado.app.utils.postEvent
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 从同一份朗读会话快照恢复阅读页进度，避免把旧偏移与新章身份拼接。 */
internal fun currentReadAloudProgress(): ReadAloudProgress? {
    val playing = ReadAloud.bookSession.state.value
    return activeReadAloudProgress(
        isPlaying = ReadBook.isCurrentBookReadAloud && BaseReadAloudService.isPlay(),
        currentProgress = playing.chapterPosition,
    )?.let { position ->
        playing.book?.bookUrl?.let { bookUrl ->
            ReadAloudProgress(bookUrl, playing.chapterIndex, position, playing.generation)
        }
    }
}

/**
 * 朗读域。
 *
 * 管朗读设置的读写、四个数值选择弹层、播放传输控制、声音目录同步和 TTS 缓存清理。
 *
 * **无自持状态**：朗读的 20 来个字段散落在 [ReadBookUiState] 里，被 `ReadAloudScreen`、
 * `ReadAloudConfigContent`、`ReadBookScreen`、`ReadBookRouteScreen` 四处直读——
 * 搬出去要同时改这四个 composable 的入参。故与 [ReadConfigUpdateDelegate] /
 * [ReadButtonConfigDelegate] 同形：状态留在 UiState，读写一律经 [Host]。
 */
class ReadAloudDelegate(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
    private val readSettingsRepository: ReadSettingsRepository,
    private val readAloudSettingsRepository: ReadAloudSettingsRepository,
    private val readAloudSessionStore: ReadAloudSessionStore,
    private val aiProfileGateway: AiProfileGateway,
) {

    val readerSessions = combine(
        readAloudSessionStore.state, ReadBook.snapshot,
        ReadAloud.bookSession.state.map { it.book?.bookUrl }.distinctUntilChanged(),
    ) { session, reader, playingBookUrl ->
        session to (reader.bookUrl != null && reader.bookUrl == playingBookUrl)
    }

    interface Host {
        val uiState: ReadBookUiState

        /** 朗读预下载章节数住在 ReadPreferences，不在 ReadBookUiState。 */
        val preDownloadNum: Int

        fun updateState(transform: (ReadBookUiState) -> ReadBookUiState)

        fun emitEffect(effect: ReadBookEffect)

        suspend fun emitEffectAwait(effect: ReadBookEffect)

        fun openReadMenuRoute(route: ReadBookMenuRoute)

        /** 已绑定书籍、章节和会话版本的进度，VM 用独立 flow 暴露。 */
        fun publishReadAloudProgress(progress: ReadAloudProgress)
    }

    /** 订阅朗读设置，投影进 UiState。VM 构造时调一次。 */
    fun collectPreferences() {
        scope.launch {
            try {
                readAloudSettingsRepository.ensureAudioPreDownloadNumMigrated()
                readAloudSettingsRepository.preferences.collect { prefs ->
                    host.updateState {
                        it.copy(
                            readAloudIgnoreAudioFocus = prefs.ignoreAudioFocus,
                            readAloudPauseOnPhoneCall = prefs.pauseReadAloudWhilePhoneCalls,
                            readAloudWakeLock = prefs.readAloudWakeLock,
                            readAloudKeepOnExit = prefs.keepReadAloudOnExit,
                            showReadAloudCapsule = prefs.showReadAloudCapsule,
                            capsuleAutoCollapse = prefs.capsuleAutoCollapse,
                            readAloudCapsuleOffsetX = prefs.capsuleOffsetX,
                            readAloudCapsuleOffsetY = prefs.capsuleOffsetY,
                            readAloudMediaButtonPerNext = prefs.mediaButtonPerNext,
                            readAloudByPage = prefs.readAloudByPage,
                            readAloudContentSplitMode = prefs.contentSplitMode,
                            readAloudContentSplitSymbols = prefs.contentSplitSymbols.toImmutableSet(),
                            readAloudSystemMediaCompat =
                                prefs.systemMediaControlCompatibilityChange,
                            readAloudAndroidMediaControl = prefs.androidMediaControlEnabled,
                            readAloudStreamAudio = prefs.streamReadAloudAudio,
                            readAloudTtsFollowSys = prefs.ttsFollowSys,
                            readAloudTtsSpeechRate = prefs.ttsSpeechRate,
                            readAloudTtsTimer = prefs.ttsTimer,
                            readAloudFinishCurrentChapterAfterTimer =
                                prefs.finishCurrentChapterAfterTimer,
                            readAloudTimerMode = prefs.timerMode,
                            readAloudTimerChapters = prefs.timerChapters,
                            speechAnalysisMode = prefs.speechAnalysisMode,
                            useMultiSpeaker = prefs.useMultiSpeaker,
                            enableSpeechEmotion = prefs.enableSpeechEmotion,
                            readChapterTitle = prefs.readChapterTitle,
                            defaultReadAloudInterface = prefs.defaultInterface,
                            preDownloadNum = prefs.audioPreDownloadNum,
                            preSynthesisConcurrency = prefs.ttsConcurrency,
                            audioCacheKeepChapters = prefs.audioCacheKeepChapters,
                            readAloudParagraphInterval = prefs.ttsParagraphInterval,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("监听朗读设置失败", e)
            }
        }
    }

    // --- 播放控制 ---

    fun updateProgress(progress: ReadAloudProgress) {
        val current = ReadAloud.bookSession.state.value
        if (ReadBook.book?.bookUrl == progress.bookUrl && BaseReadAloudService.isPlay() &&
            progress.matches(current.book?.bookUrl, current.chapterIndex, current.generation)
        ) {
            host.publishReadAloudProgress(progress)
        }
    }

    fun stop() {
        ReadAloud.stop(context)
        host.updateState { it.copy(isReadAloudRunning = false, isReadAloudPaused = false) }
    }

    fun prevParagraph() = ReadAloud.prevParagraph(context)

    fun nextParagraph() = ReadAloud.nextParagraph(context)

    /** 朗读面板换章：朗读驱动的章节移动，页面跟随朗读，不视为手动脱离。 */
    fun prevChapter() = ReadAloud.previousChapter(context)

    fun nextChapter() = ReadAloud.nextChapter(context)

    /** 回到朗读位置：恢复页面跟随朗读，并跳到朗读所在章节/字符位置。全程不打断当前朗读。 */
    fun backToSpeakingPosition() {
        if (!ReadBook.isCurrentBookReadAloud) return
        readAloudSessionStore.restoreReadAloudFollow()
        val speakingChapterIndex = BaseReadAloudService.currentChapterIndex
        val speakingChapterStart = BaseReadAloudService.currentProgress
        if (speakingChapterIndex < 0) return
        // currentProgress 为正在朗读的精确章内位置（onRangeStart 段内偏移上报），整段高亮落在当前段
        val chapterStart = speakingChapterStart.coerceAtLeast(0)
        if (speakingChapterIndex != ReadBook.durChapterIndex) {
            // 跳到朗读位置属于朗读相关的页面移动，不能触发手动脱离
            BaseReadAloudService.withSpeechNavigation {
                ReadBook.openChapter(speakingChapterIndex, chapterStart) {
                    ReadBook.upTextChapterAloudSpan(chapterStart)
                }
            }
        } else {
            ReadBook.syncReadAloudPage(speakingChapterIndex, chapterStart)
            ReadBook.upTextChapterAloudSpan(chapterStart)
        }
    }

    // --- 界面入口 ---

    /** 媒体键/胶囊触发的默认朗读界面：按设置决定开播放器还是经典控制面板。 */
    fun openDefaultInterface() {
        if (
            host.uiState.defaultReadAloudInterface ==
            ReadAloudSettingsRepository.DEFAULT_INTERFACE_PLAYER
        ) {
            openPlayer()
        } else {
            host.openReadMenuRoute(ReadBookMenuRoute.ReadAloud)
        }
    }

    /**
     * 打开听书播放弹层。
     *
     * 播放弹层是 Activity 级全局浮层（[ReadAloudPlayerOverlayBus]），不占导航栈，
     * 所以这里只请求宿主把它拉起来；先把菜单与已有弹层收掉，
     * 关闭播放弹层时不会停在半开的菜单上。
     */
    fun openPlayer() {
        host.updateState { it.copy(menuState = ReadBookMenuState()).clearSheets() }
        ReadAloudPlayerOverlayBus.request()
    }

    /** 经典朗读控制面板：阅读菜单里的一页，不遮挡正文区域之外的交互。 */
    fun openClassicControls() {
        host.updateState { it.clearSheets() }
        host.openReadMenuRoute(ReadBookMenuRoute.ReadAloud)
    }

    fun openConfigSheet() {
        // 从底栏重新打开算「新一次设置」，回到常规页；被整屏页盖住再回来才停在那一 tab
        host.updateState {
            it.copy(readAloudConfigTab = 0).withSheet(ReadBookSheet.ReadAloudConfig)
        }
    }

    /** 卡片里滑页/点 tab：tab 住在状态里，弹层被拆掉重建才不会退回常规。 */
    fun setConfigTab(tab: Int) {
        host.updateState { it.copy(readAloudConfigTab = tab.coerceIn(0, 2)) }
    }

    /*
     * 下面三个目的地是整屏 NavKey。`activeSheet` 与 `readAloudConfigTab` 分开管：
     * 推送整屏页时不清空 `activeSheet`，返回时弹层自己摊回来、tab 由
     * `readAloudConfigTab` 记住；朗读设置卡片被整屏页盖住时由 ReadBookScreen
     * 按导航栈顶收起，避免窗口级浮层悬在新页面上面。
     */
    fun openTtsEnginesAndVoices(initialTab: Int? = null) {
        host.emitEffect(ReadBookEffect.OpenTtsEnginesAndVoices(initialTab))
    }

    fun openGlobalReadAloudSettings() {
        host.emitEffect(ReadBookEffect.OpenGlobalReadAloudSettings)
    }

    fun openTtsCache() {
        host.emitEffect(ReadBookEffect.OpenTtsCache)
    }

    fun openBookVoiceCasting() {
        ReadBook.book?.bookUrl?.let { bookUrl ->
            host.emitEffect(ReadBookEffect.OpenBookVoiceCasting(bookUrl))
        }
    }

    fun openChapterSpeechPreview() {
        val bookUrl = ReadBook.book?.bookUrl ?: return
        val chapterIndex = ReadBook.durChapterIndex
        if (chapterIndex < 0) return
        host.emitEffect(
            ReadBookEffect.OpenChapterSpeechPreview(bookUrl, chapterIndex)
        )
    }

    fun openAiSettings() {
        host.emitEffect(ReadBookEffect.OpenAiSettings)
    }

    fun clearTtsCache() {
        TTSCacheUtils.clearTtsCache()
        host.emitEffect(
            ReadBookEffect.TtsCacheCleared(context.getString(R.string.clear_cache_success))
        )
    }

    // --- 四个数值选择弹层 ---

    fun openPreDownloadNumPicker() {
        host.updateState {
            it.copy(
                preDownloadNum = readAloudSettingsRepository.currentSettings.audioPreDownloadNum,
            ).withSheet(ReadBookSheet.PreDownloadConfig)
        }
    }

    fun openPreSynthesisConcurrencyPicker() {
        host.updateState {
            it.copy(
                preSynthesisConcurrency =
                    readAloudSettingsRepository.currentSettings.ttsConcurrency,
            ).withSheet(ReadBookSheet.PreSynthesisConcurrencyConfig)
        }
    }

    fun openParagraphIntervalPicker() {
        host.updateState {
            it.copy(
                readAloudParagraphInterval =
                    readAloudSettingsRepository.currentSettings.ttsParagraphInterval,
            ).withSheet(ReadBookSheet.ParagraphIntervalConfig)
        }
    }

    fun openCacheKeepChaptersPicker() {
        host.updateState {
            it.copy(
                audioCacheKeepChapters = readAloudSettingsRepository.currentSettings.audioCacheKeepChapters,
            ).withSheet(ReadBookSheet.AudioCacheKeepConfig)
        }
    }

    fun applyPreDownloadNum(value: Int) {
        val clamped = value.coerceIn(
            ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
            ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
        )
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            readAloudSettingsRepository.setAudioPreDownloadNum(clamped)
        }
        host.updateState {
            it.copy(preDownloadNum = clamped).withSheet(ReadBookSheet.ReadAloudConfig)
        }
    }

    fun applyPreSynthesisConcurrency(value: Int) {
        val clamped = value.coerceIn(
            ReadAloudSettings.TTS_CONCURRENCY_MIN,
            ReadAloudSettings.TTS_CONCURRENCY_MAX,
        )
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            readAloudSettingsRepository.update {
                it.copy(ttsPreSynthesisConcurrency = clamped)
            }
            FishAudioCloudTtsProvider.updateConcurrency(clamped)
        }
        host.updateState {
            it.copy(preSynthesisConcurrency = clamped).withSheet(ReadBookSheet.ReadAloudConfig)
        }
    }

    fun applyAudioCacheKeepChapters(value: Int) {
        val clamped = value.coerceIn(
            ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN,
            ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX,
        )
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            readAloudSettingsRepository.setAudioCacheKeepChapters(clamped)
        }
        host.updateState {
            it.copy(audioCacheKeepChapters = clamped).withSheet(ReadBookSheet.ReadAloudConfig)
        }
    }

    fun applyParagraphInterval(value: Int) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            readAloudSettingsRepository.update { it.copy(ttsParagraphInterval = value) }
        }
        host.updateState { it.copy(readAloudParagraphInterval = value) }
    }

    // --- 开关类设置 ---

    fun setIgnoreAudioFocus(value: Boolean) = updateSettings { it.copy(ignoreAudioFocus = value) }

    fun setPauseOnPhoneCall(value: Boolean) =
        updateSettings { it.copy(pauseReadAloudWhilePhoneCalls = value) }

    fun setWakeLock(value: Boolean) = updateSettings { it.copy(readAloudWakeLock = value) }

    fun setKeepOnExit(value: Boolean) = updateSettings { it.copy(keepReadAloudOnExit = value) }

    fun setShowCapsule(value: Boolean) = updateSettings { it.copy(showReadAloudCapsule = value) }

    fun setCapsuleAutoCollapse(value: Boolean) =
        updateSettings { it.copy(capsuleAutoCollapse = value) }

    fun setMediaButtonPerNext(value: Boolean) = updateSettings { it.copy(mediaButtonPerNext = value) }

    fun setSystemMediaCompat(value: Boolean) =
        updateSettings { it.copy(systemMediaControlCompatibilityChange = value) }

    fun setAndroidMediaControl(value: Boolean) =
        updateSettings { it.copy(androidMediaControlEnabled = value) }

    fun setByPage(value: Boolean) {
        updateSettings { it.copy(readAloudByPage = value) }
        if (value) postEvent(EventBus.MEDIA_BUTTON, false)
    }

    /**
     * 应用内容划分方式（含标点集合）。[value] 是
     * [ReadAloudContentSplitSetting.encode] 的 `方式|标点` 编码。
     *
     * 一个意图同时承载两者：划分方式决定是否展示标点多选，两者始终一起提交，
     * 拆成两套意图只会让 ReadBookViewModel 多长一条 when 分支。
     */
    fun setContentSplitMode(value: String) {
        val (mode, symbols) = ReadAloudContentSplitSetting.decode(value)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            readAloudSettingsRepository.setContentSplit(
                mode = mode,
                symbols = ReadAloudSplitSymbol.storageValues(symbols),
            )
        }
        host.updateState {
            it.copy(
                readAloudContentSplitMode = mode.storageValue,
                readAloudContentSplitSymbols = symbols.map(Char::toString).toImmutableSet(),
            )
        }
    }

    fun setStreamAudio(value: Boolean) {
        updateSettings { it.copy(streamReadAloudAudio = value) }
        if (value) postEvent(EventBus.MEDIA_BUTTON, false)
    }

    fun resetCapsulePosition() {
        host.updateState { it.copy(readAloudCapsuleOffsetX = 0f, readAloudCapsuleOffsetY = 0f) }
        updateSettings { it.copy(capsuleOffsetX = 0f, capsuleOffsetY = 0f) }
    }

    fun setCapsulePosition(x: Float, y: Float) {
        host.updateState { it.copy(readAloudCapsuleOffsetX = x, readAloudCapsuleOffsetY = y) }
        updateSettings { it.copy(capsuleOffsetX = x, capsuleOffsetY = y) }
    }

    fun setTtsFollowSys(value: Boolean) {
        updateSettings { it.copy(ttsFollowSys = value) }
        host.updateState { it.copy(readAloudTtsFollowSys = value) }
    }

    fun setTtsTimer(value: Int) {
        val timer = PlaybackTimer.normalize(value)
        ReadAloud.setTimer(context, timer)
        // 两种定时互斥：设分钟定时即切到分钟模式并清掉章节配额
        updateSettings {
            it.copy(
                ttsTimer = timer,
                timerMode = ReadAloudTimerMode.Minute.storageValue,
                timerChapters = 0,
            )
        }
        ReadAloud.setTimerChapters(context, 0)
        host.updateState {
            it.copy(
                readAloudTtsTimer = timer,
                readAloudTimerMode = ReadAloudTimerMode.Minute.storageValue,
                readAloudTimerChapters = 0,
            )
        }
    }

    fun setFinishCurrentChapterAfterTimer(value: Boolean) {
        updateSettings { it.copy(finishCurrentChapterAfterTimer = value) }
        host.updateState { it.copy(readAloudFinishCurrentChapterAfterTimer = value) }
    }

    fun setTimerMode(mode: ReadAloudTimerMode) {
        val prefs = readAloudSettingsRepository.currentSettings
        val minutes = if (mode == ReadAloudTimerMode.Minute) prefs.ttsTimer else 0
        val chapters = if (mode == ReadAloudTimerMode.Chapter) prefs.timerChapters else 0
        updateSettings {
            it.copy(
                timerMode = mode.storageValue,
                ttsTimer = minutes,
                timerChapters = chapters,
            )
        }
        ReadAloud.setTimer(context, minutes)
        ReadAloud.setTimerChapters(context, chapters)
        host.updateState {
            it.copy(
                readAloudTimerMode = mode.storageValue,
                readAloudTtsTimer = minutes,
                readAloudTimerChapters = chapters,
            )
        }
    }

    fun setTimerChapters(value: Int) {
        val chapters = PlaybackTimer.normalizeChapters(value)
        ReadAloud.setTimerChapters(context, chapters)
        updateSettings {
            it.copy(
                timerChapters = chapters,
                timerMode = ReadAloudTimerMode.Chapter.storageValue,
                ttsTimer = 0,
            )
        }
        // 切到章节模式要同时停掉正在跑的分钟倒计时
        ReadAloud.setTimer(context, 0)
        host.updateState {
            it.copy(
                readAloudTimerChapters = chapters,
                readAloudTimerMode = ReadAloudTimerMode.Chapter.storageValue,
                readAloudTtsTimer = 0,
            )
        }
    }

    fun setTtsSpeechRate(value: Int) {
        scope.launch {
            readAloudSettingsRepository.update { it.copy(ttsSpeechRate = value.coerceIn(0, 80)) }
            ReadAloud.upTtsSpeechRate(context)
        }
        host.updateState { it.copy(readAloudTtsSpeechRate = value) }
    }

    fun setDefaultInterface(value: String) {
        updateSettings {
            it.copy(
                defaultInterface = value.takeIf { candidate ->
                    candidate in ReadAloudSettingsRepository.AVAILABLE_INTERFACES
                } ?: ReadAloudSettingsRepository.DEFAULT_INTERFACE_CLASSIC
            )
        }
        host.updateState { it.copy(defaultReadAloudInterface = value) }
    }

    /** 非规则模式要求已配置 AI 模型，否则拒绝切换并提示。 */
    fun setSpeechAnalysisMode(value: String) {
        scope.launch {
            if (value != "rule") {
                val configured = aiProfileGateway.getTaskPreset(AiTaskType.ANALYZE_SPEECH)
                    ?: aiProfileGateway.getTaskPreset(AiTaskType.CHAT)
                if (configured == null) {
                    host.emitEffectAwait(
                        ReadBookEffect.ShowToast(
                            context.getString(R.string.speech_analysis_ai_model_required)
                        )
                    )
                    return@launch
                }
            }
            readAloudSettingsRepository.update { it.copy(speechAnalysisMode = value) }
            host.updateState { it.copy(speechAnalysisMode = value) }
        }
    }

    /**
     * 朗读章节标题开关：只决定章首那条标题 cue 要不要进朗读队列，与正文是否显示标题无关。
     *
     * 不重排当前章、也不重启服务：标题只在章首插入，中途重排/重启要么把用户拽回章首，
     * 要么这一章早就念过标题了、改了也不会有任何可见变化。下一次章节准备自然生效。
     */
    fun setReadChapterTitle(value: Boolean) {
        host.updateState { it.copy(readChapterTitle = value) }
        updateSettings { it.copy(readChapterTitle = value) }
    }

    /**
     * 朗读服务正在读的就是这一章 —— 重排时把朗读位置交给 `ReadAloud.syncLayout()` 同步，
     * 而不是让它按当前页重新起播（不保位的重载会把读过半章的朗读拽回章首）。
     */
    private fun readsDurChapterAloud(): Boolean =
        ReadBook.isCurrentBookReadAloud &&
            BaseReadAloudService.currentChapterIndex == ReadBook.durChapterIndex

    /**
     * 原版「多说话人」开关。与上面的多角色朗读一样要换掉合成管线：
     * 正在朗读时重启服务，重启前记住页内位置，等服务真的回到 Idle 再重放，避免新旧管线叠音。
     */
    fun setUseMultiSpeaker(value: Boolean) {
        scope.launch {
            val shouldRestart = ReadBook.isCurrentBookReadAloud
            val resumePlaying = shouldRestart && !BaseReadAloudService.pause
            val chapterPosition = readAloudSessionStore.state.value.playback.chapterPosition
            readAloudSettingsRepository.update { it.copy(useMultiSpeaker = value) }
            host.updateState { it.copy(useMultiSpeaker = value) }
            if (shouldRestart) {
                restartReadAloudWithNewPipeline(resumePlaying, chapterPosition)
            }
        }
    }

    /** 情绪语气演绎开关：写全局朗读设置并刷界面；不重启服务、不打断当前播放。 */
    fun setEnableSpeechEmotion(value: Boolean) {
        scope.launch {
            readAloudSettingsRepository.update { it.copy(enableSpeechEmotion = value) }
        }
        host.updateState { it.copy(enableSpeechEmotion = value) }
    }

    /**
     * 换掉朗读管线后重启朗读服务。
     *
     * 先 stop 并等旧服务真的回到 Idle 再重放，否则新旧两条管线会同时出声（叠音）。
     * [chapterPosition] 是重启前记住的页内位置，让用户听回来刚才那句而不是章首。
     */
    private suspend fun restartReadAloudWithNewPipeline(resumePlaying: Boolean, chapterPosition: Int) {
        if (ReadBook.readerChapterInputWindow.current == null) return
        ReadAloud.stop(context)
        val stopped = withTimeoutOrNull(2_000) {
            readAloudSessionStore.state.first {
                it.status == ReadAloudSessionStatus.Idle
            }
        }
        if (stopped == null) return
        ReadAloud.refreshReadAloudClass()
        ReadAloud.play(
            context = context,
            play = resumePlaying,
            chapterPosition = chapterPosition.coerceAtLeast(0),
        )
    }

    private inline fun updateSettings(
        crossinline transform: (ReadAloudSettings) -> ReadAloudSettings,
    ) {
        scope.launch {
            readAloudSettingsRepository.update { transform(it) }
        }
    }
}

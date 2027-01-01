package io.legado.app.ui.book.readaloud.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.constant.ReadAloudBgMode
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudContentSplitSetting
import io.legado.app.domain.model.readaloud.ReadAloudSplitSymbol
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadAloudTimerMode
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.config.compatDsInt
import io.legado.app.help.readaloud.playback.FishAudioCloudTtsProvider
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.widget.components.player.PlayerChapterUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ReadAloudPlayerViewModel(
    private val coordinator: ReadAloudPlayerCoordinator,
    private val readAloudSettingsGateway: ReadAloudSettingsGateway,
) : ViewModel() {

    init {
        viewModelScope.launch {
            try {
                readAloudSettingsGateway.ensureAudioPreDownloadNumMigrated()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 迁移失败不阻塞播放器启动；读路径仍返回旧值回退，下次启动重试。
            }
        }
    }

    private val activeSheet = MutableStateFlow<ReadAloudPlayerSheet?>(null)

    /**
     * 朗读设置快照。
     *
     * 听书播放界面是独立目的地，不依赖阅读器 ViewModel，所以设置直接从全局设置源投影；
     * 阅读界面里的配置卡片仍用 `ReadBookUiState`（内容相同，只是宿主不同）。
     */
    val readAloudSettings = readAloudSettingsGateway.settings
        .map { aloud -> toReadAloudSettingsUiState(aloud) }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = toReadAloudSettingsUiState(
                aloud = readAloudSettingsGateway.currentSettings,
            ),
        )

    val uiState = combine(
        coordinator.state,
        AppConfigStore.observeInt(PreferKey.readAloudPlayerBgMode),
        activeSheet,
    ) { source, bgMode, sheet ->
        toUiState(source, bgMode ?: ReadAloudBgMode.Blur, sheet)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = toUiState(coordinator.snapshot(), readBgMode(), null),
    )

    private val _effects = MutableSharedFlow<ReadAloudPlayerEffect>(extraBufferCapacity = 8)
    val effects = _effects.asSharedFlow()

    private val consumedShowErrorIds = ArrayDeque<Long>()

    /** 多个宿主同时订阅时，同一条错误提示只由最先消费的宿主展示一次。 */
    @Synchronized
    fun claimShowErrorEffect(effect: ReadAloudPlayerEffect.ShowError): Boolean {
        if (effect.id == 0L) return true
        if (effect.id in consumedShowErrorIds) return false
        consumedShowErrorIds.addLast(effect.id)
        if (consumedShowErrorIds.size > 32) consumedShowErrorIds.removeFirst()
        return true
    }

    fun onIntent(intent: ReadAloudPlayerIntent) {
        when (intent) {
            ReadAloudPlayerIntent.Refresh -> coordinator.refresh()
            ReadAloudPlayerIntent.TogglePause -> coordinator.togglePause()
            ReadAloudPlayerIntent.StopReadAloud -> coordinator.stop()
            ReadAloudPlayerIntent.PreviousParagraph -> coordinator.previousParagraph()
            ReadAloudPlayerIntent.NextParagraph -> coordinator.nextParagraph()
            ReadAloudPlayerIntent.PreviousChapter -> coordinator.previousChapter()
            ReadAloudPlayerIntent.NextChapter -> coordinator.nextChapter()
            ReadAloudPlayerIntent.SwitchToClassic -> effect(ReadAloudPlayerEffect.ReturnToClassic)
            ReadAloudPlayerIntent.CycleBgMode -> cycleBgMode()
            is ReadAloudPlayerIntent.SelectChapter -> coordinator.selectChapter(intent.index)
            is ReadAloudPlayerIntent.SetBgMode -> AppConfigStore.putInt(
                PreferKey.readAloudPlayerBgMode,
                intent.value,
            )
            is ReadAloudPlayerIntent.SetSpeed -> viewModelScope.launch {
                coordinator.setSpeed(intent.value)
            }
            is ReadAloudPlayerIntent.SetTimer -> viewModelScope.launch {
                coordinator.setTimer(intent.minutes)
            }
            is ReadAloudPlayerIntent.SetTimerMode -> viewModelScope.launch {
                coordinator.setTimerMode(ReadAloudTimerMode.fromStorage(intent.value))
            }

            is ReadAloudPlayerIntent.SetTimerChapters -> viewModelScope.launch {
                coordinator.setTimerChapters(intent.value)
            }
            is ReadAloudPlayerIntent.SetFinishCurrentChapterAfterTimer ->
                viewModelScope.launch {
                    coordinator.setFinishCurrentChapterAfterTimer(intent.value)
                }
            is ReadAloudPlayerIntent.SelectVoice -> viewModelScope.launch {
                coordinator.selectVoice(intent.voiceId).onFailure {
                    effect(ReadAloudPlayerEffect.ShowError(R.string.read_aloud_voice_select_failed))
                }
            }
            is ReadAloudPlayerIntent.OpenSheet -> activeSheet.value = intent.sheet
            ReadAloudPlayerIntent.DismissSheet -> activeSheet.value = null
            is ReadAloudPlayerIntent.SeekTo -> coordinator.seekTo(
                chapterPosition = intent.chapterPosition,
                chapterLength = uiState.value.chapterLength,
            )
        }
    }

    /** 统一音色选择器：全局默认旁白。 */
    fun selectGlobalDefaultVoice(voiceId: String) {
        viewModelScope.launch {
            coordinator.selectGlobalDefaultVoice(voiceId).onFailure {
                effect(ReadAloudPlayerEffect.ShowError(R.string.read_aloud_voice_select_failed))
            }
        }
    }

    fun selectGlobalDefaultFishVoice(engineId: String, descriptor: CloudTtsVoiceDescriptor) {
        viewModelScope.launch {
            coordinator.persistAndSelectGlobalFishVoice(engineId, descriptor).onFailure {
                effect(ReadAloudPlayerEffect.ShowError(R.string.read_aloud_voice_select_failed))
            }
        }
    }

    /** 统一音色选择器：单书旁白；null = 跟随全局。 */
    fun selectBookNarratorVoice(bookUrl: String, voiceId: String?) {
        viewModelScope.launch {
            coordinator.selectBookNarratorVoice(bookUrl, voiceId).onFailure {
                effect(ReadAloudPlayerEffect.ShowError(R.string.read_aloud_voice_select_failed))
            }
        }
    }

    fun selectBookNarratorFishVoice(
        bookUrl: String,
        engineId: String,
        descriptor: CloudTtsVoiceDescriptor,
    ) {
        viewModelScope.launch {
            coordinator.persistAndSelectBookNarratorFishVoice(bookUrl, engineId, descriptor)
                .onFailure {
                    effect(ReadAloudPlayerEffect.ShowError(R.string.read_aloud_voice_select_failed))
                }
        }
    }

    /** 听书页配置卡片的设置写入；与阅读界面共用同一份设置语义。 */
    fun onConfigIntent(
        option: ReadAloudConfigOption,
        value: String = "",
        selected: Boolean = false,
        intValue: Int = 0,
    ) {
        viewModelScope.launch {
            when (option) {
                ReadAloudConfigOption.DefaultInterface ->
                    readAloudSettingsGateway.update { it.copy(defaultInterface = value) }

                ReadAloudConfigOption.ShowCapsule ->
                    readAloudSettingsGateway.update { it.copy(showReadAloudCapsule = selected) }

                ReadAloudConfigOption.CapsuleAutoCollapse ->
                    readAloudSettingsGateway.update { it.copy(capsuleAutoCollapse = selected) }

                ReadAloudConfigOption.IgnoreAudioFocus ->
                    readAloudSettingsGateway.update { it.copy(ignoreAudioFocus = selected) }

                ReadAloudConfigOption.PauseOnPhoneCall -> readAloudSettingsGateway.update {
                    it.copy(pauseReadAloudWhilePhoneCalls = selected)
                }

                ReadAloudConfigOption.WakeLock ->
                    readAloudSettingsGateway.update { it.copy(readAloudWakeLock = selected) }

                ReadAloudConfigOption.KeepOnExit ->
                    readAloudSettingsGateway.update { it.copy(keepReadAloudOnExit = selected) }

                ReadAloudConfigOption.MediaButtonPerNext ->
                    readAloudSettingsGateway.update { it.copy(mediaButtonPerNext = selected) }

                ReadAloudConfigOption.AndroidMediaControl -> readAloudSettingsGateway.update {
                    it.copy(androidMediaControlEnabled = selected)
                }

                ReadAloudConfigOption.SystemMediaCompat -> readAloudSettingsGateway.update {
                    it.copy(systemMediaControlCompatibilityChange = selected)
                }

                ReadAloudConfigOption.StreamAudio ->
                    readAloudSettingsGateway.update { it.copy(streamReadAloudAudio = selected) }

                ReadAloudConfigOption.SpeechAnalysisMode ->
                    readAloudSettingsGateway.update { it.copy(speechAnalysisMode = value) }

                ReadAloudConfigOption.UseMultiSpeaker ->
                    readAloudSettingsGateway.update { it.copy(useMultiSpeaker = selected) }

                ReadAloudConfigOption.EnableSpeechEmotion ->
                    readAloudSettingsGateway.update { it.copy(enableSpeechEmotion = selected) }

                ReadAloudConfigOption.ReadChapterTitle ->
                    readAloudSettingsGateway.update { it.copy(readChapterTitle = selected) }

                ReadAloudConfigOption.ContentSplit -> {
                    val (mode, symbols) = ReadAloudContentSplitSetting.decode(value)
                    readAloudSettingsGateway.update {
                        it.copy(
                            contentSplitMode = mode.storageValue,
                            contentSplitSymbols = ReadAloudSplitSymbol.storageValues(symbols),
                        )
                    }
                }

                ReadAloudConfigOption.PreDownloadNum ->
                    readAloudSettingsGateway.setAudioPreDownloadNum(intValue)

                ReadAloudConfigOption.PreSynthesisConcurrency -> {
                    val clamped = intValue.coerceIn(
                        ReadAloudSettings.TTS_CONCURRENCY_MIN,
                        ReadAloudSettings.TTS_CONCURRENCY_MAX,
                    )
                    readAloudSettingsGateway.update {
                        it.copy(ttsPreSynthesisConcurrency = clamped)
                    }
                    FishAudioCloudTtsProvider.updateConcurrency(clamped)
                }

                ReadAloudConfigOption.ParagraphInterval -> readAloudSettingsGateway.update {
                    it.copy(ttsParagraphInterval = intValue)
                }

                ReadAloudConfigOption.AudioCacheCleanTime -> readAloudSettingsGateway.update {
                    it.copy(audioCacheCleanTime = intValue)
                }
            }
        }
    }

    internal fun resetCapsulePosition() {
        viewModelScope.launch {
            readAloudSettingsGateway.update {
                it.copy(capsuleOffsetX = 0f, capsuleOffsetY = 0f)
            }
        }
    }

    internal fun clearTtsCache() {
        viewModelScope.launch {
            coordinator.clearTtsCache()
            effect(ReadAloudPlayerEffect.TtsCacheCleared)
        }
    }

    private fun cycleBgMode() {
        val next = when (readBgMode()) {
            ReadAloudBgMode.Solid -> ReadAloudBgMode.Blur
            ReadAloudBgMode.Blur -> ReadAloudBgMode.FlowingLight
            ReadAloudBgMode.FlowingLight -> ReadAloudBgMode.Transparent
            else -> ReadAloudBgMode.Solid
        }
        AppConfigStore.putInt(PreferKey.readAloudPlayerBgMode, next)
    }

    /**
     * 目录列表映射缓存。
     *
     * `toUiState` 会随每个 TTS 进度事件（逐词回调）重跑，但目录只在 Room 章节流发新值时变化；
     * 长书上每次重映射几千个章节是纯浪费。
     */
    private var chaptersCacheSource: ImmutableList<ReadAloudChapterSourceState>? = null
    private var chaptersCache: ImmutableList<PlayerChapterUi> = persistentListOf()

    private fun chaptersOf(
        source: ImmutableList<ReadAloudChapterSourceState>,
    ): ImmutableList<PlayerChapterUi> {
        chaptersCacheSource?.takeIf { it == source }?.let { return chaptersCache }
        return source.map { chapter ->
            PlayerChapterUi(
                index = chapter.index,
                title = chapter.title,
                isVolume = chapter.isVolume,
                tocLevel = chapter.tocLevel,
            )
        }.toImmutableList().also {
            chaptersCacheSource = source
            chaptersCache = it
        }
    }

    private fun toUiState(
        source: ReadAloudPlayerSourceState,
        bgMode: Int,
        sheet: ReadAloudPlayerSheet?,
    ): ReadAloudPlayerUiState {
        val activeIndex = source.textLines.indexOfLast {
            it.chapterPosition <= source.chapterPosition
        }
        val chapters = chaptersOf(source.chapters)
        return ReadAloudPlayerUiState(
            bookUrl = source.bookUrl,
            bookName = source.bookName,
            author = source.author,
            coverPath = source.coverPath,
            sourceOrigin = source.sourceOrigin,
            chapterIndex = source.chapterIndex,
            chapterTitle = source.chapterTitle,
            chapters = chapters,
            chapterText = source.chapterText,
            textLines = source.textLines,
            activeTextLine = activeIndex,
            currentText = source.textLines.getOrNull(activeIndex)?.text ?: source.playbackText,
            nextText = source.textLines.getOrNull(activeIndex + 1)?.text.orEmpty(),
            chapterPosition = source.chapterPosition,
            chapterLength = source.chapterLength,
            engineName = source.engineName,
            speakerName = source.speakerName,
            isPaused = source.isPaused,
            readAloudRunning = BaseReadAloudService.isRun,
            speed = source.speed,
            timerMinutes = source.timerMinutes,
            timerMode = source.timerMode,
            timerChapters = source.timerChapters,
            finishCurrentChapterAfterTimer = source.finishCurrentChapterAfterTimer,
            bgMode = bgMode,
            voices = source.voices,
            degrade = source.degrade,
            currentVoiceName = source.currentVoiceName,
            currentEmotion = source.currentEmotion,
            currentSegmentId = source.currentSegmentId,
            currentParagraphIndex = source.currentParagraphIndex,
            enableSpeechEmotion = source.enableSpeechEmotion,
            activeEngine = source.activeEngine,
            activeSheet = sheet,
        )
    }

    private var nextEffectId = 0L

    private fun effect(value: ReadAloudPlayerEffect) {
        val payload = if (value is ReadAloudPlayerEffect.ShowError && value.id == 0L) {
            value.copy(id = ++nextEffectId)
        } else {
            value
        }
        _effects.tryEmit(payload)
    }

    private fun readBgMode(): Int {
        return AppConfigStore.preferences.compatDsInt(PreferKey.readAloudPlayerBgMode)
            ?: ReadAloudBgMode.Blur
    }

}

private fun toReadAloudSettingsUiState(
    aloud: ReadAloudSettings,
): ReadAloudSettingsUiState = ReadAloudSettingsUiState(
    defaultReadAloudInterface = aloud.defaultInterface,
    showReadAloudCapsule = aloud.showReadAloudCapsule,
    capsuleAutoCollapse = aloud.capsuleAutoCollapse,
    readAloudIgnoreAudioFocus = aloud.ignoreAudioFocus,
    readAloudPauseOnPhoneCall = aloud.pauseReadAloudWhilePhoneCalls,
    readAloudWakeLock = aloud.readAloudWakeLock,
    readAloudKeepOnExit = aloud.keepReadAloudOnExit,
    readAloudMediaButtonPerNext = aloud.mediaButtonPerNext,
    readAloudAndroidMediaControl = aloud.androidMediaControlEnabled,
    readAloudSystemMediaCompat = aloud.systemMediaControlCompatibilityChange,
    readAloudStreamAudio = aloud.streamReadAloudAudio,
    speechAnalysisMode = aloud.speechAnalysisMode,
    useMultiSpeaker = aloud.useMultiSpeaker,
    enableSpeechEmotion = aloud.enableSpeechEmotion,
    readChapterTitle = aloud.readChapterTitle,
    readAloudContentSplitMode = aloud.contentSplitMode,
    readAloudContentSplitSymbols = aloud.contentSplitSymbols,
    preDownloadNum = aloud.audioPreDownloadNum,
    preSynthesisConcurrency = aloud.ttsConcurrency,
    readAloudParagraphInterval = aloud.ttsParagraphInterval,
    audioCacheCleanTime = aloud.audioCacheCleanTime,
)

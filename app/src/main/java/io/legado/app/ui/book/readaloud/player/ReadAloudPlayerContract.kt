package io.legado.app.ui.book.readaloud.player

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.settings.ReadAloudTimerMode
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.ui.widget.components.player.PlayerChapterUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

@Stable
data class ReadAloudTextLineUi(
    val text: String,
    val chapterPosition: Int,
)

@Stable
data class ReadAloudPlayerUiState(
    val bookUrl: String = "",
    val bookName: String = "",
    val author: String = "",
    val coverPath: String? = null,
    val sourceOrigin: String? = null,
    val chapterIndex: Int = -1,
    val chapterTitle: String = "",
    val chapters: ImmutableList<PlayerChapterUi> = persistentListOf(),
    val chapterText: String = "",
    val textLines: ImmutableList<ReadAloudTextLineUi> = persistentListOf(),
    val activeTextLine: Int = -1,
    val currentText: String = "",
    val nextText: String = "",
    val chapterPosition: Int = 0,
    val chapterLength: Int = 1,
    val engineName: String = "",
    val speakerName: String = "",
    val isPaused: Boolean = false,
    /**
     * 朗读服务是否在跑（`BaseReadAloudService.isRun`）。
     *
     * 全局胶囊的显隐以它为准，而不是 `ReadAloudSessionStore.status`：status 只在
     * play/pause/stop 事件里更新，服务仍在跑时可能停在旧值。
     */
    val readAloudRunning: Boolean = false,
    val speed: Int = 10,
    val timerMinutes: Int = 0,
    /** 分钟定时到点后读完本章再停；只对分钟模式有意义。 */
    val finishCurrentChapterAfterTimer: Boolean = false,
    /** 定时模式：分钟 / 章节；两者互斥。 */
    val timerMode: String = ReadAloudTimerMode.Minute.storageValue,
    /** 章节定时剩余章数；0 表示未开启。 */
    val timerChapters: Int = 0,
    val bgMode: Int = 0,
    val activeSheet: ReadAloudPlayerSheet? = null,
    val voices: ImmutableList<ReadAloudVoiceItemUi> = persistentListOf(),
    /** AI 分析降级 + 音色回退的只读状态（T3 只消费渲染，不做视图决策）。 */
    val degrade: ReadAloudDegradeUi = ReadAloudDegradeUi(),
    /** 当前活跃朗读单元的说话人音色名；空 = 无多角色说话人信息。 */
    val currentVoiceName: String = "",
    /** 当前活跃朗读单元的情绪 storage 值；空 = 无情绪。 */
    val currentEmotion: String = "",
    /** 当前活跃朗读单元对应的分析片段 id；空 = 无（用于台词预览定位）。 */
    val currentSegmentId: String = "",
    /** 当前活跃朗读单元的 canonical 段落索引；-1 = 无有效值。 */
    val currentParagraphIndex: Int = -1,
    /** 全局「情绪语气演绎」开关；关闭时隐藏情绪微标签。 */
    val enableSpeechEmotion: Boolean = true,
    /** 当前朗读声源配置（与 `ReadAloud.ttsEngine` / 书籍覆盖同口径）。 */
    val activeEngine: String? = null,
    /** 当前章整章预设缓存状态（只读投影）。 */
    val preCache: ChapterPreCacheState = ChapterPreCacheState(),
    /** 当前生效的 Fish 模型是否为慢速免费模型。 */
    val isSlowFreeFishModel: Boolean = false,
)

@Stable
data class ReadAloudDegradeUi(
    val hasAiDegrade: Boolean = false,
    /** `not_configured` / `failed` / `timeout`，空 = 无降级。 */
    val aiReason: String = "",
    val aiDetail: String = "",
    val aiChapterIndex: Int = -1,
    val hasVoiceFallback: Boolean = false,
    /** 发生音色回退后实际使用的兜底音色名（去重）；无法定位时回落为角色 id。 */
    val voiceFallbackNames: ImmutableList<String> = persistentListOf(),
)

@Stable
data class ReadAloudVoiceItemUi(
    val id: String,
    val name: String,
    val engineType: String,
    /** 引擎分组键的一部分：只有 system 会为空。 */
    val engineId: String = "",
    val engineName: String,
    val isSelected: Boolean = false,
    /** 引擎级条目（没有具体 speaker），在音色列表里作为该引擎的默认音色。 */
    val isEngineDefault: Boolean = false,
)

sealed interface ReadAloudPlayerSheet {
    data object Speed : ReadAloudPlayerSheet
    data object Timer : ReadAloudPlayerSheet
    data object Voice : ReadAloudPlayerSheet
}

sealed interface ReadAloudPlayerIntent {
    data object Refresh : ReadAloudPlayerIntent
    data object TogglePause : ReadAloudPlayerIntent

    /** 悬浮胶囊上的停止按钮与经典控制面板同义。 */
    data object StopReadAloud : ReadAloudPlayerIntent
    data object PreviousChapter : ReadAloudPlayerIntent
    data object NextChapter : ReadAloudPlayerIntent
    data object PreviousParagraph : ReadAloudPlayerIntent
    data object NextParagraph : ReadAloudPlayerIntent
    data object SwitchToClassic : ReadAloudPlayerIntent
    data object CycleBgMode : ReadAloudPlayerIntent
    data class SelectChapter(val index: Int) : ReadAloudPlayerIntent
    data class SetBgMode(val value: Int) : ReadAloudPlayerIntent
    data class SetSpeed(val value: Int) : ReadAloudPlayerIntent
    data class SetTimer(val minutes: Int) : ReadAloudPlayerIntent

    /** 切换定时模式；切到分钟模式会清掉章节配额，反之亦然。 */
    data class SetTimerMode(val value: String) : ReadAloudPlayerIntent

    /** 章节定时剩余章数；0 表示关闭章节定时。 */
    data class SetTimerChapters(val value: Int) : ReadAloudPlayerIntent

    /** 分钟定时到点后是否读完本章再停。 */
    data class SetFinishCurrentChapterAfterTimer(val value: Boolean) : ReadAloudPlayerIntent
    data class OpenSheet(val sheet: ReadAloudPlayerSheet) : ReadAloudPlayerIntent
    data object DismissSheet : ReadAloudPlayerIntent
    data class SeekTo(val chapterPosition: Int) : ReadAloudPlayerIntent
    data class SelectVoice(val voiceId: String) : ReadAloudPlayerIntent
}

sealed interface ReadAloudPlayerEffect {
    data object ReturnToClassic : ReadAloudPlayerEffect
    data object TtsCacheCleared : ReadAloudPlayerEffect
    data class ShowError(val messageRes: Int, val id: Long = 0L) : ReadAloudPlayerEffect
}

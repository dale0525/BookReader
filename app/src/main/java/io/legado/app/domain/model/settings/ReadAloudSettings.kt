package io.legado.app.domain.model.settings

/**
 * 听书内容划分方式：只有两档。
 *
 * [SmartMerge] 默认：内容仍按句级/角色边界精准落库与锁定，播放/合成计划层再把连续同说话人
 * 非锁定片段合并到约 250 字；[Sentence] 逐句朗读，不跨句合并。旧版的 default/paragraph/page
 * 以及「按页朗读」统一映射到 [SmartMerge]，旧 symbols 映射到 [Sentence]。
 */
enum class ReadAloudContentSplitMode(val storageValue: String) {
    SmartMerge("smart_merge"),
    Sentence("sentence");

    /** 两种模式都按句级切分并允许段内角色切分，保证锁定段与角色归属保持精确。 */
    val allowsRoleSplits: Boolean
        get() = true

    companion object {
        fun fromStorage(value: String?): ReadAloudContentSplitMode = when (
            value?.substringBefore('|')?.trim()?.lowercase()
        ) {
            Sentence.storageValue, "symbols" -> Sentence
            else -> SmartMerge
        }
    }
}

/**
 * 朗读定时模式。两者互斥：同时只有一个倒计时在跑。
 *
 * [Minute] 到点即停（或按 [ReadAloudSettings.ttsTimer] 归零收尾）；
 * [Chapter] 读满 [ReadAloudSettings.timerChapters] 章后停在章末。
 */
enum class ReadAloudTimerMode(val storageValue: String) {
    Minute("minute"),
    Chapter("chapter");

    companion object {
        fun fromStorage(value: String): ReadAloudTimerMode =
            entries.firstOrNull { it.storageValue == value } ?: Minute
    }
}

data class ReadAloudSettings(
    val ttsEngine: String? = null,
    /** 试听用的文本；null = 用内置默认。音色行长按试听按钮可改。 */
    val voicePreviewText: String? = null,
    val ttsParagraphInterval: Int = 0,
    val audioCacheCleanTime: Int = 10,
    val ignoreAudioFocus: Boolean = false,
    val mediaButtonOnExit: Boolean = true,
    val readAloudByMediaButton: Boolean = false,
    val pauseReadAloudWhilePhoneCalls: Boolean = false,
    val readAloudWakeLock: Boolean = false,
    /** 退出阅读界面时不停朗读，继续在后台/胶囊里播放。 */
    val keepReadAloudOnExit: Boolean = false,
    val showReadAloudCapsule: Boolean = true,
    val capsuleAutoCollapse: Boolean = true,
    /** 相对屏幕底部中央默认中心的 dp 偏移；应用内外共用，尺寸/系统栏不参与。 */
    val capsuleOffsetX: Float = 0f,
    val capsuleOffsetY: Float = 0f,
    val mediaButtonPerNext: Boolean = false,
    val readAloudByPage: Boolean = false,
    val contentSplitMode: String = ReadAloudContentSplitMode.SmartMerge.storageValue,
    /** 旧版「按符号」标点集合；仅保留存储兼容，R2 起不再参与划分。 */
    val contentSplitSymbols: Set<String> = emptySet(),
    val androidMediaControlEnabled: Boolean = false,
    val systemMediaControlCompatibilityChange: Boolean = true,
    val streamReadAloudAudio: Boolean = false,
    val ttsTimer: Int = 0,
    /**
     * 分钟定时到点后不立刻停，读完当前章再停。
     *
     * 只对 [ReadAloudTimerMode.Minute] 有意义：章节模式本身就是「读满 N 章后在章末停」，
     * 不需要这个修饰。
     */
    val finishCurrentChapterAfterTimer: Boolean = false,
    val timerMode: String = ReadAloudTimerMode.Minute.storageValue,
    /** 章节定时：还剩几章；0 表示未开启。 */
    val timerChapters: Int = 0,
    val ttsFollowSys: Boolean = false,
    val ttsSpeechRate: Int = 15,
    val speechAnalysisMode: String = "rule_with_ai",
    /** 全局「情绪语气演绎」开关：默认开启，关闭后回到平实朗读、零情绪注入。 */
    val enableSpeechEmotion: Boolean = true,
    val useMultiSpeaker: Boolean = true,
    /**
     * 每章开头是否把章节标题也念出来。
     *
     * 与阅读器的 `TitleMode == 隐藏` 完全独立：正文要不要显示标题管的是渲染，这里管的是
     * 送进引擎的队列里有没有标题这一 cue。只有卷名没有正文的章节不受它影响（标题是唯一内容）。
     * 修改后从下一次章节准备开始生效，不会打断正在读的这一章。
     */
    val readChapterTitle: Boolean = true,
    val defaultInterface: String = "classic",
    val contentSelectSpeakMode: Int = 0,
    val audioPreDownloadNum: Int = 10,
    val ttsPreSynthesisConcurrency: Int = TTS_CONCURRENCY_DEFAULT,
    /** 普通章节音频/章节分析缓存按 LRU 保留的章节数（0..100；0 = 退出朗读即清理）。 */
    val audioCacheKeepChapters: Int = AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT,
    /** 最近一次显式停止朗读时的书/章/章内位置；null / -1 表示尚未记录。 */
    val lastReadAloudBookUrl: String? = null,
    val lastReadAloudChapterIndex: Int = -1,
    val lastReadAloudChapterPosition: Int = 0,
) {
    /**
     * 当前生效的 TTS 并发数：复用既有偏好键 [ttsPreSynthesisConcurrency]，
     * 统一钳制到 1..16（默认 5）。
     */
    val ttsConcurrency: Int
        get() = ttsPreSynthesisConcurrency.coerceIn(
            TTS_CONCURRENCY_MIN,
            TTS_CONCURRENCY_MAX,
        )

    companion object {
        const val AUDIO_PRE_DOWNLOAD_NUM_MIN = 0
        const val AUDIO_PRE_DOWNLOAD_NUM_MAX = 100
        const val TTS_CONCURRENCY_MIN = 1
        const val TTS_CONCURRENCY_MAX = 16
        const val TTS_CONCURRENCY_DEFAULT = 5
        const val AUDIO_CACHE_KEEP_CHAPTERS_MIN = 0
        const val AUDIO_CACHE_KEEP_CHAPTERS_MAX = 100
        const val AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT = 10
    }
}

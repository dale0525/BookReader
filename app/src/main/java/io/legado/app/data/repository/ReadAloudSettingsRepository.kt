package io.legado.app.data.repository

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.constant.ReadAloudBgMode
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.PlaybackTimer
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadAloudTimerMode
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.config.compatDsInt
import io.legado.app.help.config.compatDsString
import io.legado.app.help.config.compatDsValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

class ReadAloudSettingsRepository : ReadAloudSettingsGateway {

    override val currentSettings: ReadAloudSettings
        get() = AppConfigStore.preferences.toReadAloudSettings()

    override val settings: Flow<ReadAloudSettings> = AppConfigStore.preferencesFlow
        .onStart {
            ensureAudioPreDownloadNumMigrated()
            ensureAudioCacheKeepChaptersMigrated()
        }
        .map { preferences ->
            preferences.toReadAloudSettings()
        }
    val preferences: Flow<ReadAloudSettings> = settings

    override val playerBgMode: Flow<Int> = AppConfigStore.preferencesFlow
        .map { it.compatDsInt(PreferKey.readAloudPlayerBgMode) ?: ReadAloudBgMode.Blur }

    override suspend fun setPlayerBgMode(value: Int) {
        AppConfigStore.putInt(PreferKey.readAloudPlayerBgMode, value.coerceIn(0, 3))
    }

    override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
        AppConfigStore.atomicUpdate(
            read = Preferences::toReadAloudSettings,
            toPrefMap = ReadAloudSettings::toPrefMap,
            transform = transform,
        )
    }

    /**
     * 一次性迁移旧的 ReadSettings.preDownloadNum 到 audioPreDownloadNum。
     *
     * 在 AppConfigStore 的同一把锁/同一次 atomicUpdateAndAwait 里完成“检查标记 → 计算新值 →
     * 同批落盘 audioPreDownloadNum 与迁移标记”，不会被并发新写入覆盖，也不会因为值相等被
     * PendingOverlayCore 的 diff 过滤丢掉标记写入。
     */
    override suspend fun ensureAudioPreDownloadNumMigrated() {
        try {
            AppConfigStore.atomicUpdateAndAwait(
                read = { preferences ->
                    AudioPreDownloadMigrationSnapshot(
                        settings = preferences.toReadAloudSettings(),
                        migrated = preferences.compatDsValue(
                            ReadAloudKeys.AudioPreDownloadNumMigrated,
                            false,
                        ),
                        hasAudioKey = ReadAloudKeys.AudioPreDownloadNum in preferences,
                        legacyPreDownloadNum = preferences.compatDsValue(
                            intPreferencesKey(PreferKey.preDownloadNum),
                            Int.MIN_VALUE,
                        ).takeUnless { it == Int.MIN_VALUE },
                    )
                },
                toPrefMap = { snapshot ->
                    buildMap {
                        putAll(snapshot.settings.toPrefMap())
                        if (!snapshot.hasAudioKey) remove(PreferKey.audioPreDownloadNum)
                        put(AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY, snapshot.migrated)
                    }
                },
                transform = { snapshot ->
                    when {
                        snapshot.migrated -> snapshot
                        snapshot.hasAudioKey -> snapshot.copy(migrated = true)
                        else -> snapshot.copy(
                            settings = snapshot.settings.copy(
                                audioPreDownloadNum = (snapshot.legacyPreDownloadNum ?: 10).coerceIn(
                                    ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
                                    ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
                                )
                            ),
                            migrated = true,
                            hasAudioKey = true,
                        )
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 写盘失败时 AppConfigStore 已回滚 pending overlay，且迁移标记尚未写入；
            // 读取仍通过 compatAudioPreDownloadNum() 得到旧值回退，下次启动/读取会重试迁移。
            AppLog.put("听书预下载数迁移失败，保留回退值并在下次重试", e)
        }
    }

    /** 听书预下载章节数：统一写 audioPreDownloadNum（0..100）并落一次性迁移标记。 */
    override suspend fun setAudioPreDownloadNum(value: Int) {
        AppConfigStore.putAllAndAwait(
            mapOf(
                PreferKey.audioPreDownloadNum to value.coerceIn(
                    ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
                    ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
                ),
                AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY to true,
            )
        )
    }

    /**
     * 一次性迁移旧 audioCacheCleanTime → audioCacheKeepChapters：
     * 旧值 0 表示即听即焚（新值 0），旧值 >0 统一迁到默认保留 10 章；已迁移后不再覆盖用户新值。
     */
    override suspend fun ensureAudioCacheKeepChaptersMigrated() {
        try {
            AppConfigStore.atomicUpdateAndAwait(
                read = { preferences ->
                    AudioCacheKeepChaptersMigrationSnapshot(
                        settings = preferences.toReadAloudSettings(),
                        migrated = preferences.compatDsValue(
                            ReadAloudKeys.AudioCacheKeepChaptersMigrated,
                            false,
                        ),
                        hasKeepKey = ReadAloudKeys.AudioCacheKeepChapters in preferences,
                        legacyCleanTime = preferences.compatDsValue(
                            ReadAloudKeys.AudioCacheCleanTime,
                            Int.MIN_VALUE,
                        ).takeUnless { it == Int.MIN_VALUE },
                    )
                },
                toPrefMap = { snapshot ->
                    buildMap {
                        putAll(snapshot.settings.toPrefMap())
                        if (!snapshot.hasKeepKey) remove(PreferKey.audioCacheKeepChapters)
                        put(AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY, snapshot.migrated)
                    }
                },
                transform = { snapshot ->
                    when {
                        snapshot.migrated -> snapshot
                        snapshot.hasKeepKey -> snapshot.copy(migrated = true)
                        else -> snapshot.copy(
                            settings = snapshot.settings.copy(
                                audioCacheKeepChapters = snapshot.legacyCleanTime
                                    ?.let { legacy -> if (legacy <= 0) 0 else 10 }
                                    ?: ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT
                            ),
                            migrated = true,
                            hasKeepKey = true,
                        )
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("听书缓存保留章节数迁移失败，保留回退值并在下次重试", e)
        }
    }

    override suspend fun setAudioCacheKeepChapters(value: Int) {
        AppConfigStore.putAllAndAwait(
            mapOf(
                PreferKey.audioCacheKeepChapters to value.coerceIn(
                    ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN,
                    ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX,
                ),
                AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY to true,
            )
        )
    }

    override suspend fun saveLastReadAloudPosition(
        bookUrl: String,
        chapterIndex: Int,
        chapterPosition: Int,
    ) {
        AppConfigStore.putAllAndAwait(
            mapOf(
                PreferKey.lastReadAloudBookUrl to bookUrl,
                PreferKey.lastReadAloudChapterIndex to chapterIndex,
                PreferKey.lastReadAloudChapterPosition to chapterPosition.coerceAtLeast(0),
            )
        )
    }

    override suspend fun clearLastReadAloudPosition() {
        AppConfigStore.putAllAndAwait(
            mapOf(
                PreferKey.lastReadAloudBookUrl to null,
                PreferKey.lastReadAloudChapterIndex to -1,
                PreferKey.lastReadAloudChapterPosition to 0,
            )
        )
    }

    private data class AudioCacheKeepChaptersMigrationSnapshot(
        val settings: ReadAloudSettings,
        val migrated: Boolean,
        val hasKeepKey: Boolean,
        val legacyCleanTime: Int?,
    )

    private data class AudioPreDownloadMigrationSnapshot(
        val settings: ReadAloudSettings,
        val migrated: Boolean,
        val hasAudioKey: Boolean,
        val legacyPreDownloadNum: Int?,
    )

    /** 悬浮胶囊位置；两个分量同批写入，避免只落一个导致胶囊跳位。 */
    suspend fun putCapsulePosition(x: Float, y: Float) {
        AppConfigStore.putAllAndAwait(
            mapOf(
                ReadAloudKeys.CapsuleOffsetX.name to x,
                ReadAloudKeys.CapsuleOffsetY.name to y,
            )
        )
    }

    /**
     * 应用内容划分方式与配套标点集合。
     *
     * 两者在同一次写入里提交：划分方式与标点始终一起选择，
     * 迁移标记也必须与划分方式同批落盘，否则旧版「按页朗读」开关会在下次读取时
     * 反过来覆盖用户刚选的划分方式。
     */
    suspend fun setContentSplit(mode: ReadAloudContentSplitMode, symbols: Set<String>) {
        AppConfigStore.putAllAndAwait(
            mapOf(
                PreferKey.readAloudContentSplitMode to mode.storageValue,
                PreferKey.readAloudContentSplitSymbols to symbols,
                CONTENT_SPLIT_MIGRATION_KEY to true,
            )
        )
    }

    companion object {
        const val DEFAULT_INTERFACE_CLASSIC = "classic"
        const val DEFAULT_INTERFACE_PLAYER = "player"
        val AVAILABLE_INTERFACES = setOf(DEFAULT_INTERFACE_CLASSIC, DEFAULT_INTERFACE_PLAYER)

        /** 一次性迁移标记：把旧的「按页朗读」布尔值搬进「内容划分方式」。 */
        const val CONTENT_SPLIT_MIGRATION_KEY = "readAloudContentSplitMigrated"

        /** 一次性 fallback 迁移标记：旧的 ReadSettings.preDownloadNum 只在未迁移时作为初值。 */
        const val AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY = "audioPreDownloadNumMigrated"

        /** 一次性迁移标记：旧 audioCacheCleanTime 只在未迁移时作为初值。 */
        const val AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY = "audioCacheKeepChaptersMigrated"
    }
}

internal fun Preferences.toReadAloudSettings(): ReadAloudSettings = ReadAloudSettings(
    ttsEngine = compatDsString(PreferKey.ttsEngine),
    voicePreviewText = compatDsString(PreferKey.voicePreviewText),
    ttsParagraphInterval = compatDsValue(ReadAloudKeys.TtsParagraphInterval, 0),
    audioCacheCleanTime = compatDsValue(ReadAloudKeys.AudioCacheCleanTime, 10),
    audioCacheKeepChapters = compatAudioCacheKeepChapters(),
    ignoreAudioFocus = compatDsValue(ReadAloudKeys.IgnoreAudioFocus, false),
    mediaButtonOnExit = compatDsValue(ReadAloudKeys.MediaButtonOnExit, true),
    readAloudByMediaButton = compatDsValue(ReadAloudKeys.ReadAloudByMediaButton, false),
    pauseReadAloudWhilePhoneCalls =
        compatDsValue(ReadAloudKeys.PauseReadAloudWhilePhoneCalls, false),
    readAloudWakeLock = compatDsValue(ReadAloudKeys.ReadAloudWakeLock, false),
    keepReadAloudOnExit = compatDsValue(ReadAloudKeys.KeepReadAloudOnExit, false),
    showReadAloudCapsule = compatDsValue(ReadAloudKeys.ShowReadAloudCapsule, true),
    capsuleAutoCollapse = compatDsValue(ReadAloudKeys.CapsuleAutoCollapse, true),
    capsuleOffsetX = compatDsValue(ReadAloudKeys.CapsuleOffsetX, 0f),
    capsuleOffsetY = compatDsValue(ReadAloudKeys.CapsuleOffsetY, 0f),
    mediaButtonPerNext = compatDsValue(ReadAloudKeys.MediaButtonPerNext, false),
    readAloudByPage = compatDsValue(ReadAloudKeys.ReadAloudByPage, false),
    contentSplitMode = compatContentSplitMode(),
    contentSplitSymbols = compatContentSplitSymbols(),
    androidMediaControlEnabled = compatDsValue(ReadAloudKeys.AndroidMediaControlEnabled, false),
    systemMediaControlCompatibilityChange =
        compatDsValue(ReadAloudKeys.SystemMediaControlCompatibilityChange, true),
    streamReadAloudAudio = compatDsValue(ReadAloudKeys.StreamReadAloudAudio, false),
    ttsTimer = PlaybackTimer.normalize(compatDsValue(ReadAloudKeys.TtsTimer, 0)),
    finishCurrentChapterAfterTimer =
        compatDsValue(ReadAloudKeys.FinishCurrentChapterAfterTimer, false),
    timerMode = compatDsValue(
        ReadAloudKeys.TimerMode,
        ReadAloudTimerMode.Minute.storageValue,
    ),
    timerChapters = PlaybackTimer.normalizeChapters(
        compatDsValue(ReadAloudKeys.TimerChapters, 0)
    ),
    ttsFollowSys = compatDsValue(ReadAloudKeys.TtsFollowSys, false),
    ttsSpeechRate = compatDsValue(ReadAloudKeys.TtsSpeechRate, 15),
    speechAnalysisMode = compatDsValue(ReadAloudKeys.SpeechAnalysisMode, "rule_with_ai"),
    enableSpeechEmotion = compatDsValue(ReadAloudKeys.EnableSpeechEmotion, true),
    useMultiSpeaker = compatDsValue(ReadAloudKeys.UseMultiSpeaker, true),
    readChapterTitle = compatDsValue(ReadAloudKeys.ReadChapterTitle, true),
    defaultInterface = compatDsValue(
        ReadAloudKeys.DefaultInterface,
        ReadAloudSettingsRepository.DEFAULT_INTERFACE_CLASSIC,
    ),
    contentSelectSpeakMode = compatDsValue(ReadAloudKeys.ContentSelectSpeakMode, 0),
    audioPreDownloadNum = compatAudioPreDownloadNum(),
    ttsPreSynthesisConcurrency = compatDsValue(
        ReadAloudKeys.PreSynthesisConcurrency,
        ReadAloudSettings.TTS_CONCURRENCY_DEFAULT,
    ).coerceIn(
        ReadAloudSettings.TTS_CONCURRENCY_MIN,
        ReadAloudSettings.TTS_CONCURRENCY_MAX,
    ),
    lastReadAloudBookUrl = compatDsString(PreferKey.lastReadAloudBookUrl),
    lastReadAloudChapterIndex = compatDsValue(ReadAloudKeys.LastReadAloudChapterIndex, -1),
    lastReadAloudChapterPosition = compatDsValue(ReadAloudKeys.LastReadAloudChapterPosition, 0)
        .coerceAtLeast(0),
)

/**
 * 读取内容划分方式，并一次性把旧的「按页朗读」开关迁移进来。
 *
 * 迁移标记保证只搬一次：否则用户把划分方式显式改回「整段」后，下一次读取又会被旧布尔值覆盖。
 * 显式选择过划分方式的用户（新 key 已存在）不参与迁移。
 */
private fun Preferences.compatContentSplitMode(): String {
    val stored = compatDsString(PreferKey.readAloudContentSplitMode)
    if (stored != null) {
        return ReadAloudContentSplitMode.fromStorage(stored).storageValue
    }
    // 旧版「按页朗读」、default/paragraph/page/未知/空白统一落到 SmartMerge。
    return ReadAloudContentSplitMode.SmartMerge.storageValue
}

private fun Preferences.compatContentSplitSymbols(): Set<String> =
    compatDsValue(ReadAloudKeys.ReadAloudContentSplitSymbols, emptySet())

/**
 * 听书预下载章节数：新键优先并钳制 0..100；新键缺失且未迁移时回退旧 ReadSettings.preDownloadNum。
 */
private fun Preferences.compatAudioPreDownloadNum(): Int {
    if (ReadAloudKeys.AudioPreDownloadNum in this) {
        return (get(ReadAloudKeys.AudioPreDownloadNum) ?: 10).coerceIn(
            ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
            ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
        )
    }
    if (compatDsValue(ReadAloudKeys.AudioPreDownloadNumMigrated, false)) {
        return 10
    }
    val legacy = compatDsValue(intPreferencesKey(PreferKey.preDownloadNum), Int.MIN_VALUE)
    return if (legacy == Int.MIN_VALUE) {
        10
    } else {
        legacy.coerceIn(
            ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
            ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
        )
    }
}

/**
 * 普通缓存保留章节数：新键优先并钳制 0..100；新键缺失且未迁移时回退旧 audioCacheCleanTime
 * （旧 0 保持 0，旧 >0 迁移为默认 10）。迁移标记阻止每次重启覆盖用户新值。
 */
private fun Preferences.compatAudioCacheKeepChapters(): Int {
    if (ReadAloudKeys.AudioCacheKeepChapters in this) {
        return (get(ReadAloudKeys.AudioCacheKeepChapters) ?: 10).coerceIn(
            ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN,
            ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX,
        )
    }
    if (compatDsValue(ReadAloudKeys.AudioCacheKeepChaptersMigrated, false)) {
        return ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT
    }
    val legacy = compatDsValue(ReadAloudKeys.AudioCacheCleanTime, Int.MIN_VALUE)
    return when {
        legacy == Int.MIN_VALUE -> ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT
        legacy <= 0 -> 0
        else -> ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT
    }
}

internal fun ReadAloudSettings.toPrefMap(): Map<String, Any?> = mapOf(
    PreferKey.ttsEngine to ttsEngine,
    PreferKey.voicePreviewText to voicePreviewText,
    PreferKey.ttsParagraphInterval to ttsParagraphInterval,
    PreferKey.audioCacheCleanTime to audioCacheCleanTime,
    PreferKey.ignoreAudioFocus to ignoreAudioFocus,
    PreferKey.mediaButtonOnExit to mediaButtonOnExit,
    PreferKey.readAloudByMediaButton to readAloudByMediaButton,
    PreferKey.pauseReadAloudWhilePhoneCalls to pauseReadAloudWhilePhoneCalls,
    PreferKey.readAloudWakeLock to readAloudWakeLock,
    PreferKey.keepReadAloudOnExit to keepReadAloudOnExit,
    PreferKey.showReadAloudCapsule to showReadAloudCapsule,
    PreferKey.capsuleAutoCollapse to capsuleAutoCollapse,
    ReadAloudKeys.CapsuleOffsetX.name to capsuleOffsetX,
    ReadAloudKeys.CapsuleOffsetY.name to capsuleOffsetY,
    PreferKey.mediaButtonPerNext to mediaButtonPerNext,
    PreferKey.readAloudByPage to readAloudByPage,
    PreferKey.readAloudContentSplitMode to contentSplitMode,
    PreferKey.readAloudContentSplitSymbols to contentSplitSymbols,
    PreferKey.readAloudAndroidMediaControl to androidMediaControlEnabled,
    PreferKey.systemMediaControlCompatibilityChange to systemMediaControlCompatibilityChange,
    PreferKey.streamReadAloudAudio to streamReadAloudAudio,
    PreferKey.ttsTimer to ttsTimer,
    PreferKey.finishCurrentChapterAfterTimer to finishCurrentChapterAfterTimer,
    PreferKey.readAloudTimerMode to timerMode,
    PreferKey.readAloudTimerChapters to timerChapters,
    PreferKey.ttsFollowSys to ttsFollowSys,
    PreferKey.ttsSpeechRate to ttsSpeechRate,
    PreferKey.speechAnalysisMode to speechAnalysisMode,
    PreferKey.enableSpeechEmotion to enableSpeechEmotion,
    PreferKey.useMultiSpeaker to useMultiSpeaker,
    PreferKey.readAloudChapterTitle to readChapterTitle,
    PreferKey.defaultReadAloudInterface to defaultInterface,
    PreferKey.contentSelectSpeakMod to contentSelectSpeakMode,
    PreferKey.audioPreDownloadNum to audioPreDownloadNum.coerceIn(
        ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
        ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
    ),
    PreferKey.ttsPreSynthesisConcurrency to ttsPreSynthesisConcurrency.coerceIn(
        ReadAloudSettings.TTS_CONCURRENCY_MIN,
        ReadAloudSettings.TTS_CONCURRENCY_MAX,
    ),
    PreferKey.audioCacheKeepChapters to audioCacheKeepChapters.coerceIn(
        ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN,
        ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX,
    ),
    PreferKey.lastReadAloudBookUrl to lastReadAloudBookUrl,
    PreferKey.lastReadAloudChapterIndex to lastReadAloudChapterIndex,
    PreferKey.lastReadAloudChapterPosition to lastReadAloudChapterPosition.coerceAtLeast(0),
)

private object ReadAloudKeys {
    val TtsParagraphInterval = intPreferencesKey(PreferKey.ttsParagraphInterval)
    val AudioCacheCleanTime = intPreferencesKey(PreferKey.audioCacheCleanTime)
    val AudioCacheKeepChapters = intPreferencesKey(PreferKey.audioCacheKeepChapters)
    val AudioCacheKeepChaptersMigrated = booleanPreferencesKey(
        ReadAloudSettingsRepository.AUDIO_CACHE_KEEP_CHAPTERS_MIGRATION_KEY
    )
    val LastReadAloudChapterIndex = intPreferencesKey(PreferKey.lastReadAloudChapterIndex)
    val LastReadAloudChapterPosition = intPreferencesKey(PreferKey.lastReadAloudChapterPosition)
    val IgnoreAudioFocus = booleanPreferencesKey(PreferKey.ignoreAudioFocus)
    val MediaButtonOnExit = booleanPreferencesKey(PreferKey.mediaButtonOnExit)
    val ReadAloudByMediaButton = booleanPreferencesKey(PreferKey.readAloudByMediaButton)
    val PauseReadAloudWhilePhoneCalls =
        booleanPreferencesKey(PreferKey.pauseReadAloudWhilePhoneCalls)
    val ReadAloudWakeLock = booleanPreferencesKey(PreferKey.readAloudWakeLock)
    val KeepReadAloudOnExit = booleanPreferencesKey(PreferKey.keepReadAloudOnExit)
    val ShowReadAloudCapsule = booleanPreferencesKey(PreferKey.showReadAloudCapsule)
    val CapsuleAutoCollapse = booleanPreferencesKey(PreferKey.capsuleAutoCollapse)
    val CapsuleOffsetX = floatPreferencesKey("read_aloud_capsule_offset_x")
    val CapsuleOffsetY = floatPreferencesKey("read_aloud_capsule_offset_y")
    val MediaButtonPerNext = booleanPreferencesKey(PreferKey.mediaButtonPerNext)
    val ReadAloudByPage = booleanPreferencesKey(PreferKey.readAloudByPage)
    val ReadAloudContentSplitMode = stringPreferencesKey(PreferKey.readAloudContentSplitMode)
    val ReadAloudContentSplitSymbols =
        stringSetPreferencesKey(PreferKey.readAloudContentSplitSymbols)

    /** 一次性迁移标记：把旧的「按页朗读」布尔值搬进「内容划分方式」。 */
    val ReadAloudContentSplitMigrated =
        booleanPreferencesKey(ReadAloudSettingsRepository.CONTENT_SPLIT_MIGRATION_KEY)
    val AndroidMediaControlEnabled =
        booleanPreferencesKey(PreferKey.readAloudAndroidMediaControl)
    val SystemMediaControlCompatibilityChange =
        booleanPreferencesKey(PreferKey.systemMediaControlCompatibilityChange)
    val StreamReadAloudAudio = booleanPreferencesKey(PreferKey.streamReadAloudAudio)
    val TtsTimer = intPreferencesKey(PreferKey.ttsTimer)
    val FinishCurrentChapterAfterTimer =
        booleanPreferencesKey(PreferKey.finishCurrentChapterAfterTimer)
    val TimerMode = stringPreferencesKey(PreferKey.readAloudTimerMode)
    val TimerChapters = intPreferencesKey(PreferKey.readAloudTimerChapters)
    val TtsFollowSys = booleanPreferencesKey(PreferKey.ttsFollowSys)
    val TtsSpeechRate = intPreferencesKey(PreferKey.ttsSpeechRate)
    val SpeechAnalysisMode = stringPreferencesKey(PreferKey.speechAnalysisMode)
    val EnableSpeechEmotion = booleanPreferencesKey(PreferKey.enableSpeechEmotion)
    val UseMultiSpeaker = booleanPreferencesKey(PreferKey.useMultiSpeaker)
    val ReadChapterTitle = booleanPreferencesKey(PreferKey.readAloudChapterTitle)
    val DefaultInterface = stringPreferencesKey(PreferKey.defaultReadAloudInterface)
    val ContentSelectSpeakMode = intPreferencesKey(PreferKey.contentSelectSpeakMod)
    val AudioPreDownloadNum = intPreferencesKey(PreferKey.audioPreDownloadNum)
    val AudioPreDownloadNumMigrated = booleanPreferencesKey(
        ReadAloudSettingsRepository.AUDIO_PRE_DOWNLOAD_NUM_MIGRATION_KEY
    )
    val PreSynthesisConcurrency = intPreferencesKey(PreferKey.ttsPreSynthesisConcurrency)
}

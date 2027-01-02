package io.legado.app.ui.book.readaloud.global

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.FishAudioConnectionRecord
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.playback.resolveEffectiveReadAloudEngine
import io.legado.app.ui.book.read.sheet.resolveReadAloudAiReadiness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class GlobalReadAloudSettingsViewModel(
    private val application: Application,
    private val settingsGateway: ReadAloudSettingsGateway,
    private val voiceGateway: ReadAloudVoiceGateway,
    private val engineGateway: CloudTtsEngineGateway,
    private val aiProfileGateway: AiProfileGateway,
) : ViewModel() {

    private val _uiState = MutableStateFlow(GlobalReadAloudSettingsUiState())
    val uiState = _uiState.asStateFlow()

    private var settings = ReadAloudSettings()
    private var voices = emptyList<ReadAloudVoice>()
    private var engines = emptyList<CloudTtsEngine>()
    private var models = emptyList<AiModelProfile>()
    private var presets = emptyList<AiTaskPreset>()
    private var providers = emptyList<AiProviderProfile>()
    private var connectionRecord: FishAudioConnectionRecord? = null
    private var bgMode = 0
    private var generalExpanded = false
    private var upgradeDismissed = false

    init {
        viewModelScope.launch {
            combine(
                settingsGateway.settings,
                voiceGateway.observeVoices(),
                engineGateway.observeAllReadOnly(),
                combine(
                    aiProfileGateway.observeModels(),
                    aiProfileGateway.observePresets(),
                    aiProfileGateway.observeProviders(),
                ) { modelList, presetList, providerList ->
                    Triple(modelList, presetList, providerList)
                },
                combine(
                    settingsGateway.playerBgMode,
                    FishAudioConnectionStatusHolder.status,
                ) { mode, record -> mode to record },
            ) { settingsValue, voiceList, engineList, aiTriple, generalPair ->
                settings = settingsValue
                voices = voiceList
                engines = engineList
                models = aiTriple.first
                presets = aiTriple.second
                providers = aiTriple.third
                bgMode = generalPair.first
                connectionRecord = generalPair.second
                publish()
            }.collect { }
        }
        viewModelScope.launch {
            val size = withContext(Dispatchers.IO) { computeCacheSize() }
            _uiState.update { it.copy(cacheSizeBytes = size) }
        }
        viewModelScope.launch {
            voiceGateway.observeGlobalBindings().collect { bindings ->
                val count = GlobalDefaultCastingSubjects.count { subject ->
                    bindings.any {
                        it.subjectType == subject && it.subjectId == subject && it.voiceId.isNotBlank()
                    }
                }
                _uiState.update { it.copy(defaultCastingConfiguredCount = count) }
            }
        }
    }

    fun onIntent(intent: GlobalReadAloudSettingsIntent) {
        when (intent) {
            is GlobalReadAloudSettingsIntent.SetUseMultiSpeaker -> updateSettings {
                it.copy(useMultiSpeaker = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetEnableSpeechEmotion -> updateSettings {
                it.copy(enableSpeechEmotion = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetContentSplitMode -> updateSettings {
                it.copy(
                    contentSplitMode = ReadAloudContentSplitMode.fromStorage(intent.mode)
                        .storageValue
                )
            }

            is GlobalReadAloudSettingsIntent.SetConcurrency -> updateSettings {
                it.copy(
                    ttsPreSynthesisConcurrency = intent.value.coerceIn(
                        ReadAloudSettings.TTS_CONCURRENCY_MIN,
                        ReadAloudSettings.TTS_CONCURRENCY_MAX,
                    )
                )
            }

            is GlobalReadAloudSettingsIntent.SetPreDownloadNum -> updateSettings {
                it.copy(
                    audioPreDownloadNum = intent.value.coerceIn(
                        ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN,
                        ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX,
                    )
                )
            }

            is GlobalReadAloudSettingsIntent.SetParagraphInterval -> updateSettings {
                it.copy(ttsParagraphInterval = intent.value.coerceIn(0, 5000))
            }

            is GlobalReadAloudSettingsIntent.SetDefaultInterface -> updateSettings {
                it.copy(defaultInterface = if (intent.value == "player") "player" else "classic")
            }

            is GlobalReadAloudSettingsIntent.SetReadChapterTitle -> updateSettings {
                it.copy(readChapterTitle = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetShowReadAloudCapsule -> updateSettings {
                it.copy(showReadAloudCapsule = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetBgMode -> {
                viewModelScope.launch {
                    settingsGateway.setPlayerBgMode(intent.value.coerceIn(0, 3))
                }
            }

            is GlobalReadAloudSettingsIntent.SetIgnoreAudioFocus -> updateSettings {
                it.copy(ignoreAudioFocus = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetPauseOnPhoneCall -> updateSettings {
                it.copy(pauseReadAloudWhilePhoneCalls = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetWakeLock -> updateSettings {
                it.copy(readAloudWakeLock = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetKeepOnExit -> updateSettings {
                it.copy(keepReadAloudOnExit = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetMediaButtonPerNext -> updateSettings {
                it.copy(mediaButtonPerNext = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetAndroidMediaControl -> updateSettings {
                it.copy(androidMediaControlEnabled = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetSystemMediaCompat -> updateSettings {
                it.copy(systemMediaControlCompatibilityChange = intent.value)
            }

            is GlobalReadAloudSettingsIntent.SetCacheKeepChapters -> {
                viewModelScope.launch {
                    settingsGateway.setAudioCacheKeepChapters(intent.value)
                }
            }

            GlobalReadAloudSettingsIntent.ToggleGeneralBehavior -> {
                generalExpanded = !generalExpanded
                publish()
            }

            GlobalReadAloudSettingsIntent.DismissUpgradeBanner -> {
                upgradeDismissed = true
                publish()
            }

            GlobalReadAloudSettingsIntent.FocusGatewayConfig -> {
                upgradeDismissed = true
                publish()
            }

            GlobalReadAloudSettingsIntent.OpenCacheManagement -> {
                viewModelScope.launch {
                    val size = withContext(Dispatchers.IO) { computeCacheSize() }
                    _uiState.update { it.copy(cacheSizeBytes = size) }
                }
            }

            else -> Unit
        }
    }

    private fun updateSettings(transform: (ReadAloudSettings) -> ReadAloudSettings) {
        viewModelScope.launch {
            settingsGateway.update(transform)
        }
    }

    private fun publish() {
        val legacyEngineDetected = !settings.ttsEngine.isNullOrBlank() &&
            resolveEffectiveReadAloudEngine(
                engines = engines,
                settingsTtsEngine = settings.ttsEngine,
                bookTtsEngine = null,
            ) == null
        val readiness = resolveReadAloudAiReadiness(
            engines = engines,
            connectionRecord = connectionRecord,
            voices = voices,
            bindings = emptyList(),
            settings = settings,
            bookTtsEngine = null,
            presets = presets,
            models = models,
            providers = providers,
        )
        _uiState.update {
            it.copy(
                showUpgradeBanner = legacyEngineDetected && !upgradeDismissed,
                narratorVoiceName = readiness.narratorVoiceName,
                voiceLibraryCount = voices.count {
                    it.engineType == ReadAloudVoice.ENGINE_CLOUD && it.enabled && !it.excluded
                },
                useMultiSpeaker = settings.useMultiSpeaker,
                enableSpeechEmotion = settings.enableSpeechEmotion,
                contentSplitMode = settings.contentSplitMode,
                aiModelName = readiness.aiModelName,
                aiConfigured = readiness.aiConfigured,
                concurrency = settings.ttsPreSynthesisConcurrency.coerceIn(
                    ReadAloudSettings.TTS_CONCURRENCY_MIN,
                    ReadAloudSettings.TTS_CONCURRENCY_MAX,
                ),
                preDownloadNum = settings.audioPreDownloadNum,
                paragraphInterval = settings.ttsParagraphInterval,
                cacheKeepChapters = settings.audioCacheKeepChapters,
                generalExpanded = generalExpanded,
                defaultInterface = settings.defaultInterface,
                readChapterTitle = settings.readChapterTitle,
                showReadAloudCapsule = settings.showReadAloudCapsule,
                bgMode = bgMode,
                ignoreAudioFocus = settings.ignoreAudioFocus,
                pauseOnPhoneCall = settings.pauseReadAloudWhilePhoneCalls,
                wakeLock = settings.readAloudWakeLock,
                keepOnExit = settings.keepReadAloudOnExit,
                mediaButtonPerNext = settings.mediaButtonPerNext,
                androidMediaControl = settings.androidMediaControlEnabled,
                systemMediaCompat = settings.systemMediaControlCompatibilityChange,
            )
        }
    }

    private fun computeCacheSize(): Long {
        val base = application.externalCacheDir ?: application.cacheDir
        return listOf(
            File(base, "httpTTS"),
            File(base, "httpTTS_cache"),
            File(application.cacheDir, "httpTTS"),
        ).sumOf { dir -> dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
    }
}

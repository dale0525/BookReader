package io.legado.app.ui.book.readaloud.cloudtts

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.data.appDb
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceCatalogType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.FishAudioConnectionState
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.profile
import io.legado.app.help.readaloud.cast.VoicePoolStore
import io.legado.app.help.readaloud.playback.CloudTtsAudioSynthesizer
import io.legado.app.help.readaloud.playback.FishAudioCloudTtsProvider
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.uuid.Uuid

class CloudTtsViewModel(
    private val application: Application,
    private val engineGateway: CloudTtsEngineGateway,
    private val voiceGateway: ReadAloudVoiceGateway,
    private val readAloudSettingsGateway: ReadAloudSettingsGateway,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CloudTtsUiState())
    val uiState = _uiState.asStateFlow()
    private val _effects = MutableSharedFlow<CloudTtsEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()
    private val synthesizer = CloudTtsAudioSynthesizer(engineGateway)
    private var engines = emptyList<CloudTtsEngine>()
    private var voices = emptyList<ReadAloudVoice>()
    private var savedVoices = emptyList<ReadAloudVoice>()
    private var bookUrl: String? = null
    private var bookEngineValue: String? = null
    private var fishSaveJob: Job? = null
    private var fishTestGeneration: Long = 0L

    init {
        viewModelScope.launch {
            combine(
                engineGateway.observeAll(),
                voiceGateway.observeVoices(),
            ) { allEngines, allVoices ->
                allEngines to allVoices.filter { it.engineType == ReadAloudVoice.ENGINE_CLOUD }
            }.collect { (allEngines, allSavedVoices) ->
                engines = allEngines
                savedVoices = allSavedVoices
                publishObservedState()
            }
        }
    }

    /**
     * 把观察到的引擎/音色投影到这一屏。
     *
     * 观察侧绝不做物理删除：引擎与音色是两条独立 Flow，乱序或空快照都可能让
     * 「所属引擎暂未出现」的 Fish 音色被误判为孤儿并连带悬空单书绑定。旧供应商
     * 音色的隐藏由 DAO 的 Fish EXISTS 过滤兜底；用户显式删除某个引擎时才在
     * [deleteEngine] 里按该明确 engineId 清理关联音色。
     */
    private suspend fun publishObservedState() {
        val fishEngineIds = engines
            .filter { it.provider == CloudTtsProviderType.FishAudio }
            .mapTo(mutableSetOf()) { it.id }
        // 观察流若来自未过滤的实现（如测试替身），这里也只把当前 Fish 引擎名下音色发到界面。
        voices = savedVoices.filter { voice ->
            voice.engineType == ReadAloudVoice.ENGINE_CLOUD &&
                voice.engineId.isNotBlank() &&
                voice.engineId in fishEngineIds
        }
        val excludedCount = voiceGateway.countExcludedVoices()
        val fishEngineId = engines.firstOrNull {
            it.provider == CloudTtsProviderType.FishAudio
        }?.id
        val fishVoiceIds = voices.filter { voice ->
            voice.engineType == ReadAloudVoice.ENGINE_CLOUD &&
                fishEngineId != null && voice.engineId == fishEngineId
        }.mapTo(mutableSetOf()) { it.speakerId }
        _uiState.update { state ->
            state.copy(
                fishAudio = syncFishAudioConfig(state.fishAudio),
                fishAudioVoiceIds = fishVoiceIds.toPersistentSet(),
                selectedVoiceIds = state.selectedVoiceIds.intersect(
                    voices.filter(::isRemovable).mapTo(mutableSetOf()) { it.id }
                ).toPersistentSet(),
                loading = false,
                excludedVoiceCount = excludedCount,
                previewText = previewText(defaultPreviewText()),
                engines = engines.map { engine ->
                    CloudTtsEngineItemUi(
                        engine.id,
                        engine.name,
                        engine.provider.profile.displayName,
                        isDefaultEngine(ReadAloudVoice.ENGINE_CLOUD, engine.id),
                    )
                }.toImmutableList(),
                voices = voices.map { voice ->
                    CloudTtsVoiceItemUi(
                        voice.id,
                        voice.displayName,
                        buildString {
                            append(engineName(voice.engineType, voice.engineId))
                            if (voice.managedBy != ReadAloudVoice.MANAGED_BY_USER) append(application.getString(R.string.cloud_tts_auto_synced_suffix))
                            if (!voice.available) append(application.getString(R.string.cloud_tts_unavailable_suffix))
                        },
                        deletable = isRemovable(voice),
                        editable = voice.managedBy == ReadAloudVoice.MANAGED_BY_USER,
                    )
                }.toImmutableList(),
                availableEngines = engineOptions(),
            )
        }
    }

    fun onIntent(intent: CloudTtsIntent) {
        when (intent) {
            is CloudTtsIntent.SelectTab -> _uiState.update { it.copy(selectedTab = intent.tab) }
            is CloudTtsIntent.SetBookContext -> setBookContext(intent.bookUrl)
            CloudTtsIntent.AddEngine -> _uiState.update { it.copy(
                engineEditor = CloudTtsEngineEditorUi(
                    name = "Fish Audio",
                    provider = CloudTtsProviderType.FishAudio.storageValue,
                    model = CloudTtsFishAudio.FREE_MODEL,
                ),
            ) }
            CloudTtsIntent.AddVoice -> _uiState.update { it.copy(showVoiceEnginePicker = true) }
            is CloudTtsIntent.AddVoiceForEngine -> {
                _uiState.update { it.copy(showVoiceEnginePicker = false) }
                addVoice(intent.engineType, intent.engineId)
            }
            is CloudTtsIntent.EditEngine -> editEngine(intent.id)
            is CloudTtsIntent.DeleteEngine -> deleteEngine(intent.id)
            is CloudTtsIntent.SetDefaultEngine -> setDefaultEngine(
                intent.engineType,
                intent.engineId
            )

            CloudTtsIntent.ApplyDefaultEngineGlobally -> applyPendingDefaultEngine(forBook = false)
            CloudTtsIntent.ApplyDefaultEngineForBook -> applyPendingDefaultEngine(forBook = true)
            CloudTtsIntent.ClearTtsCache -> {
                io.legado.app.utils.TTSCacheUtils.clearTtsCache()
                toast(application.getString(R.string.clear_cache_success))
            }

            is CloudTtsIntent.RequestDeleteVoice -> requestDeleteVoice(intent.id)
            CloudTtsIntent.ConfirmDeleteVoice -> confirmDeleteVoice()
            CloudTtsIntent.ToggleVoiceBatchMode -> _uiState.update {
                it.copy(
                    voiceBatchMode = !it.voiceBatchMode,
                    selectedVoiceIds = persistentSetOf(),
                )
            }

            is CloudTtsIntent.ToggleVoiceSelection -> _uiState.update {
                val picked = it.selectedVoiceIds.toMutableSet()
                if (voices.none { voice -> voice.id == intent.id && isRemovable(voice) }) return@update it
                if (!picked.remove(intent.id)) picked += intent.id
                it.copy(selectedVoiceIds = picked.toPersistentSet())
            }

            CloudTtsIntent.ToggleSelectAllVoices -> _uiState.update {
                val picked = toggleAllRemovableVoices(voices, it.selectedVoiceIds)
                it.copy(selectedVoiceIds = picked.toPersistentSet())
            }

            CloudTtsIntent.RequestDeleteSelectedVoices -> {
                val ids = _uiState.value.selectedVoiceIds.toList()
                if (ids.isNotEmpty()) {
                    _uiState.update {
                        it.copy(
                            activeDialog = CloudTtsDialog.DeleteVoices(
                                ids.toImmutableList(),
                                ids.size,
                            )
                        )
                    }
                }
            }

            CloudTtsIntent.ConfirmDeleteSelectedVoices -> deleteVoices(
                (_uiState.value.activeDialog as? CloudTtsDialog.DeleteVoices)?.ids.orEmpty()
            )

            CloudTtsIntent.RestoreExcludedVoices -> restoreExcludedVoices()

            is CloudTtsIntent.RequestAddToPool -> openPoolPicker(intent.ids)
            CloudTtsIntent.DismissPoolPicker -> _uiState.update { it.copy(poolPicker = null) }
            is CloudTtsIntent.ConfirmAddToPool -> addVoicesToPool(intent.poolId)
            is CloudTtsIntent.EditVoice -> editVoice(intent.id)
            is CloudTtsIntent.UpdateEngineEditor -> updateEngineEditor(intent.editor)
            is CloudTtsIntent.UpdateVoiceEditor -> _uiState.update { it.copy(voiceEditor = intent.editor) }
            CloudTtsIntent.DismissEngineEditor -> _uiState.update { it.copy(engineEditor = null) }
            CloudTtsIntent.DismissVoiceEditor -> _uiState.update { it.copy(voiceEditor = null) }
            CloudTtsIntent.DismissVoiceEnginePicker -> _uiState.update {
                it.copy(showVoiceEnginePicker = false)
            }
            is CloudTtsIntent.SelectEngine -> selectEngine(intent.engineType, intent.engineId)
            CloudTtsIntent.DiscoverVoices -> discoverVoices()
            is CloudTtsIntent.SelectVoice -> selectVoice(intent.id)
            CloudTtsIntent.TestEngine -> testEngine()
            CloudTtsIntent.Preview -> preview()
            is CloudTtsIntent.PreviewVoice -> previewVoice(intent.id, intent.text)
            is CloudTtsIntent.SavePreviewText -> savePreviewText(intent.text)
            CloudTtsIntent.Save -> if (_uiState.value.engineEditor != null) saveEngine() else saveVoice()
            is CloudTtsIntent.UpdateFishAudioBaseUrl -> updateFishAudioBaseUrl(intent.value)
            is CloudTtsIntent.UpdateFishAudioApiKey -> updateFishAudioApiKey(intent.value)
            is CloudTtsIntent.SelectFishAudioModel -> selectFishAudioModel(intent.model)
            is CloudTtsIntent.SetFishAudioCustomModelExpanded ->
                setFishAudioCustomModelExpanded(intent.expanded)
            CloudTtsIntent.TestFishAudioConnection -> testFishAudioConnection()
            CloudTtsIntent.OpenFishAudioVoiceBrowser -> openFishAudioVoiceBrowser()
            is CloudTtsIntent.AddFishAudioVoice -> addFishAudioVoice(intent.descriptor)
            CloudTtsIntent.MarkFishAudioKeyInvalid -> markFishAudioKeyInvalid()
            CloudTtsIntent.DismissError -> _uiState.update { it.copy(activeDialog = null) }
            CloudTtsIntent.CopyError -> copyError()
            is CloudTtsIntent.ReportError -> showError(intent.message)
        }
    }

    private fun updateEngineEditor(editor: CloudTtsEngineEditorUi) {
        val existing = editor.editingEngineId?.let { id -> engines.firstOrNull { it.id == id } }
        val previous = _uiState.value.engineEditor
        val next = editor.withFishAudioGatewayKeyGuard(existing, previous)
        _uiState.update { it.copy(engineEditor = next) }
        if (editor.apiKey.isNotBlank() && next.apiKey.isBlank()) {
            toast(application.getString(R.string.fish_tts_api_key_required))
        }
    }

    private fun editEngine(id: String) {
        val engine = engines.firstOrNull { it.id == id } ?: return
        _uiState.update { it.copy(
            engineEditor = CloudTtsEngineEditorUi(
                editingEngineId = engine.id,
                name = engine.name,
                provider = engine.provider.storageValue,
                baseUrl = engine.baseUrl,
                apiKey = engine.apiKey,
                apiKeyBoundOrigin = initialApiKeyBoundOrigin(engine.apiKey, engine.baseUrl),
                secretKey = engine.secretKey,
                region = engine.region,
                appId = engine.appId,
                model = engine.model,
                optionsJson = engine.optionsJson,
            ),
        ) }
    }

    private fun addVoice(engineType: String = "", engineId: String = "") {
        if (_uiState.value.availableEngines.isEmpty()) {
            return toast(application.getString(R.string.cloud_tts_no_available_engine))
        }
        val engine = _uiState.value.availableEngines.firstOrNull {
            it.engineType == engineType && it.engineId == engineId
        }
        _uiState.update { state -> state.copy(
            voiceEditor = TtsVoicePresetEditorUi(
                engineType = engine?.engineType.orEmpty(),
                engineId = engine?.engineId.orEmpty(),
                engineName = engine?.title.orEmpty(),
                speed = "1.0",
                pitch = "1.0",
                format = engine?.let { defaultFormat(it.engineType, it.engineId) }.orEmpty(),
                formatOptions = engine?.let { formatOptions(it.engineType, it.engineId) }
                    ?: persistentListOf(),
            ),
            discoveredVoices = persistentListOf(),
        ) }
        if (engine != null) discoverVoices()
    }

    private fun editVoice(id: String) {
        val voice = voices.firstOrNull {
            it.id == id && it.managedBy == ReadAloudVoice.MANAGED_BY_USER
        } ?: return
        val engine = _uiState.value.availableEngines.firstOrNull {
            it.engineType == voice.engineType && it.engineId == voice.engineId
        } ?: return toast(application.getString(R.string.cloud_tts_voice_engine_unavailable))
        _uiState.update { state -> state.copy(
            voiceEditor = voiceEditorOf(voice, engine.title),
            discoveredVoices = persistentListOf(),
        ) }
        discoverVoices()
    }

    /** 音色行 → 编辑器模型。行内试听和编辑弹窗要的是同一套参数，不另算一份。 */
    private fun voiceEditorOf(
        voice: ReadAloudVoice,
        engineTitle: String,
    ): TtsVoicePresetEditorUi {
        val cloudConfig = runCatching {
            GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
        }.getOrNull()
        return TtsVoicePresetEditorUi(
            editingVoiceId = voice.id,
            engineType = voice.engineType,
            engineId = voice.engineId,
            engineName = engineTitle,
            voiceId = voice.speakerId,
            voiceName = voice.displayName,
            locale = cloudConfig?.locale.orEmpty(),
            style = cloudConfig?.style.orEmpty(),
            role = cloudConfig?.role.orEmpty(),
            instructions = cloudConfig?.instructions.orEmpty(),
            automaticEmotion = cloudConfig?.automaticEmotion != false,
            characterPersonality = cloudConfig?.characterPersonality != false,
            thoughtPerformance = cloudConfig?.thoughtPerformance != false,
            speed = cloudConfig?.speed?.toString() ?: "1.0",
            pitch = cloudConfig?.pitch?.toString() ?: "1.0",
            volume = cloudConfig?.volume?.toString() ?: "1.0",
            format = cloudConfig?.format ?: defaultFormat(voice.engineType, voice.engineId),
            formatOptions = formatOptions(voice.engineType, voice.engineId),
        )
    }

    private fun selectEngine(engineType: String, engineId: String) {
        if (_uiState.value.voiceEditor?.editingVoiceId != null) {
            return toast(application.getString(R.string.cloud_tts_cannot_change_engine))
        }
        val engine = _uiState.value.availableEngines.firstOrNull {
            it.engineType == engineType && it.engineId == engineId
        } ?: return
        _uiState.update { state -> state.copy(
            voiceEditor = state.voiceEditor?.copy(
                engineType = engine.engineType,
                engineId = engine.engineId,
                engineName = engine.title,
                voiceId = "",
                voiceName = "",
                locale = "",
                style = "",
                role = "",
                speed = "1.0",
                pitch = "1.0",
                format = defaultFormat(engine.engineType, engine.engineId),
                formatOptions = formatOptions(engine.engineType, engine.engineId),
            ),
            discoveredVoices = persistentListOf(),
        ) }
        discoverVoices()
    }

    private fun discoverVoices() = viewModelScope.launch {
        val editor = _uiState.value.voiceEditor ?: return@launch
        _uiState.update { it.copy(discovering = true) }
        runCatching {
            if (editor.engineType != ReadAloudVoice.ENGINE_CLOUD) {
                emptyList()
            } else {
                val engine = engines.firstOrNull { it.id == editor.engineId }
                    ?: error(application.getString(R.string.cloud_tts_engine_missing))
                synthesizer.fetchVoices(engine).map { voice ->
                    CloudTtsDiscoveredVoiceUi(
                        voice.id,
                        listOf(voice.displayName, voice.locale, voice.gender)
                            .filter(String::isNotBlank).joinToString(" · "),
                        voice.locale,
                        voice.styles.toImmutableList(),
                        voice.roles.toImmutableList(),
                        traitsJson = voice.traitsJson,
                        sampleAudioUrl = voice.sampleAudioUrl,
                        gender = voice.gender,
                    )
                }
            }
        }.onSuccess { catalog ->
            _uiState.update { state -> state.copy(discoveredVoices = catalog.toImmutableList()) }
            toast(application.getString(R.string.cloud_tts_voice_count, catalog.size))
        }.onFailure { showError(formatError(it)) }
        _uiState.update { it.copy(discovering = false) }
    }

    private fun selectVoice(id: String) {
        if (_uiState.value.voiceEditor?.editingVoiceId != null) {
            return toast(application.getString(R.string.cloud_tts_cannot_change_native_voice))
        }
        val voice = _uiState.value.discoveredVoices.firstOrNull { it.id == id } ?: return
        _uiState.update { state -> state.copy(voiceEditor = state.voiceEditor?.copy(
            voiceId = voice.id,
            voiceName = voice.label.substringBefore(" · "),
            locale = voice.locale,
            style = "",
            role = "",
        )) }
    }

    private fun saveEngine() = viewModelScope.launch {
        val engine = buildEngine() ?: return@launch
        engineGateway.upsert(engine)
        _uiState.update { it.copy(engineEditor = null) }
            toast(application.getString(R.string.cloud_tts_engine_saved))
    }

    private fun saveVoice() = viewModelScope.launch {
        val voice = buildVoice() ?: return@launch
        voiceGateway.upsertVoice(voice)
        _uiState.value.voiceEditor?.editingVoiceId
            ?.takeIf { it != voice.id }
            ?.let { oldId -> voices.firstOrNull { it.id == oldId } }
            ?.let { oldVoice -> voiceGateway.deleteVoice(oldVoice) }
        _uiState.update { it.copy(voiceEditor = null, discoveredVoices = persistentListOf()) }
        toast(application.getString(R.string.cloud_tts_voice_saved))
    }

    private fun testEngine() {
        val engine = buildEngine() ?: return
        launchEngineConnectionTest(engine)
    }

    private fun launchEngineConnectionTest(engine: CloudTtsEngine) {
        if (_uiState.value.testing) return
        val isFish = engine.provider == CloudTtsProviderType.FishAudio
        val generation = if (isFish) fishTestGeneration + 1 else fishTestGeneration
        val launch = _uiState.value.beginConnectionTest(engine, generation) ?: return
        if (isFish) fishTestGeneration = generation
        _uiState.value = launch.state
        viewModelScope.launch {
            try {
                testEngineConnection(engine, launch.fishSnapshot)
            } finally {
                finishEngineConnectionTest()
            }
        }
    }

    private fun finishEngineConnectionTest() {
        _uiState.update { it.finishConnectionTest() }
    }

    private fun currentFishBaseUrl(fish: FishAudioQuickConfigUi): String = fish.baseUrl.trim()

    /**
     * 引擎连接测试。Fish Audio 直接合成极短有效文本（不先拉 fetchVoices，也不强制音色），
     * 并按 FishAudioException 分类给出可操作的中文提示；其余 7 家供应商逻辑保持原样。
     */
    private suspend fun testEngineConnection(
        engine: CloudTtsEngine,
        fishSnapshot: FishAudioConnectionTestSnapshot?,
    ) {
        val isFish = engine.provider == CloudTtsProviderType.FishAudio
        runCatching {
            val file = File(application.cacheDir, "cloud_tts_preview/${engine.id.hashCode()}.audio")
            if (isFish) {
                val request = CloudTtsSynthesisRequest(
                    text = application.getString(R.string.fish_tts_connection_test_text),
                    voiceId = "",
                    format = "mp3",
                )
                check(synthesizer.synthesize(engine, request, file)) {
                    application.getString(R.string.cloud_tts_no_audio)
                }
            } else {
                val voice = synthesizer.fetchVoices(engine).firstOrNull()
                    ?: error(application.getString(R.string.cloud_tts_no_test_voice))
                val request = CloudTtsSynthesisRequest(
                    text = application.getString(R.string.cloud_tts_connection_test_text),
                    voiceId = voice.id,
                )
                check(synthesizer.synthesize(engine, request, file)) {
                    application.getString(R.string.cloud_tts_no_audio)
                }
            }
        }.onSuccess {
            if (!isFish) {
                toast(application.getString(R.string.cloud_tts_connection_success))
                return@onSuccess
            }
            val snapshot = fishSnapshot ?: return@onSuccess
            var applied = false
            _uiState.update { state ->
                val currentBaseUrl = currentFishBaseUrl(state.fishAudio)
                if (!state.fishAudio.isConnectionTestResultFresh(
                        snapshot,
                        fishTestGeneration,
                        currentBaseUrl,
                    )
                ) {
                    return@update state
                }
                applied = true
                state.copy(
                    fishAudio = state.fishAudio.applyConnectionTestResult(
                        snapshot = snapshot,
                        currentGeneration = fishTestGeneration,
                        engine = engine,
                        currentBaseUrl = currentBaseUrl,
                        success = true,
                    )
                )
            }
            if (applied) {
                FishAudioConnectionStatusHolder.record(
                    engineId = engine.id,
                    apiKey = engine.apiKey,
                    model = engine.model,
                    baseUrl = engine.baseUrl,
                    state = FishAudioConnectionState.Verified,
                )
                toast(application.getString(R.string.cloud_tts_connection_success))
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            if (!isFish) {
                showError(formatError(error))
                return@onFailure
            }
            val snapshot = fishSnapshot ?: return@onFailure
            val kind = fishAudioVoiceErrorKindOf(error)
            val invalidKey = kind == FishAudioVoiceErrorKind.InvalidApiKey ||
                kind == FishAudioVoiceErrorKind.PermissionDenied
            var applied = false
            _uiState.update { state ->
                val currentBaseUrl = currentFishBaseUrl(state.fishAudio)
                if (!state.fishAudio.isConnectionTestResultFresh(
                        snapshot,
                        fishTestGeneration,
                        currentBaseUrl,
                    )
                ) {
                    return@update state
                }
                applied = true
                state.copy(
                    fishAudio = state.fishAudio.applyConnectionTestResult(
                        snapshot = snapshot,
                        currentGeneration = fishTestGeneration,
                        engine = engine,
                        currentBaseUrl = currentBaseUrl,
                        success = false,
                        invalidKey = invalidKey,
                    )
                )
            }
            if (applied) {
                FishAudioConnectionStatusHolder.record(
                    engineId = engine.id,
                    apiKey = engine.apiKey,
                    model = engine.model,
                    baseUrl = engine.baseUrl,
                    state = if (invalidKey) {
                        FishAudioConnectionState.AuthError
                    } else {
                        FishAudioConnectionState.OtherError
                    },
                )
                showError(application.getString(fishAudioErrorMessageRes(kind)))
            }
        }
    }

    override fun onCleared() {
        fishSaveJob?.cancel()
        val fish = _uiState.value.fishAudio
        if (fish.dirty) {
            // 600ms 防抖窗口内退出页面时用非取消 coroutine 兜底落盘，不留旧 Key/旧草稿。
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                withContext(NonCancellable) {
                    persistFishAudioConfig(
                        apiKeyInput = fish.apiKey,
                        modelInput = fish.model,
                        baseUrlInput = fish.baseUrl,
                        notifyError = false,
                    )
                }
            }
        }
        super.onCleared()
    }

    private fun preview() {
        val editor = _uiState.value.voiceEditor ?: return
        previewWith(editor)
    }

    /** 列表行上的试听按钮：拿这一行音色自己的参数合成一句，不碰编辑弹窗。 */
    private fun previewVoice(id: String, text: String? = null) {
        val voice = voices.firstOrNull { it.id == id } ?: return
        val engine = _uiState.value.availableEngines.firstOrNull {
            it.engineType == voice.engineType && it.engineId == voice.engineId
        } ?: return toast(application.getString(R.string.cloud_tts_voice_engine_unavailable))
        previewWith(voiceEditorOf(voice, engine.title), text)
    }

    private fun previewWith(editor: TtsVoicePresetEditorUi, textOverride: String? = null) =
        viewModelScope.launch {
        if (editor.voiceId.isBlank()) {
            return@launch toast(application.getString(R.string.cloud_tts_select_voice_first))
        }
        _uiState.update { it.copy(testing = true) }
        val draft = textOverride?.takeIf { it.isNotBlank() }
        try {
            runCatching {
                val file = File(application.cacheDir, "cloud_tts_preview/${editor.engineId.hashCode()}.audio")
                val engine = engines.firstOrNull { it.id == editor.engineId }
                    ?: error(application.getString(R.string.cloud_tts_engine_missing))
                val request = buildRequest(
                    editor,
                    editor.voiceId,
                    draft ?: previewText(defaultPreviewText()),
                ) ?: return@launch
                check(synthesizer.synthesize(engine, request, file)) {
                    application.getString(R.string.cloud_tts_no_audio)
                }
                file
            }.onSuccess { _effects.tryEmit(CloudTtsEffect.PlayPreview(it.absolutePath)) }
                .onFailure { if (it is CancellationException) throw it else showError(formatError(it)) }
        } finally {
            _uiState.update { it.copy(testing = false) }
        }
    }

    /** 试听文本：用户自定义过就用他的，没改过沿用各引擎原本的内置默认，不动官方行为。 */
    private fun previewText(default: String): String =
        readAloudSettingsGateway.currentSettings.voicePreviewText
            ?.takeIf { it.isNotBlank() }
            ?: default

    private fun savePreviewText(text: String) = viewModelScope.launch {
        val value = text.trim()
        readAloudSettingsGateway.update { it.copy(voicePreviewText = value.ifBlank { null }) }
        _uiState.update {
            it.copy(previewText = previewText(defaultPreviewText()))
        }
        toast(application.getString(R.string.cloud_tts_preview_text_saved))
    }

    private fun defaultPreviewText() =
        application.getString(R.string.cloud_tts_voice_preview_text)

    private fun buildEngine(): CloudTtsEngine? {
        val editor = _uiState.value.engineEditor ?: return null
        val provider = CloudTtsProviderType.entries.firstOrNull {
            it.storageValue == editor.provider
        } ?: return null.also { toast(application.getString(R.string.cloud_tts_select_provider)) }
        if (editor.name.isBlank()) return null.also { toast(application.getString(R.string.cloud_tts_engine_name_required)) }
        val old = editor.editingEngineId?.let { id -> engines.firstOrNull { it.id == id } }
        if (!editor.fishAudioGatewayEditAllowed(old)) {
            val messageRes = when {
                editor.baseUrl.isBlank() -> R.string.fish_tts_base_url_required
                fishOriginOf(editor.baseUrl) == null -> R.string.fish_tts_base_url_invalid
                else -> R.string.fish_tts_api_key_required
            }
            return null.also { toast(application.getString(messageRes)) }
        }
        if (editor.apiKey.isBlank()) return null.also { toast(application.getString(R.string.cloud_tts_api_key_required)) }
        val now = System.currentTimeMillis()
        return CloudTtsEngine(
            id = old?.id ?: Uuid.random().toString(),
            name = editor.name.trim(),
            provider = provider,
            baseUrl = editor.baseUrl.trim(),
            apiKey = editor.apiKey.trim(),
            secretKey = editor.secretKey.trim(),
            region = editor.region.trim(),
            appId = editor.appId.trim(),
            model = editor.model.trim(),
            optionsJson = editor.optionsJson.trim().ifBlank { "{}" },
            createdAt = old?.createdAt ?: now,
            updatedAt = now,
        )
    }

    private fun buildVoice(): ReadAloudVoice? {
        val editor = _uiState.value.voiceEditor ?: return null
        if (editor.voiceId.isBlank()) return null.also { toast(application.getString(R.string.cloud_tts_select_voice_first)) }
        val speakerId = editor.voiceId
        val request = buildRequest(editor, editor.voiceId) ?: return null
        val now = System.currentTimeMillis()
        val id = SpeechIdentity.voiceId(editor.engineType, editor.engineId, speakerId)
        val old = editor.editingVoiceId?.let { editingId -> voices.firstOrNull { it.id == editingId } }
            ?: voices.firstOrNull { it.id == id }
        val discovered = _uiState.value.discoveredVoices.firstOrNull { it.id == editor.voiceId }
        val oldCloudConfig = runCatching {
            GSON.fromJson(
                old?.traitsJson?.takeIf(String::isNotBlank).orEmpty(),
                CloudTtsVoiceConfig::class.java,
            )
        }.getOrNull()
        val discoveredConfig = runCatching {
            GSON.fromJson(
                discovered?.traitsJson?.takeIf(String::isNotBlank).orEmpty(),
                CloudTtsVoiceConfig::class.java,
            )
        }.getOrNull()
        val baseCloudConfig = mergeCloudTtsVoiceConfig(
            base = oldCloudConfig ?: discoveredConfig ?: CloudTtsVoiceConfig(),
            discovered = discoveredConfig,
            discoveredGender = discovered?.gender.orEmpty(),
            discoveredSampleAudioUrl = discovered?.sampleAudioUrl,
        )
        return ReadAloudVoice(
            id = id,
            engineType = editor.engineType,
            engineId = editor.engineId,
            speakerId = speakerId.trim(),
            displayName = editor.voiceName.trim().ifBlank { engineName(editor.engineType, editor.engineId) },
            traitsJson = request?.let { value ->
                GSON.toJson(
                    baseCloudConfig.copy(
                        locale = value.locale,
                        style = value.style,
                        role = value.role,
                        instructions = value.instructions,
                        automaticEmotion = editor.automaticEmotion,
                        characterPersonality = editor.characterPersonality,
                        thoughtPerformance = editor.thoughtPerformance,
                        speed = value.speed,
                        pitch = value.pitch,
                        volume = value.volume,
                        format = value.format,
                    )
                )
            } ?: "{}",
            emotionCatalogJson = GSON.toJson(
                _uiState.value.discoveredVoices.firstOrNull { it.id == editor.voiceId }?.styles.orEmpty()
            ),
            createdAt = old?.createdAt ?: now,
            revision = (old?.revision ?: 0L) + 1L,
            updatedAt = now,
        )
    }

    private fun buildRequest(
        editor: TtsVoicePresetEditorUi,
        voiceId: String,
        text: String = previewText(defaultPreviewText()),
    ): CloudTtsSynthesisRequest? {
        val speed = editor.speed.toFloatOrNull()
        val pitch = editor.pitch.toFloatOrNull()
        val volume = editor.volume.toFloatOrNull()
        if (speed == null || pitch == null || volume == null) {
            toast(application.getString(R.string.cloud_tts_numeric_voice_parameters))
            return null
        }
        return CloudTtsSynthesisRequest(
            text = text,
            voiceId = voiceId,
            locale = editor.locale,
            style = editor.style,
            role = editor.role,
            instructions = editor.instructions,
            speed = speed,
            pitch = pitch,
            volume = volume,
            format = editor.format.ifBlank { "mp3" },
        )
    }

    private fun engineOptions(): kotlinx.collections.immutable.ImmutableList<TtsEngineOptionUi> =
        engines.map { engine ->
            TtsEngineOptionUi(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engine.id,
                title = engine.name,
                summary = application.getString(R.string.cloud_tts_cloud_engine_summary, engine.provider.profile.displayName),
                catalogHint = when (engine.provider.profile.voiceCatalogType) {
                    CloudTtsVoiceCatalogType.BuiltIn -> application.getString(R.string.cloud_tts_builtin_catalog)
                    CloudTtsVoiceCatalogType.Remote -> application.getString(R.string.cloud_tts_remote_catalog)
                    CloudTtsVoiceCatalogType.Partial -> application.getString(R.string.cloud_tts_partial_catalog)
                },
                remoteCatalog = engine.provider.profile.voiceCatalogType ==
                    CloudTtsVoiceCatalogType.Remote,
            )
        }.toImmutableList()

    private fun engineName(engineType: String, engineId: String): String = when (engineType) {
        ReadAloudVoice.ENGINE_CLOUD -> engines.firstOrNull { it.id == engineId }?.name ?: engineId
        else -> engineId
    }

    private fun defaultFormat(engineType: String, engineId: String): String =
        engines.firstOrNull { it.id == engineId }
            ?.provider?.profile?.audioFormats?.firstOrNull().orEmpty().ifBlank { "mp3" }

    private fun formatOptions(
        engineType: String,
        engineId: String,
    ): kotlinx.collections.immutable.ImmutableList<String> =
        engines.firstOrNull { it.id == engineId }
            ?.provider?.profile?.audioFormats.orEmpty().toImmutableList()

    private fun isDefaultEngine(engineType: String, engineId: String): Boolean {
        val value = bookEngineValue ?: readAloudSettingsGateway.currentSettings.ttsEngine
        return when (engineType) {
            ReadAloudVoice.ENGINE_CLOUD -> selectionMatches(value, engineType, engineId)
            else -> false
        }
    }

    private fun selectionMatches(value: String?, engineType: String, engineId: String): Boolean =
        GSON.fromJsonObject<ReadAloudEngineSelection>(value)
            .getOrNull()?.let { it.engineType == engineType && it.engineId == engineId } == true

    private fun refreshEngineSelection() {
        _uiState.update { state ->
            state.copy(
                engines = engines.map { engine ->
                    CloudTtsEngineItemUi(
                        engine.id,
                        engine.name,
                        engine.provider.profile.displayName,
                        isDefaultEngine(ReadAloudVoice.ENGINE_CLOUD, engine.id),
                    )
                }.toImmutableList(),
            )
        }
    }

    private fun setDefaultEngine(engineType: String, engineId: String) = viewModelScope.launch {
        if (engineType != ReadAloudVoice.ENGINE_CLOUD) return@launch
        val voice = voices.firstOrNull {
            it.engineType == engineType && it.engineId == engineId && it.enabled && it.available
        }
            ?: return@launch toast(application.getString(R.string.cloud_tts_default_requires_voice))
        val name = engines.firstOrNull { it.id == engineId }?.name ?: engineId
        val value = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = engineType,
                engineId = engineId,
                speakerId = voice.speakerId,
                displayName = name,
            )
        )
        if (bookUrl != null) {
            _uiState.update {
                it.copy(
                    activeDialog = CloudTtsDialog.DefaultEngineScope(
                        value,
                        name
                    )
                )
            }
        } else {
            applyDefaultEngine(value, forBook = false)
        }
    }

    private fun setBookContext(value: String?) = viewModelScope.launch {
        bookUrl = value
        bookEngineValue = withContext(Dispatchers.IO) {
            value?.let(appDb.bookDao::getBook)?.getTtsEngine()
        }
        refreshEngineSelection()
    }

    private fun applyPendingDefaultEngine(forBook: Boolean) = viewModelScope.launch {
        val dialog =
            _uiState.value.activeDialog as? CloudTtsDialog.DefaultEngineScope ?: return@launch
        applyDefaultEngine(dialog.value, forBook)
    }

    private suspend fun updateStoredBookEngine(url: String, value: String?) {
        withContext(Dispatchers.IO) {
            appDb.bookDao.getBook(url)?.let { book ->
                book.setTtsEngine(value)
                appDb.bookDao.update(book)
            }
        }
    }

    private suspend fun applyDefaultEngine(value: String?, forBook: Boolean) {
        if (forBook && bookUrl != null) {
            ReadBook.book?.takeIf { it.bookUrl == bookUrl }?.setTtsEngine(value)
            updateStoredBookEngine(bookUrl!!, value)
            bookEngineValue = value
        } else {
            ReadBook.book?.takeIf { it.bookUrl == bookUrl }?.setTtsEngine(null)
            bookUrl?.let { url -> updateStoredBookEngine(url, null) }
            readAloudSettingsGateway.update { it.copy(ttsEngine = value) }
            bookEngineValue = null
        }
        ReadAloud.upReadAloudClass()
        _uiState.update { it.copy(activeDialog = null) }
        refreshEngineSelection()
        toast(application.getString(R.string.read_aloud_default_engine_updated))
    }

    private fun deleteEngine(id: String) = viewModelScope.launch {
        val engineType = ReadAloudVoice.ENGINE_CLOUD
        // 全局默认与单书覆盖分别判断，避免删单书 B 时误清全局 A。
        val clearsGlobal = selectionMatches(
            readAloudSettingsGateway.currentSettings.ttsEngine,
            engineType,
            id,
        )
        val clearsBook = bookUrl != null &&
            selectionMatches(bookEngineValue, engineType, id)
        // 显式删除引擎是唯一允许物理清理音色的路径：引擎仓库在单个 Room 事务内
        // 依次删除绑定、音色与引擎本身，避免出现引擎已删而音色残留的中间态。
        engines.firstOrNull { it.id == id }?.let { engine ->
            if (engine.provider == CloudTtsProviderType.FishAudio) {
                FishAudioConnectionStatusHolder.clear()
            }
            engineGateway.delete(engine)
        }
        if (clearsGlobal) {
            readAloudSettingsGateway.update { it.copy(ttsEngine = null) }
        }
        if (clearsBook) {
            val url = bookUrl
            if (url != null) {
                ReadBook.book?.takeIf { it.bookUrl == url }?.setTtsEngine(null)
                updateStoredBookEngine(url, null)
                bookEngineValue = null
            }
        }
        if (clearsGlobal || clearsBook) {
            ReadAloud.upReadAloudClass()
        }
    }

    private fun requestDeleteVoice(id: String) {
        val voice = voices.firstOrNull { it.id == id && isRemovable(it) } ?: return
        _uiState.update {
            it.copy(
                activeDialog = CloudTtsDialog.DeleteVoice(
                    voice.id,
                    voice.displayName
                )
            )
        }
    }

    private fun confirmDeleteVoice() = viewModelScope.launch {
        val id = (_uiState.value.activeDialog as? CloudTtsDialog.DeleteVoice)?.id
            ?: return@launch
        deleteVoices(listOf(id))
    }

    /** 移走音色（单个与批量同一条路）：正被当作默认引擎的要一并清掉设置。 */
    private fun deleteVoices(ids: List<String>) = viewModelScope.launch {
        val doomed = voices.filter { it.id in ids && isRemovable(it) }
        val now = System.currentTimeMillis()
        // 源自带目录的音色不能真删行：删了下次导入同一个源它就又回来了。
        // 标记成「用户排除」，行留着，同步时这个标记会被保留。
        val (deleted, excluded) = doomed.partition {
            it.managedBy == ReadAloudVoice.MANAGED_BY_USER
        }
        deleted.forEach { voiceGateway.deleteVoice(it) }
        excluded.forEach { voiceGateway.upsertVoice(it.copy(excluded = true, updatedAt = now)) }
        val selection = GSON.fromJsonObject<ReadAloudEngineSelection>(
            readAloudSettingsGateway.currentSettings.ttsEngine
        ).getOrNull()
        if (selection != null && doomed.any { voice ->
                selection.engineType == voice.engineType &&
                    selection.engineId == voice.engineId &&
                    selection.speakerId == voice.speakerId
            }
        ) {
            readAloudSettingsGateway.update { it.copy(ttsEngine = null) }
            ReadAloud.upReadAloudClass()
            refreshEngineSelection()
        }
        _uiState.update {
            it.copy(
                activeDialog = null,
                voiceBatchMode = false,
                selectedVoiceIds = persistentSetOf(),
            )
        }
    }

    /** 把排除掉的音色放回来。行一直留着，所以能原样恢复。 */
    private fun restoreExcludedVoices() = viewModelScope.launch {
        val restored = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val excluded = voiceGateway.getVoices().filter { it.excluded }
            excluded.forEach { voiceGateway.upsertVoice(it.copy(excluded = false, updatedAt = now)) }
            excluded.size
        }
        toast(
            if (restored == 0) {
                application.getString(R.string.cloud_tts_no_excluded_voices)
            } else {
                application.getString(R.string.cloud_tts_restored_voices, restored)
            }
        )
    }

    /**
     * 打开「添加到声音池」弹层。池列表要现读：本页不认识声音池那套缓存，
     * 顺带 ensureSeeded 一次，否则新设备上弹层里一个池都没有。
     */
    private fun openPoolPicker(ids: List<String>) = viewModelScope.launch {
        val candidates = voices.filter(::isRemovable).mapTo(mutableSetOf()) { it.id }
        val picked = ids.ifEmpty { _uiState.value.selectedVoiceIds.toList() }.filter { it in candidates }
        if (picked.isEmpty()) return@launch
        val pools = withContext(Dispatchers.IO) {
            VoicePoolStore.ensureSeeded()
            VoicePoolStore.listPools().map {
                VoicePoolOptionUi(it.id, it.name, it.groupName, it.total)
            }
        }
        _uiState.update {
            it.copy(
                poolPicker = VoicePoolPickerUi(
                    voiceIds = picked.toImmutableList(),
                    voiceLabel = voices.firstOrNull { voice ->
                        voice.id == picked.singleOrNull()
                    }?.displayName.orEmpty(),
                    pools = pools.toImmutableList(),
                )
            )
        }
    }

    /** 把弹层里那批音色加进选中的池：已有的成员不动，只报真正新增的条数。 */
    private fun addVoicesToPool(poolId: String) = viewModelScope.launch {
        val picker = _uiState.value.poolPicker ?: return@launch
        val added = withContext(Dispatchers.IO) {
            VoicePoolStore.addMembers(poolId, picker.voiceIds.toSet())
        }
        _uiState.update {
            it.copy(
                poolPicker = null,
                voiceBatchMode = false,
                selectedVoiceIds = persistentSetOf(),
            )
        }
        toast(
            if (added == 0) {
                application.getString(R.string.cloud_tts_add_to_pool_none)
            } else {
                application.getString(
                    R.string.cloud_tts_added_to_pool,
                    added,
                    picker.pools.firstOrNull { it.id == poolId }?.name.orEmpty(),
                )
            }
        )
    }

    private fun updateFishAudioBaseUrl(value: String) {
        fishTestGeneration++
        val previous = _uiState.value.fishAudio
        // 草稿地址被清空时回退到已绑定引擎的地址，避免「清空→输入新网关」漏判跨 origin。
        val previousGatewayBaseUrl = if (fishAudioGatewayOrigin(previous.baseUrl) != null) {
            previous.baseUrl
        } else {
            engines.firstOrNull {
                it.provider == CloudTtsProviderType.FishAudio &&
                    (previous.engineId == null || it.id == previous.engineId)
            }?.baseUrl ?: previous.baseUrl
        }
        val originChanged = fishAudioGatewayOriginChanged(previousGatewayBaseUrl, value)
        if (value.trim() != previous.baseUrl.trim() || value.isBlank()) {
            FishAudioConnectionStatusHolder.clear()
        }
        _uiState.update { state ->
            state.copy(
                fishAudio = state.fishAudio.withBaseUrlForGateway(
                    value = value,
                    previousGatewayBaseUrl = previousGatewayBaseUrl,
                )
            )
        }
        val clearedKey = previous.apiKey.isNotBlank() && _uiState.value.fishAudio.apiKey.isBlank()
        if (originChanged || clearedKey) {
            toast(application.getString(R.string.fish_tts_api_key_required))
        }
        scheduleFishAudioSave(
            delayMillis = if (value.isBlank()) 0L else fishAudioSaveDelayMillis(_uiState.value.fishAudio.apiKey),
        )
    }

    private fun updateFishAudioApiKey(value: String) {
        fishTestGeneration++
        val previous = _uiState.value.fishAudio
        if (value.trim() != previous.apiKey.trim() || value.isBlank()) {
            FishAudioConnectionStatusHolder.clear()
        }
        _uiState.update { state ->
            state.copy(fishAudio = state.fishAudio.withApiKey(value))
        }
        // 清空 Key 跳过 600ms 防抖立即落盘：否则期间退出页面，旧 Key 会从引擎表里复活。
        scheduleFishAudioSave(delayMillis = fishAudioSaveDelayMillis(value))
    }

    private fun selectFishAudioModel(model: String) {
        val normalized = model.trim()
        if (normalized.isEmpty()) return
        fishTestGeneration++
        if (normalized != _uiState.value.fishAudio.model) {
            FishAudioConnectionStatusHolder.clear()
        }
        _uiState.update { state ->
            state.copy(fishAudio = state.fishAudio.withModel(normalized))
        }
        scheduleFishAudioSave()
    }

    private fun setFishAudioCustomModelExpanded(expanded: Boolean) {
        _uiState.update { state ->
            state.copy(fishAudio = state.fishAudio.copy(customModelExpanded = expanded))
        }
    }

    private fun scheduleFishAudioSave(
        delayMillis: Long = fishAudioSaveDelayMillis(_uiState.value.fishAudio.apiKey),
    ) {
        fishSaveJob?.cancel()
        fishSaveJob = viewModelScope.launch {
            if (delayMillis > 0) delay(delayMillis)
            val fish = _uiState.value.fishAudio
            // 清空 Key 也必须落盘：否则重启后旧 Key 会从引擎表里复活。
            persistFishAudioConfig(
                apiKeyInput = fish.apiKey,
                modelInput = fish.model,
                baseUrlInput = fish.baseUrl,
                notifyError = false,
            )
        }
    }

    private suspend fun persistFishAudioConfig(
        apiKeyInput: String = _uiState.value.fishAudio.apiKey,
        modelInput: String = _uiState.value.fishAudio.model,
        baseUrlInput: String = _uiState.value.fishAudio.baseUrl,
        notifyError: Boolean = false,
        requireKey: Boolean = false,
    ): CloudTtsEngine? {
        val rawKey = apiKeyInput.trim()
        val requestedBaseUrl = baseUrlInput.trim()
        val model = modelInput.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL }
        val fish = _uiState.value.fishAudio
        val existing = engines.firstOrNull {
            it.provider == CloudTtsProviderType.FishAudio &&
                (fish.engineId == null || it.id == fish.engineId)
        }
        val invalidBaseUrl = requestedBaseUrl.isNotBlank() && fishOriginOf(requestedBaseUrl) == null
        if (invalidBaseUrl) {
            if (notifyError) toast(application.getString(R.string.fish_tts_base_url_invalid))
            val sameModel = existing != null &&
                model == existing.model.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL }
            // 无效中间态地址绝不落盘覆盖可信 existing.baseUrl；仅显式清空 Key 时保留原地址清 Key。
            if (existing == null || rawKey.isNotBlank() || !sameModel) return null
        }
        val baseUrl = if (invalidBaseUrl) existing?.baseUrl.orEmpty().trim() else requestedBaseUrl
        val targetBaseUrl = baseUrl.ifBlank { existing?.baseUrl.orEmpty() }
        val boundOrigin = fish.apiKeyBoundOrigin
        val keyInput = if (boundOrigin != null && rawKey.isNotBlank() &&
            rawKey == fish.apiKey.trim() && fishOriginOf(targetBaseUrl) != boundOrigin
        ) "" else rawKey
        // 跨网关改地址时旧网关 Key 一律作废，绝不自动带给新网关。
        val key = effectiveFishAudioGatewayKey(
            rawApiKey = keyInput,
            existing = existing,
            baseUrl = targetBaseUrl,
        )
        val missingRequiredKey = key.isBlank() && requireKey
        if (missingRequiredKey && notifyError) {
            toast(application.getString(R.string.fish_tts_api_key_required))
        }
        // 显式空白网关地址时只允许清空 Key，绝不把新 Key / 模型回填到旧网关地址。
        val rejectedBlankBaseUrl = existing != null && baseUrl.isBlank() && (
            model != existing.model.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL } ||
                (key.isNotBlank() && key != existing.apiKey.trim())
            )
        if (rejectedBlankBaseUrl) {
            toast(application.getString(R.string.fish_tts_base_url_required))
            return null
        }
        return try {
            val engine = persistFishAudioEngineConfig(
                engineGateway = engineGateway,
                existing = existing,
                current = fish,
                apiKeyInput = key,
                modelInput = model,
                baseUrlInput = baseUrl,
            )
            _uiState.update { state ->
                val current = state.fishAudio
                // 落库期间用户已改写草稿：保留新输入，绝不用旧被测 Key/地址/模型回写覆盖。
                if (current.apiKey.trim() != rawKey || current.model != model ||
                    current.baseUrl.trim() != requestedBaseUrl
                ) {
                    return@update state.copy(
                        fishAudio = current.copy(engineId = engine?.id ?: current.engineId),
                    )
                }
                val fingerprint = fishAudioConfigFingerprint(
                    key,
                    model,
                    engine?.baseUrl.orEmpty(),
                )
                val keepStatus = engine != null &&
                    current.statusFingerprint == fingerprint &&
                    (current.status == FishAudioQuickStatus.Connected ||
                        current.status == FishAudioQuickStatus.InvalidKey)
                val status = when {
                    key.isBlank() -> FishAudioQuickStatus.NotConfigured
                    keepStatus -> current.status
                    else -> FishAudioQuickStatus.Configured
                }
                state.copy(
                    fishAudio = current.copy(
                        engineId = engine?.id ?: current.engineId,
                        apiKey = key,
                        apiKeyBoundOrigin = initialApiKeyBoundOrigin(
                            key,
                            engine?.baseUrl?.takeIf(String::isNotBlank) ?: targetBaseUrl,
                        ),
                        baseUrl = baseUrl,
                        model = model,
                        status = status,
                        statusFingerprint = if (keepStatus) fingerprint else null,
                        dirty = false,
                    )
                )
            }
            if (missingRequiredKey) null else engine
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (notifyError) showError(formatError(error))
            null
        }
    }

    private fun testFishAudioConnection() = viewModelScope.launch {
        if (_uiState.value.testing) return@launch
        fishSaveJob?.cancel()
        val fish = _uiState.value.fishAudio
        when (fish.connectionTestBlocker()) {
            FishAudioConnectionTestBlocker.MissingBaseUrl -> {
                toast(application.getString(R.string.fish_tts_base_url_required))
                return@launch
            }
            FishAudioConnectionTestBlocker.InvalidBaseUrl -> {
                toast(application.getString(R.string.fish_tts_base_url_invalid))
                return@launch
            }
            FishAudioConnectionTestBlocker.MissingApiKey -> {
                persistFishAudioConfig(notifyError = true, requireKey = true)
                return@launch
            }
            FishAudioConnectionTestBlocker.None -> Unit
        }
        val generation = fishTestGeneration + 1
        val launch = _uiState.value.beginFishConnectionTest(
            baseUrl = currentFishBaseUrl(fish),
            fishGeneration = generation,
        ) ?: return@launch
        fishTestGeneration = generation
        _uiState.value = launch.state
        try {
            val engine = persistFishAudioConfig(
                baseUrlInput = fish.baseUrl,
                notifyError = true,
                requireKey = true,
            ) ?: return@launch
            testEngineConnection(engine, launch.fishSnapshot)
        } finally {
            finishEngineConnectionTest()
        }
    }

    private fun openFishAudioVoiceBrowser() = viewModelScope.launch {
        fishSaveJob?.cancel()
        // 在线音色库为匿名公共接口：未填网关地址 / Key 也能直接浏览与试听。
        val engine = persistFishAudioConfig(notifyError = false, requireKey = false)
        _effects.tryEmit(CloudTtsEffect.ShowFishAudioVoiceBrowser(engine))
    }

    private fun markFishAudioKeyInvalid() {
        val fish = _uiState.value.fishAudio
        if (fish.apiKey.isBlank()) return
        val engine = engines.firstOrNull {
            it.provider == CloudTtsProviderType.FishAudio &&
                (fish.engineId == null || it.id == fish.engineId)
        }
        val baseUrl = currentFishBaseUrl(fish).ifBlank { engine?.baseUrl.orEmpty() }
        _uiState.update { state ->
            val current = state.fishAudio
            state.copy(
                fishAudio = current.copy(
                    status = FishAudioQuickStatus.InvalidKey,
                    statusFingerprint = fishAudioConfigFingerprint(
                        current.apiKey,
                        current.model,
                        baseUrl,
                    ),
                )
            )
        }
        FishAudioConnectionStatusHolder.record(
            engineId = engine?.id ?: fish.engineId,
            apiKey = fish.apiKey,
            model = fish.model,
            baseUrl = baseUrl,
            state = FishAudioConnectionState.AuthError,
        )
    }

    private fun syncFishAudioConfig(current: FishAudioQuickConfigUi): FishAudioQuickConfigUi {
        if (current.dirty) return current
        val engine = engines.firstOrNull { it.provider == CloudTtsProviderType.FishAudio }
        return if (engine == null) {
            if (current.engineId == null && current.apiKey.isBlank() &&
                current.status == FishAudioQuickStatus.NotConfigured
            ) {
                current
            } else {
                current.copy(
                    engineId = null,
                    apiKey = "",
                    apiKeyBoundOrigin = null,
                    baseUrl = "",
                    model = CloudTtsFishAudio.FREE_MODEL,
                    customModelExpanded = false,
                    status = FishAudioQuickStatus.NotConfigured,
                    statusFingerprint = null,
                )
            }
        } else {
            val model = engine.model.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL }
            val baseUrl = engine.baseUrl.trim()
            val fingerprint = fishAudioConfigFingerprint(engine.apiKey, model, baseUrl)
            val keepStatus = current.engineId == engine.id &&
                current.statusFingerprint == fingerprint &&
                (current.status == FishAudioQuickStatus.Connected ||
                    current.status == FishAudioQuickStatus.InvalidKey)
            current.copy(
                engineId = engine.id,
                apiKey = engine.apiKey,
                apiKeyBoundOrigin = initialApiKeyBoundOrigin(engine.apiKey, baseUrl),
                baseUrl = baseUrl,
                model = model,
                customModelExpanded = model !in CloudTtsFishAudio.MODELS,
                status = when {
                    engine.apiKey.isBlank() -> FishAudioQuickStatus.NotConfigured
                    keepStatus -> current.status
                    else -> FishAudioQuickStatus.Configured
                },
                statusFingerprint = if (keepStatus) fingerprint else null,
            )
        }
    }

    private fun addFishAudioVoice(descriptor: CloudTtsVoiceDescriptor) = viewModelScope.launch {
        fishSaveJob?.cancel()
        val engine = persistFishAudioConfig(notifyError = true, requireKey = true) ?: return@launch
        runCatching {
            val voiceId = SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, engine.id, descriptor.id)
            val existing = voices.firstOrNull { it.id == voiceId } ?: voiceGateway.getVoice(voiceId)
            voiceGateway.upsertVoice(buildFishAudioReadAloudVoice(engine.id, descriptor, existing))
        }.onSuccess {
            _uiState.update { state ->
                state.copy(fishAudioVoiceIds = (state.fishAudioVoiceIds + descriptor.id).toPersistentSet())
            }
            toast(application.getString(R.string.fish_tts_voice_added_toast))
        }.onFailure { error ->
            if (error is CancellationException) throw error
            showError(formatError(error))
        }
    }

    private fun toast(message: String) { _effects.tryEmit(CloudTtsEffect.ShowToast(message)) }    private fun showError(message: String) { _uiState.update { it.copy(activeDialog = CloudTtsDialog.Error(message)) } }
    private fun copyError() {
        val message = (_uiState.value.activeDialog as? CloudTtsDialog.Error)?.message ?: return
        _effects.tryEmit(
            CloudTtsEffect.CopyText(
                message,
                application.getString(R.string.cloud_tts_error_copied),
            )
        )
    }
    private fun formatError(error: Throwable): String = buildString {
        append(application.getString(R.string.cloud_tts_request_failed))
        generateSequence(error) { it.cause }.mapNotNull { cause ->
            cause.localizedMessage?.takeIf(String::isNotBlank)?.let {
                "${cause::class.java.simpleName}: $it"
            }
        }.distinct().toList().takeIf { it.isNotEmpty() }?.let {
            append("\n\n").append(it.joinToString("\nCaused by: "))
        }
    }
}

/**
 * 合并云 TTS 音色画像：新发现 descriptor 的画像字段优先（非空且非 unknown），
 * 缺失时才回退到旧画像；非画像字段（locale/instructions/速度等）保留旧值，交由编辑器覆盖。
 */
internal fun mergeCloudTtsVoiceConfig(
    base: CloudTtsVoiceConfig,
    discovered: CloudTtsVoiceConfig?,
    discoveredGender: String = "",
    discoveredSampleAudioUrl: String? = null,
): CloudTtsVoiceConfig {
    fun known(value: String?): String? =
        value?.takeIf { it.isNotBlank() && it != "unknown" }
    val gender = known(discovered?.voiceGender)
        ?: known(discoveredGender)
        ?: base.voiceGender
    val ageBand = known(discovered?.ageBand) ?: base.ageBand
    val timbreTags = discovered?.timbreTags
        ?.filter(String::isNotBlank)
        ?.takeIf { it.isNotEmpty() }
        ?: base.timbreTags
    val narratorScore = discovered?.narratorScore?.takeIf { it > 0 } ?: base.narratorScore
    val sampleAudioUrl = discovered?.sampleAudioUrl?.takeIf(String::isNotBlank)
        ?: discoveredSampleAudioUrl?.takeIf(String::isNotBlank)
        ?: base.sampleAudioUrl
    return base.copy(
        voiceGender = gender,
        ageBand = ageBand,
        timbreTags = timbreTags,
        narratorScore = narratorScore,
        sampleAudioUrl = sampleAudioUrl,
    )
}

private const val FISH_AUDIO_SAVE_DEBOUNCE_MILLIS = 600L

/** 空 Key 跳过防抖立即写入，其余输入保持 600ms 防抖。 */
internal fun fishAudioSaveDelayMillis(apiKeyInput: String): Long =
    if (apiKeyInput.isBlank()) 0L else FISH_AUDIO_SAVE_DEBOUNCE_MILLIS

/**
 * 把 Fish 快捷配置写入引擎表。
 *
 * 显式允许空 [apiKeyInput]：用户清空 Key 时要把空串真正写回引擎，不能因 blank 提前返回，
 * 否则重启后旧 Key 会复活；仅当从未建过 Fish 引擎且 Key 为空时无事可做。
 */
internal suspend fun persistFishAudioEngineConfig(
    engineGateway: CloudTtsEngineGateway,
    existing: CloudTtsEngine?,
    current: FishAudioQuickConfigUi,
    apiKeyInput: String,
    modelInput: String,
    now: Long = System.currentTimeMillis(),
    baseUrlInput: String = current.baseUrl,
): CloudTtsEngine? {
    val model = modelInput.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL }
    val explicitBaseUrl = baseUrlInput.trim()
    val invalidExplicitBaseUrl = explicitBaseUrl.isNotBlank() && fishOriginOf(explicitBaseUrl) == null
    if (invalidExplicitBaseUrl) {
        val sameModel = existing != null &&
            model == existing.model.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL }
        // 无效中间态地址绝不落盘；仅显式清空 Key 时保持原可信地址清 Key。
        if (existing == null || apiKeyInput.trim().isNotBlank() || !sameModel) return null
    }
    val baseUrl = when {
        invalidExplicitBaseUrl -> existing?.baseUrl?.trim().orEmpty()
        explicitBaseUrl.isNotBlank() -> explicitBaseUrl
        else -> existing?.baseUrl?.trim().orEmpty()
    }
    val boundOrigin = current.apiKeyBoundOrigin
    val keyInput = if (boundOrigin != null && apiKeyInput.isNotBlank() &&
        apiKeyInput.trim() == current.apiKey.trim() && fishOriginOf(baseUrl) != boundOrigin
    ) "" else apiKeyInput
    // 网关 origin 变化时，旧网关 Key 不能随保存落到新网关。
    val key = effectiveFishAudioGatewayKey(
        rawApiKey = keyInput,
        existing = existing,
        baseUrl = baseUrl,
    )
    // 显式空白 baseUrl：只允许清空 Key；新 Key / 改模型绝不回填绑定到旧网关地址。
    if (explicitBaseUrl.isBlank() && existing != null) {
        val sameModel = model == existing.model.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL }
        val newKey = key.isNotBlank() && key != existing.apiKey.trim()
        if (!sameModel || newKey) return null
    }
    if (existing == null && (key.isBlank() || baseUrl.isBlank())) return null
    val candidate = CloudTtsEngine(
        id = existing?.id ?: current.engineId ?: Uuid.random().toString(),
        name = existing?.name?.takeIf(String::isNotBlank) ?: "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = baseUrl,
        apiKey = key,
        secretKey = existing?.secretKey.orEmpty(),
        region = existing?.region.orEmpty(),
        appId = existing?.appId.orEmpty(),
        model = model,
        optionsJson = existing?.optionsJson ?: "{}",
        enabled = existing?.enabled ?: true,
        createdAt = existing?.createdAt ?: now,
        updatedAt = now,
    )
    if (existing == null) {
        engineGateway.upsert(candidate)
        return candidate
    }
    if (existing == candidate.copy(updatedAt = existing.updatedAt)) return existing
    val updatedAt = if (candidate.updatedAt <= existing.updatedAt) existing.updatedAt + 1 else candidate.updatedAt
    val engine = candidate.copy(updatedAt = updatedAt)
    engineGateway.upsert(engine)
    return engine
}

/** Fish 网关 origin（scheme://host:effectivePort）；空白或不可解析/不合法的地址返回 null。 */
internal fun fishOriginOf(raw: String): String? {
    val url = runCatching { FishAudioCloudTtsProvider.fishBaseUrl(raw) }.getOrNull() ?: return null
    return "${url.scheme.lowercase()}://${url.host.lowercase()}:${url.port}"
}

/** 初始绑定 origin：原 Key 为空或无有效网关地址时为 null。 */
internal fun initialApiKeyBoundOrigin(apiKey: String, baseUrl: String): String? =
    if (apiKey.isBlank()) null else fishOriginOf(baseUrl)

/**
 * 通用引擎编辑器草稿守卫：Key 绑定输入时的 origin，改地址跨 origin / 无效地址立即清空；
 * 同时把历史旧 Key 的校验作为纵深兜底。
 */
internal fun CloudTtsEngineEditorUi.withFishAudioGatewayKeyGuard(
    existing: CloudTtsEngine?,
    previous: CloudTtsEngineEditorUi? = null,
): CloudTtsEngineEditorUi {
    val provider = CloudTtsProviderType.entries.firstOrNull {
        it.storageValue == this.provider
    } ?: return this
    if (provider != CloudTtsProviderType.FishAudio) {
        return if (apiKeyBoundOrigin != null) copy(apiKeyBoundOrigin = null) else this
    }
    if (apiKey.isBlank()) {
        return if (apiKeyBoundOrigin != null) copy(apiKeyBoundOrigin = null) else this
    }
    val newOrigin = fishOriginOf(baseUrl)
    val keyChanged = previous != null && apiKey != previous.apiKey
    val baseUrlChanged = previous != null && baseUrl.trim() != previous.baseUrl.trim()
    var boundOrigin = when {
        keyChanged -> newOrigin
        else -> apiKeyBoundOrigin ?: previous?.apiKeyBoundOrigin
    }
    if (baseUrlChanged && boundOrigin != null &&
        (newOrigin == null || newOrigin != boundOrigin)
    ) {
        return copy(apiKey = "", apiKeyBoundOrigin = null)
    }
    if (!fishAudioGatewayKeyAllowedFor(existing, boundOrigin)) {
        return copy(apiKey = "", apiKeyBoundOrigin = null)
    }
    if (boundOrigin == null && newOrigin != null) boundOrigin = newOrigin
    return if (boundOrigin != apiKeyBoundOrigin) {
        copy(apiKeyBoundOrigin = boundOrigin)
    } else this
}

/** 通用编辑器保存/测试入口：FishAudio 地址需合法，且跨 origin/无效地址不得沿用旧 Key。 */
internal fun CloudTtsEngineEditorUi.fishAudioGatewayEditAllowed(
    existing: CloudTtsEngine?,
): Boolean {
    val provider = CloudTtsProviderType.entries.firstOrNull {
        it.storageValue == this.provider
    } ?: return true
    if (provider != CloudTtsProviderType.FishAudio) return true
    if (apiKey.isBlank() || baseUrl.isBlank() || fishOriginOf(baseUrl) == null) return false
    return fishAudioGatewayKeyAllowed(existing)
}

/** 通用编辑器保存/测试前的 origin 纵深校验：旧 Key 不得落到新网关或无效地址。 */
internal fun CloudTtsEngineEditorUi.fishAudioGatewayKeyAllowed(
    existing: CloudTtsEngine?,
): Boolean = fishAudioGatewayKeyAllowedFor(existing, apiKeyBoundOrigin)

private fun CloudTtsEngineEditorUi.fishAudioGatewayKeyAllowedFor(
    existing: CloudTtsEngine?,
    boundOrigin: String?,
): Boolean {
    val provider = CloudTtsProviderType.entries.firstOrNull {
        it.storageValue == this.provider
    } ?: return true
    if (provider != CloudTtsProviderType.FishAudio) return true
    val draftKey = apiKey.trim()
    if (draftKey.isEmpty()) return true
    val newOrigin = fishOriginOf(baseUrl)
    if (boundOrigin != null) {
        return newOrigin != null && newOrigin == boundOrigin
    }
    val old = existing?.takeIf { it.provider == CloudTtsProviderType.FishAudio } ?: return true
    if (draftKey != old.apiKey.trim()) return true
    return newOrigin != null && newOrigin == fishOriginOf(old.baseUrl)
}

/** 网关 origin（scheme://host:effectivePort）；无法解析时返回 null。 */
internal fun fishAudioGatewayOrigin(baseUrl: String): String? = fishOriginOf(baseUrl)

/** 仅当新旧地址都能解析且 origin 不同时才算跨网关；同 origin 改路径（补/去 /v1、末尾 /）不算。 */
internal fun fishAudioGatewayOriginChanged(previousBaseUrl: String, newBaseUrl: String): Boolean {
    val previous = fishAudioGatewayOrigin(previousBaseUrl) ?: return false
    val next = fishAudioGatewayOrigin(newBaseUrl) ?: return false
    return previous != next
}

/** 跨网关改地址时绑定旧网关的 Key 立即作废；同 origin 的写法变化保留原 Key。 */
internal fun FishAudioQuickConfigUi.withBaseUrlForGateway(
    value: String,
    previousGatewayBaseUrl: String = baseUrl,
): FishAudioQuickConfigUi {
    val updated = withBaseUrl(value).let {
        if (it.apiKey.isBlank()) it.copy(apiKeyBoundOrigin = null) else it
    }
    if (updated.apiKey.isBlank()) return updated
    val newOrigin = fishOriginOf(value)
    val trustedOrigin = apiKeyBoundOrigin ?: fishAudioGatewayOrigin(previousGatewayBaseUrl)
    if (newOrigin == null) {
        // 无效中间态保留最后一个可信草稿 origin，避免打字途中丢 Key，同时记住换域前的 origin。
        return if (trustedOrigin != null && updated.apiKeyBoundOrigin != trustedOrigin) {
            updated.copy(apiKeyBoundOrigin = trustedOrigin)
        } else updated
    }
    if (trustedOrigin != null && newOrigin != trustedOrigin) {
        return updated.copy(
            apiKey = "",
            apiKeyBoundOrigin = null,
            status = FishAudioQuickStatus.NotConfigured,
            statusFingerprint = null,
            dirty = true,
        )
    }
    return updated.copy(apiKeyBoundOrigin = newOrigin)
}

/** 跨网关保存时，与旧引擎相同的旧 Key 一律视为空 Key，绝不带给新网关。 */
internal fun effectiveFishAudioGatewayKey(
    rawApiKey: String,
    existing: CloudTtsEngine?,
    baseUrl: String,
): String {
    val key = rawApiKey.trim()
    if (existing == null || key.isBlank()) return key
    val existingOrigin = fishOriginOf(existing.baseUrl)
    val nextOrigin = fishOriginOf(baseUrl)
    if (existingOrigin != null && nextOrigin == existingOrigin) return key
    return if (key == existing.apiKey.trim()) "" else key
}

/** 用户音色可删除，外部目录音色可排除；其他自动目录由同步维护。 */
internal fun isRemovable(voice: ReadAloudVoice): Boolean =
    voice.managedBy == ReadAloudVoice.MANAGED_BY_USER

internal fun toggleAllRemovableVoices(voices: List<ReadAloudVoice>, selected: Set<String>): Set<String> {
    val candidates = voices.filter(::isRemovable).mapTo(mutableSetOf()) { it.id }
    return if (selected.containsAll(candidates)) emptySet() else candidates
}

package io.legado.app.ui.book.readaloud.global

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.ui.book.readaloud.casting.CastingSubjectKind
import io.legado.app.ui.book.readaloud.casting.VoiceOptionUi
import io.legado.app.ui.book.readaloud.player.persistFishAudioVoice
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.init.appCtx

class GlobalDefaultCastingViewModel(
    private val settingsGateway: ReadAloudSettingsGateway,
    private val voiceGateway: ReadAloudVoiceGateway,
) : ViewModel() {

    private val _uiState = MutableStateFlow(GlobalDefaultCastingUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<GlobalDefaultCastingEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private var settings: ReadAloudSettings = settingsGateway.currentSettings
    private var voices: List<ReadAloudVoice> = emptyList()
    private var globalBindings: List<GlobalVoiceBinding> = emptyList()
    private val writeMutex = Mutex()

    init {
        viewModelScope.launch {
            try {
                combine(
                    settingsGateway.settings,
                    voiceGateway.observeVoices(),
                    voiceGateway.observeGlobalBindings(),
                ) { latestSettings, latestVoices, latestGlobalBindings ->
                    Triple(latestSettings, latestVoices, latestGlobalBindings)
                }.collect { (latestSettings, latestVoices, latestGlobalBindings) ->
                    settings = latestSettings
                    voices = latestVoices
                    globalBindings = latestGlobalBindings
                    publishState(isLoading = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                publishState(isLoading = false)
                showError(e)
            }
        }
    }

    fun onIntent(intent: GlobalDefaultCastingIntent) {
        when (intent) {
            GlobalDefaultCastingIntent.Refresh -> viewModelScope.launch {
                writeMutex.withLock {
                    runCatchingCancellable { reloadSnapshot() }
                }
            }
            is GlobalDefaultCastingIntent.OpenPicker -> {
                if (intent.subject !in GlobalDefaultCastingSubjects) return
                _uiState.update { it.copy(editingSubject = intent.subject) }
            }
            GlobalDefaultCastingIntent.ClosePicker -> {
                _uiState.update { it.copy(editingSubject = null) }
            }
            is GlobalDefaultCastingIntent.SetSlotVoice -> {
                setSlotVoice(intent.subject, intent.voiceId)
            }
            is GlobalDefaultCastingIntent.AddAndSelectFishVoice -> {
                addAndSelectFishVoice(intent)
            }
            is GlobalDefaultCastingIntent.ClearSlotVoice -> {
                clearSlotVoice(intent.subject)
            }
        }
    }

    private fun setSlotVoice(subject: String, voiceId: String) {
        if (subject !in GlobalDefaultCastingSubjects || voiceId.isBlank()) return
        viewModelScope.launch {
            writeMutex.withLock {
                runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        val voice = voiceGateway.getVoice(voiceId)
                            ?: error("voice not found: $voiceId")
                        if (!voice.available || !voice.enabled || voice.excluded) {
                            error("voice unavailable: $voiceId")
                        }
                        upsertSlotBindingLocked(subject, voice)
                    }
                    _uiState.update { it.copy(editingSubject = null) }
                }
            }
        }
    }

    private fun addAndSelectFishVoice(intent: GlobalDefaultCastingIntent.AddAndSelectFishVoice) {
        val subject = intent.subject
        if (subject !in GlobalDefaultCastingSubjects || intent.engineId.isBlank()) return
        if (intent.descriptor.id.isBlank()) return
        viewModelScope.launch {
            writeMutex.withLock {
                runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        voiceGateway.withTransaction {
                            val saved = persistFishAudioVoice(
                                voiceGateway = voiceGateway,
                                engineId = intent.engineId,
                                descriptor = intent.descriptor,
                            ) ?: error("invalid fish voice")
                            upsertSlotBindingLocked(subject, saved)
                        }
                    }
                    _uiState.update { it.copy(editingSubject = null) }
                }
            }
        }
    }

    /** 全局旁白经 Gateway 写入时由 Repository 同步 ttsEngine 单一真源；通用槽位严格写 `(subject, subject)`。 */
    private suspend fun upsertSlotBindingLocked(subject: String, voice: ReadAloudVoice) {
        val now = System.currentTimeMillis()
        val existing = voiceGateway.getGlobalBinding(subject, subject)
        voiceGateway.upsertGlobalBinding(
            GlobalVoiceBinding(
                subjectType = subject,
                subjectId = subject,
                voiceId = voice.id,
                locked = true,
                source = GlobalVoiceBinding.SOURCE_USER,
                confidence = 1f,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    private fun clearSlotVoice(subject: String) {
        if (subject == GlobalVoiceBinding.SUBJECT_NARRATOR || subject !in GlobalDefaultCastingSubjects) {
            return
        }
        viewModelScope.launch {
            writeMutex.withLock {
                runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        val existing = voiceGateway.getGlobalBinding(subject, subject)
                        voiceGateway.deleteGlobalBinding(
                            existing ?: GlobalVoiceBinding(
                                subjectType = subject,
                                subjectId = subject,
                                voiceId = "",
                            )
                        )
                    }
                }
            }
        }
    }

    private suspend fun reloadSnapshot() {
        val snapshot = withContext(Dispatchers.IO) {
            Triple(
                settingsGateway.currentSettings,
                voiceGateway.getVoices(),
                voiceGateway.getGlobalBindings(),
            )
        }
        settings = snapshot.first
        voices = snapshot.second
        globalBindings = snapshot.third
        publishState(isLoading = false)
    }

    private fun publishState(isLoading: Boolean = false) {
        val voicesById = voices.associateBy(ReadAloudVoice::id)
        val globalBySubject = globalBindings.associateBy { it.subjectType to it.subjectId }
        val slots = listOf(
            narratorSlot(),
            genericSlot(
                GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                CastingSubjectKind.UnknownMale,
                voicesById,
                globalBySubject,
            ),
            genericSlot(
                GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                CastingSubjectKind.UnknownFemale,
                voicesById,
                globalBySubject,
            ),
            genericSlot(
                GlobalVoiceBinding.SUBJECT_UNKNOWN,
                CastingSubjectKind.Unknown,
                voicesById,
                globalBySubject,
            ),
        )
        val voiceOptions = voices.map { voice ->
            VoiceOptionUi(
                id = voice.id,
                name = voice.displayName,
                engineType = voice.engineType,
                engineName = voice.engineId,
                engineId = voice.engineId,
                selectable = voice.available && voice.enabled && !voice.excluded,
                sampleAudioUrl = runCatching {
                    GSON.fromJsonObject<CloudTtsVoiceConfig>(voice.traitsJson)
                        .getOrNull()?.sampleAudioUrl
                }.getOrNull(),
            )
        }.sortedWith(
            compareByDescending<VoiceOptionUi> { it.selectable }
                .thenBy { it.engineType }
                .thenBy { it.name.lowercase() }
        )
        _uiState.update {
            it.copy(
                isLoading = isLoading,
                slots = slots.toImmutableList(),
                voices = voiceOptions.toImmutableList(),
            )
        }
    }

    private fun narratorSlot(): GlobalDefaultCastingSlotUi {
        val subject = GlobalVoiceBinding.SUBJECT_NARRATOR
        val kind = CastingSubjectKind.Narrator
        val ttsEngine = settings.ttsEngine?.takeIf { it.isNotBlank() }
            ?: return GlobalDefaultCastingSlotUi(subject = subject, kind = kind)
        val selection = runCatching {
            GSON.fromJsonObject<ReadAloudEngineSelection>(ttsEngine).getOrNull()
        }.getOrNull()
            ?: return GlobalDefaultCastingSlotUi(subject = subject, kind = kind)
        val matched = voices.firstOrNull {
            it.engineType == selection.engineType &&
                it.engineId == selection.engineId &&
                it.speakerId == selection.speakerId
        }
        val name = matched?.displayName?.takeIf(String::isNotBlank)
            ?: selection.displayName
        return GlobalDefaultCastingSlotUi(
            subject = subject,
            kind = kind,
            hasBinding = true,
            voiceId = matched?.id.orEmpty(),
            voiceName = name,
            voiceAvailable = matched?.let { it.available && it.enabled && !it.excluded } == true,
        )
    }

    private fun genericSlot(
        subject: String,
        kind: CastingSubjectKind,
        voicesById: Map<String, ReadAloudVoice>,
        globalBySubject: Map<Pair<String, String>, GlobalVoiceBinding>,
    ): GlobalDefaultCastingSlotUi {
        val binding = globalBySubject[subject to subject]
        val voice = binding?.voiceId?.let(voicesById::get)
        return GlobalDefaultCastingSlotUi(
            subject = subject,
            kind = kind,
            hasBinding = binding != null && binding.voiceId.isNotBlank(),
            voiceId = binding?.voiceId.orEmpty(),
            voiceName = voice?.displayName.orEmpty(),
            voiceAvailable = voice?.let { it.available && it.enabled && !it.excluded } == true,
        )
    }

    private suspend fun runCatchingCancellable(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            showError(e)
        }
    }

    private fun showError(error: Throwable) {
        _effects.tryEmit(
            GlobalDefaultCastingEffect.ShowToast(
                error.localizedMessage ?: appCtx.getString(R.string.save_error)
            )
        )
    }
}

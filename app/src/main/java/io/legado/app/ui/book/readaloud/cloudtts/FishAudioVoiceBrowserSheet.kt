package io.legado.app.ui.book.readaloud.cloudtts

import io.legado.app.help.readaloud.playback.FishAudioVoiceSearch
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.R
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.playback.FishAudioCloudTtsProvider
import io.legado.app.help.readaloud.playback.FishAudioErrorKind
import io.legado.app.help.readaloud.playback.FishAudioException
import io.legado.app.help.readaloud.playback.FishAudioVoiceFeatureParser
import io.legado.app.help.readaloud.playback.FishAudioVoicePage
import io.legado.app.help.readaloud.playback.FishAudioVoiceQuery
import io.legado.app.help.readaloud.playback.PreviewAudioPlayer
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.button.ToggleChip
import io.legado.app.ui.widget.components.button.series.MediumOutlinedButton
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.utils.GSON
import java.io.File
import java.io.IOException
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 在线音色选择器筛选条件（芯片顺序即设计稿顺序）。 */
enum class FishAudioVoiceFilter {
    ChinesePopular,
    Role,
    Narrator,
    Male,
    Female,
}

/** 选择器主按钮语义：云 TTS 页加入我的音色库，角色配音页直接选用并锁定。 */
enum class FishAudioVoiceBrowserMode {
    AddToPool,
    SelectAndLock,
}

enum class FishAudioPreviewState {
    Idle,
    Loading,
    Playing,
}

enum class FishAudioVoiceErrorKind {
    NotConfigured,
    InvalidApiKey,
    InsufficientBalance,
    PermissionDenied,
    RateLimited,
    ServiceUnavailable,
    Network,
    BadRequest,
    Unknown,
}

@Stable
data class FishAudioVoiceError(
    val kind: FishAudioVoiceErrorKind,
    /** true 表示来自匿名公共 `/model` 目录查询，401/403 与用户网关 Key 无关。 */
    val fromPublicCatalog: Boolean = false,
)

@Stable
data class FishAudioVoiceItemUi(
    val id: String,
    val displayName: String,
    val voiceGender: String = "unknown",
    val ageBand: String = "unknown",
    val timbreTags: ImmutableList<String> = persistentListOf(),
    val narratorScore: Int = 0,
    val sampleAudioUrl: String? = null,
    val fromMine: Boolean = false,
    val descriptor: CloudTtsVoiceDescriptor,
)

@Stable
data class FishAudioVoiceBrowserUi(
    val visible: Boolean = false,
    val mode: FishAudioVoiceBrowserMode = FishAudioVoiceBrowserMode.AddToPool,
    val query: String = "",
    val filter: FishAudioVoiceFilter = FishAudioVoiceFilter.ChinesePopular,
    val items: ImmutableList<FishAudioVoiceItemUi> = persistentListOf(),
    val addedVoiceIds: ImmutableSet<String> = persistentSetOf(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val pageNumber: Int = 0,
    val error: FishAudioVoiceError? = null,
    val previewVoiceId: String? = null,
    val previewState: FishAudioPreviewState = FishAudioPreviewState.Idle,
)

sealed interface FishAudioVoiceBrowserIntent {
    data class QueryChanged(val query: String) : FishAudioVoiceBrowserIntent
    data class SelectFilter(val filter: FishAudioVoiceFilter) : FishAudioVoiceBrowserIntent
    data object ClearFilters : FishAudioVoiceBrowserIntent
    data object Retry : FishAudioVoiceBrowserIntent
    data object LoadMore : FishAudioVoiceBrowserIntent
    data class TogglePreview(val voiceId: String) : FishAudioVoiceBrowserIntent
}

/** 试听播放器抽象：生产实现包 [PreviewAudioPlayer]，单测注入假实现，不依赖 MediaPlayer。 */
internal interface FishAudioPreviewPlayer {
    var onStarted: (() -> Unit)?
    var onCompleted: (() -> Unit)?
    var onError: ((Throwable) -> Unit)?
    fun play(url: String)
    fun stop()
    fun release()
}

internal class AndroidFishAudioPreviewPlayer(
    private val player: PreviewAudioPlayer,
) : FishAudioPreviewPlayer {
    override var onStarted: (() -> Unit)?
        get() = player.onStarted
        set(value) { player.onStarted = value }
    override var onCompleted: (() -> Unit)?
        get() = player.onCompleted
        set(value) { player.onCompleted = value }
    override var onError: ((Throwable) -> Unit)?
        get() = player.onError
        set(value) { player.onError = value }

    override fun play(url: String) = player.play(url)
    override fun stop() = player.stop()
    override fun release() = player.release()
}

/** 把筛选条件 + 关键词翻译成 Fish `/model` 查询参数。 */
internal fun fishAudioQueryFor(
    filter: FishAudioVoiceFilter,
    keyword: String,
    pageNumber: Int,
    pageSize: Int,
): FishAudioVoiceQuery {
    val title = keyword.trim()
    return when (filter) {
        FishAudioVoiceFilter.ChinesePopular -> FishAudioVoiceQuery(
            pageSize = pageSize,
            pageNumber = pageNumber,
            title = title,
            language = "zh",
            sortBy = "score",
        )
        FishAudioVoiceFilter.Role -> FishAudioVoiceQuery(
            pageSize = pageSize,
            pageNumber = pageNumber,
            title = title,
            language = "zh",
            tag = "character-voice",
        )
        FishAudioVoiceFilter.Narrator -> FishAudioVoiceQuery(
            pageSize = pageSize,
            pageNumber = pageNumber,
            title = title,
            tag = "narrator",
        )
        FishAudioVoiceFilter.Male -> FishAudioVoiceQuery(
            pageSize = pageSize,
            pageNumber = pageNumber,
            title = title,
            tag = "male",
        )
        FishAudioVoiceFilter.Female -> FishAudioVoiceQuery(
            pageSize = pageSize,
            pageNumber = pageNumber,
            title = title,
            tag = "female",
        )
    }
}

/** 公共在线音色查询固定匿名：任何错误都不归因到网关 API Key，绝不标记密钥异常。 */
internal fun fishAudioBrowserErrorMarksKeyInvalid(kind: FishAudioVoiceErrorKind?): Boolean = false

internal fun fishAudioVoiceErrorKindOf(error: Throwable): FishAudioVoiceErrorKind {
    val fish = generateSequence(error) { it.cause }
        .filterIsInstance<FishAudioException>()
        .firstOrNull()
    if (fish != null) {
        return when (fish.kind) {
            FishAudioErrorKind.InvalidApiKey -> FishAudioVoiceErrorKind.InvalidApiKey
            FishAudioErrorKind.InsufficientBalance -> FishAudioVoiceErrorKind.InsufficientBalance
            FishAudioErrorKind.PermissionDenied -> FishAudioVoiceErrorKind.PermissionDenied
            FishAudioErrorKind.BadRequest -> FishAudioVoiceErrorKind.BadRequest
            FishAudioErrorKind.RateLimited -> FishAudioVoiceErrorKind.RateLimited
            FishAudioErrorKind.ServiceUnavailable -> FishAudioVoiceErrorKind.ServiceUnavailable
            FishAudioErrorKind.Network -> FishAudioVoiceErrorKind.Network
            FishAudioErrorKind.Unknown -> FishAudioVoiceErrorKind.Unknown
        }
    }
    return if (error is IOException) FishAudioVoiceErrorKind.Network else FishAudioVoiceErrorKind.Unknown
}

/** 合并 Fish 音色画像：强制保留 `voiceGender`/`ageBand`/`timbreTags`/`narratorScore` 与 `sampleAudioUrl`。 */
internal fun mergeFishAudioTraitsJson(
    descriptor: CloudTtsVoiceDescriptor,
    existingTraitsJson: String = "",
): String {
    val existing = runCatching {
        GSON.fromJson(existingTraitsJson, CloudTtsVoiceConfig::class.java)
    }.getOrNull()
    val parsed = runCatching {
        GSON.fromJson(descriptor.traitsJson, CloudTtsVoiceConfig::class.java)
    }.getOrNull() ?: CloudTtsVoiceConfig()
    val portraitGender = parsed.voiceGender.takeIf { it.isNotBlank() && it != "unknown" }
        ?: descriptor.gender.takeIf(String::isNotBlank)
        ?: existing?.voiceGender?.takeIf { it.isNotBlank() }
        ?: "unknown"
    val portraitAge = parsed.ageBand.takeIf { it.isNotBlank() && it != "unknown" }
        ?: existing?.ageBand?.takeIf { it.isNotBlank() }
        ?: "unknown"
    val portraitTags = parsed.timbreTags.ifEmpty { existing?.timbreTags.orEmpty() }
    val narratorScore = parsed.narratorScore.takeIf { it > 0 } ?: (existing?.narratorScore ?: 0)
    val sample = parsed.sampleAudioUrl?.takeIf(String::isNotBlank)
        ?: descriptor.sampleAudioUrl?.takeIf(String::isNotBlank)
        ?: existing?.sampleAudioUrl?.takeIf(String::isNotBlank)
    val base = existing ?: parsed
    return GSON.toJson(
        base.copy(
            voiceGender = portraitGender,
            ageBand = portraitAge,
            timbreTags = portraitTags,
            narratorScore = narratorScore,
            sampleAudioUrl = sample,
        )
    )
}

/** 把在线音色描述映射为选择器行数据；手动输入与搜索结果共用。 */
internal fun CloudTtsVoiceDescriptor.toFishAudioVoiceItem(
    fromMine: Boolean = false,
): FishAudioVoiceItemUi {
    val config = runCatching {
        GSON.fromJson(traitsJson, CloudTtsVoiceConfig::class.java)
    }.getOrNull()
    val resolvedGender = config?.voiceGender?.takeIf { it.isNotBlank() && it != "unknown" }
        ?: gender.takeIf { it.isNotBlank() && it != "unknown" }
        ?: "unknown"
    val ageBand = config?.ageBand?.takeIf { it.isNotBlank() && it != "unknown" } ?: "unknown"
    val tags = FishAudioVoiceFeatureParser
        .filterTimbreTags(config?.timbreTags.orEmpty())
        .toImmutableList()
    val narratorScore = config?.narratorScore ?: 0
    val sample = sampleAudioUrl?.takeIf { it.isNotBlank() }
        ?: config?.sampleAudioUrl?.takeIf { it.isNotBlank() }
    return FishAudioVoiceItemUi(
        id = id,
        displayName = displayName.ifBlank { id },
        voiceGender = resolvedGender,
        ageBand = ageBand,
        timbreTags = tags,
        narratorScore = narratorScore,
        sampleAudioUrl = sample,
        fromMine = fromMine,
        descriptor = this,
    )
}

/** 手动输入 32 位音色 ID：非法返回 null；合法直接构造可入池/锁定的行数据。 */
internal fun buildManualFishAudioVoiceItem(
    rawId: String,
    displayName: String,
): FishAudioVoiceItemUi? {
    if (!FishAudioCloudTtsProvider.isValidManualVoiceId(rawId)) return null
    val descriptor = FishAudioCloudTtsProvider.buildManualVoiceDescriptor(rawId, displayName)
    return descriptor.toFishAudioVoiceItem()
}

/** 从在线音色描述构造落库音色（云 TTS 加入音色库与角色配音锁定共用）。 */
internal fun buildFishAudioReadAloudVoice(
    engineId: String,
    descriptor: CloudTtsVoiceDescriptor,
    existing: ReadAloudVoice? = null,
    now: Long = System.currentTimeMillis(),
): ReadAloudVoice = ReadAloudVoice(
    id = SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, engineId, descriptor.id),
    engineType = ReadAloudVoice.ENGINE_CLOUD,
    engineId = engineId,
    speakerId = descriptor.id,
    displayName = descriptor.displayName.ifBlank { descriptor.id },
    traitsJson = mergeFishAudioTraitsJson(descriptor, existing?.traitsJson.orEmpty()),
    emotionCatalogJson = descriptor.styles.takeIf { it.isNotEmpty() }
        ?.let(GSON::toJson)
        ?: existing?.emotionCatalogJson
        ?: "[]",
    managedBy = ReadAloudVoice.MANAGED_BY_USER,
    enabled = true,
    available = true,
    excluded = false,
    createdAt = existing?.createdAt ?: now,
    revision = (existing?.revision ?: 0L) + 1L,
    updatedAt = now,
)

/**
 * 在线音色浏览器状态托管者：搜索防抖、请求代际取消、分页加载与试听播放全部在这里。
 *
 * - 搜索/分页在 IO 调度器执行（[searchVoices] 由非 UI 渲染路径注入，测试可替换为假实现）；
 * - 400/401/402/403/429/5xx 与网络错映射为可操作错误类别；
 * - 试听 `play`/`stop`/`release` 统一在 [mainDispatcher] 上串行调用。
 */
internal class FishAudioVoiceBrowserController(
    private val scope: CoroutineScope,
    private val preview: FishAudioPreviewPlayer,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val debounceMs: Long = 300L,
    private val pageSize: Int = FishAudioVoiceSearch.DEFAULT_PAGE_SIZE,
    private val maxVoiceOffset: Int = FishAudioVoiceSearch.MAX_VOICE_OFFSET,
    private val searchVoices: suspend (CloudTtsEngine, FishAudioVoiceQuery) -> FishAudioVoicePage,
) {
    private val _state = MutableStateFlow(FishAudioVoiceBrowserUi())
    val state: StateFlow<FishAudioVoiceBrowserUi> = _state.asStateFlow()

    private val previewScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var searchJob: Job? = null
    private var loadMoreJob: Job? = null
    private var searchGeneration = 0L
    private var engine: CloudTtsEngine? = null
    private var activePreviewId: String? = null

    init {
        preview.onStarted = {
            val id = activePreviewId
            if (id != null && _state.value.previewVoiceId == id) {
                _state.update { it.copy(previewState = FishAudioPreviewState.Playing) }
            }
        }
        preview.onCompleted = { finishPreviewIfActive() }
        preview.onError = { finishPreviewIfActive() }
    }

    fun open(
        engine: CloudTtsEngine?,
        mode: FishAudioVoiceBrowserMode,
        addedVoiceIds: Set<String> = emptySet(),
    ) {
        cancelSearches()
        stopPreviewInternal()
        this.engine = engine
        _state.value = FishAudioVoiceBrowserUi(
            visible = true,
            mode = mode,
            addedVoiceIds = addedVoiceIds.toImmutableSet(),
        )
        runSearch(debounce = false, clearNow = true)
    }

    fun dismiss() {
        cancelSearches()
        stopPreviewInternal()
        _state.update {
            it.copy(
                visible = false,
                loading = false,
                loadingMore = false,
                previewVoiceId = null,
                previewState = FishAudioPreviewState.Idle,
            )
        }
    }

    fun release() {
        cancelSearches()
        stopPreviewInternal()
        previewScope.launch {
            preview.stop()
            preview.release()
        }
    }

    fun onIntent(intent: FishAudioVoiceBrowserIntent) {
        when (intent) {
            is FishAudioVoiceBrowserIntent.QueryChanged -> queryChanged(intent.query)
            is FishAudioVoiceBrowserIntent.SelectFilter -> selectFilter(intent.filter)
            FishAudioVoiceBrowserIntent.ClearFilters -> clearFilters()
            FishAudioVoiceBrowserIntent.Retry -> retry()
            FishAudioVoiceBrowserIntent.LoadMore -> loadMore()
            is FishAudioVoiceBrowserIntent.TogglePreview -> togglePreview(intent.voiceId)
        }
    }

    fun updateAddedVoiceIds(ids: Set<String>) {
        _state.update { it.copy(addedVoiceIds = ids.toImmutableSet()) }
    }

    private fun queryChanged(query: String) {
        val current = _state.value
        if (!current.visible || current.query == query) return
        _state.update { it.copy(query = query) }
        runSearch(debounce = true, clearNow = false)
    }

    private fun selectFilter(filter: FishAudioVoiceFilter) {
        val current = _state.value
        if (!current.visible || current.filter == filter) return
        _state.update { it.copy(filter = filter) }
        runSearch(debounce = false, clearNow = true)
    }

    private fun clearFilters() {
        if (!_state.value.visible) return
        _state.update {
            it.copy(query = "", filter = FishAudioVoiceFilter.ChinesePopular)
        }
        runSearch(debounce = false, clearNow = true)
    }

    private fun retry() {
        val current = _state.value
        if (current.items.isNotEmpty() && current.hasMore && current.error != null) {
            loadMore()
            return
        }
        runSearch(debounce = false, clearNow = true)
    }

    private fun loadMore() {
        val current = _state.value
        if (!current.visible || current.loading || current.loadingMore || !current.hasMore) return
        val engine = searchEngine()
        val nextPage = current.pageNumber + 1
        if ((nextPage.toLong() - 1L) * pageSize.toLong() >= maxVoiceOffset.toLong()) {
            _state.update { it.copy(hasMore = false) }
            return
        }
        val generation = searchGeneration
        val filter = current.filter
        val keyword = current.query
        loadMoreJob?.cancel()
        loadMoreJob = scope.launch {
            _state.update { it.copy(loadingMore = true, error = null) }
            val query = fishAudioQueryFor(filter, keyword, nextPage, pageSize)
            try {
                val page = withContext(ioDispatcher) { searchVoices(engine, query) }
                if (generation != searchGeneration) return@launch
                val hasMore = page.hasMore &&
                    page.pageNumber.toLong() * page.pageSize.toLong() < maxVoiceOffset.toLong()
                _state.update { latest ->
                    if (generation != searchGeneration) return@update latest
                    val existing = latest.items.mapTo(HashSet()) { it.id }
                    val appended = page.voices
                        .filter { it.id !in existing }
                        .map { it.toFishAudioVoiceItem() }
                    latest.copy(
                        loadingMore = false,
                        items = (latest.items + appended).toImmutableList(),
                        hasMore = hasMore,
                        pageNumber = page.pageNumber,
                        error = null,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (generation == searchGeneration) {
                    _state.update {
                        it.copy(
                            loadingMore = false,
                            error = FishAudioVoiceError(
                                kind = fishAudioVoiceErrorKindOf(error),
                                fromPublicCatalog = true,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun searchEngine(): CloudTtsEngine = engine ?: CloudTtsEngine(
        id = "fish-public-model",
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = CloudTtsFishAudio.PUBLIC_MODEL_BASE_URL,
    )

    private fun runSearch(debounce: Boolean, clearNow: Boolean) {
        searchJob?.cancel()
        loadMoreJob?.cancel()
        val generation = ++searchGeneration
        val snapshot = _state.value
        val engine = searchEngine()
        if (clearNow) {
            stopPreviewInternal()
            _state.update {
                it.copy(
                    loading = true,
                    loadingMore = false,
                    items = persistentListOf(),
                    hasMore = false,
                    pageNumber = 0,
                    error = null,
                )
            }
        }
        searchJob = scope.launch {
            if (debounce) delay(debounceMs)
            if (generation != searchGeneration) return@launch
            if (!clearNow) {
                stopPreviewInternal()
                _state.update {
                    it.copy(
                        loading = true,
                        loadingMore = false,
                        items = persistentListOf(),
                        hasMore = false,
                        pageNumber = 0,
                        error = null,
                    )
                }
            }
            val query = fishAudioQueryFor(snapshot.filter, snapshot.query, 1, pageSize)
            try {
                val page = withContext(ioDispatcher) { searchVoices(engine, query) }
                if (generation != searchGeneration) return@launch
                val items = page.voices
                    .map { it.toFishAudioVoiceItem() }
                    .toImmutableList()
                val hasMore = page.hasMore &&
                    page.pageNumber.toLong() * page.pageSize.toLong() < maxVoiceOffset.toLong()
                _state.update { latest ->
                    if (generation != searchGeneration) return@update latest
                    latest.copy(
                        loading = false,
                        loadingMore = false,
                        items = items,
                        hasMore = hasMore,
                        pageNumber = page.pageNumber,
                        error = null,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (generation == searchGeneration) {
                    stopPreviewInternal()
                    _state.update {
                        it.copy(
                            loading = false,
                            loadingMore = false,
                            items = persistentListOf(),
                            hasMore = false,
                            pageNumber = 0,
                            error = FishAudioVoiceError(
                                kind = fishAudioVoiceErrorKindOf(error),
                                fromPublicCatalog = true,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun togglePreview(voiceId: String) {
        val current = _state.value
        val item = current.items.firstOrNull { it.id == voiceId } ?: return
        val url = item.sampleAudioUrl?.takeIf(String::isNotBlank) ?: return
        if (current.previewVoiceId == voiceId && current.previewState != FishAudioPreviewState.Idle) {
            activePreviewId = null
            _state.update {
                it.copy(previewVoiceId = null, previewState = FishAudioPreviewState.Idle)
            }
            previewScope.launch { preview.stop() }
            return
        }
        activePreviewId = voiceId
        _state.update {
            it.copy(previewVoiceId = voiceId, previewState = FishAudioPreviewState.Loading)
        }
        previewScope.launch {
            preview.stop()
            preview.play(url)
        }
    }

    private fun finishPreviewIfActive() {
        activePreviewId = null
        _state.update {
            if (it.previewVoiceId != null || it.previewState != FishAudioPreviewState.Idle) {
                it.copy(previewVoiceId = null, previewState = FishAudioPreviewState.Idle)
            } else {
                it
            }
        }
    }

    private fun stopPreviewInternal() {
        activePreviewId = null
        previewScope.launch { preview.stop() }
    }

    private fun cancelSearches() {
        searchJob?.cancel()
        loadMoreJob?.cancel()
        searchGeneration++
    }

}

@Composable
internal fun rememberFishAudioVoiceBrowserController(
    scope: CoroutineScope,
    searchVoices: suspend (CloudTtsEngine, FishAudioVoiceQuery) -> FishAudioVoicePage,
): FishAudioVoiceBrowserController {
    val context = LocalContext.current
    val controller = remember(scope, searchVoices) {
        FishAudioVoiceBrowserController(
            scope = scope,
            preview = AndroidFishAudioPreviewPlayer(
                PreviewAudioPlayer(File(context.applicationContext.cacheDir, "fish_audio_preview"))
            ),
            searchVoices = searchVoices,
        )
    }
    DisposableEffect(controller) { onDispose { controller.release() } }
    return controller
}

@Composable
fun FishAudioVoiceBrowserSheet(
    state: FishAudioVoiceBrowserUi,
    onDismiss: () -> Unit,
    onIntent: (FishAudioVoiceBrowserIntent) -> Unit,
    onPrimaryAction: (FishAudioVoiceItemUi) -> Unit,
    onConfigure: () -> Unit = onDismiss,
    onSwitchToFreeModel: (() -> Unit)? = null,
) {
    AppModalBottomSheet(
        data = state.takeIf { it.visible },
        onDismissRequest = onDismiss,
        title = null,
        animateContentSize = false,
    ) { browser ->
        FishAudioVoiceBrowserContent(
            state = browser,
            onIntent = onIntent,
            onPrimaryAction = onPrimaryAction,
            onConfigure = onConfigure,
            onClose = onDismiss,
            onSwitchToFreeModel = onSwitchToFreeModel,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun FishAudioVoiceBrowserContent(
    state: FishAudioVoiceBrowserUi,
    onIntent: (FishAudioVoiceBrowserIntent) -> Unit,
    onPrimaryAction: (FishAudioVoiceItemUi) -> Unit,
    onConfigure: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onSwitchToFreeModel: (() -> Unit)? = null,
) {
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val sheetHeight = (screenHeight * 0.85f).coerceAtLeast(420.dp)
    val secondary = LegadoTheme.colorScheme.onSurfaceVariant
    var manualExpanded by remember { mutableStateOf(false) }
    var manualVoiceId by remember { mutableStateOf("") }
    var manualVoiceName by remember { mutableStateOf("") }
    var manualVoiceIdInvalid by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .heightIn(min = 360.dp)
            .height(sheetHeight)
            .padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                AppText(
                    text = stringResource(R.string.fish_tts_browser_title),
                    style = LegadoTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                AppText(
                    text = stringResource(R.string.fish_tts_browser_subtitle),
                    modifier = Modifier.padding(top = 2.dp),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = secondary,
                )
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(48.dp),
            ) {
                AppIcon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.fish_tts_close),
                    tint = LegadoTheme.colorScheme.onSurface,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        SearchBar(
            query = state.query,
            onQueryChange = { onIntent(FishAudioVoiceBrowserIntent.QueryChanged(it)) },
            placeholder = stringResource(R.string.fish_tts_search_placeholder),
            autoFocus = false,
            onClear = { onIntent(FishAudioVoiceBrowserIntent.QueryChanged("")) },
            clearDescription = stringResource(R.string.fish_tts_browser_clear_filters),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val selectedLabel = stringResource(R.string.fish_tts_filter_selected)
            val unselectedLabel = stringResource(R.string.fish_tts_filter_unselected)
            FishAudioVoiceFilter.entries.forEach { filter ->
                ToggleChip(
                    label = fishFilterLabel(filter),
                    selected = state.filter == filter,
                    onToggle = { onIntent(FishAudioVoiceBrowserIntent.SelectFilter(filter)) },
                    modifier = Modifier.minimumInteractiveComponentSize(),
                    checkedContentDescription = selectedLabel,
                    uncheckedContentDescription = unselectedLabel,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MediumTonalButton(
                onClick = {
                    manualExpanded = !manualExpanded
                    manualVoiceIdInvalid = false
                },
                text = stringResource(R.string.fish_tts_manual_voice_entry),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .testTag("fish_manual_voice_toggle"),
            )
        }
        if (manualExpanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(LegadoTheme.colorScheme.surfaceContainerHigh)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppTextField(
                    value = manualVoiceId,
                    onValueChange = { raw ->
                        manualVoiceId = raw
                        manualVoiceIdInvalid = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fish_manual_voice_id_field"),
                    label = stringResource(R.string.fish_tts_manual_voice_id_label),
                    placeholderText = stringResource(R.string.fish_tts_manual_voice_id_placeholder),
                    singleLine = true,
                )
                AppTextField(
                    value = manualVoiceName,
                    onValueChange = { manualVoiceName = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fish_manual_voice_name_field"),
                    label = stringResource(R.string.fish_tts_manual_voice_name_label),
                    singleLine = true,
                )
                if (manualVoiceIdInvalid) {
                    AppText(
                        text = stringResource(R.string.fish_tts_manual_voice_id_invalid),
                        style = LegadoTheme.typography.labelSmall,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = secondary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MediumTonalButton(
                        onClick = {
                            manualExpanded = false
                            manualVoiceId = ""
                            manualVoiceName = ""
                            manualVoiceIdInvalid = false
                        },
                        text = stringResource(R.string.fish_tts_manual_voice_cancel),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .heightIn(min = 48.dp)
                            .testTag("fish_manual_voice_cancel"),
                    )
                    FishAudioFilledButton(
                        onClick = {
                            val item = buildManualFishAudioVoiceItem(manualVoiceId, manualVoiceName)
                            if (item == null) {
                                manualVoiceIdInvalid = true
                            } else {
                                manualVoiceIdInvalid = false
                                manualExpanded = false
                                manualVoiceId = ""
                                manualVoiceName = ""
                                onPrimaryAction(item)
                            }
                        },
                        text = stringResource(
                            when (state.mode) {
                                FishAudioVoiceBrowserMode.AddToPool ->
                                    R.string.fish_tts_voice_add_to_pool
                                FishAudioVoiceBrowserMode.SelectAndLock ->
                                    R.string.fish_tts_voice_select_and_lock
                            }
                        ),
                        modifier = Modifier.testTag("fish_manual_voice_confirm"),
                    )
                }
            }
        }
        HorizontalDivider(
            color = LegadoTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        val error = state.error
        when {
            state.loading && state.items.isEmpty() -> FishAudioBrowserSkeleton()
            error != null && state.items.isEmpty() -> FishAudioBrowserErrorState(
                error = error,
                onRetry = { onIntent(FishAudioVoiceBrowserIntent.Retry) },
                onConfigure = onConfigure,
                onSwitchToFreeModel = onSwitchToFreeModel,
            )
            state.items.isEmpty() -> FishAudioBrowserEmptyState(
                onClear = { onIntent(FishAudioVoiceBrowserIntent.ClearFilters) },
            )
            else -> LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                state.error?.let { error ->
                    item(key = "inline_error") {
                        FishAudioBrowserInlineError(
                            error = error,
                            onRetry = { onIntent(FishAudioVoiceBrowserIntent.Retry) },
                            onConfigure = onConfigure,
                            onSwitchToFreeModel = onSwitchToFreeModel,
                        )
                    }
                }
                itemsIndexed(
                    items = state.items,
                    key = { _, item -> item.id },
                ) { index, item ->
                    if (index > 0) {
                        HorizontalDivider(
                            color = LegadoTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                    }
                    FishAudioVoiceRow(
                        item = item,
                        mode = state.mode,
                        added = item.id in state.addedVoiceIds,
                        previewState = if (state.previewVoiceId == item.id) {
                            state.previewState
                        } else {
                            FishAudioPreviewState.Idle
                        },
                        onTogglePreview = {
                            onIntent(FishAudioVoiceBrowserIntent.TogglePreview(item.id))
                        },
                        onPrimaryAction = { onPrimaryAction(item) },
                    )
                }
                if (state.hasMore) {
                    item(key = "load_more") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (state.loadingMore) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    AppText(
                                        text = stringResource(R.string.fish_tts_browser_loading_more),
                                        style = LegadoTheme.typography.labelSmall,
                                        fontSize = 12.sp,
                                        color = secondary,
                                    )
                                }
                            } else {
                                MediumTonalButton(
                                    onClick = { onIntent(FishAudioVoiceBrowserIntent.LoadMore) },
                                    text = stringResource(R.string.fish_tts_browser_load_more),
                                    modifier = Modifier.minimumInteractiveComponentSize(),
                                )
                            }
                        }
                    }
                }
                item(key = "footer_note") {
                    AppText(
                        text = stringResource(R.string.fish_tts_browser_footer_note),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        style = LegadoTheme.typography.labelSmall,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = secondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun fishFilterLabel(filter: FishAudioVoiceFilter): String = when (filter) {
    FishAudioVoiceFilter.ChinesePopular -> stringResource(R.string.fish_tts_filter_chinese_popular)
    FishAudioVoiceFilter.Role -> stringResource(R.string.fish_tts_filter_role)
    FishAudioVoiceFilter.Narrator -> stringResource(R.string.fish_tts_filter_narrator)
    FishAudioVoiceFilter.Male -> stringResource(R.string.fish_tts_filter_male)
    FishAudioVoiceFilter.Female -> stringResource(R.string.fish_tts_filter_female)
}

@Composable
private fun FishAudioBrowserSkeleton() {
    val loading = stringResource(R.string.fish_tts_browser_loading)
    val placeholder = LegadoTheme.colorScheme.surfaceContainerHigh
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clearAndSetSemantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        repeat(4) { index ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(if (index % 2 == 0) 0.55f else 0.45f)
                            .height(14.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(placeholder),
                    )
                    Box(
                        Modifier
                            .fillMaxWidth(0.7f)
                            .height(12.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(placeholder),
                    )
                    Box(
                        Modifier
                            .fillMaxWidth(if (index % 2 == 0) 0.4f else 0.5f)
                            .height(10.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(placeholder),
                    )
                }
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(placeholder),
                )
                Box(
                    Modifier
                        .height(36.dp)
                        .fillMaxWidth(0.22f)
                        .clip(RoundedCornerShape(50))
                        .background(placeholder),
                )
            }
        }
    }
}

@Composable
private fun FishAudioBrowserEmptyState(onClear: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppText(
            text = stringResource(R.string.fish_tts_browser_empty),
            style = LegadoTheme.typography.bodyMedium,
            color = LegadoTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        MediumTonalButton(
            onClick = onClear,
            text = stringResource(R.string.fish_tts_browser_clear_filters),
            modifier = Modifier.minimumInteractiveComponentSize(),
        )
    }
}

@Composable
private fun FishAudioBrowserErrorState(
    error: FishAudioVoiceError,
    onRetry: () -> Unit,
    onConfigure: () -> Unit,
    onSwitchToFreeModel: (() -> Unit)?,
) {
    val secondary = LegadoTheme.colorScheme.onSurfaceVariant
    val switchFree = onSwitchToFreeModel
    val needsConfig = error.kind == FishAudioVoiceErrorKind.NotConfigured ||
        fishAudioVoiceErrorIsGatewayAuth(error)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(
            imageVector = Icons.Default.Warning,
            contentDescription = null,
            tint = LegadoTheme.colorScheme.error,
            modifier = Modifier.size(32.dp),
        )
        AppText(
            text = stringResource(R.string.fish_tts_browser_error_title),
            style = LegadoTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        AppText(
            text = fishAudioErrorMessage(error),
            style = LegadoTheme.typography.bodyMedium,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = secondary,
            textAlign = TextAlign.Center,
        )
        when {
            error.kind == FishAudioVoiceErrorKind.InsufficientBalance && switchFree != null ->
                FishAudioFilledButton(
                    onClick = switchFree,
                    text = stringResource(R.string.fish_tts_browser_switch_free),
                )
            needsConfig -> FishAudioFilledButton(
                onClick = onConfigure,
                text = stringResource(R.string.fish_tts_browser_configure),
            )
            else -> MediumTonalButton(
                onClick = onRetry,
                text = stringResource(R.string.fish_tts_browser_retry),
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
    }
}

@Composable
private fun FishAudioBrowserInlineError(
    error: FishAudioVoiceError,
    onRetry: () -> Unit,
    onConfigure: () -> Unit,
    onSwitchToFreeModel: (() -> Unit)?,
) {
    val secondary = LegadoTheme.colorScheme.onSurfaceVariant
    val switchFree = onSwitchToFreeModel
    val needsConfig = error.kind == FishAudioVoiceErrorKind.NotConfigured ||
        fishAudioVoiceErrorIsGatewayAuth(error)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppText(
            text = fishAudioErrorMessage(error),
            modifier = Modifier.weight(1f),
            style = LegadoTheme.typography.labelSmall,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = secondary,
        )
        when {
            error.kind == FishAudioVoiceErrorKind.InsufficientBalance && switchFree != null ->
                FishAudioFilledButton(
                    onClick = switchFree,
                    text = stringResource(R.string.fish_tts_browser_switch_free),
                )
            needsConfig -> MediumTonalButton(
                onClick = onConfigure,
                text = stringResource(R.string.fish_tts_browser_configure),
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
            else -> MediumTonalButton(
                onClick = onRetry,
                text = stringResource(R.string.fish_tts_browser_retry),
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
    }
}

@Composable
private fun FishAudioVoiceRow(
    item: FishAudioVoiceItemUi,
    mode: FishAudioVoiceBrowserMode,
    added: Boolean,
    previewState: FishAudioPreviewState,
    onTogglePreview: () -> Unit,
    onPrimaryAction: () -> Unit,
) {
    val secondary = LegadoTheme.colorScheme.onSurfaceVariant
    val persona = fishVoicePersonaLine(item)
    val sourceLabel = stringResource(
        if (item.fromMine) R.string.fish_tts_source_mine else R.string.fish_tts_source_online
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            AppText(
                text = item.displayName,
                style = LegadoTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (persona.isNotBlank()) {
                AppText(
                    text = persona,
                    modifier = Modifier.padding(top = 4.dp),
                    style = LegadoTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = secondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AppText(
                text = sourceLabel,
                modifier = Modifier.padding(top = 2.dp),
                style = LegadoTheme.typography.labelSmall,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FishAudioPreviewButton(
                previewState = previewState,
                enabled = !item.sampleAudioUrl.isNullOrBlank(),
                onClick = onTogglePreview,
            )
            FishAudioRowPrimaryButton(
                mode = mode,
                added = added,
                onClick = onPrimaryAction,
            )
        }
    }
}

@Composable
private fun FishAudioPreviewButton(
    previewState: FishAudioPreviewState,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    if (!enabled) {
        // 无官方样本：保留 48dp 圆形禁用态占位，避免行尾出现空白洞。
        val unavailable = stringResource(R.string.fish_tts_preview_unavailable)
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(LegadoTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            IconButton(
                onClick = {},
                enabled = false,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(48.dp),
            ) {
                AppIcon(
                    imageVector = Icons.AutoMirrored.Rounded.VolumeOff,
                    contentDescription = unavailable,
                    tint = LegadoTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        return
    }
    val description = when {
        previewState == FishAudioPreviewState.Playing -> stringResource(R.string.fish_tts_preview_pause)
        previewState == FishAudioPreviewState.Loading -> stringResource(R.string.fish_tts_preview_loading)
        else -> stringResource(R.string.fish_tts_preview_play)
    }
    val playing = previewState == FishAudioPreviewState.Playing
    val container = if (playing) {
        LegadoTheme.colorScheme.primary
    } else {
        LegadoTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (playing) {
        LegadoTheme.colorScheme.onPrimary
    } else {
        LegadoTheme.colorScheme.onSurface
    }
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .size(48.dp)
            .clip(CircleShape)
            .background(container)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        when (previewState) {
            FishAudioPreviewState.Loading -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = contentColor,
                )
            }
            FishAudioPreviewState.Playing -> AppIcon(
                imageVector = Icons.Default.Pause,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(22.dp),
            )
            FishAudioPreviewState.Idle -> AppIcon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun FishAudioRowPrimaryButton(
    mode: FishAudioVoiceBrowserMode,
    added: Boolean,
    onClick: () -> Unit,
) {
    when (mode) {
        FishAudioVoiceBrowserMode.AddToPool -> {
            if (added) {
                MediumTonalButton(
                    onClick = null,
                    selected = true,
                    text = stringResource(R.string.fish_tts_voice_added),
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            } else {
                MediumOutlinedButton(
                    onClick = onClick,
                    text = stringResource(R.string.fish_tts_voice_add_to_pool),
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        FishAudioVoiceBrowserMode.SelectAndLock -> {
            FishAudioFilledButton(
                onClick = onClick,
                text = stringResource(R.string.fish_tts_voice_select_and_lock),
            )
        }
    }
}

@Composable
private fun fishVoicePersonaLine(item: FishAudioVoiceItemUi): String {
    val parts = buildList {
        when (item.voiceGender) {
            "male" -> add(stringResource(R.string.fish_tts_gender_male))
            "female" -> add(stringResource(R.string.fish_tts_gender_female))
            "neutral" -> add(stringResource(R.string.fish_tts_gender_neutral))
        }
        when (item.ageBand) {
            "child" -> add(stringResource(R.string.fish_tts_age_child))
            "youth" -> add(stringResource(R.string.fish_tts_age_youth))
            "middle" -> add(stringResource(R.string.fish_tts_age_middle))
            "elder" -> add(stringResource(R.string.fish_tts_age_elder))
        }
        FishAudioVoiceFeatureParser.filterTimbreTags(item.timbreTags).take(2).forEach { add(it) }
        if (item.narratorScore >= FISH_NARRATOR_APPLICABLE_SCORE) {
            add(stringResource(R.string.fish_tts_narrator_applicable))
        }
    }
    return parts.distinct().joinToString(" · ")
}

/** 真实网关鉴权错误：只有非匿名目录来源的 401/403 才引导检查配置。 */
internal fun fishAudioVoiceErrorIsGatewayAuth(error: FishAudioVoiceError): Boolean =
    !error.fromPublicCatalog && (
        error.kind == FishAudioVoiceErrorKind.InvalidApiKey ||
            error.kind == FishAudioVoiceErrorKind.PermissionDenied
        )

@Composable
private fun fishAudioErrorMessage(error: FishAudioVoiceError): String = when {
    // 匿名公共 /model 目录 401/403 与用户网关 API Key 无关：只提示服务不可用 + 手动音色 ID。
    error.fromPublicCatalog && (
        error.kind == FishAudioVoiceErrorKind.InvalidApiKey ||
            error.kind == FishAudioVoiceErrorKind.PermissionDenied
        ) -> stringResource(R.string.fish_tts_error_unavailable) + " " +
        stringResource(R.string.fish_tts_manual_voice_id_placeholder)
    else -> stringResource(fishAudioErrorMessageRes(error.kind))
}

internal fun fishAudioErrorMessageRes(kind: FishAudioVoiceErrorKind): Int = when (kind) {
    FishAudioVoiceErrorKind.NotConfigured -> R.string.fish_tts_error_not_configured
    FishAudioVoiceErrorKind.InvalidApiKey -> R.string.fish_tts_error_invalid_key
    FishAudioVoiceErrorKind.InsufficientBalance -> R.string.fish_tts_error_insufficient_balance
    FishAudioVoiceErrorKind.PermissionDenied -> R.string.fish_tts_error_permission_denied
    FishAudioVoiceErrorKind.RateLimited -> R.string.fish_tts_error_rate_limited
    FishAudioVoiceErrorKind.ServiceUnavailable -> R.string.fish_tts_error_unavailable
    FishAudioVoiceErrorKind.Network -> R.string.fish_tts_error_network
    FishAudioVoiceErrorKind.BadRequest -> R.string.fish_tts_error_bad_request
    FishAudioVoiceErrorKind.Unknown -> R.string.fish_tts_error_unknown
}

/** 主色胶囊按钮：跨主题引擎统一填充态（库内无 FilledButton 组件，按项目主题 Token 直接实现）。 */
@Composable
internal fun FishAudioFilledButton(
    onClick: () -> Unit,
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val colors = LegadoTheme.colorScheme
    val container = if (enabled) colors.primary else colors.surfaceContainerHigh
    val contentColor = if (enabled) colors.onPrimary else colors.onSurfaceVariant
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .height(48.dp)
            .clip(RoundedCornerShape(50))
            .background(container)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (icon != null) {
                AppIcon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(18.dp),
                )
            }
            AppText(
                text = text,
                style = LegadoTheme.typography.labelLarge,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val FISH_NARRATOR_APPLICABLE_SCORE = 70

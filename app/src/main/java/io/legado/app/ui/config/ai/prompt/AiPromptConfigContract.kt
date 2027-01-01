package io.legado.app.ui.config.ai.prompt

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.AiPromptTemplate
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.AiGenerationConstants
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

@Stable
data class AiPromptTaskItem(
    val taskType: String,
    val nameResId: Int,
    val descResId: Int,
    val defaultPrompt: String,
    val currentPrompt: String,
    /** ANALYZE_SPEECH 的任务级推理档位（storageValue）；其他任务默认 AUTO。 */
    val reasoningLevel: String = "auto"
)

@Stable
data class AiPromptConfigUiState(
    val loading: Boolean = true,
    val items: ImmutableList<AiPromptTaskItem> = persistentListOf(),
    val activeDialog: AiPromptConfigDialog? = null
)

@Stable
sealed interface AiPromptConfigDialog {
    data class EditPrompt(val taskType: String, val currentPrompt: String) : AiPromptConfigDialog
    data object RestoreAllConfirm : AiPromptConfigDialog
}

sealed interface AiPromptConfigIntent {
    data class OpenPromptDialog(val taskType: String, val currentPrompt: String) :
        AiPromptConfigIntent

    data class UpdateDialogPrompt(val prompt: String) : AiPromptConfigIntent
    data object CloseDialog : AiPromptConfigIntent
    data class SavePrompt(val taskType: String, val prompt: String) : AiPromptConfigIntent
    data class ResetPrompt(val taskType: String) : AiPromptConfigIntent
    data class SetReasoningLevel(val taskType: String, val value: String) : AiPromptConfigIntent
    data object OpenRestoreAllDialog : AiPromptConfigIntent
    data object RestoreAllDefaults : AiPromptConfigIntent
}

sealed interface AiPromptConfigEffect {
    data class ShowMessage(val message: String) : AiPromptConfigEffect
}

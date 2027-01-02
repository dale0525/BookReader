package io.legado.app.ui.book.readaloud.preview

import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterSpeechPreviewInitialLoadPolicyTest {

    @Test
    fun `rule mode never enters analyzing state`() {
        assertFalse(
            shouldAnalyzeInitialSpeechPreview(
                mode = SpeechAnalysisMode.Rule,
                hasCachedAiAnalysis = false,
            )
        )
    }

    @Test
    fun `ai mode with completed cache skips analyzing flash`() {
        assertFalse(
            shouldAnalyzeInitialSpeechPreview(
                mode = SpeechAnalysisMode.RuleWithAi,
                hasCachedAiAnalysis = true,
            )
        )
    }

    @Test
    fun `ai mode without cache analyzes on initial load`() {
        assertTrue(
            shouldAnalyzeInitialSpeechPreview(
                mode = SpeechAnalysisMode.RuleWithAi,
                hasCachedAiAnalysis = false,
            )
        )
    }
}

package io.legado.app.ui.book.readaloud.preview

import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterSpeechPreviewMergePolicyTest {

    private val voice = ReadAloudVoice(
        id = "voice-1",
        engineType = ReadAloudVoice.ENGINE_CLOUD,
        engineId = "fish",
        speakerId = "sp-1",
        displayName = "Qingsong",
    )

    private fun planItem(
        id: String,
        start: Int,
        end: Int,
        text: String,
    ) = SpeechPlanItem(
        segment = ChapterSpeechSegment(
            id = id,
            analysisId = "analysis",
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = 0,
            start = start,
            end = end,
            chapterPosition = start,
            text = text,
            roleType = SpeechRoleType.Narrator,
            source = SpeechResolutionSource.Rule,
        ),
        voice = voice,
        fallbackVoices = emptyList(),
    )

    @Test
    fun `sentence mode keeps merge groups empty`() {
        val plan = listOf(
            planItem("a", 0, 3, "你好。"),
            planItem("b", 3, 6, "世界。"),
        )
        val groups = buildPreviewMergeGroupsForMode(
            mode = ReadAloudContentSplitMode.Sentence,
            plan = plan,
            chapterText = "你好。世界。",
        )
        assertTrue(groups.isEmpty())
    }

    @Test
    fun `smart merge mode groups adjacent same speaker lines`() {
        val plan = listOf(
            planItem("a", 0, 3, "你好。"),
            planItem("b", 3, 6, "世界。"),
        )
        val groups = buildPreviewMergeGroupsForMode(
            mode = ReadAloudContentSplitMode.SmartMerge,
            plan = plan,
            chapterText = "你好。世界。",
        )
        assertEquals(1, groups.size)
        assertEquals(listOf("a", "b"), groups.first().segmentIds)
        assertEquals("你好。世界。", groups.first().text)
    }
}

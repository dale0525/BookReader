package io.legado.app.domain.model.readaloud

import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.help.readaloud.playback.speakFileKeyMaterial
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartMergeSpeechUnitsTest {

    private val narratorVoice = ReadAloudVoice(
        id = "voice-narrator",
        engineType = ReadAloudVoice.ENGINE_CLOUD,
        engineId = "engine",
        speakerId = "narrator",
        displayName = "旁白",
    )
    private val otherVoice = narratorVoice.copy(id = "voice-other", speakerId = "other")

    @Test
    fun `adjacent same speaker units merge with real chapter separator up to soft cap`() {
        val aText = "甲".repeat(125)
        val bText = "乙".repeat(124)
        val chapterText = "$aText\n$bText"
        val a = item(aText, start = 0, paragraph = 0, id = "a", chapterPosition = 0)
        val b = item(bText, start = 0, paragraph = 1, id = "b", chapterPosition = 126)

        val merged = mergeSmartSpeechUnits(listOf(a, b), chapterText = chapterText)

        assertEquals(1, merged.size)
        val only = merged.single()
        assertEquals(250, only.segment.text.length)
        assertEquals(chapterText, only.segment.text)
        assertTrue(only.segment.text.contains('\n'))
        // 合并文本是原章节文本的精确切片，chapterStart 仍为首块原坐标
        assertEquals(0, only.segment.chapterPosition)
        assertEquals(chapterText, chapterText.substring(0, only.segment.text.length))
        assertEquals(listOf("a", "b"), only.sourceSegmentIds)
        assertEquals(listOf("a", "b"), only.sourceSegments.map { it.id })
    }

    @Test
    fun `separator counts toward 250 char budget`() {
        val aText = "甲".repeat(125)
        val bText = "乙".repeat(125)
        val chapterText = "$aText\n$bText"
        val a = item(aText, start = 0, paragraph = 0, id = "a", chapterPosition = 0)
        val b = item(bText, start = 0, paragraph = 1, id = "b", chapterPosition = 126)

        val merged = mergeSmartSpeechUnits(listOf(a, b), chapterText = chapterText)

        // 125 + 1 separator + 125 = 251 > 250
        assertEquals(2, merged.size)
        assertEquals(aText, merged[0].segment.text)
        assertEquals(bText, merged[1].segment.text)
        assertEquals(0, merged[0].segment.chapterPosition)
        assertEquals(126, merged[1].segment.chapterPosition)
    }

    @Test
    fun `single unit longer than cap stands alone untruncated`() {
        val longText = "长".repeat(300)
        val nextText = "短句。"
        val chapterText = "$longText\n$nextText"
        val long = item(longText, start = 0, paragraph = 0, id = "long", chapterPosition = 0)
        val next = item(nextText, start = 0, paragraph = 1, id = "next", chapterPosition = 301)

        val merged = mergeSmartSpeechUnits(listOf(long, next), chapterText = chapterText)

        assertEquals(2, merged.size)
        assertEquals(300, merged[0].segment.text.length)
        assertEquals(300, merged[0].segment.end - merged[0].segment.start)
        assertEquals(longText, merged[0].segment.text)
        assertEquals(0, merged[0].segment.chapterPosition)
        assertEquals(301, merged[1].segment.chapterPosition)
    }

    @Test
    fun `different voice role emotion fallback or performance do not merge`() {
        val leftText = "第一句。"
        val rightText = "第二句。"
        val chapterText = "$leftText\n$rightText"
        val left = item(leftText, start = 0, paragraph = 0, id = "a", chapterPosition = 0)
        val right = item(rightText, start = 0, paragraph = 1, id = "b", chapterPosition = 5)

        fun assertSplit(name: String, l: SpeechPlanItem, r: SpeechPlanItem) {
            assertEquals(name, 2, mergeSmartSpeechUnits(listOf(l, r), chapterText = chapterText).size)
        }

        assertSplit("voice", left, right.copy(voice = otherVoice))
        assertSplit("fallback", left, right.copy(fallbackVoices = listOf(otherVoice)))
        assertSplit(
            "role",
            left,
            right.copy(segment = right.segment.copy(roleType = SpeechRoleType.Character)),
        )
        assertSplit(
            "character",
            left.copy(segment = left.segment.copy(characterId = "c1", characterName = "甲")),
            right.copy(segment = right.segment.copy(characterId = "c2", characterName = "乙")),
        )
        assertSplit(
            "character name when id null",
            left.copy(segment = left.segment.copy(characterName = "甲")),
            right.copy(segment = right.segment.copy(characterName = "乙")),
        )
        assertSplit(
            "emotion",
            left,
            right.copy(segment = right.segment.copy(emotion = "cheerful")),
        )
        assertSplit(
            "performance",
            left,
            right.copy(characterPerformance = CharacterPerformanceProfile(characterId = "c1")),
        )
        assertSplit("sound effect", left, right.copy(soundEffect = "effect.mp3"))
    }

    @Test
    fun `neutral and empty emotion are treated as same emotion`() {
        val chapterText = "第一句。\n第二句。"
        val a = item("第一句。", start = 0, paragraph = 0, id = "a", emotion = "", chapterPosition = 0)
        val b = item("第二句。", start = 0, paragraph = 1, id = "b", emotion = "neutral", chapterPosition = 5)

        assertEquals(1, mergeSmartSpeechUnits(listOf(a, b), chapterText = chapterText).size)
    }

    @Test
    fun `locked units never merge with anything including locked neighbors`() {
        val chapterText = "第一句。\n第二句。\n第三句。"
        val a = item("第一句。", start = 0, paragraph = 0, id = "a", chapterPosition = 0).let {
            it.copy(segment = it.segment.copy(userLocked = true))
        }
        val b = item("第二句。", start = 0, paragraph = 1, id = "b", chapterPosition = 5).let {
            it.copy(segment = it.segment.copy(userLocked = true))
        }
        val c = item("第三句。", start = 0, paragraph = 2, id = "c", chapterPosition = 10)

        assertEquals(3, mergeSmartSpeechUnits(listOf(a, b, c), chapterText = chapterText).size)
    }

    @Test
    fun `merged playback cue keeps chapterEnd invariant and exact chapter slice`() {
        val chapterText = "第一句。\n第二句。"
        val a = item("第一句。", start = 0, paragraph = 0, id = "a", chapterPosition = 0)
        val b = item("第二句。", start = 0, paragraph = 1, id = "b", chapterPosition = 5)

        val merged = mergeSmartSpeechUnits(listOf(a, b), chapterText = chapterText)
        val queue = ReadAloudPlaybackQueue.from(merged)

        assertEquals(1, queue.cues.size)
        val cue = queue.cues.single()
        assertEquals(cue.chapterStart + cue.text.length, cue.chapterEnd)
        assertEquals(0, cue.chapterStart)
        assertEquals(chapterText.length, cue.chapterEnd)
        assertEquals(chapterText, cue.text)
    }

    @Test
    fun `overlapping chapter positions are never merged or shifted`() {
        val a = item("第一句。", start = 0, paragraph = 0, id = "a", chapterPosition = 0)
        val b = item("第二句。", start = 0, paragraph = 0, id = "b", chapterPosition = 2)

        val merged = mergeSmartSpeechUnits(listOf(a, b), chapterText = "第一句。第二句。")

        assertEquals(2, merged.size)
        assertEquals(0, merged[0].segment.chapterPosition)
        assertEquals(2, merged[1].segment.chapterPosition)
        assertEquals("第一句。", merged[0].segment.text)
        assertEquals("第二句。", merged[1].segment.text)
    }

    @Test
    fun `missing original chapter text keeps non zero gap blocks separate but merges contiguous`() {
        val a = item("第一句。", start = 0, paragraph = 0, id = "a", chapterPosition = 0)
        val gap = item("第二句。", start = 0, paragraph = 1, id = "b", chapterPosition = 5)
        val contiguous = item("第二句。", start = 0, paragraph = 0, id = "c", chapterPosition = 4)

        assertEquals(2, mergeSmartSpeechUnits(listOf(a, gap), chapterText = null).size)
        val merged = mergeSmartSpeechUnits(listOf(a, contiguous), chapterText = null)
        assertEquals(1, merged.size)
        assertEquals("第一句。第二句。", merged.single().segment.text)
        assertEquals(listOf("a", "c"), merged.single().sourceSegmentIds)
    }

    @Test
    fun `invalid ranges or mismatched original text keep blocks separate`() {
        val chapterText = "第一句。\n第二句。"
        val valid = item("第一句。", start = 0, paragraph = 0, id = "a", chapterPosition = 0)

        val wrongText = item("错句。", start = 0, paragraph = 1, id = "b", chapterPosition = 5)
        assertEquals(
            2,
            mergeSmartSpeechUnits(listOf(valid, wrongText), chapterText = chapterText).size,
        )
        val badRange = item("第二句。", start = 0, paragraph = 1, id = "c", chapterPosition = 5)
            .copy(segment = item("第二句。", start = 0, paragraph = 1, id = "c", chapterPosition = 5)
                .segment.copy(end = 99))
        assertEquals(
            2,
            mergeSmartSpeechUnits(listOf(valid, badRange), chapterText = chapterText).size,
        )
        val outOfBounds = item("第二句。", start = 0, paragraph = 1, id = "d", chapterPosition = 100)
        assertEquals(
            2,
            mergeSmartSpeechUnits(listOf(valid, outOfBounds), chapterText = chapterText).size,
        )
    }

    @Test
    fun `smart merge and sentence modes produce distinct audio cache keys for same source`() {
        val chapterText = "第一句。\n第二句。"
        val merged = mergeSmartSpeechUnits(
            listOf(
                item("第一句。", start = 0, paragraph = 0, id = "a", chapterPosition = 0),
                item("第二句。", start = 0, paragraph = 1, id = "b", chapterPosition = 5),
            ),
            chapterText = chapterText,
        )
        val sentence = listOf(
            item("第一句。", start = 0, paragraph = 0, id = "a", chapterPosition = 0),
            item("第二句。", start = 0, paragraph = 1, id = "b", chapterPosition = 5),
        )
        val sourceKey = "cloud:voice-narrator:0:emotion"
        val mergedFile = speakFileKeyMaterial(sourceKey, speechRate = 5, content = merged.single().segment.text)
        val sentenceFile = speakFileKeyMaterial(sourceKey, speechRate = 5, content = sentence.first().segment.text)

        assertNotEquals(mergedFile, sentenceFile)
    }

    @Test
    fun `multi speaker off still builds merged narrator plan around 250 chars`() = runBlocking {
        val gateway = FakeVoiceGateway(listOf(narratorVoice))
        val build = BuildSpeechPlanUseCase(gateway)
        val segments = (0 until 8).map { index ->
            ChapterSpeechSegment(
                id = "seg-$index",
                analysisId = "analysis",
                bookUrl = "book",
                chapterIndex = 0,
                paragraphIndex = index,
                start = 0,
                end = 30,
                chapterPosition = index * 30,
                text = "句子${index}".padEnd(30, '。'),
                roleType = if (index % 2 == 0) SpeechRoleType.Character else SpeechRoleType.Narrator,
                characterId = if (index % 2 == 0) "char-$index" else null,
                characterName = if (index % 2 == 0) "角色$index" else "",
                emotion = if (index % 2 == 0) "cheerful" else "",
                source = SpeechResolutionSource.Rule,
            )
        }

        val plan = build(
            bookUrl = "book",
            segments = segments,
            preferredDefaultVoiceId = narratorVoice.id,
            useMultiSpeaker = false,
            backfillLegacyBindings = {},
        )
        val merged = mergeSmartSpeechUnits(plan)

        assertTrue(merged.size < segments.size)
        assertTrue(merged.all { it.voice?.id == narratorVoice.id })
        assertTrue(merged.all { it.segment.roleType == SpeechRoleType.Narrator })
        assertTrue(merged.all { it.segment.text.length <= SMART_SPEECH_MERGE_TARGET_MAX_CHARS })
        assertEquals(
            ReadAloudContentSplitMode.SmartMerge,
            ReadAloudContentSplitMode.fromStorage("smart_merge"),
        )
        assertFalse(merged.isEmpty())
    }

    private fun item(
        text: String,
        start: Int,
        paragraph: Int,
        id: String,
        emotion: String = "",
        chapterPosition: Int = start,
    ): SpeechPlanItem = SpeechPlanItem(
        segment = ChapterSpeechSegment(
            id = id,
            analysisId = "analysis",
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = paragraph,
            start = start,
            end = start + text.length,
            chapterPosition = chapterPosition,
            text = text,
            roleType = SpeechRoleType.Narrator,
            emotion = emotion,
            source = SpeechResolutionSource.Rule,
        ),
        voice = narratorVoice,
        fallbackVoices = emptyList(),
    )

    private class FakeVoiceGateway(private val voices: List<ReadAloudVoice>) : ReadAloudVoiceGateway {
        override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
        override suspend fun countExcludedVoices(): Int = 0
        override fun observeVoices(): Flow<List<ReadAloudVoice>> = flowOf(voices)
        override suspend fun getVoices(): List<ReadAloudVoice> = voices
        override suspend fun getEnabledVoices(): List<ReadAloudVoice> = voices
        override suspend fun getVoice(id: String): ReadAloudVoice? = voices.firstOrNull { it.id == id }
        override suspend fun upsertVoice(voice: ReadAloudVoice) = Unit
        override suspend fun deleteVoice(voice: ReadAloudVoice) = Unit
        override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> = flowOf(emptyList())
        override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> = emptyList()
        override suspend fun getBinding(
            bookUrl: String,
            subjectType: String,
            subjectId: String,
        ): BookVoiceBinding? = null
        override suspend fun upsertBinding(binding: BookVoiceBinding) = Unit
        override suspend fun deleteBinding(binding: BookVoiceBinding) = Unit
    }
}

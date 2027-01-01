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
    fun `adjacent same speaker units merge with real newline up to soft cap`() {
        val a = item("甲".repeat(125), start = 0, paragraph = 0, id = "a")
        val b = item("乙".repeat(124), start = 130, paragraph = 1, id = "b")

        val merged = mergeSmartSpeechUnits(listOf(a, b))

        assertEquals(1, merged.size)
        assertEquals(250, merged.single().segment.text.length)
        assertEquals(a.segment.text + "\n" + b.segment.text, merged.single().segment.text)
        assertTrue(merged.single().segment.text.contains('\n'))
        assertEquals(listOf("a", "b"), merged.single().sourceSegmentIds)
    }

    @Test
    fun `exceeding soft cap starts a new group`() {
        val a = item("甲".repeat(125), start = 0, paragraph = 0, id = "a")
        val b = item("乙".repeat(125), start = 130, paragraph = 1, id = "b")

        val merged = mergeSmartSpeechUnits(listOf(a, b))

        assertEquals(2, merged.size)
        assertEquals(a.segment.text, merged[0].segment.text)
        assertEquals(b.segment.text, merged[1].segment.text)
    }

    @Test
    fun `single unit longer than cap stands alone untruncated`() {
        val long = item("长".repeat(300), start = 0, paragraph = 0, id = "long")
        val next = item("短句。", start = 301, paragraph = 1, id = "next")

        val merged = mergeSmartSpeechUnits(listOf(long, next))

        assertEquals(2, merged.size)
        assertEquals(300, merged[0].segment.text.length)
        assertEquals(300, merged[0].segment.end - merged[0].segment.start)
    }

    @Test
    fun `different voice role emotion fallback or performance do not merge`() {
        val left = item("第一句。", start = 0, paragraph = 0, id = "a")
        val right = item("第二句。", start = 10, paragraph = 1, id = "b")

        fun assertSplit(name: String, l: SpeechPlanItem, r: SpeechPlanItem) {
            assertEquals(name, 2, mergeSmartSpeechUnits(listOf(l, r)).size)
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
        val a = item("第一句。", start = 0, paragraph = 0, id = "a", emotion = "")
        val b = item("第二句。", start = 10, paragraph = 1, id = "b", emotion = "neutral")

        assertEquals(1, mergeSmartSpeechUnits(listOf(a, b)).size)
    }

    @Test
    fun `locked units never merge with anything including locked neighbors`() {
        val a = item("第一句。", start = 0, paragraph = 0, id = "a").let {
            it.copy(segment = it.segment.copy(userLocked = true))
        }
        val b = item("第二句。", start = 10, paragraph = 1, id = "b").let {
            it.copy(segment = it.segment.copy(userLocked = true))
        }
        val c = item("第三句。", start = 20, paragraph = 2, id = "c")

        assertEquals(3, mergeSmartSpeechUnits(listOf(a, b, c)).size)
    }

    @Test
    fun `merged playback cue keeps chapterEnd invariant and non overlapping positions`() {
        val a = item("第一句。", start = 0, paragraph = 0, id = "a")
        val b = item("第二句。", start = 5, paragraph = 1, id = "b")

        val merged = mergeSmartSpeechUnits(listOf(a, b))
        val queue = ReadAloudPlaybackQueue.from(merged)

        assertEquals(1, queue.cues.size)
        val cue = queue.cues.single()
        assertEquals(cue.chapterStart + cue.text.length, cue.chapterEnd)
        assertEquals(0, cue.chapterStart)
        assertEquals("第一句。\n第二句。", cue.text)
    }

    @Test
    fun `overlapping chapter positions are shifted so queue does not overlap`() {
        val a = item("第一句。", start = 0, paragraph = 0, id = "a")
        val b = item("第二句。", start = 2, paragraph = 0, id = "b")

        val merged = mergeSmartSpeechUnits(listOf(a, b))
        val queue = ReadAloudPlaybackQueue.from(merged)

        assertEquals(1, queue.cues.size)
        assertEquals(0, queue.cues.single().chapterStart)
    }

    @Test
    fun `smart merge and sentence modes produce distinct audio cache keys for same source`() {
        val merged = mergeSmartSpeechUnits(
            listOf(
                item("第一句。", start = 0, paragraph = 0, id = "a"),
                item("第二句。", start = 5, paragraph = 1, id = "b"),
            ),
        )
        val sentence = listOf(
            item("第一句。", start = 0, paragraph = 0, id = "a"),
            item("第二句。", start = 5, paragraph = 1, id = "b"),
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
                start = index * 30,
                end = index * 30 + 30,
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
    ): SpeechPlanItem = SpeechPlanItem(
        segment = ChapterSpeechSegment(
            id = id,
            analysisId = "analysis",
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = paragraph,
            start = start,
            end = start + text.length,
            chapterPosition = start,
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

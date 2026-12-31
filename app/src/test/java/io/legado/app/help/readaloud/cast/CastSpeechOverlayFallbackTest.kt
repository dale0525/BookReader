package io.legado.app.help.readaloud.cast

import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CastSpeechOverlay 角色音色解析的纯 JUnit4 回归：
 * - canonical 主档 ID 与 cast ID 双口径查绑定；
 * - 绑定不可用时复用同性别闲置备用 → 书籍旁白 → 全局默认降级链，绝不串成其他角色音色；
 * - 演出档案双 ID 对齐。
 */
class CastSpeechOverlayFallbackTest {

    @Test
    fun `finds binding stored under canonical profile id when cast id differs`() {
        val bound = voice("bound", gender = "female")
        val idle = voice("idle", gender = "female")
        val otherCharacter = voice("other-character", gender = "male")
        val narrator = voice("narrator", gender = "male")
        val context = context(
            voices = listOf(bound, idle, otherCharacter, narrator),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "profile-1", bound.id),
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "other-cast", otherCharacter.id),
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narrator.id,
                ),
            ),
            narrator = narrator,
        )

        val resolution = resolveOverlayCharacterVoice(
            context = context,
            characterId = "cast-1",
            characterName = "林晓",
            profile = profile("profile-1", "林晓", "female"),
            mirrorVoiceId = "",
        )

        assertEquals(bound, resolution.characterVoice)
        assertEquals(bound, resolution.voice)
        assertNull(resolution.notice)
        assertEquals(listOf(idle, narrator), resolution.fallbackVoices)
        assertFalse(resolution.fallbackVoices.contains(otherCharacter))
    }

    @Test
    fun `keeps cast id binding compatibility when profile id binding is absent`() {
        val bound = voice("bound", gender = "female")
        val narrator = voice("narrator", gender = "male")
        val context = context(
            voices = listOf(bound, narrator),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "cast-1", bound.id),
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narrator.id,
                ),
            ),
            narrator = narrator,
        )

        val resolution = resolveOverlayCharacterVoice(
            context = context,
            characterId = "cast-1",
            characterName = "林晓",
            profile = profile("profile-1", "林晓", "female"),
            mirrorVoiceId = "",
        )

        assertEquals(bound, resolution.characterVoice)
        assertNull(resolution.notice)
    }

    @Test
    fun `unavailable binding falls back to same gender idle voice then narrator without stealing other character voice`() {
        val femaleIdle = voice("female-idle", gender = "female")
        val otherCharacterFemale = voice("other-character-female", gender = "female")
        val maleIdle = voice("male-idle", gender = "male")
        val narrator = voice("narrator", gender = "unknown")
        val context = context(
            voices = listOf(femaleIdle, otherCharacterFemale, maleIdle, narrator),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "profile-1", "missing-voice"),
                binding(
                    BookVoiceBinding.SUBJECT_CHARACTER,
                    "other-cast",
                    otherCharacterFemale.id,
                ),
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narrator.id,
                ),
            ),
            narrator = narrator,
        )

        val resolution = resolveOverlayCharacterVoice(
            context = context,
            characterId = "cast-1",
            characterName = "林晓",
            profile = profile("profile-1", "林晓", "female"),
            mirrorVoiceId = "",
        )

        assertNull(resolution.characterVoice)
        assertEquals(femaleIdle, resolution.voice)
        assertEquals(listOf(narrator), resolution.fallbackVoices)
        assertFalse(resolution.fallbackVoices.contains(otherCharacterFemale))
        assertFalse(resolution.fallbackVoices.contains(maleIdle))
        val notice = resolution.notice
        assertNotNull(notice)
        assertEquals("cast-1", notice!!.characterId)
        assertEquals("missing-voice", notice.requestedVoiceId)
        assertEquals(femaleIdle.id, notice.fallbackVoiceId)
        assertTrue(notice.reason.contains("降级链"))
    }

    @Test
    fun `no same gender idle voice falls directly to narrator`() {
        val maleIdle = voice("male-idle", gender = "male")
        val narrator = voice("narrator", gender = "unknown")
        val context = context(
            voices = listOf(maleIdle, narrator),
            bindings = listOf(
                binding(BookVoiceBinding.SUBJECT_CHARACTER, "profile-1", "missing-voice"),
                binding(
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    BookVoiceBinding.SUBJECT_NARRATOR,
                    narrator.id,
                ),
            ),
            narrator = narrator,
        )

        val resolution = resolveOverlayCharacterVoice(
            context = context,
            characterId = "cast-1",
            characterName = "林晓",
            profile = profile("profile-1", "林晓", "female"),
            mirrorVoiceId = "",
        )

        assertNull(resolution.characterVoice)
        assertEquals(narrator, resolution.voice)
        assertEquals(emptyList<ReadAloudVoice>(), resolution.fallbackVoices)
        assertEquals(narrator.id, resolution.notice?.fallbackVoiceId)
    }

    @Test
    fun `user locked segment keeps attribution role emotion source and lock flag`() {
        val lockedVoice = voice("locked-voice")
        val narrator = voice("narrator")
        val segment = ChapterSpeechSegment(
            id = "seg-locked",
            analysisId = "analysis",
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = 0,
            start = 0,
            end = 18,
            chapterPosition = 0,
            text = "“<<林晓（女声）>>你好。”",
            roleType = SpeechRoleType.Thought,
            characterId = "cast-1",
            characterName = "林晓",
            emotion = SpeechEmotion.Angry.storageValue,
            source = SpeechResolutionSource.User,
            userLocked = true,
        )
        val item = SpeechPlanItem(
            segment = segment,
            voice = lockedVoice,
            fallbackVoices = listOf(narrator),
        )

        val preserved = lockedSpeechItem(
            item = item,
            voices = mapOf(lockedVoice.id to lockedVoice, narrator.id to narrator),
            narrator = narrator,
        )

        assertEquals(segment, preserved.segment)
        assertEquals(SpeechRoleType.Thought, preserved.segment.roleType)
        assertEquals("cast-1", preserved.segment.characterId)
        assertEquals("林晓", preserved.segment.characterName)
        assertEquals(SpeechEmotion.Angry.storageValue, preserved.segment.emotion)
        assertEquals(SpeechResolutionSource.User, preserved.segment.source)
        assertTrue(preserved.segment.userLocked)
        assertEquals(lockedVoice, preserved.voice)
    }

    @Test
    fun `user locked segment keeps attribution when missing voice falls back`() {
        val missing = voice("missing-voice")
        val narrator = voice("narrator")
        val segment = ChapterSpeechSegment(
            id = "seg-locked-fallback",
            analysisId = "analysis",
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = 1,
            start = 0,
            end = 8,
            chapterPosition = 20,
            text = "<<旁白>>继续。",
            roleType = SpeechRoleType.Narrator,
            characterId = null,
            characterName = "",
            emotion = SpeechEmotion.Calm.storageValue,
            source = SpeechResolutionSource.User,
            userLocked = true,
        )
        val item = SpeechPlanItem(
            segment = segment,
            voice = missing,
            fallbackVoices = listOf(narrator),
        )

        val preserved = lockedSpeechItem(
            item = item,
            voices = mapOf(narrator.id to narrator),
            narrator = narrator,
        )

        assertEquals(segment, preserved.segment)
        assertEquals(SpeechRoleType.Narrator, preserved.segment.roleType)
        assertEquals(SpeechEmotion.Calm.storageValue, preserved.segment.emotion)
        assertEquals(SpeechResolutionSource.User, preserved.segment.source)
        assertTrue(preserved.segment.userLocked)
        assertEquals(narrator, preserved.voice)
    }

    @Test
    fun `performance profile matches either cast id or canonical profile id`() {
        assertTrue(overlayPerformanceMatches("cast-1", "cast-1", "profile-1"))
        assertTrue(overlayPerformanceMatches("profile-1", "cast-1", "profile-1"))
        assertFalse(overlayPerformanceMatches("other", "cast-1", "profile-1"))
        assertFalse(overlayPerformanceMatches(null, "cast-1", "profile-1"))
    }

    private fun context(
        voices: List<ReadAloudVoice>,
        bindings: List<BookVoiceBinding>,
        narrator: ReadAloudVoice?,
        defaultVoice: ReadAloudVoice? = null,
        usage: Map<String, Int> = emptyMap(),
    ) = OverlayCharacterVoiceContext(
        bookUrl = "book",
        bindings = bindings.associateBy { it.subjectType to it.subjectId },
        voices = voices.associateBy { it.id },
        traitsById = voices.associate { it.id to CastVoicePicker.parseTraits(it.traitsJson) },
        narrator = narrator,
        defaultVoice = defaultVoice,
        usage = usage,
    )

    private fun voice(
        id: String,
        gender: String = "unknown",
        displayName: String = id,
    ) = ReadAloudVoice(
        id = id,
        engineType = ReadAloudVoice.ENGINE_HTTP,
        engineId = "engine-1",
        speakerId = "speaker-$id",
        displayName = displayName,
        traitsJson = """{"voiceGender":"$gender"}""",
    )

    private fun profile(id: String, name: String, gender: String) = BookCharacterProfile(
        id = id,
        bookUrl = "book",
        name = name,
        voiceGender = gender,
    )

    private fun binding(subjectType: String, subjectId: String, voiceId: String) =
        BookVoiceBinding(
            bookUrl = "book",
            subjectType = subjectType,
            subjectId = subjectId,
            voiceId = voiceId,
        )
}

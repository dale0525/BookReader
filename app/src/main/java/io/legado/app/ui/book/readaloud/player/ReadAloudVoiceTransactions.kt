package io.legado.app.ui.book.readaloud.player

import io.legado.app.data.repository.BookRepository
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.ui.book.readaloud.cloudtts.buildFishAudioReadAloudVoice
import io.legado.app.utils.GSON

/**
 * 单书旁白选择的事务写入：书引擎覆盖 + 旁白绑定必须在同一个 Room 事务内完成，
 * 且事务块内只能调用同步 DAO 或不再切 Dispatchers.IO 的 suspend DAO。
 */
internal suspend fun persistBookNarratorSelectionInTransaction(
    bookRepository: BookRepository,
    voiceGateway: ReadAloudVoiceGateway,
    bookUrl: String,
    voiceId: String,
    engineValue: String,
) {
    voiceGateway.withTransaction {
        val book = bookRepository.getBookInTransaction(bookUrl)
            ?: error("book not found: $bookUrl")
        book.setTtsEngine(engineValue)
        bookRepository.updateInTransaction(book)
        upsertNarratorBinding(voiceGateway, bookUrl, voiceId)
    }
}

/** 跟随全局：清旁白绑定并清除单书引擎覆盖，保持原子性；书不存在时显式失败。 */
internal suspend fun persistBookFollowGlobalInTransaction(
    bookRepository: BookRepository,
    voiceGateway: ReadAloudVoiceGateway,
    bookUrl: String,
) {
    voiceGateway.withTransaction {
        val book = bookRepository.getBookInTransaction(bookUrl)
            ?: error("book not found: $bookUrl")
        val existing = voiceGateway.getBinding(
            bookUrl,
            BookVoiceBinding.SUBJECT_NARRATOR,
            BookVoiceBinding.SUBJECT_NARRATOR,
        )
        if (existing != null) voiceGateway.deleteBinding(existing)
        if (book.getTtsEngine() != null) {
            book.setTtsEngine(null)
            bookRepository.updateInTransaction(book)
        }
    }
}

/** Fish 在线音色落库 + 单书覆盖 + 旁白绑定，同一事务提交。 */
internal suspend fun persistAndSelectBookFishVoiceInTransaction(
    bookRepository: BookRepository,
    voiceGateway: ReadAloudVoiceGateway,
    bookUrl: String,
    engineId: String,
    descriptor: CloudTtsVoiceDescriptor,
): ReadAloudVoice = voiceGateway.withTransaction {
    val saved = persistFishAudioVoice(voiceGateway, engineId, descriptor)
        ?: error("invalid fish voice")
    val book = bookRepository.getBookInTransaction(bookUrl)
        ?: error("book not found: $bookUrl")
    val engineValue = saved.engineSelectionJson()
    book.setTtsEngine(engineValue)
    bookRepository.updateInTransaction(book)
    upsertNarratorBinding(voiceGateway, bookUrl, saved.id)
    saved
}

internal suspend fun persistFishAudioVoice(
    voiceGateway: ReadAloudVoiceGateway,
    engineId: String,
    descriptor: CloudTtsVoiceDescriptor,
): ReadAloudVoice? {
    if (engineId.isBlank() || descriptor.id.isBlank()) return null
    val voiceId = SpeechIdentity.voiceId(
        ReadAloudVoice.ENGINE_CLOUD,
        engineId,
        descriptor.id,
    )
    val existing = voiceGateway.getVoice(voiceId)
    val voice = buildFishAudioReadAloudVoice(engineId, descriptor, existing)
    voiceGateway.upsertVoice(voice)
    return voice
}

internal suspend fun upsertNarratorBinding(
    voiceGateway: ReadAloudVoiceGateway,
    bookUrl: String,
    voiceId: String,
) {
    val now = System.currentTimeMillis()
    val existing = voiceGateway.getBinding(
        bookUrl,
        BookVoiceBinding.SUBJECT_NARRATOR,
        BookVoiceBinding.SUBJECT_NARRATOR,
    )
    voiceGateway.upsertBinding(
        BookVoiceBinding(
            bookUrl = bookUrl,
            subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
            subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
            voiceId = voiceId,
            locked = true,
            source = BookVoiceBinding.SOURCE_USER,
            confidence = 1f,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
    )
}

internal fun ReadAloudVoice.engineSelectionJson(): String = GSON.toJson(
    ReadAloudEngineSelection(
        engineType = engineType,
        engineId = engineId,
        speakerId = speakerId,
        displayName = displayName,
    )
)

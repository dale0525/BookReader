package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.GlobalVoiceBindingEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ReadAloudVoiceDao {

    /** UI 列表：只暴露属于保留 Fish 引擎的云音色；旧 system/http/已删供应商行保留在库但不进界面。 */
    @Query(
        "select * from read_aloud_voices where excluded = 0 and engineType = 'cloud_tts' " +
            "and exists (select 1 from cloud_tts_engines where cloud_tts_engines.id = read_aloud_voices.engineId " +
            "and cloud_tts_engines.provider = 'fish_audio') " +
            "order by available desc, enabled desc, displayName collate nocase"
    )
    @Transaction
    fun observeVoices(): Flow<List<ReadAloudVoiceEntity>>

    /**
     * 当前保留的 Fish 云音色，含被排除的；旧 system/http/已删云引擎行保留在库但不暴露。
     *
     * 目录同步要靠它比对已有行并保留排除标记，所以这里不能过滤 excluded。
     */
    @Query(
        "select * from read_aloud_voices where engineType = 'cloud_tts' " +
            "and exists (select 1 from cloud_tts_engines where cloud_tts_engines.id = read_aloud_voices.engineId " +
            "and cloud_tts_engines.provider = 'fish_audio') " +
            "order by available desc, enabled desc, displayName collate nocase"
    )
    @Transaction
    suspend fun getVoices(): List<ReadAloudVoiceEntity>

    /** 可选/自动选音候选：排除的不参与；仅保留属于 Fish 引擎的云音色。 */
    @Query(
        "select * from read_aloud_voices where enabled = 1 and available = 1 and excluded = 0 " +
            "and engineType = 'cloud_tts' " +
            "and exists (select 1 from cloud_tts_engines where cloud_tts_engines.id = read_aloud_voices.engineId " +
            "and cloud_tts_engines.provider = 'fish_audio') " +
            "order by displayName collate nocase"
    )
    @Transaction
    suspend fun getEnabledVoices(): List<ReadAloudVoiceEntity>

    @Query(
        "select count(*) from read_aloud_voices where excluded = 1 and engineType = 'cloud_tts' " +
            "and exists (select 1 from cloud_tts_engines where cloud_tts_engines.id = read_aloud_voices.engineId " +
            "and cloud_tts_engines.provider = 'fish_audio')"
    )
    suspend fun countExcludedVoices(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVoices(voices: List<ReadAloudVoiceEntity>)

    @Query(
        "select * from read_aloud_voices where id = :id and engineType = 'cloud_tts' " +
            "and exists (select 1 from cloud_tts_engines where cloud_tts_engines.id = read_aloud_voices.engineId " +
            "and cloud_tts_engines.provider = 'fish_audio') limit 1"
    )
    suspend fun getVoice(id: String): ReadAloudVoiceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVoice(voice: ReadAloudVoiceEntity)

    /**
     * 云 TTS 引擎改模型/地址/核心配置后，联动 bump 该引擎下所有云音色的 revision，
     * 让音频缓存键失效、避免命中旧模型或旧地址的合成缓存。
     */
    @Query(
        "update read_aloud_voices set revision = revision + 1, updatedAt = :now " +
            "where engineType = 'cloud_tts' and engineId = :engineId"
    )
    suspend fun bumpCloudVoiceRevision(engineId: String, now: Long)

    @Delete
    suspend fun deleteVoice(voice: ReadAloudVoiceEntity)

    /** 删除引用某云引擎音色的单书绑定；与 [deleteVoicesByEngine] 在同一事务内执行。 */
    @Query(
        "delete from book_voice_bindings where voiceId in (" +
            "select id from read_aloud_voices where engineType = 'cloud_tts' and engineId = :engineId)"
    )
    suspend fun deleteBookBindingsByEngine(engineId: String)

    /** 删除引用某云引擎音色的全局默认绑定，和单书绑定/音色一起原子清理。 */
    @Query(
        "delete from global_voice_bindings where voiceId in (" +
            "select id from read_aloud_voices where engineType = 'cloud_tts' and engineId = :engineId)"
    )
    suspend fun deleteGlobalBindingsByEngine(engineId: String)

    @Transaction
    suspend fun deleteBindingsByEngine(engineId: String) {
        deleteBookBindingsByEngine(engineId)
        deleteGlobalBindingsByEngine(engineId)
    }

    /** 删除某云引擎名下的全部音色（仅显式删引擎调用）。 */
    @Query("delete from read_aloud_voices where engineType = 'cloud_tts' and engineId = :engineId")
    suspend fun deleteVoicesByEngine(engineId: String)

    @Query(
        "select * from book_voice_bindings where bookUrl = :bookUrl " +
            "order by subjectType, subjectId"
    )
    fun observeBindings(bookUrl: String): Flow<List<BookVoiceBindingEntity>>

    @Query(
        "select * from book_voice_bindings where bookUrl = :bookUrl " +
            "order by subjectType, subjectId"
    )
    suspend fun getBindings(bookUrl: String): List<BookVoiceBindingEntity>

    @Query(
        "select * from book_voice_bindings where bookUrl = :bookUrl " +
            "and subjectType = :subjectType and subjectId = :subjectId limit 1"
    )
    suspend fun getBinding(
        bookUrl: String,
        subjectType: String,
        subjectId: String,
    ): BookVoiceBindingEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBinding(binding: BookVoiceBindingEntity)

    @Delete
    suspend fun deleteBinding(binding: BookVoiceBindingEntity)

    @Query(
        "select * from global_voice_bindings " +
            "order by subjectType, subjectId"
    )
    fun observeGlobalBindings(): Flow<List<GlobalVoiceBindingEntity>>

    @Query(
        "select * from global_voice_bindings " +
            "order by subjectType, subjectId"
    )
    suspend fun getGlobalBindings(): List<GlobalVoiceBindingEntity>

    @Query(
        "select * from global_voice_bindings where subjectType = :subjectType " +
            "and subjectId = :subjectId limit 1"
    )
    suspend fun getGlobalBinding(subjectType: String, subjectId: String): GlobalVoiceBindingEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGlobalBinding(binding: GlobalVoiceBindingEntity)

    @Delete
    suspend fun deleteGlobalBinding(binding: GlobalVoiceBindingEntity)

    @Query("delete from global_voice_bindings")
    suspend fun clearGlobalBindings()
}

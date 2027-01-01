package io.legado.app.data.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 旧版变声器预设表：R1b 已移除变声器业务与 ExoPlayer 音效调度，
 * 本表仅为 Room schema 兼容保留（不 DROP 表）。
 */
@Entity(
    tableName = "voice_effect_presets",
    indices = [Index(value = ["enabled", "order"])],
)
data class VoiceEffectPreset(
    /** 预设名 = 身份，角色表按名字引用。 */
    @PrimaryKey
    val name: String,
    /** 音高倍率，与音色自带音高相乘（0.25–4）。 */
    @ColumnInfo(defaultValue = "1")
    var pitch: Float = 1f,
    /** 语速倍率，与朗读语速相乘（0.5–2）。 */
    @ColumnInfo(defaultValue = "1")
    var speed: Float = 1f,
    /** 平台混响预设号，0 = 不加混响（见 AudioEffect.PRESET_*）。 */
    @ColumnInfo(defaultValue = "0")
    var reverbPreset: Int = 0,
    /** 中频带通：机器人/电话音那种金属感。 */
    @ColumnInfo(defaultValue = "0")
    var metal: Boolean = false,
    @ColumnInfo(defaultValue = "1")
    var enabled: Boolean = true,
    @ColumnInfo(defaultValue = "0")
    var order: Int = 0,
    /** 内置预设：删除时连带回收，导入同名记录会覆盖参数。 */
    @ColumnInfo(defaultValue = "0")
    var builtin: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
)

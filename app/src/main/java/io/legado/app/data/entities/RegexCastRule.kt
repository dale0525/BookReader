package io.legado.app.data.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 旧版正则角色规则表：R1b 已移除正则角色业务，本表仅为 Room schema 兼容保留。
 *
 * 表 `regex_cast_rules` 建表见 `DatabaseMigrations.migration_127_128`（Room version 128），
 * [useRegex] 这一列由 Room version 129 的 AutoMigration 追加，[voiceEffect] 由 130 追加。
 */
@Entity(
    tableName = "regex_cast_rules",
    indices = [
        Index(value = ["enabled", "order"]),
        Index(value = ["groupId", "order"]),
    ],
)
data class RegexCastRule(
    @PrimaryKey(autoGenerate = true)
    var id: Long = 0L,
    /** 角色名称：只在列表里认得出这条规则是干什么的，不参与匹配。 */
    var name: String = "",
    /**
     * 匹配的地方。怎么解释这一串由 [useRegex] 决定，编译入口是
     * 旧版正则角色编译链（R1b 已移除）。
     */
    var pattern: String = "",
    /**
     * 是否按正则匹配。true = [pattern] 当正则编译；false = 整串按字面量匹配，
     * 里面那些 `(`、`[`、`*` 之类都只是普通字符。
     *
     * 只在编译这一步分叉，命中之后换音色还是放音频、怎么切朗读单元都不看这个开关。
     */
    @ColumnInfo(defaultValue = "1")
    var useRegex: Boolean = true,
    @ColumnInfo(defaultValue = "role")
    var poolKind: String = POOL_ROLE,
    /** 声音池 id（角色池或配乐池，看 [poolKind]）。 */
    @ColumnInfo(defaultValue = "")
    var poolId: String = "",
    /** 音色 id / 配乐 id。空 = 只选了池，朗读时按池内启用的随机取一条。 */
    @ColumnInfo(defaultValue = "")
    var itemId: String = "",
    /** 旧版变声器预设名，空 = 不变声；仅为旧表兼容保留。 */
    @ColumnInfo(defaultValue = "")
    var voiceEffect: String = "",
    /** 所属分组 id，指向 [RegexCastGroup.id]，空串 = 未分组；无 Room 外键。 */
    @ColumnInfo(defaultValue = "")
    var groupId: String = "",
    @ColumnInfo(defaultValue = "1")
    var enabled: Boolean = true,
    @ColumnInfo(defaultValue = "0")
    var order: Int = 0,
    /** 特定范围：书名或书源 URL 的子串，空 = 不限。 */
    var scope: String? = null,
    /** 排除范围：命中这些子串的书不应用本条。 */
    var excludeScope: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
) {

    companion object {
        const val POOL_ROLE = "role"
        const val POOL_BGM = "bgm"
    }
}

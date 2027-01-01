package io.legado.app.ui.book.read.sheet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * 悬浮卡片退场期间的「还要继续 compose」标记：show 撤下后再多留 [exitMillis]。
 *
 * 正文内这几张卡片的宿主一律是 `if (!show) return`，一撤整棵树就没了，淡出根本播不出来
 * （官方那侧也是这个套路：ChangeChapterSourceSheet 先本地关掉、动画跑完再清 sheet）。
 * 宿主拿这个返回值决定要不要继续挂树，真正的开关状态仍然用 `show` 传给卡片。
 */
@Composable
fun rememberSheetAlive(show: Boolean, exitMillis: Long = 180L): Boolean {
    var alive by remember { mutableStateOf(show) }
    LaunchedEffect(show) {
        if (show) {
            alive = true
        } else {
            delay(exitMillis)
            alive = false
        }
    }
    return alive
}

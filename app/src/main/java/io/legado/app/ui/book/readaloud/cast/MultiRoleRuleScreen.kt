package io.legado.app.ui.book.readaloud.cast

import io.legado.app.feature.settings.search.SearchableSetting
import io.legado.app.feature.settings.search.SearchableSettingsList
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.SplicedColumnGroup
import io.legado.app.ui.widget.components.settingItem.ClickableSettingItem
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton

/**
 * 朗读设置 hub（设置 → 朗读设置）。
 *
 * 只做菜单跳转：语音引擎与音色、AI 配置。
 */
@Composable
fun MultiRoleRuleRouteScreen(
    onBackClick: () -> Unit,
    onNavigateToEngines: () -> Unit,
    onNavigateToCastModel: () -> Unit,
) {
    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()
    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        // Miuix 引擎分支不套 contentColor，隐式 LocalContentColor 会落到 Unspecified → 深色下文字发黑
        contentColor = LegadoTheme.colorScheme.onSurface,
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = stringResource(R.string.aloud_config),
                scrollBehavior = scrollBehavior,
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
            )
        },
    ) { paddingValues ->
        SearchableSettingsList(
            modifier = Modifier.fillMaxSize(),
            contentPadding = adaptiveContentPadding(
                top = paddingValues.calculateTopPadding(),
                bottom = 120.dp,
            ),
        ) {
            item {
                SplicedColumnGroup {
                    SearchableSetting("aloud.read_aloud_engines_and_voices") {
                        ClickableSettingItem(
                            title = stringResource(R.string.read_aloud_engines_and_voices),
                            description = stringResource(R.string.cast_tts_engines_summary),
                            onClick = onNavigateToEngines,
                        )
                    }
                    ClickableSettingItem(
                        title = stringResource(R.string.ai_config),
                        onClick = onNavigateToCastModel,
                    )
                }
            }
        }
    }
}

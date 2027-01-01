package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsEngine

/**
 * Fish 在线音色检索的生产入口，供页面在非 UI 渲染路径注入给
 * `FishAudioVoiceBrowserController`：provider 在 IO 线程首次真正发请求时才惰性创建，
 * Composable 不直接构造网络客户端；公共 `/model` 查询固定匿名访问，不依赖 `engine.apiKey`，
 * 也不会携带任何网关 `Authorization` 头；测试注入自己的检索函数。
 */
internal object FishAudioVoiceSearch {
    const val DEFAULT_PAGE_SIZE: Int = FishAudioCloudTtsProvider.DEFAULT_PAGE_SIZE
    const val MAX_VOICE_OFFSET: Int = FishAudioCloudTtsProvider.MAX_VOICE_OFFSET

    private val provider: FishAudioCloudTtsProvider by lazy { FishAudioCloudTtsProvider() }

    val search: suspend (CloudTtsEngine, FishAudioVoiceQuery) -> FishAudioVoicePage =
        { engine, query -> provider.fetchVoicePageAsync(engine, query) }
}

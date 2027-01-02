package io.legado.app.ui.book.readaloud

/** 预览页触发「从此处朗读」时是否需要主动收起播放器，避免返回阅读页后被全屏层遮挡。 */
internal fun shouldCollapseReadAloudPlayerForStart(
    visible: Boolean,
    expanded: Boolean,
    configVisible: Boolean,
    hasActiveNumberConfig: Boolean,
): Boolean = visible || expanded || configVisible || hasActiveNumberConfig

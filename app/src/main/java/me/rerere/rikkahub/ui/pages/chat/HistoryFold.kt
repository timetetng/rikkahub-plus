package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.datastore.DisplaySetting

/** 超过这个条数才启用历史折叠，避免短会话出现无意义的折叠条。 */
internal const val FOLD_HISTORY_MIN_MESSAGES = 30

/**
 * 历史折叠窗口。
 * visibleFrom 是当前应该从第几条开始渲染；hiddenCount 是折叠掉的条数。
 * 只影响渲染，不改动 Conversation 里的数据，也不影响模型上下文。
 */
internal data class HistoryFoldWindow(
    val visibleFrom: Int,
    val hiddenCount: Int,
) {
    val showFoldItem: Boolean get() = hiddenCount > 0
}

internal fun computeHistoryFold(
    nodeCount: Int,
    displaySetting: DisplaySetting,
    expandedCount: Int,
): HistoryFoldWindow {
    if (!displaySetting.foldHistoryEnabled || nodeCount <= FOLD_HISTORY_MIN_MESSAGES) {
        return HistoryFoldWindow(visibleFrom = 0, hiddenCount = 0)
    }
    val keep = (displaySetting.foldHistoryRecentCount + expandedCount).coerceAtLeast(1)
    val visibleFrom = (nodeCount - keep).coerceAtLeast(0)
    return HistoryFoldWindow(visibleFrom = visibleFrom, hiddenCount = visibleFrom)
}

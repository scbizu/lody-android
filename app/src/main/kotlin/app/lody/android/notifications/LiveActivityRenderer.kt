package app.lody.android.notifications

import android.app.Notification
import android.content.Context

internal data class LiveActivityContent(
    val state: ConversationActivityPolicy.LiveActivityState,
    val items: List<ConversationActivityPolicy.ActivityItem>,
    val userId: String,
    val nowMs: Long,
)

// Only the presenter posts and cancels notifications. Switching renderers keeps the same identity.
internal interface LiveActivityRenderer {
    fun render(context: Context, builder: Notification.Builder, content: LiveActivityContent)
}

internal fun resolveLiveActivityRenderer(
    state: ConversationActivityPolicy.LiveActivityState,
    canPromote: Boolean,
    nowMs: Long,
): LiveActivityRenderer = if (
    canPromote && state.effectiveLifecycle(nowMs) == ConversationActivityPolicy.ActivityLifecycle.ACTIVE &&
    state.statusCounts.activeCount > 0
) NativeLiveUpdateRenderer else CustomLiveActivityRenderer

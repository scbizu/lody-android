package app.lody.android.notifications

import android.app.Notification
import android.content.Context
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import app.lody.android.R

internal object CustomLiveActivityRenderer : LiveActivityRenderer {
    override fun render(context: Context, builder: Notification.Builder, content: LiveActivityContent) {
        val (state, items, userId, nowMs) = content
        val collapsed = buildCollapsedRemoteViews(context, state, items, userId, nowMs)
        builder.setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(buildExpandedRemoteViews(context, state, items, userId, nowMs))
            .setCustomHeadsUpContentView(collapsed)
    }
}

private fun buildCollapsedRemoteViews(
    context: Context,
    state: ConversationActivityPolicy.LiveActivityState,
    visibleItems: List<ConversationActivityPolicy.ActivityItem>,
    userId: String,
    nowMs: Long,
): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.notification_live_activity_collapsed)
    views.setTextViewText(R.id.live_activity_collapsed_summary, formatCountsSummary(context, state))
    if (visibleItems.size == 1 && liveActivityCount(state) == 1) {
        views.setViewVisibility(R.id.live_activity_collapsed_summary, View.GONE)
    }

    val featured = visibleItems.firstOrNull()
    if (featured != null) {
        views.setViewVisibility(R.id.live_activity_collapsed_dot, View.VISIBLE)
        views.setViewVisibility(R.id.live_activity_collapsed_status, View.VISIBLE)
        views.setViewVisibility(R.id.live_activity_collapsed_row, View.VISIBLE)
        views.setImageViewResource(R.id.live_activity_collapsed_dot, statusDotDrawable(featured.status))
        views.setTextViewText(R.id.live_activity_collapsed_status, formatStatusLabel(context, featured.status))
        setRemoteTextColor(context, views, R.id.live_activity_collapsed_status, statusTextColorRes(featured.status))
        views.setImageViewBitmap(
            R.id.live_activity_collapsed_agent,
            renderAgentBadgeBitmap(context, featured.agentLogoKind, featured.agentLogoText),
        )
        views.setTextViewText(
            R.id.live_activity_collapsed_title,
            featured.title.ifBlank { context.getString(R.string.app_name) },
        )
        views.setTextViewText(
            R.id.live_activity_collapsed_time,
            formatCompactRelativeTime(featured.updatedAt, nowMs),
        )
        views.setOnClickPendingIntent(
            R.id.live_activity_collapsed_row,
            buildOpenIntent(context, state, featured.id, userId, REQUEST_CODE_OPEN_BASE),
        )
    } else {
        views.setViewVisibility(R.id.live_activity_collapsed_dot, View.GONE)
        views.setViewVisibility(R.id.live_activity_collapsed_status, View.GONE)
        views.setViewVisibility(R.id.live_activity_collapsed_row, View.GONE)
    }
    return views
}

private fun buildExpandedRemoteViews(
    context: Context,
    state: ConversationActivityPolicy.LiveActivityState,
    visibleItems: List<ConversationActivityPolicy.ActivityItem>,
    userId: String,
    nowMs: Long,
): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.notification_live_activity_expanded)
    views.setTextViewText(R.id.live_activity_expanded_summary, formatCountsSummary(context, state))
    if (visibleItems.size == 1 && liveActivityCount(state) == 1) {
        views.setViewVisibility(R.id.live_activity_expanded_summary, View.GONE)
    }
    views.removeAllViews(R.id.live_activity_rows)

    if (visibleItems.isEmpty()) {
        views.setViewVisibility(R.id.live_activity_rows, View.GONE)
    } else {
        views.setViewVisibility(R.id.live_activity_rows, View.VISIBLE)
        visibleItems.forEachIndexed { index, item ->
            val row = RemoteViews(context.packageName, R.layout.notification_live_activity_row)
            row.setImageViewResource(R.id.live_activity_row_dot, statusDotDrawable(item.status))
            row.setTextViewText(R.id.live_activity_row_status, formatStatusLabel(context, item.status))
            setRemoteTextColor(context, row, R.id.live_activity_row_status, statusTextColorRes(item.status))
            row.setImageViewBitmap(
                R.id.live_activity_row_agent,
                renderAgentBadgeBitmap(context, item.agentLogoKind, item.agentLogoText),
            )
            row.setTextViewText(
                R.id.live_activity_row_title,
                item.title.ifBlank { context.getString(R.string.app_name) },
            )
            row.setTextViewText(
                R.id.live_activity_row_time,
                formatCompactRelativeTime(item.updatedAt, nowMs),
            )
            row.setOnClickPendingIntent(
                R.id.live_activity_row_root,
                buildOpenIntent(context, state, item.id, userId, REQUEST_CODE_OPEN_BASE + index + 1),
            )
            views.addView(R.id.live_activity_rows, row)
        }
    }

    val extraCount = (state.totalCount - visibleItems.size).coerceAtLeast(0)
    if (extraCount > 0) {
        views.setViewVisibility(R.id.live_activity_more, View.VISIBLE)
        views.setTextViewText(R.id.live_activity_more, context.getString(R.string.live_activity_more_count, extraCount))
    } else {
        views.setViewVisibility(R.id.live_activity_more, View.GONE)
    }

    return views
}

private fun statusDotDrawable(status: ConversationActivityPolicy.ActivityStatus): Int = when (status) {
    ConversationActivityPolicy.ActivityStatus.PERMISSION -> R.drawable.bg_live_activity_dot_permission
    ConversationActivityPolicy.ActivityStatus.QUESTION -> R.drawable.bg_live_activity_dot_question
    ConversationActivityPolicy.ActivityStatus.RUNNING -> R.drawable.bg_live_activity_dot_running
    ConversationActivityPolicy.ActivityStatus.UNREAD -> R.drawable.bg_live_activity_dot_unread
}

private fun setRemoteTextColor(
    context: Context,
    views: RemoteViews,
    viewId: Int,
    @ColorRes colorResId: Int,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        views.setColor(viewId, "setTextColor", colorResId)
    } else {
        views.setTextColor(viewId, context.getColor(colorResId))
    }
}

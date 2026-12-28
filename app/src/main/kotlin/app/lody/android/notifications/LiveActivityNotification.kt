package app.lody.android.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.annotation.ColorRes
import app.lody.android.R
import app.lody.android.home.HomeActivity

internal const val LIVE_ACTIVITY_CHANNEL_ID = "lody_live_activity"
internal const val LIVE_ACTIVITY_NOTIFICATION_TAG = "lody_live_activity"
internal const val LIVE_ACTIVITY_NOTIFICATION_GROUP = "lody_live_activity_group"
internal const val LIVE_ACTIVITY_NOTIFICATION_ID = 0x4C4F4459

internal const val REQUEST_CODE_OPEN_BASE = 0x4C10
private const val REQUEST_CODE_DISMISS = 0x4C04

internal interface LiveActivityPresenter {
    fun areNotificationsEnabled(): Boolean
    fun show(state: ConversationActivityPolicy.LiveActivityState, userId: String)
    fun cancel()
}

/**
 * Ensures the silent Live Activity notification channel exists (`IMPORTANCE_DEFAULT` with sound
 * and vibration disabled so updates stay visible on the Lock Screen without ringing or buzzing).
 */
internal fun ensureLiveActivityChannel(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = NotificationChannel(
        LIVE_ACTIVITY_CHANNEL_ID,
        context.getString(R.string.live_activity_channel_name),
        NotificationManager.IMPORTANCE_DEFAULT,
    ).apply {
        description = context.getString(R.string.live_activity_channel_description)
        setSound(null, null)
        enableVibration(false)
        setShowBadge(false)
        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
    }
    manager.createNotificationChannel(channel)
    clearOrphanedLiveActivityClone(manager)
}

/**
 * Removes any legacy untagged `(tag=null, id=LIVE_ACTIVITY_NOTIFICATION_ID)` notification
 * previously cloned by OneSignal's groupless handler, scoped strictly to our Live Activity channel.
 */
internal fun clearOrphanedLiveActivityClone(manager: NotificationManager) {
    val hasOrphan = try {
        manager.activeNotifications.any { sbn ->
            sbn.id == LIVE_ACTIVITY_NOTIFICATION_ID &&
                sbn.tag == null &&
                sbn.notification.channelId == LIVE_ACTIVITY_CHANNEL_ID
        }
    } catch (_: SecurityException) {
        false
    }
    if (hasOrphan) {
        manager.cancel(LIVE_ACTIVITY_NOTIFICATION_ID)
    }
}

internal fun isLiveActivityNotificationAuthorized(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return false
    val channel = manager.getNotificationChannel(LIVE_ACTIVITY_CHANNEL_ID)
    return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
}

internal class SystemLiveActivityPresenter(private val context: Context) : LiveActivityPresenter {
    override fun areNotificationsEnabled(): Boolean = isLiveActivityNotificationAuthorized(context)

    override fun show(state: ConversationActivityPolicy.LiveActivityState, userId: String) {
        ensureLiveActivityChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val canPromote = Build.VERSION.SDK_INT >= 36 && manager.canPostPromotedNotifications() &&
            (manager.getNotificationChannel(LIVE_ACTIVITY_CHANNEL_ID)?.importance ?: 0) > NotificationManager.IMPORTANCE_MIN
        val notification = buildLiveActivityNotification(context, state, userId, canPromote = canPromote)
        manager.notify(LIVE_ACTIVITY_NOTIFICATION_TAG, LIVE_ACTIVITY_NOTIFICATION_ID, notification)
    }

    override fun cancel() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(LIVE_ACTIVITY_NOTIFICATION_TAG, LIVE_ACTIVITY_NOTIFICATION_ID)
        clearOrphanedLiveActivityClone(manager)
    }
}

internal fun formatCompactRelativeTime(updatedAtMs: Long, nowMs: Long): String {
    if (updatedAtMs <= 0L) return ""
    val elapsedMs = (nowMs - updatedAtMs).coerceAtLeast(0L)
    val minute = 60_000L
    val hour = 60L * minute
    val day = 24L * hour
    return when {
        elapsedMs < minute -> "now"
        elapsedMs < hour -> "${(elapsedMs / minute).coerceAtLeast(1L)}m"
        elapsedMs < day -> "${(elapsedMs / hour).coerceAtLeast(1L)}h"
        else -> "${(elapsedMs / day).coerceAtLeast(1L)}d"
    }
}

internal fun buildLiveActivityNotification(
    context: Context,
    state: ConversationActivityPolicy.LiveActivityState,
    userId: String,
    nowMs: Long = System.currentTimeMillis(),
    canPromote: Boolean = false,
): Notification {
    val isActive = state.lifecycle == ConversationActivityPolicy.ActivityLifecycle.ACTIVE ||
        state.lifecycle == ConversationActivityPolicy.ActivityLifecycle.STALE
    val visibleItems = state.items.take(ConversationActivityPolicy.MAX_VISIBLE_ITEMS).sortedBy { item ->
        when (item.status) {
            ConversationActivityPolicy.ActivityStatus.PERMISSION -> 0
            ConversationActivityPolicy.ActivityStatus.QUESTION -> 1
            ConversationActivityPolicy.ActivityStatus.RUNNING -> 2
            ConversationActivityPolicy.ActivityStatus.UNREAD -> 3
        }
    }
    val target = visibleItems.firstOrNull()

    val fallbackTitle = if (isActive) {
        formatCountsSummary(context, state)
    } else {
        context.getString(R.string.live_activity_completed_title, state.statusCounts.unread.coerceAtLeast(visibleItems.size))
    }
    val fallbackText = target?.title?.ifBlank { state.workspaceName } ?: state.workspaceName

    val builder = Notification.Builder(context, LIVE_ACTIVITY_CHANNEL_ID)
        .setSmallIcon(R.drawable.lody_notification)
        .setContentTitle(fallbackTitle)
        .setContentText(fallbackText)
        .setGroup(LIVE_ACTIVITY_NOTIFICATION_GROUP)
        .setOnlyAlertOnce(true)
        .setShowWhen(true)
        .setWhen(state.updatedAt.takeIf { it > 0L } ?: nowMs)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setOngoing(isActive)
        .setAutoCancel(!isActive)
        .setCategory(if (isActive) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
        .setContentIntent(buildOpenIntent(context, state, target?.id, userId, REQUEST_CODE_OPEN_BASE))

    // The system can withdraw an unconfirmed running indicator even if our process dies.
    // This does not mark a task complete or expire pending approval/question actions.
    if (isActive && state.statusCounts.runningOnly) {
        builder.setTimeoutAfter(ConversationActivityPolicy.RUNNING_TIMEOUT_MS)
    }

    val renderer = resolveLiveActivityRenderer(state, canPromote, nowMs)
    renderer.render(context, builder, LiveActivityContent(state, visibleItems, userId, nowMs))

    if (!isActive) {
        val dismissIntent = Intent(context, LiveActivityDismissReceiver::class.java)
            .setAction(ACTION_LIVE_ACTIVITY_DISMISS)
            .putExtra(EXTRA_ACTIVITY_ID, state.activityId)
        builder.setDeleteIntent(
            PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_DISMISS,
                dismissIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
    }

    return builder.build()
}

@ColorRes
internal fun statusTextColorRes(status: ConversationActivityPolicy.ActivityStatus): Int = when (status) {
    ConversationActivityPolicy.ActivityStatus.PERMISSION -> R.color.live_activity_status_permission
    ConversationActivityPolicy.ActivityStatus.QUESTION -> R.color.live_activity_status_question
    ConversationActivityPolicy.ActivityStatus.RUNNING -> R.color.live_activity_status_running
    ConversationActivityPolicy.ActivityStatus.UNREAD -> R.color.live_activity_status_unread
}

internal fun buildOpenIntent(
    context: Context,
    state: ConversationActivityPolicy.LiveActivityState,
    sessionId: String?,
    userId: String,
    requestCode: Int,
): PendingIntent {
    val intent = if (!sessionId.isNullOrBlank() && state.workspaceSlug.isNotBlank()) {
        Intent(context, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("route", "/${state.workspaceSlug}/sessions/$sessionId")
            .putExtra("recipientUserId", userId)
    } else if (!sessionId.isNullOrBlank()) {
        val deepLink = Uri.Builder()
            .scheme("lody")
            .authority("session")
            .appendPath(sessionId)
            .appendQueryParameter("workspace", state.workspaceId)
            .build()
        Intent(Intent.ACTION_VIEW, deepLink, context, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    } else {
        Intent(context, HomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
    return PendingIntent.getActivity(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

internal fun formatStatusLabel(context: Context, status: ConversationActivityPolicy.ActivityStatus): String =
    when (status) {
        ConversationActivityPolicy.ActivityStatus.PERMISSION -> context.getString(R.string.live_activity_status_permission)
        ConversationActivityPolicy.ActivityStatus.QUESTION -> context.getString(R.string.live_activity_status_question)
        ConversationActivityPolicy.ActivityStatus.RUNNING -> context.getString(R.string.live_activity_status_running)
        ConversationActivityPolicy.ActivityStatus.UNREAD -> context.getString(R.string.live_activity_status_unread)
    }

internal fun liveActivityCount(state: ConversationActivityPolicy.LiveActivityState): Int =
    maxOf(state.totalCount, state.items.size, state.statusCounts.activeCount + state.statusCounts.unread)

internal fun formatCountsSummary(
    context: Context,
    state: ConversationActivityPolicy.LiveActivityState,
): String {
    val counts = state.statusCounts
    val parts = ArrayList<String>(4)
    if (counts.permission > 0) parts.add(context.getString(R.string.live_activity_summary_permission, counts.permission))
    if (counts.question > 0) parts.add(context.getString(R.string.live_activity_summary_question, counts.question))
    if (counts.running > 0) parts.add(context.getString(R.string.live_activity_summary_running, counts.running))
    if (counts.unread > 0) parts.add(context.getString(R.string.live_activity_summary_unread, counts.unread))
    return if (parts.isEmpty()) context.getString(R.string.app_name) else parts.joinToString(" · ")
}

package app.lody.android.notifications

import android.app.Notification
import android.content.Context
import android.os.Build
import app.lody.android.R
import app.lody.android.notifications.ConversationActivityPolicy.ActivityItem
import app.lody.android.notifications.ConversationActivityPolicy.ActivityStatus

internal object NativeLiveUpdateRenderer : LiveActivityRenderer {
    private val lineBreaks = Regex("[\\r\\n]+")

    override fun render(context: Context, builder: Notification.Builder, content: LiveActivityContent) {
        val (state, items) = content
        val total = liveActivityCount(state)
        val status = when {
            state.statusCounts.permission > 0 -> ActivityStatus.PERMISSION
            state.statusCounts.question > 0 -> ActivityStatus.QUESTION
            else -> ActivityStatus.RUNNING
        }
        val first = items.firstOrNull()
        val style = Notification.BigTextStyle()
        builder.setColor(context.getColor(statusTextColorRes(status)))
        if (total == 1 && first != null) {
            val label = formatStatusLabel(context, status)
            val title = first.title.ifBlank { state.workspaceName }
            builder.setContentTitle("${status.dot()} ${first.agentName()} · $label")
                .setContentText(title)
                .setLargeIcon(renderAgentBadgeBitmap(context, first.agentLogoKind, first.agentLogoText))
            style.bigText(title)
        } else {
            val rows = items.take(3).map { item ->
                val raw = item.title.ifBlank { state.workspaceName }.replace(lineBreaks, " ").trim()
                val title = if (raw.codePointCount(0, raw.length) > 24) {
                    raw.take(raw.offsetByCodePoints(0, 23)) + "…"
                } else raw
                "${item.status.dot()} ${item.agentName()} · $title"
            }
            val summary = formatCountsSummary(context, state)
            val remaining = total - rows.size
            builder.setContentTitle(context.getString(R.string.live_activity_sessions_title, total))
                .setContentText(rows.firstOrNull() ?: summary)
            val details = buildList {
                addAll(rows)
                if (remaining > 0 && rows.isNotEmpty()) add(context.getString(R.string.live_activity_more_count, remaining))
            }
            style.setSummaryText(summary).bigText(details.joinToString("\n").ifBlank { summary })
        }
        builder.setStyle(style)
        builder.extras.putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
        if (Build.VERSION.SDK_INT >= 36) builder.setShortCriticalText(chipText(status, total))
    }

    internal fun chipText(status: ActivityStatus, total: Int) =
        "${status.dot()} ${if (total > 99) "99+" else total.toString()}"

    private fun ActivityStatus.dot() = when (this) {
        ActivityStatus.PERMISSION -> "🟠"
        ActivityStatus.QUESTION -> "🟣"
        ActivityStatus.RUNNING -> "🔵"
        ActivityStatus.UNREAD -> "🟢"
    }

    private fun ActivityItem.agentName(): String {
        val name = sequenceOf(roleName, providerName).filterNotNull()
            .map { it.replace(lineBreaks, " ").trim() }.firstOrNull { it.isNotEmpty() }
            ?: return agentBrand()
        return if (name.codePointCount(0, name.length) > 16) {
            name.take(name.offsetByCodePoints(0, 15)) + "…"
        } else name
    }

    private fun ActivityItem.agentBrand(): String = when (val kind = ConversationActivityPolicy.normalizeAgentLogoKind(agentLogoKind)) {
        "glm" -> "GLM"
        "deepseek" -> "DeepSeek"
        "minimax" -> "MiniMax"
        "mimo" -> "MiMo"
        "codex", "claude", "kimi", "antigravity", "devin", "grok", "pi", "bub", "dimcode", "sorbet" ->
            kind.replaceFirstChar { it.uppercase() }
        else -> agentLogoText.trim().take(4).ifBlank { "AI" }
    }
}

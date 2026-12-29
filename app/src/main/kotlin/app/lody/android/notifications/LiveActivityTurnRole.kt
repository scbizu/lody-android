package app.lody.android.notifications

import app.lody.android.chat.ChatRepository
import app.lody.android.runtime.RuntimeEvent
import app.lody.android.runtime.RuntimeOwner
import app.lody.android.runtime.RuntimeScope
import app.lody.android.runtime.SessionSnapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class LiveTurn(val scope: RuntimeScope, val sessionId: String, val userTurnId: String?, val configId: String?)

// A known empty role explicitly clears the catalog default. A null result means no evidence yet.
internal data class TurnRole(val id: String?, val name: String?)

internal fun LiveTurn.resolve(snapshot: SessionSnapshot): TurnRole? {
    if (snapshot.id != sessionId || snapshot.overflow) return null
    val latest = snapshot.messages.lastOrNull { it.role == "user" || it.role == "assistant" }
    if (latest?.role == "assistant" && latest.streaming) {
        val author = latest.author
        if (author != null && author.sessionId == sessionId &&
            (configId == null || author.agentConfigId == null || author.agentConfigId == configId) &&
            (userTurnId == null || latest.userTurnId == null || latest.userTurnId == userTurnId)
        ) {
            author.role?.let { return TurnRole(it.id, it.name) }
        }
    }
    // A queued draft can be the composer baseline while another turn is still running.
    val choice = snapshot.composer?.takeIf { it.roleKnown } ?: return null
    val key = snapshot.composerTurnKey
    if (userTurnId != null && key != "turn:$userTurnId") return null
    if (snapshot.queuedMessages.isNotEmpty() && userTurnId == null) return null
    return TurnRole(choice.agentRoleId, null)
}

internal class LiveActivityTurnSource(private val owner: RuntimeOwner) {
    fun observe(turn: LiveTurn): Flow<TurnRole> = channelFlow {
        // Keep listening to already open sessions without holding a runtime reservation.
        launch(start = CoroutineStart.UNDISPATCHED) {
            owner.events.collect { emission ->
                if (emission.scope != turn.scope || emission.generation != owner.state.value.status.generation) return@collect
                val update = emission.event as? RuntimeEvent.SessionUpdated ?: return@collect
                turn.resolve(update.snapshot)?.let { send(it) }
            }
        }
        // One bounded preview per visible turn, including runs started on another device.
        // Use an isolated preview cache so a previous turn cannot populate a new role.
        withTimeoutOrNull(5_000L) {
            ChatRepository(owner).peek(turn.scope, turn.sessionId).filterNotNull().collect { snapshot ->
                turn.resolve(snapshot)?.let { send(it) }
            }
        }
    }.distinctUntilChanged()
}

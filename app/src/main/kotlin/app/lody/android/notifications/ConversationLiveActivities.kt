package app.lody.android.notifications

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import app.lody.android.auth.Account
import app.lody.android.auth.AccountContext
import app.lody.android.auth.AuthState
import app.lody.android.auth.Credential
import app.lody.android.auth.Workspace
import app.lody.android.auth.WorkspaceContentMode
import app.lody.android.catalog.CatalogState
import app.lody.android.catalog.ConnectionPhase
import app.lody.android.home.ChatAttention
import app.lody.android.home.ChatListModel
import app.lody.android.runtime.AgentRole
import app.lody.android.runtime.CatalogSession
import app.lody.android.runtime.CatalogSnapshot
import app.lody.android.runtime.RuntimeScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Application-owned coordinator for Android 16 Live Updates (Promoted Ongoing Notifications,
 * gracefully falling back to silent ongoing notifications on Android 15 and below).
 *
 * Mirrors iOS `ConversationActivities`: reconciles live foreground catalog state and accepts
 * background FCM data-only updates.
 */
internal class ConversationLiveActivities(
    private val storage: LiveActivityStorage,
    private val presenter: LiveActivityPresenter,
    private val isPreferenceEnabled: () -> Boolean,
    private val isDirectPushActive: () -> Boolean,
    private val workspaceModePin: (String) -> WorkspaceContentMode,
    private val readStoredAccountContext: suspend () -> AccountContext?,
    private val readStoredCredential: suspend () -> Credential?,
    private val authState: StateFlow<AuthState>,
    private val catalogState: StateFlow<CatalogState>,
    private val scope: CoroutineScope,
    private val observeTurn: (LiveTurn) -> Flow<TurnRole> = { emptyFlow() },
    private val observeRoles: (RuntimeScope) -> Flow<List<AgentRole>?> = { emptyFlow() },
    private val now: () -> Long = System::currentTimeMillis,
) : DefaultLifecycleObserver {
    private val mutex = Mutex()
    private var deferredJob: Job? = null
    private var hasDeferredUpdate = false
    private var lastUpdateAtMs: Long? = null
    private var inBackground = false
    private var resumeCheck: Job? = null
    private var resumeCatalogRevision: Long? = null
    private var resumedAtMs: Long? = null
    private var sawLoadingAfterResume = false
    private var waitingForPostResumeCatalogSync = false

    private val turnObservers = mutableMapOf<LiveTurn, Job>()
    private val turnRoles = mutableMapOf<LiveTurn, TurnRole>()

    // Called under the same mutex as reconciliation. A late event cannot repopulate a removed turn.
    private fun observeVisibleTurns(turns: Set<LiveTurn>) {
        for (old in turnObservers.keys - turns) {
            turnObservers.remove(old)?.cancel()
            turnRoles.remove(old)
        }
        for (turn in turns - turnObservers.keys) {
            turnObservers[turn] = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                observeTurn(turn).collect { role ->
                    val changed = mutex.withLock {
                        if (turn !in turnObservers || role == turnRoles[turn]) return@withLock false
                        turnRoles[turn] = role
                        true
                    }
                    if (changed) reconcileFromCatalog(flushingForBackground = false)
                }
            }
            turnObservers[turn]?.start()
        }
    }

    private val roleScope = MutableStateFlow<RuntimeScope?>(null)
    private var roleNames = emptyMap<String, String>()

    private fun clearLiveRoles() {
        observeVisibleTurns(emptySet())
        selectRoleScope(null)
    }

    private fun selectRoleScope(next: RuntimeScope?) {
        if (roleScope.value != next) {
            roleNames = emptyMap()
            roleScope.value = next
        }
    }

    fun startObserving() {
        scope.launch {
            roleScope.collectLatest { selected ->
                if (selected == null) return@collectLatest
                observeRoles(selected).filterNotNull().collect { roles ->
                    val names = roles.associate { it.id to it.name }
                    val changed = mutex.withLock {
                        if (roleScope.value != selected || roleNames == names) return@withLock false
                        roleNames = names
                        true
                    }
                    if (changed) reconcileFromCatalog(flushingForBackground = false)
                }
            }
        }
        scope.launch {
            combine(authState, catalogState) { auth, catalog -> auth to catalog }
                .distinctUntilChanged()
                .collectLatest {
                    reconcileFromCatalog(flushingForBackground = false)
                }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        scope.launch {
            mutex.withLock {
                inBackground = false
                val existing = storage.readState()
                val catalog = catalogState.value
                if (existing != null && existing.lifecycle != ConversationActivityPolicy.ActivityLifecycle.DISMISSED) {
                    resumeCatalogRevision = catalog.revision
                    resumedAtMs = now()
                    sawLoadingAfterResume = catalog.phase == ConnectionPhase.CONNECTING || catalog.phase == ConnectionPhase.SYNCING
                    waitingForPostResumeCatalogSync = true
                    resumeCheck?.cancel()
                    resumeCheck = scope.launch {
                        delay(POST_RESUME_SYNC_GRACE_MS)
                        reconcileFromCatalog(flushingForBackground = false)
                    }
                } else {
                    clearPostResumeSyncWait()
                }
            }
            reconcileFromCatalog(flushingForBackground = false)
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        scope.launch {
            val shouldFlush = mutex.withLock {
                inBackground = true
                val hadDeferred = hasDeferredUpdate || waitingForPostResumeCatalogSync
                clearPostResumeSyncWait()
                cancelDeferredFlushLocked()
                hadDeferred
            }
            if (shouldFlush) {
                reconcileFromCatalog(flushingForBackground = true)
            }
        }
    }

    fun onPreferenceChanged(enabled: Boolean) {
        scope.launch {
            if (!enabled) {
                mutex.withLock {
                    clearLiveRoles()
                    cancelDeferredFlushLocked()
                    storage.writeState(null)
                    presenter.cancel()
                }
            } else {
                reconcileFromCatalog(flushingForBackground = false)
            }
        }
    }

    fun onConfirmedProviderChanged(direct: Boolean) {
        storage.writeConfirmedProvider(
            if (direct) SharedPrefsLiveActivityStorage.PROVIDER_SELF_HOSTED
            else SharedPrefsLiveActivityStorage.PROVIDER_ONESIGNAL,
        )
    }

    suspend fun clear() {
        mutex.withLock {
            cancelDeferredFlushLocked()
            clearPostResumeSyncWait()
            lastUpdateAtMs = null
            clearLiveRoles()
            storage.clear()
            presenter.cancel()
        }
    }

    suspend fun onWorkspaceModeDegraded() {
        mutex.withLock {
            val existing = storage.readState() ?: return
            if (workspaceModePin(existing.workspaceId) == WorkspaceContentMode.E2EE) {
                clearLiveRoles()
                cancelDeferredFlushLocked()
                storage.writeState(null)
                presenter.cancel()
            }
        }
    }

    suspend fun onSummaryDismissed(activityId: String?) {
        mutex.withLock {
            val existing = storage.readState() ?: return
            if (activityId != null && existing.activityId != activityId) return
            if (existing.lifecycle == ConversationActivityPolicy.ActivityLifecycle.ENDED) {
                storage.writeState(existing.copy(lifecycle = ConversationActivityPolicy.ActivityLifecycle.DISMISSED))
            }
        }
    }

    suspend fun onRemotePush(data: Map<String, String>): Boolean {
        val message = LiveActivityWireParser.parse(data) ?: return false
        return mutex.withLock {
            val nowMs = now()
            if (!isPreferenceEnabled() || !presenter.areNotificationsEnabled()) {
                val existing = storage.readState()
                if (existing != null) {
                    cancelDeferredFlushLocked()
                    storage.writeState(null)
                    presenter.cancel()
                }
                return@withLock false
            }

            val workspace = resolveAuthorizedPlaintextWorkspace(message.recipientUserId, message.workspaceId)
            if (workspace == null) {
                val existing = storage.readState()
                if (existing != null && (existing.workspaceId == message.workspaceId || !existing.belongsTo(message.recipientUserId))) {
                    cancelDeferredFlushLocked()
                    storage.writeState(null)
                    presenter.cancel()
                }
                return@withLock false
            }

            val existing = storage.readState()
            if (existing != null &&
                existing.activityId == message.activityId &&
                message.updatedAt > 0L &&
                existing.updatedAt > message.updatedAt
            ) {
                return@withLock false
            }

            cancelDeferredFlushLocked()
            val nextRaw = message.toState(
                nowMs = nowMs,
                fallbackWorkspaceName = workspace.name,
                fallbackWorkspaceSlug = workspace.slug.orEmpty(),
            )
            if (nextRaw.lifecycle == ConversationActivityPolicy.ActivityLifecycle.DISMISSED) {
                storage.writeState(null)
                presenter.cancel()
                lastUpdateAtMs = nowMs
                return@withLock true
            }

            // Older push payloads omit names. Reuse only the same activity, session and agent.
            val previous = existing?.takeIf { it.activityId == nextRaw.activityId }?.items.orEmpty()
            val next = nextRaw.copy(items = nextRaw.items.map { item ->
                val prior = previous.firstOrNull { it.id == item.id && it.agentLogoKind == item.agentLogoKind }
                val active = turnRoles.entries.firstOrNull { (turn, _) ->
                    turn.sessionId == item.id && turn.scope.accountId == message.recipientUserId &&
                        turn.scope.workspaceId == message.workspaceId
                }?.value
                item.copy(
                    roleName = item.roleName?.takeIf { it.isNotBlank() } ?: if (active != null) {
                        active.name ?: active.id?.let { roleNames[it] }
                    } else prior?.roleName?.takeIf { item.providerName == null || item.providerName == prior.providerName },
                    providerName = item.providerName ?: prior?.providerName,
                )
            })
            storage.writeState(next)
            presenter.show(next, message.recipientUserId)
            lastUpdateAtMs = nowMs
            true
        }
    }

    internal suspend fun reconcileFromCatalog(flushingForBackground: Boolean) {
        var deferMs: Long? = null
        mutex.withLock {
            val nowMs = now()
            val auth = authState.value
            val catalog = catalogState.value
            val user = auth.account
            val workspace = catalog.workspace
            val loading = catalog.phase == ConnectionPhase.CONNECTING || catalog.phase == ConnectionPhase.SYNCING

            if (waitingForPostResumeCatalogSync) {
                if (loading) sawLoadingAfterResume = true
                val revisionChanged = catalog.revision != resumeCatalogRevision
                val loadingSettled = sawLoadingAfterResume && !loading
                val graceElapsed = resumedAtMs?.let { (nowMs - it) >= POST_RESUME_SYNC_GRACE_MS } ?: true
                if (revisionChanged || loadingSettled || graceElapsed) {
                    clearPostResumeSyncWait()
                }
            }

            val existing = storage.readState()
            val workspaceMode = resolveWorkspaceMode(workspace)
            val existingWorkspaceMode = existing?.workspaceId?.let { id ->
                val pin = workspaceModePin(id)
                if (pin == WorkspaceContentMode.E2EE) WorkspaceContentMode.E2EE
                else user?.workspaces?.firstOrNull { it.id == id }?.contentMode ?: pin
            }
            val context = ConversationActivityPolicy.ReconcileContext(
                preferenceEnabled = isPreferenceEnabled(),
                systemAuthorized = presenter.areNotificationsEnabled(),
                userId = if (auth.verified && user != null) user.id else "",
                workspaceId = workspace?.id.orEmpty(),
                workspaceMode = workspaceMode,
                loading = loading || !auth.verified,
            )

            val currentScope = roleScope.value ?: turnObservers.keys.firstOrNull()?.scope
            if (currentScope?.let { it.accountId != context.userId || it.workspaceId != context.workspaceId } == true ||
                workspaceMode != WorkspaceContentMode.PLAINTEXT
            ) clearLiveRoles()

            when (val plan = ConversationActivityPolicy.planExisting(existing, existingWorkspaceMode, context, nowMs)) {
                is ConversationActivityPolicy.ExistingPlan.Disabled -> {
                    clearLiveRoles()
                    cancelDeferredFlushLocked()
                    if (plan.dismissExisting) {
                        storage.writeState(null)
                        presenter.cancel()
                    }
                    return
                }
                is ConversationActivityPolicy.ExistingPlan.DeferReconcile -> {
                    cancelDeferredFlushLocked()
                    if (plan.dismissExisting) {
                        storage.writeState(null)
                        presenter.cancel()
                    }
                    return
                }
                is ConversationActivityPolicy.ExistingPlan.Ready -> {
                    if (plan.dismissExisting) {
                        storage.writeState(null)
                        presenter.cancel()
                    }
                    val currentExisting = if (plan.dismissExisting) null else existing
                    if (workspace == null || user == null) return

                    // A confirmed catalog pair can arrive after the runtime has suspended.
                    // Only consume it for an existing activity, never start from a paused cache.
                    val lateSync = catalog.phase == ConnectionPhase.PAUSED && plan.keepActive &&
                        currentExisting != null && (catalog.syncedAt ?: 0L) > currentExisting.updatedAt
                    if (catalog.cached || catalog.snapshot == null ||
                        (catalog.phase != ConnectionPhase.LIVE && !lateSync)
                    ) return

                    if (plan.keepActive && currentExisting != null) {
                        val staleCatalog = ConversationActivityPolicy.isCatalogStaleRelativeToExisting(
                            existingUpdatedAtMs = currentExisting.updatedAt,
                            catalogSyncedAtMs = catalog.syncedAt,
                            connected = catalog.phase == ConnectionPhase.LIVE || lateSync,
                            nowMs = nowMs,
                            waitingForPostResumeCatalogSync = waitingForPostResumeCatalogSync,
                        )
                        if (staleCatalog) return
                    }

                    // Do not resurrect work from a snapshot older than the terminal push.
                    if (!plan.keepActive && currentExisting != null &&
                        (catalog.syncedAt ?: 0L) < currentExisting.updatedAt
                    ) return
                    val snapshot = catalog.snapshot
                    val nextState = buildSummaryState(
                        userId = user.id,
                        workspace = workspace,
                        snapshot = snapshot,
                        existingItems = if (plan.keepActive && currentExisting != null) currentExisting.items else emptyList(),
                        syncedAtMs = catalog.syncedAt,
                        nowMs = nowMs,
                    )

                    when (
                        ConversationActivityPolicy.endStrategy(
                            activeCount = nextState.statusCounts.activeCount,
                            hasItems = nextState.items.isNotEmpty(),
                            hasActiveActivity = plan.keepActive,
                            hasEndedSummary = plan.hasEndedSummary,
                        )
                    ) {
                        ConversationActivityPolicy.EndStrategy.DISMISS_IMMEDIATELY -> {
                            cancelDeferredFlushLocked()
                            if (currentExisting != null) {
                                storage.writeState(null)
                                presenter.cancel()
                            }
                            return
                        }
                        ConversationActivityPolicy.EndStrategy.KEEP_COMPLETED_SUMMARY -> {
                            cancelDeferredFlushLocked()
                            val ended = nextState.copy(
                                lifecycle = ConversationActivityPolicy.ActivityLifecycle.ENDED,
                                staleAtMs = 0L,
                            )
                            storage.writeState(ended)
                            presenter.show(ended, user.id)
                            lastUpdateAtMs = nowMs
                            return
                        }
                        ConversationActivityPolicy.EndStrategy.PRESERVE_ENDED_SUMMARY -> {
                            cancelDeferredFlushLocked()
                            return
                        }
                        ConversationActivityPolicy.EndStrategy.NONE -> Unit
                    }

                    if (plan.keepActive && currentExisting != null) {
                        when (
                            val decision = ConversationActivityPolicy.decideUpdate(
                                existing = currentExisting,
                                next = nextState,
                                nowMs = nowMs,
                                lastUpdateAtMs = lastUpdateAtMs,
                                inBackground = inBackground,
                                flushingForBackground = flushingForBackground,
                            )
                        ) {
                            ConversationActivityPolicy.UpdateDecision.Skip -> return
                            is ConversationActivityPolicy.UpdateDecision.DeferUpdate -> {
                                deferMs = decision.afterMs
                            }
                            ConversationActivityPolicy.UpdateDecision.UpdateNow -> {
                                cancelDeferredFlushLocked()
                                storage.writeState(nextState)
                                presenter.show(nextState, user.id)
                                lastUpdateAtMs = nowMs
                            }
                        }
                    } else {
                        // Avoid starting a brand-new host Live Update while already backgrounded;
                        // direct FCM data pushes own background starts.
                        if (inBackground) return
                        cancelDeferredFlushLocked()
                        storage.writeState(nextState)
                        presenter.show(nextState, user.id)
                        lastUpdateAtMs = nowMs
                    }
                }
            }
        }
        deferMs?.let { scheduleDeferredFlush(it) }
    }

    private suspend fun resolveAuthorizedPlaintextWorkspace(recipientUserId: String, workspaceId: String): Workspace? {
        val pinMode = workspaceModePin(workspaceId)
        if (pinMode == WorkspaceContentMode.E2EE) return null

        val auth = authState.value
        val account: Account?
        if (auth.verified && auth.account != null) {
            if (!isDirectPushActive()) return null
            if (auth.account.id != recipientUserId) return null
            account = auth.account
        } else {
            if (storage.readConfirmedProvider() != SharedPrefsLiveActivityStorage.PROVIDER_SELF_HOSTED) return null
            val cred = try { readStoredCredential() } catch (c: CancellationException) { throw c } catch (_: Exception) { null }
            if (cred == null) return null
            val saved = try { readStoredAccountContext() } catch (c: CancellationException) { throw c } catch (_: Exception) { null }
            val resolved = auth.account ?: saved?.account ?: return null
            if (resolved.id != recipientUserId) return null
            account = resolved
        }

        val workspace = account.workspaces.firstOrNull { it.id == workspaceId } ?: return null
        if (workspace.contentMode == WorkspaceContentMode.E2EE) return null
        val confirmedPlaintext = workspace.contentMode == WorkspaceContentMode.PLAINTEXT || pinMode == WorkspaceContentMode.PLAINTEXT
        return workspace.takeIf { confirmedPlaintext }
    }

    private fun resolveWorkspaceMode(workspace: Workspace?): WorkspaceContentMode {
        if (workspace == null) return WorkspaceContentMode.UNKNOWN
        val pin = workspaceModePin(workspace.id)
        if (pin == WorkspaceContentMode.E2EE || workspace.contentMode == WorkspaceContentMode.E2EE) {
            return WorkspaceContentMode.E2EE
        }
        if (workspace.contentMode == WorkspaceContentMode.PLAINTEXT || pin == WorkspaceContentMode.PLAINTEXT) {
            return WorkspaceContentMode.PLAINTEXT
        }
        return WorkspaceContentMode.UNKNOWN
    }

    private fun buildSummaryState(
        userId: String,
        workspace: Workspace,
        snapshot: CatalogSnapshot,
        existingItems: List<ConversationActivityPolicy.ActivityItem>,
        syncedAtMs: Long?,
        nowMs: Long,
    ): ConversationActivityPolicy.LiveActivityState {
        var permission = 0
        var question = 0
        var running = 0
        var unread = 0
        val candidates = ArrayList<ConversationActivityPolicy.CandidateRow>()
        val byId = HashMap<String, Pair<CatalogSession, ConversationActivityPolicy.ActivityStatus>>()

        for (session in snapshot.sessions) {
            if (session.archived || session.isTabClosed || session.userId != userId) continue
            val status: ConversationActivityPolicy.ActivityStatus
            val priority: Int
            when {
                session.status == "requestPermission" -> {
                    permission += 1
                    status = ConversationActivityPolicy.ActivityStatus.PERMISSION
                    priority = 1
                }
                session.status == "waiting" || session.awaitingUserSince != null -> {
                    question += 1
                    status = ConversationActivityPolicy.ActivityStatus.QUESTION
                    priority = 0
                }
                ChatListModel.attention(session.status) == ChatAttention.Running -> {
                    running += 1
                    status = ConversationActivityPolicy.ActivityStatus.RUNNING
                    priority = 2
                }
                ChatListModel.isUnread(session) -> {
                    unread += 1
                    status = ConversationActivityPolicy.ActivityStatus.UNREAD
                    priority = 3
                }
                else -> continue
            }
            val activityAt = session.lastMessageAt ?: 0L
            candidates.add(ConversationActivityPolicy.CandidateRow(session.id, status, priority, activityAt))
            byId[session.id] = session to status
        }

        val ordered = ConversationActivityPolicy.stabilizeOrder(candidates, existingItems, ConversationActivityPolicy.MAX_VISIBLE_ITEMS)
        val selected = RuntimeScope(userId, workspace.id)
        val turns = ordered.filter { it.status.isUrgent }.take(3).associate { row ->
            val session = byId.getValue(row.id).first
            row.id to LiveTurn(selected, row.id, session.latestUserMsgId, session.agentConfigId)
        }
        val needsRoles = turns.values.any { turnRoles[it]?.id != null && turnRoles[it]?.name.isNullOrBlank() } ||
            ordered.any { !byId[it.id]?.first?.agentRoleId.isNullOrBlank() }
        selectRoleScope(if (needsRoles) selected else null)
        val visibleTurns = turns.values.toSet()
        observeVisibleTurns(if (inBackground) visibleTurns.intersect(turnObservers.keys) else visibleTurns)
        val items = ordered.mapNotNull { row ->
            val (session, status) = byId[row.id] ?: return@mapNotNull null
            val kind = ConversationActivityPolicy.normalizeAgentLogoKind(session.agentType ?: session.cliType ?: "agent")
            val turnRole = turns[row.id]?.let { turnRoles[it] }
            val roleId = if (turnRole != null) turnRole.id else session.agentRoleId
            ConversationActivityPolicy.ActivityItem(
                id = session.id,
                status = status,
                title = session.title.trim().take(96),
                agentLogoKind = kind,
                agentLogoText = kind.take(2).uppercase(),
                updatedAt = row.activityAt,
                roleName = turnRole?.name?.takeIf { it.isNotBlank() } ?: roleId?.let { roleNames[it] },
                providerName = session.agentConfigId?.let { configId ->
                    snapshot.agentUsage[session.machineId]?.configs?.firstOrNull { it.id == configId }?.name
                },
            )
        }
        val updatedAt = syncedAtMs ?: nowMs
        return ConversationActivityPolicy.LiveActivityState(
            activityId = ConversationActivityPolicy.expectedActivityId(workspace.id, userId),
            workspaceId = workspace.id,
            workspaceName = workspace.name,
            workspaceSlug = workspace.slug.orEmpty(),
            lifecycle = ConversationActivityPolicy.ActivityLifecycle.ACTIVE,
            totalCount = candidates.size,
            statusCounts = ConversationActivityPolicy.StatusCounts(permission, question, running, unread),
            items = items,
            updatedAt = updatedAt,
            staleAtMs = nowMs + ConversationActivityPolicy.DEFAULT_STALE_INTERVAL_MS,
        )
    }

    private fun scheduleDeferredFlush(delayMs: Long) {
        hasDeferredUpdate = true
        if (deferredJob?.isActive == true) return
        deferredJob = scope.launch {
            delay(maxOf(500L, delayMs))
            hasDeferredUpdate = false
            deferredJob = null
            reconcileFromCatalog(flushingForBackground = false)
        }
    }

    private fun cancelDeferredFlushLocked() {
        deferredJob?.cancel()
        deferredJob = null
        hasDeferredUpdate = false
    }

    private fun clearPostResumeSyncWait() {
        resumeCheck?.cancel()
        resumeCheck = null
        resumeCatalogRevision = null
        resumedAtMs = null
        sawLoadingAfterResume = false
        waitingForPostResumeCatalogSync = false
    }

    companion object {
        private const val POST_RESUME_SYNC_GRACE_MS = 10_000L
    }
}

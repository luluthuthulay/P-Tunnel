package com.zaneschepke.wireguardautotunnel.ptunnel

import com.wgtunnel.backend.Tunnel
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelCoordinator
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelActionSource
import com.zaneschepke.wireguardautotunnel.domain.events.TunnelActionEvent
import com.zaneschepke.wireguardautotunnel.domain.repository.AutoTunnelSettingsRepository
import com.zaneschepke.wireguardautotunnel.service.ServiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Application-scope recovery owner for the v5.8.11 Phoenix-Pro VPN
 * logic merge. Bound once from WireGuardAutoTunnel.onCreate (like
 * AppProvider.bind) so it survives ViewModel death and app swipe
 * while the process / VPN service lives. It never starts
 * AutoTunnelService and never reads or changes auto on/off
 * semantics: auto remains owner of auto start/stop decisions, this
 * coordinator only adds the Pro behaviours P-Tunnel lacked —
 *
 * - desired-ON recovery: a manually connected tunnel that dies
 *   (backend gone, call cut) reconnects by itself, auto OFF
 *   included; manual OFF clears desired and always wins, including
 *   a tap during recovery;
 * - dead-tunnel/idle-stall detector on backend handshake/rx/tx
 *   counters (split-tunnel state cannot blind it; no through-tunnel
 *   probe), gated on a live usable underlying network and on the
 *   restart guard, never false-killing an idle or offline tunnel;
 * - WiFi<->data switch walk with the guard held until handshake
 *   lands or times out;
 * - bounded exhausted escape: one recheck per IP-Scanner feed
 *   identity change or network return, never a steady-state loop;
 *   a live tunnel is never disturbed by a new publish.
 *
 * Every walk reuses [PTunnelRestoreHandler.tryRecoveryWalk] (the
 * existing probe-first walk); there is no second walker. All logic
 * is on-device; the existing feed/conf fetch is untouched.
 *
 * Guard/flag lifetimes:
 * - desiredOn: set by manual ON (ViewModel) or loaded from the
 *   persisted record at bind; cleared only by manual OFF, another
 *   tunnel takeover, or VPN revoke. Persisted on every clear here.
 * - restart guard (guardUntilMs/baseline): set when a recovery or
 *   switch walk is triggered; cleared early when a handshake lands
 *   after the baseline, otherwise at the timeout escape; both
 *   clearings are log-marked.
 * - stall window: opened by policy on tx-growing/rx-flat/old-
 *   handshake samples; reset by rx growth, tx idle, fresh
 *   handshake, offline, guard, or any recovery trigger.
 * - exhausted: set by a walk that connected nothing; cleared by
 *   manual ON, a successful walk, one feed identity change, or
 *   one network return — never by a steady-state tick.
 */
class PTunnelRecoveryCoordinator(
    private val ptunnelStore: PTunnelStore,
    private val tunnelCoordinator: TunnelCoordinator,
    private val restoreHandler: PTunnelRestoreHandler,
    private val serviceManager: ServiceManager,
    private val autoTunnelSettingsRepository: AutoTunnelSettingsRepository,
) {
    @Volatile private var bound = false
    @Volatile private var autoEnabled = false
    private var recoveryJob: Job? = null
    private var stallState = PTunnelRecoveryPolicy.StallState()
    private var prevRxBytes: Long? = null
    private var prevTxBytes: Long? = null
    private var guardUntilMs = 0L
    private var guardBaselineHandshakeSec = 0L
    private var lastNetworkType: String? = null
    private var wasUsable = false
    private var lastFeedIdentity: String? = null
    private var noHandshakeSinceMs: Long? = null
    private var lastNetworkIdentity: String? = null
    private var offlineSinceMs: Long? = null
    private var lastExhaustedRetryMs: Long? = null

    fun bind(scope: CoroutineScope) {
        if (bound) return
        bound = true
        scope.launch {
            PTunnelWalkGuard.loadDesiredOn(ptunnelStore.getDesiredOn())
            Timber.i(
                "P-Tunnel recovery: bound, desiredOn=${PTunnelWalkGuard.desiredOn}",
            )
            // Let startup/auto restore settle first; the walk guard
            // serializes anything that still overlaps.
            delay(STARTUP_GRACE_MS)
            while (true) {
                runCatching { tick(scope) }
                    .onFailure { Timber.w(it, "P-Tunnel recovery tick failed") }
                delay(TICK_MS)
            }
        }
        scope.launch {
            // Cached, not re-queried per tick: the tick runs every 2s
            // and must stay cheap on low-RAM phones.
            autoTunnelSettingsRepository.flow.collect { settings ->
                autoEnabled = settings.isAutoTunnelEnabled
            }
        }
        scope.launch {
            tunnelCoordinator.actions.collect { event ->
                // Notification/tile/tunnel-list USER stop bypasses the
                // ViewModel. Internal walk candidate stops also emit
                // USER, but only while a walk holds the guard, so a
                // USER stop with no walk running is the user's hand:
                // manual OFF wins and desired clears.
                if (event is TunnelActionEvent.Stopped &&
                    event.tunnelId == PTunnelConnect.PTUNNEL_TUNNEL_ID &&
                    event.source == TunnelActionSource.USER &&
                    !PTunnelWalkGuard.isBusy &&
                    recoveryJob?.isActive != true &&
                    PTunnelWalkGuard.desiredOn
                ) {
                    clearDesired(scope, "user stop outside walk")
                }
            }
        }
    }

    /** External VPN takeover/revoke: never steal it back. */
    fun onVpnRevoked(scope: CoroutineScope) {
        if (PTunnelWalkGuard.desiredOn) {
            clearDesired(scope, "vpn revoked")
        }
        PTunnelWalkGuard.manualOverride = true
    }

    private fun clearDesired(scope: CoroutineScope, reason: String) {
        PTunnelWalkGuard.setDesiredOn(false)
        recoveryJob?.cancel()
        stallState = PTunnelRecoveryPolicy.StallState()
        offlineSinceMs = null
        lastExhaustedRetryMs = null
        noHandshakeSinceMs = null
        Timber.i("P-Tunnel recovery: desired cleared ($reason)")
        scope.launch { ptunnelStore.saveDesiredOn(false) }
    }

    private suspend fun tick(scope: CoroutineScope) {
        val context = ptunnelStore.appContext
        val nowMs = System.currentTimeMillis()
        val status = tunnelCoordinator.backendStatus.value
        val active = status.activeTunnels[PTunnelConnect.PTUNNEL_TUNNEL_ID]
        val backendHasPTunnel = active != null
        val otherTunnelActive =
            status.activeTunnels.keys.any { it != PTunnelConnect.PTUNNEL_TUNNEL_ID }
        val usable = PTunnelUnderlyingNetwork.hasUsableUnderlyingNetwork(context)
        val networkType = PTunnelUnderlyingNetwork.currentNetworkType(context)
        val networkIdentity =
            PTunnelUnderlyingNetwork.currentNetworkIdentity(context)
        val desiredOn = PTunnelWalkGuard.desiredOn
        val walkBusy = PTunnelWalkGuard.isBusy || recoveryJob?.isActive == true

        // Manual OFF during recovery: the walk's shouldContinue also
        // aborts, cancelling here just makes it immediate.
        if (!desiredOn && recoveryJob?.isActive == true) {
            recoveryJob?.cancel()
            Timber.i("P-Tunnel recovery: cancelled, desired off")
        }

        val peers = active?.activeConfig?.peers.orEmpty()
        val lastHandshakeSec = peers.mapNotNull { it.lastHandshakeSeconds }
            .maxOrNull()
        val handshakeAgeMs = lastHandshakeSec?.let {
            (nowMs / 1000L - it).coerceAtLeast(0L) * 1000L
        }
        val rxBytes = peers.sumOf { it.rxBytes ?: 0L }
        val txBytes = peers.sumOf { it.txBytes ?: 0L }

        // Restart guard lifetime: early clear on handshake, timeout
        // escape otherwise. Both marked so field logs pin it.
        var guardJustTimedOut = false
        if (guardUntilMs > 0L) {
            when {
                lastHandshakeSec != null &&
                    lastHandshakeSec > guardBaselineHandshakeSec -> {
                    Timber.i("P-Tunnel recovery: guard cleared, handshake landed")
                    guardUntilMs = 0L
                }
                PTunnelRecoveryPolicy.guardTimedOut(
                    nowMs, guardUntilMs, guardBaselineHandshakeSec,
                    lastHandshakeSec,
                ) -> {
                    Timber.i("P-Tunnel recovery: guard timeout, detection resumed")
                    guardUntilMs = 0L
                    guardJustTimedOut = true
                    stallState = PTunnelRecoveryPolicy.StallState()
                }
            }
        }
        val guardActive = PTunnelRecoveryPolicy.guardActive(
            nowMs, guardUntilMs, guardBaselineHandshakeSec, lastHandshakeSec,
        )

        // Feed identity: catches IP Scanner publishes however they
        // landed in the cache (open fetch, 1-minute poll, refresh).
        // Only read/parse the cache when a publish could change a
        // decision (desired, exhausted, or auto), so the 2s tick
        // stays cheap on low-RAM phones when nothing is wanted up.
        val feedIdentity = if (!desiredOn && !autoEnabled &&
            !PTunnelWalkGuard.exhausted
        ) {
            null
        } else {
            ptunnelStore.getEndpointsJson()?.let { raw ->
                runCatching { PTunnelFeedService.parse(raw).endpoints }
                    .getOrNull()
                    ?.let { PTunnelRecoveryPolicy.feedIdentity(it) }
            }
        }
        if (feedIdentity != null) {
            when (
                PTunnelRecoveryPolicy.feedChangeAction(
                    prevIdentity = lastFeedIdentity,
                    newIdentity = feedIdentity,
                    desiredOn = desiredOn,
                    backendHasPTunnel = backendHasPTunnel,
                    usableNetwork = usable,
                    walkBusy = walkBusy,
                    hasVpnPermission = serviceManager.hasVpnPermission(),
                )
            ) {
                PTunnelRecoveryPolicy.FeedChangeAction.RECHECK_WALK -> {
                    Timber.i("P-Tunnel recovery: new feed publish, recheck walk")
                    PTunnelWalkGuard.exhausted = false
                    lastFeedIdentity = feedIdentity
                    triggerWalk(scope, excludeEndpointId = null,
                        startAtFeedHead = true, reason = "feed change")
                    updateNetworkMemory(networkType, usable, networkIdentity)
                    return
                }
                PTunnelRecoveryPolicy.FeedChangeAction.CLEAR_EXHAUSTED_ONLY -> {
                    if (PTunnelWalkGuard.exhausted) {
                        Timber.i(
                            "P-Tunnel recovery: new feed publish, exhausted cleared",
                        )
                    }
                    PTunnelWalkGuard.exhausted = false
                    lastFeedIdentity = feedIdentity
                }
                PTunnelRecoveryPolicy.FeedChangeAction.NONE -> {
                    if (lastFeedIdentity == null) lastFeedIdentity = feedIdentity
                }
            }
        }

        // Network return: one exhausted escape per return transition.
        val networkReturned = usable && !wasUsable && lastNetworkType != null
        if (networkReturned && PTunnelWalkGuard.exhausted) {
            Timber.i("P-Tunnel recovery: network return, exhausted cleared")
            PTunnelWalkGuard.exhausted = false
        }

        // Detector/switch run for a manual desired tunnel, and for an
        // auto tunnel while auto is on (auto still owns start/stop;
        // this only repairs a stalled/switched live tunnel).
        // Adopt desired from a live tunnel when auto is off: a
        // tunnel connected before the update (or restored) has no
        // desired record, yet the user clearly wanted it up — Pro
        // treats a live desired tunnel the same. Auto ON is excluded
        // so adoption never fights auto stop decisions; manual OFF
        // override blocks adoption.
        var effectiveDesired = desiredOn
        if (!desiredOn && !autoEnabled && backendHasPTunnel &&
            !PTunnelWalkGuard.manualOverride
        ) {
            PTunnelWalkGuard.setDesiredOn(true)
            effectiveDesired = true
            Timber.i("P-Tunnel recovery: desired adopted from live tunnel")
            scope.launch { ptunnelStore.saveDesiredOn(true) }
        }
        val wantUp = effectiveDesired || (autoEnabled && backendHasPTunnel)

        // Manual-mode offline rule (user 2026-12-21): wait 1 hour
        // with no internet, only then stop. Auto-only tunnels are
        // excluded (auto owns its stop); manual OFF/takeover/revoke
        // clear desired and with it this timer. Return before 1h
        // resets the timer and the return path reconnects at once.
        val offlineDurationMs = offlineSinceMs?.let { nowMs - it } ?: 0L
        val offline = PTunnelRecoveryPolicy.offlineSample(
            sinceMs = offlineSinceMs,
            nowMs = nowMs,
            desiredManual = effectiveDesired && !autoEnabled,
            usableNetwork = usable,
        )
        offlineSinceMs = offline.sinceMs
        if (offline.stop) {
            Timber.i(
                "P-Tunnel recovery: offline 1h, stopping manual tunnel",
            )
            clearDesired(scope, "offline 1h")
            scope.launch {
                tunnelCoordinator.stopTunnel(
                    PTunnelConnect.PTUNNEL_TUNNEL_ID,
                )
            }
            updateNetworkMemory(networkType, usable, networkIdentity)
            return
        }

        // Pro guard-timeout escape: guard expired and still no
        // handshake after the restart baseline means the restarted
        // endpoint is dead on this path — failover excluding it,
        // never sit in handshake-failure forever.
        if (guardJustTimedOut && wantUp && backendHasPTunnel && usable &&
            !walkBusy
        ) {
            val deadId = ptunnelStore.getConnectedEndpoint()
            Timber.i(
                "P-Tunnel recovery: guard timeout no handshake " +
                    "endpoint=$deadId, failover",
            )
            noHandshakeSinceMs = null
            updateNetworkMemory(networkType, usable, networkIdentity)
            triggerWalk(scope, excludeEndpointId = deadId,
                startAtFeedHead = false, reason = "guard timeout")
            return
        }

        // Handshake-never detector (field case 2026-12-21): tunnel
        // UP, handshake never, rx 0. The stall sample resets on a
        // null handshake age, so this window is its escape.
        val noHandshake = PTunnelRecoveryPolicy.noHandshakeSample(
            sinceMs = noHandshakeSinceMs,
            nowMs = nowMs,
            backendHasPTunnel = backendHasPTunnel,
            wantUp = wantUp,
            usableNetwork = usable,
            guardActive = guardActive,
            handshakeNever = lastHandshakeSec == null,
        )
        noHandshakeSinceMs = noHandshake.sinceMs
        if (noHandshake.dead && !walkBusy) {
            val deadId = ptunnelStore.getConnectedEndpoint()
            Timber.i(
                "P-Tunnel recovery: handshake never for " +
                    "${PTunnelRecoveryPolicy.NO_HANDSHAKE_WINDOW_MS}ms " +
                    "endpoint=$deadId, failover",
            )
            noHandshakeSinceMs = null
            updateNetworkMemory(networkType, usable, networkIdentity)
            triggerWalk(scope, excludeEndpointId = deadId,
                startAtFeedHead = false, reason = "handshake never")
            return
        }

        // Network switch walk (WiFi<->data), guard held until
        // handshake/timeout by triggerWalk.
        if (PTunnelRecoveryPolicy.shouldSwitchWalk(
                prevNetworkType = lastNetworkType,
                newNetworkType = networkType,
                wantUp = wantUp,
                backendHasPTunnel = backendHasPTunnel,
                usableNetwork = usable,
                walkBusy = walkBusy,
                handshakeAgeMs = handshakeAgeMs,
            )
        ) {
            Timber.i(
                "P-Tunnel recovery: network switch " +
                    "$lastNetworkType->$networkType, switch walk",
            )
            updateNetworkMemory(networkType, usable, networkIdentity)
            triggerWalk(scope, excludeEndpointId = null,
                startAtFeedHead = false, reason = "network switch")
            return
        }

        // Identity switch walk (SIM1<->SIM2): type stays Cellular,
        // identity changes. Same gates as the type switch.
        if (PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                prevIdentity = lastNetworkIdentity,
                newIdentity = networkIdentity,
                wantUp = wantUp,
                backendHasPTunnel = backendHasPTunnel,
                usableNetwork = usable,
                walkBusy = walkBusy,
                handshakeAgeMs = handshakeAgeMs,
            )
        ) {
            Timber.i(
                "P-Tunnel recovery: network identity switch " +
                    "$lastNetworkIdentity->$networkIdentity, switch walk",
            )
            updateNetworkMemory(networkType, usable, networkIdentity)
            triggerWalk(scope, excludeEndpointId = null,
                startAtFeedHead = false, reason = "identity switch")
            return
        }

        // Return-from-loss (call cut / internet back): offline >=5s
        // restarts immediately regardless of handshake freshness;
        // short flaps keep the stale-only rule.
        if (networkReturned && wantUp && backendHasPTunnel && !walkBusy &&
            PTunnelRecoveryPolicy.shouldReturnRestart(
                offlineDurationMs, handshakeAgeMs,
            )
        ) {
            Timber.i("P-Tunnel recovery: network return, stale tunnel walk")
            updateNetworkMemory(networkType, usable, networkIdentity)
            triggerWalk(scope, excludeEndpointId = null,
                startAtFeedHead = false, reason = "network return")
            return
        }

        // Backend-gone recovery / takeover.
        when (
            PTunnelRecoveryPolicy.backendGoneAction(
                desiredOn = desiredOn,
                backendHasPTunnel = backendHasPTunnel,
                otherTunnelActive = otherTunnelActive,
                usableNetwork = usable,
                exhausted = PTunnelWalkGuard.exhausted,
                walkBusy = walkBusy,
                hasVpnPermission = serviceManager.hasVpnPermission(),
            )
        ) {
            PTunnelRecoveryPolicy.BackendGoneAction.TAKEOVER_CLEAR_DESIRED -> {
                PTunnelWalkGuard.manualOverride = true
                clearDesired(scope, "other tunnel takeover")
                updateNetworkMemory(networkType, usable, networkIdentity)
                return
            }
            PTunnelRecoveryPolicy.BackendGoneAction.RECOVER -> {
                Timber.i("P-Tunnel recovery: desired tunnel gone, recovery walk")
                updateNetworkMemory(networkType, usable, networkIdentity)
                triggerWalk(scope, excludeEndpointId = null,
                    startAtFeedHead = false, reason = "tunnel gone")
                return
            }
            PTunnelRecoveryPolicy.BackendGoneAction.NONE -> Unit
        }

        // Manual-mode exhausted retry: internet exists and the user
        // wants the tunnel up, so retry every 60s until connected,
        // manual OFF, or internet lost (1h timer then governs).
        if (PTunnelRecoveryPolicy.shouldExhaustedRetry(
                desiredOn = effectiveDesired,
                backendHasPTunnel = backendHasPTunnel,
                usableNetwork = usable,
                exhausted = PTunnelWalkGuard.exhausted,
                walkBusy = walkBusy,
                hasVpnPermission = serviceManager.hasVpnPermission(),
                lastRetryMs = lastExhaustedRetryMs,
                nowMs = nowMs,
            )
        ) {
            Timber.i("P-Tunnel recovery: exhausted retry walk")
            PTunnelWalkGuard.exhausted = false
            lastExhaustedRetryMs = nowMs
            updateNetworkMemory(networkType, usable, networkIdentity)
            triggerWalk(scope, excludeEndpointId = null,
                startAtFeedHead = false, reason = "exhausted retry")
            return
        }

        // Stall detector on the live tunnel.
        if (backendHasPTunnel && wantUp && !walkBusy) {
            val healthy = active?.transportState is Tunnel.State.Up.Healthy
            val verdict = PTunnelRecoveryPolicy.stallSample(
                state = stallState,
                nowMs = nowMs,
                usableNetwork = usable,
                guardActive = guardActive || healthy,
                handshakeAgeMs = handshakeAgeMs,
                rxBytes = rxBytes,
                txBytes = txBytes,
                prevRxBytes = prevRxBytes ?: rxBytes,
                prevTxBytes = prevTxBytes ?: txBytes,
            )
            stallState = verdict.state
            if (verdict.dead) {
                val deadId = ptunnelStore.getConnectedEndpoint()
                Timber.i(
                    "P-Tunnel recovery: dead tunnel detected " +
                        "endpoint=$deadId handshakeAgeMs=$handshakeAgeMs, failover",
                )
                stallState = PTunnelRecoveryPolicy.StallState()
                updateNetworkMemory(networkType, usable, networkIdentity)
                triggerWalk(scope, excludeEndpointId = deadId,
                    startAtFeedHead = false, reason = "dead tunnel")
                prevRxBytes = rxBytes
                prevTxBytes = txBytes
                return
            }
        } else {
            stallState = PTunnelRecoveryPolicy.StallState()
        }

        prevRxBytes = if (backendHasPTunnel) rxBytes else null
        prevTxBytes = if (backendHasPTunnel) txBytes else null
        updateNetworkMemory(networkType, usable, networkIdentity)
    }

    private fun updateNetworkMemory(
        networkType: String,
        usable: Boolean,
        networkIdentity: String?,
    ) {
        lastNetworkType = networkType
        wasUsable = usable
        // Keep the last non-null identity across offline ticks so a
        // SIM change during the outage is still seen on return.
        if (networkIdentity != null) lastNetworkIdentity = networkIdentity
    }

    private fun triggerWalk(
        scope: CoroutineScope,
        excludeEndpointId: String?,
        startAtFeedHead: Boolean,
        reason: String,
    ) {
        if (recoveryJob?.isActive == true) return
        val nowMs = System.currentTimeMillis()
        guardUntilMs = nowMs + PTunnelRecoveryPolicy.RESTART_GUARD_MS
        guardBaselineHandshakeSec = nowMs / 1000L
        stallState = PTunnelRecoveryPolicy.StallState()
        Timber.i(
            "P-Tunnel recovery: walk start ($reason) " +
                "exclude=$excludeEndpointId guardUntilMs=$guardUntilMs",
        )
        recoveryJob = scope.launch {
            val attempted = restoreHandler.tryRecoveryWalk(
                excludeEndpointId = excludeEndpointId,
                startAtFeedHead = startAtFeedHead,
                reason = reason,
            )
            if (PTunnelWalkGuard.exhausted) {
                lastExhaustedRetryMs = System.currentTimeMillis()
            }
            Timber.i(
                "P-Tunnel recovery: walk end ($reason) attempted=$attempted " +
                    "exhausted=${PTunnelWalkGuard.exhausted}",
            )
        }
    }

    private companion object {
        const val TICK_MS = 2_000L
        const val STARTUP_GRACE_MS = 5_000L
    }
}

package com.zaneschepke.wireguardautotunnel.ptunnel

/**
 * Pure decision logic for the Phoenix-Pro-style P-Tunnel recovery merge
 * (v5.8.11). No Android, no coroutines, no server: every rule here is
 * on-device and unit-testable, and the coordinator
 * ([PTunnelRecoveryCoordinator]) only feeds it live samples.
 *
 * Rules carried over from the Pro machinery, adapted to P-Tunnel:
 * - Desired-ON is the user's manual connect intent. It is set by a
 *   manual ON and cleared only by a manual OFF (or a takeover/revoke,
 *   which must never be stolen back). Auto on/off settings are not
 *   read or changed by this policy.
 * - A detector sample taken while there is no usable underlying
 *   network proves nothing (path dead vs endpoint dead), so it waits
 *   and never exhausts or false-kills.
 * - An idle tunnel is never declared dead on handshake age alone:
 *   stall requires tx growth with flat rx over a bounded window
 *   while the handshake is already old. Split-tunnel state cannot
 *   blind this because it reads backend handshake/rx/tx counters,
 *   never a through-tunnel probe.
 * - The restart guard suppresses detection from the restart until a
 *   handshake lands after the restart, with a timeout escape so a
 *   guard can never suppress detection forever.
 * - Exhaustion is escaped exactly once per feed identity change or
 *   network return; a steady state never re-walks in a loop.
 */
object PTunnelRecoveryPolicy {

    /** Handshake must be at least this old before stall can be declared. */
    const val STALL_HANDSHAKE_AGE_MS = 90_000L

    /** Tx-growing / rx-flat window that confirms a stall. */
    const val STALL_WINDOW_MS = 20_000L

    /** Detector suppression after a restart, until handshake or timeout. */
    const val RESTART_GUARD_MS = 30_000L

    /**
     * On a network switch/return, restart-walk only when the last
     * handshake already predates the switch by this much; a fresh
     * handshake means the tunnel likely roamed fine and the stall
     * detector remains the backstop.
     */
    const val SWITCH_HANDSHAKE_AGE_MS = 10_000L

    /**
     * Tunnel UP with handshake never (epoch null) for this long on a
     * usable network is dead (Phoenix Pro detector fires on epoch 0;
     * field case 2026-12-21: uptime 18s, handshake never, rx 0).
     * The stall sample cannot see it: handshake age is null, so it
     * resets forever without this separate window.
     */
    const val NO_HANDSHAKE_WINDOW_MS = 12_000L

    /** Manual-mode rule (user 2026-12-21): wait this long with no
     * internet before stopping; internet return before it reconnects. */
    const val OFFLINE_STOP_MS = 3_600_000L

    /** Offline at least this long -> return restarts immediately,
     * regardless of handshake freshness. Shorter flaps keep the
     * stale-only return rule. */
    const val RETURN_RESTART_MIN_OFFLINE_MS = 5_000L

    /** Exhausted retry cadence while internet exists (manual mode:
     * any disconnect reconnects; bounded, never a tight loop). */
    const val EXHAUSTED_RETRY_MS = 60_000L

    /** Stop-on-no-internet confirm (user 2026-12-21, Pro-like): only
     * when the toggle AND auto are ON, and only after this long with
     * continuously no usable internet. Return inside it cancels. */
    const val STOP_ON_NO_INTERNET_CONFIRM_MS = 5_000L

    fun shouldStopOnNoInternet(
        autoEnabled: Boolean,
        stopToggleEnabled: Boolean,
        tunnelActive: Boolean,
        usableNetwork: Boolean,
        noUsableForMs: Long,
    ): Boolean =
        autoEnabled && stopToggleEnabled && tunnelActive &&
            !usableNetwork && noUsableForMs >= STOP_ON_NO_INTERNET_CONFIRM_MS

    enum class BackendGoneAction {
        /** Nothing to do (not desired, offline, exhausted, busy, takeover). */
        NONE,

        /** Desired-ON tunnel is gone on a usable network: recovery walk. */
        RECOVER,

        /** Another tunnel is active: clear desired, never steal it back. */
        TAKEOVER_CLEAR_DESIRED,
    }

    fun backendGoneAction(
        desiredOn: Boolean,
        backendHasPTunnel: Boolean,
        otherTunnelActive: Boolean,
        usableNetwork: Boolean,
        exhausted: Boolean,
        walkBusy: Boolean,
        hasVpnPermission: Boolean,
    ): BackendGoneAction {
        if (otherTunnelActive && desiredOn) {
            return BackendGoneAction.TAKEOVER_CLEAR_DESIRED
        }
        if (!desiredOn || backendHasPTunnel) return BackendGoneAction.NONE
        if (!usableNetwork || exhausted || walkBusy || !hasVpnPermission) {
            return BackendGoneAction.NONE
        }
        return BackendGoneAction.RECOVER
    }

    /** Stall tracking state; [sinceMs] null means no stall window is open. */
    data class StallState(
        val sinceMs: Long? = null,
        val rxAtStart: Long = 0L,
        val txAtStart: Long = 0L,
    )

    data class StallVerdict(val state: StallState, val dead: Boolean)

    /**
     * One detector sample. [prevRxBytes]/[prevTxBytes] are the previous
     * sample's counters (pass the current values on the first sample).
     * Dead is returned only when every gate holds at once: usable
     * network, guard inactive, handshake old, tx grew since the last
     * sample, rx did not, and that has held for [STALL_WINDOW_MS].
     * Any sample that breaks a gate resets the window.
     */
    fun stallSample(
        state: StallState,
        nowMs: Long,
        usableNetwork: Boolean,
        guardActive: Boolean,
        handshakeAgeMs: Long?,
        rxBytes: Long,
        txBytes: Long,
        prevRxBytes: Long,
        prevTxBytes: Long,
    ): StallVerdict {
        val reset = StallVerdict(StallState(), dead = false)
        if (!usableNetwork || guardActive) return reset
        if (handshakeAgeMs == null || handshakeAgeMs < STALL_HANDSHAKE_AGE_MS) {
            return reset
        }
        if (rxBytes > prevRxBytes) return reset
        if (txBytes <= prevTxBytes) return reset
        val since = state.sinceMs
        if (since == null) {
            return StallVerdict(
                StallState(sinceMs = nowMs, rxAtStart = rxBytes, txAtStart = txBytes),
                dead = false,
            )
        }
        if (rxBytes > state.rxAtStart) return reset
        val dead = nowMs - since >= STALL_WINDOW_MS &&
            txBytes > state.txAtStart
        return StallVerdict(state, dead = dead)
    }

    data class NoHandshakeVerdict(val sinceMs: Long?, val dead: Boolean)

    /**
     * One no-handshake sample: dead only when the tunnel is up,
     * wanted up, on a usable network, outside the restart guard,
     * and the handshake has never landed for [NO_HANDSHAKE_WINDOW_MS].
     * Offline, guard, unwanted, or a landed handshake resets.
     */
    fun noHandshakeSample(
        sinceMs: Long?,
        nowMs: Long,
        backendHasPTunnel: Boolean,
        wantUp: Boolean,
        usableNetwork: Boolean,
        guardActive: Boolean,
        handshakeNever: Boolean,
    ): NoHandshakeVerdict {
        if (!backendHasPTunnel || !wantUp || !usableNetwork ||
            guardActive || !handshakeNever
        ) {
            return NoHandshakeVerdict(null, dead = false)
        }
        val since = sinceMs ?: return NoHandshakeVerdict(nowMs, dead = false)
        return NoHandshakeVerdict(
            since,
            dead = nowMs - since >= NO_HANDSHAKE_WINDOW_MS,
        )
    }

    /**
     * Restart guard lifetime: set at a restart with
     * guardUntilMs = restartMs + [RESTART_GUARD_MS] and
     * baselineHandshakeSec = restart time in epoch seconds. The guard
     * clears early when a handshake lands strictly after the baseline,
     * and always clears at [guardUntilMs] (timeout escape).
     */
    fun guardActive(
        nowMs: Long,
        guardUntilMs: Long,
        baselineHandshakeSec: Long,
        lastHandshakeSec: Long?,
    ): Boolean {
        if (guardUntilMs <= 0L) return false
        if (lastHandshakeSec != null && lastHandshakeSec > baselineHandshakeSec) {
            return false
        }
        return nowMs < guardUntilMs
    }

    fun guardTimedOut(
        nowMs: Long,
        guardUntilMs: Long,
        baselineHandshakeSec: Long,
        lastHandshakeSec: Long?,
    ): Boolean {
        if (guardUntilMs <= 0L || nowMs < guardUntilMs) return false
        return lastHandshakeSec == null ||
            lastHandshakeSec <= baselineHandshakeSec
    }

    /**
     * Network-switch walk trigger: a real type change between two
     * usable types (WiFi <-> Cellular/Ethernet) while the tunnel is
     * up, the user/auto wants it up, and the handshake predates the
     * switch. A change to/from Disconnected is the auto flow's and
     * the network-return path's business, never a switch walk.
     */
    fun shouldSwitchWalk(
        prevNetworkType: String?,
        newNetworkType: String,
        wantUp: Boolean,
        backendHasPTunnel: Boolean,
        usableNetwork: Boolean,
        walkBusy: Boolean,
        handshakeAgeMs: Long?,
    ): Boolean {
        if (!wantUp || !backendHasPTunnel || !usableNetwork || walkBusy) {
            return false
        }
        if (prevNetworkType == null || prevNetworkType == newNetworkType) {
            return false
        }
        if (prevNetworkType == TYPE_DISCONNECTED ||
            newNetworkType == TYPE_DISCONNECTED
        ) {
            return false
        }
        return handshakeAgeMs == null ||
            handshakeAgeMs >= SWITCH_HANDSHAKE_AGE_MS
    }

    /**
     * Identity-switch walk (SIM1<->SIM2, interface change): same
     * gates as the type switch. First observation is a baseline,
     * never a switch; a null new identity is offline, handled by
     * the return path, never a switch walk.
     */
    fun shouldIdentitySwitchWalk(
        prevIdentity: String?,
        newIdentity: String?,
        wantUp: Boolean,
        backendHasPTunnel: Boolean,
        usableNetwork: Boolean,
        walkBusy: Boolean,
        handshakeAgeMs: Long?,
    ): Boolean {
        if (!wantUp || !backendHasPTunnel || !usableNetwork || walkBusy) {
            return false
        }
        if (prevIdentity == null || newIdentity == null ||
            prevIdentity == newIdentity
        ) {
            return false
        }
        return handshakeAgeMs == null ||
            handshakeAgeMs >= SWITCH_HANDSHAKE_AGE_MS
    }

    data class OfflineVerdict(val sinceMs: Long?, val stop: Boolean)

    /**
     * Manual-mode offline timer: only a desired-ON manual tunnel
     * (auto-only excluded, auto owns its stop) accumulates offline
     * time; usable internet or no desired resets it. Stop only
     * after [OFFLINE_STOP_MS] continuously offline.
     */
    fun offlineSample(
        sinceMs: Long?,
        nowMs: Long,
        desiredManual: Boolean,
        usableNetwork: Boolean,
    ): OfflineVerdict {
        if (!desiredManual || usableNetwork) {
            return OfflineVerdict(null, stop = false)
        }
        val since = sinceMs ?: return OfflineVerdict(nowMs, stop = false)
        return OfflineVerdict(since, stop = nowMs - since >= OFFLINE_STOP_MS)
    }

    /** Return restart: long outage restarts at once even with a
     * fresh-looking handshake (the flow died with the old path);
     * short flaps keep the stale-only rule. */
    fun shouldReturnRestart(
        offlineDurationMs: Long,
        handshakeAgeMs: Long?,
    ): Boolean {
        if (offlineDurationMs >= RETURN_RESTART_MIN_OFFLINE_MS) return true
        return handshakeAgeMs == null ||
            handshakeAgeMs >= SWITCH_HANDSHAKE_AGE_MS
    }

    /** Exhausted retry while internet exists: desired, disconnected,
     * usable, exhausted, not busy, permission held, cadence elapsed
     * (first retry immediate, then every [EXHAUSTED_RETRY_MS]). */
    fun shouldExhaustedRetry(
        desiredOn: Boolean,
        backendHasPTunnel: Boolean,
        usableNetwork: Boolean,
        exhausted: Boolean,
        walkBusy: Boolean,
        hasVpnPermission: Boolean,
        lastRetryMs: Long?,
        nowMs: Long,
    ): Boolean {
        if (!desiredOn || backendHasPTunnel || !usableNetwork ||
            !exhausted || walkBusy || !hasVpnPermission
        ) {
            return false
        }
        return lastRetryMs == null || nowMs - lastRetryMs >= EXHAUSTED_RETRY_MS
    }

    /** Identity of a published feed: endpoint ids in published order. */
    fun feedIdentity(endpoints: List<EndpointInfo>): String =
        endpoints.joinToString(",") { it.id }

    enum class FeedChangeAction {
        NONE,

        /** New publish landed: clear exhausted, do not disturb anything. */
        CLEAR_EXHAUSTED_ONLY,

        /** New publish + desired-ON + disconnected: one recheck walk. */
        RECHECK_WALK,
    }

    fun feedChangeAction(
        prevIdentity: String?,
        newIdentity: String,
        desiredOn: Boolean,
        backendHasPTunnel: Boolean,
        usableNetwork: Boolean,
        walkBusy: Boolean,
        hasVpnPermission: Boolean,
    ): FeedChangeAction {
        // First observation in a process is the baseline, not a change.
        if (prevIdentity == null || prevIdentity == newIdentity) {
            return FeedChangeAction.NONE
        }
        if (desiredOn && !backendHasPTunnel && usableNetwork &&
            !walkBusy && hasVpnPermission
        ) {
            return FeedChangeAction.RECHECK_WALK
        }
        return FeedChangeAction.CLEAR_EXHAUSTED_ONLY
    }

    /**
     * Recovery candidates with the dead endpoint excluded precisely.
     * When exclusion would leave nothing (single-endpoint feed), the
     * original list is kept: retrying the only endpoint after the
     * guard is better than guaranteeing no connection.
     */
    fun recoveryCandidates(
        candidates: List<EndpointInfo>,
        excludeEndpointId: String?,
    ): List<EndpointInfo> {
        if (excludeEndpointId == null) return candidates
        val filtered = candidates.filter { it.id != excludeEndpointId }
        return filtered.ifEmpty { candidates }
    }

    const val TYPE_DISCONNECTED = "Disconnected"
}

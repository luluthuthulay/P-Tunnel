package com.zaneschepke.wireguardautotunnel.ptunnel

import com.wgtunnel.backend.Tunnel
import com.zaneschepke.networkmonitor.StableNetworkEngine
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelCoordinator
import com.zaneschepke.wireguardautotunnel.service.ServiceManager
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Restores the P-Tunnel tunnel under WG Tunnel's StartupCoordinator policy,
 * without inventing an always-on rule and without a Room row for P-Tunnel
 * (so the home tunnel list is never polluted with a synthetic row).
 *
 * Why a handler is needed at all: the P-Tunnel tunnel is transient
 * (id -1, see [PTunnelConnect]). WG Tunnel's sticky/package-replace path
 * resolves last-active ids through TunnelRepository.getById with
 * mapNotNull (StartupCoordinator.kt, restoreRuntimeState), so -1 would be
 * dropped and then pruned from the stored list. This handler therefore
 * resolves P-Tunnel from its own app-private store instead of Room, while
 * StartupCoordinator keeps every WG gate and precedence rule intact
 * (see StartupCoordinator.kt: AutoTunnel first, then the restore gate,
 * revoked means clear-and-skip).
 *
 * Last-active record: PTunnelStore's stored connected endpoint. It is
 * saved on a successful connect and cleared on a manual disconnect
 * (SharedAppViewModel.stopPTunnel), so it survives a reboot / process
 * death exactly when P-Tunnel was up at shutdown, and is absent when the
 * user had disconnected. No separate flag is needed, and no new
 * persistence is introduced.
 *
 * Restored endpoint: the stored connected endpoint (the last-active
 * tunnel, as WG restores last-active tunnels), NOT a fresh feed #1 and
 * NOT a network fetch — boot restore must not depend on the network
 * being ready. If the stored endpoint is no longer in the cached feed,
 * it is still used as-is (ip:port from the stored id), because the
 * endpoint itself is what was last active.
 *
 * Returns true only when a restore start was actually attempted (a
 * config could be built from a stored conf + endpoint). A false return
 * means "P-Tunnel was not restorable here" and the caller should fall
 * through to the normal WG path (Room default / Room last-active).
 * Note: an attempted start may still no-op inside TunnelCoordinator if
 * VPN permission is gone — that mirrors WG's boot path, which also
 * calls startTunnel and returns without trying another tunnel.
 *
 * Never logs the conf text or key material; only ids and presence.
 *
 * Boot auto ([tryBootAuto]) is separate from [tryRestore]: it runs only
 * in the AutoTunnel branch (after the service starts, which holds the
 * process foreground), waits for usable internet, then probe-walks the
 * effective list (cached feed, else bundled trio) last-connected-first
 * with the same probe-first helper as the ViewModel walk. The instant
 * single-attempt [tryRestore] stays the path everywhere else, so the
 * default/sticky branches keep their no-network-dependency behavior.
 */
class PTunnelRestoreHandler(
    private val ptunnelStore: PTunnelStore,
    private val tunnelCoordinator: TunnelCoordinator,
    private val serviceManager: ServiceManager,
    private val stableNetworkEngine: StableNetworkEngine,
) {

    /** True when P-Tunnel was last-active at process death (stored endpoint present). */
    suspend fun isLastActive(): Boolean {
        return ptunnelStore.getConnectedEndpoint() != null &&
            ptunnelStore.getBaseConf() != null
    }

    /** Clears the P-Tunnel last-active record (mirrors WG's clear on VPN revoke). */
    suspend fun clearLastActive() {
        ptunnelStore.clearConnectedEndpoint()
    }

    suspend fun tryRestore(): Boolean {
        val storedId = ptunnelStore.getConnectedEndpoint() ?: return false
        val baseConf = ptunnelStore.getBaseConf() ?: return false
        val endpoint = parseStoredEndpoint(storedId) ?: return false
        val config =
            try {
                PTunnelConnect.buildConfig(baseConf, endpoint)
            } catch (_: Exception) {
                // Stored conf has no Endpoint line: cannot restore, and
                // must not invent one. Fall through to the normal path.
                return false
            }
        Timber.d("P-Tunnel restore: starting last-active endpoint ${endpoint.id}")
        tunnelCoordinator.startTunnel(config)
        return true
    }

    private fun parseStoredEndpoint(storedId: String): EndpointInfo? {
        val trimmed = storedId.trim()
        if (trimmed.isEmpty()) return null
        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon <= 0) return null
        val ip = trimmed.substring(0, lastColon)
        val port = trimmed.substring(lastColon + 1).toIntOrNull() ?: 500
        if (ip.isBlank()) return null
        return EndpointInfo(ip = ip, port = port)
    }

    /**
     * Boot auto (WG-style): on boot, once usable internet is available,
     * auto-connect the LAST-CONNECTED endpoint, probe-walking to the
     * next responder on failure exactly like the ViewModel walk
     * (probe rounds pick responders; success stops at once; exhaustion
     * stops until a manual ON).
     *
     * Gates (all must hold, else false = "not applicable"):
     * - a base conf is stored, and either a last-connected record
     *   exists OR a cached feed exists OR the bundled trio (fresh
     *   install, never connected: the cached feed is the implicit
     *   config, walk starts at feed #1 — WG pre-configured-tunnel
     *   rule; with no cache the trio is the list);
     * - VPN permission is granted (auto never requests permission);
     * - no other P-Tunnel walk holds [PTunnelWalkGuard].
     *
     * Network: waits up to [BOOT_NETWORK_WAIT_MS] for usable internet.
     * On timeout it falls back to a single start of the last-connected
     * endpoint (the old tryRestore behavior): the tunnel itself
     * handshakes when the network arrives, instead of burning the walk
     * on 40 futile handshake timeouts with no network at all.
     *
     * Returns true when a start or walk was attempted (the boot slot is
     * claimed; callers must not fall through to a Room default). Runs
     * only where a foreground service holds the process (the AutoTunnel
     * branch, after the service starts); the instant single-attempt
     * [tryRestore] stays the path everywhere else.
     */
    suspend fun tryBootAuto(): Boolean = walkEffectiveList(
        waitForUsableMs = BOOT_NETWORK_WAIT_MS,
        excludeEndpointId = null,
        startAtFeedHead = false,
        requireDesired = false,
        singleStartFallback = true,
        reason = "boot auto",
    )

    /**
     * Recovery walk (v5.8.11 Pro-logic merge): the same probe-first
     * walk as boot auto, driven by [PTunnelRecoveryCoordinator] when
     * a desired-ON tunnel died/stalled, the network switched, the
     * feed changed, or the network returned after exhaustion.
     * Differences from boot auto, all deliberate:
     * - no usable-network wait: the coordinator already gated on a
     *   live usable network, and a walk into a dead network must
     *   abort without exhausting instead of burning candidates;
     * - [excludeEndpointId] (the proven-dead endpoint) is removed
     *   precisely when alternatives exist;
     * - [startAtFeedHead] starts at the new publish's #1 (feed
     *   recheck) instead of the last-connected endpoint;
     * - desired-ON is rechecked before every round/attempt, so a
     *   manual OFF during recovery aborts the walk (manual wins).
     * Returns false when gated out before any attempt (no conf, no
     * permission, walk busy, offline, desired cleared).
     */
    suspend fun tryRecoveryWalk(
        excludeEndpointId: String? = null,
        startAtFeedHead: Boolean = false,
        reason: String,
    ): Boolean = walkEffectiveList(
        waitForUsableMs = 0L,
        excludeEndpointId = excludeEndpointId,
        startAtFeedHead = startAtFeedHead,
        requireDesired = true,
        singleStartFallback = false,
        reason = reason,
    )

    private suspend fun walkEffectiveList(
        waitForUsableMs: Long,
        excludeEndpointId: String?,
        startAtFeedHead: Boolean,
        requireDesired: Boolean,
        singleStartFallback: Boolean,
        reason: String,
    ): Boolean {
        // WG pre-configured-tunnel rule (user 2026-11-01): a fresh
        // install that never connected can still auto-connect, like
        // WG's stored tunnel that was configured but never manually
        // started. The cached feed is the implicit config: with no
        // stored last-connected id, the walk starts at feed #1
        // (orderedWalk with a null start id). Base conf + cached feed
        // both arrive on the first app open (prefetch), so this only
        // runs after settings were opened at least once — never on a
        // truly untouched install with no feed at all. v5.8.9: with no
        // cached feed the bundled trio is the effective list, so a
        // first open whose conf arrived but whose feed failed can
        // still auto-connect.
        // Recovery walks come in two flavours: desired-ON (manual
        // tunnel; desired must stay on) and auto-only stall repair
        // (desired off, auto owns the tunnel; a manual OFF override
        // must stop the walk). Snapshot which one this is at start.
        val desiredAtStart = PTunnelWalkGuard.desiredOn
        if (requireDesired && !desiredAtStart &&
            PTunnelWalkGuard.manualOverride
        ) {
            return false
        }
        val storedId = ptunnelStore.getConnectedEndpoint()
        val baseConf = ptunnelStore.getBaseConf() ?: return false
        if (!serviceManager.hasVpnPermission()) return false
        if (!PTunnelWalkGuard.tryAcquire()) return false
        try {
            val usable =
                if (waitForUsableMs > 0L) {
                    withTimeoutOrNull(waitForUsableMs) {
                        stableNetworkEngine.stableState.mapNotNull { it?.state }
                            .first { it.hasUsableNetwork() }
                    }
                } else if (
                    PTunnelUnderlyingNetwork.hasUsableUnderlyingNetwork(
                        ptunnelStore.appContext,
                    )
                ) {
                    Unit
                } else {
                    null
                }
            if (usable == null) {
                if (!singleStartFallback) {
                    // Recovery gated on a live network by the
                    // coordinator; if it vanished in between, abort
                    // without exhausting so network return retries.
                    Timber.i("P-Tunnel recovery ($reason): no usable network, not walking")
                    return false
                }
                // No usable network yet: only a stored endpoint can
                // single-start (the tunnel handshakes when the network
                // arrives). A fresh install with no stored id has
                // nothing to single-start; the next network change
                // re-triggers this walk.
                val endpoint = storedId?.let { parseStoredEndpoint(it) } ?: return false
                val config =
                    try {
                        PTunnelConnect.buildConfig(baseConf, endpoint)
                    } catch (_: Exception) {
                        return false
                    }
                Timber.d("P-Tunnel boot auto: no usable network yet, single start of last-connected ${endpoint.id}")
                tunnelCoordinator.startTunnel(config)
                return true
            }
            val cached =
                ptunnelStore.getEndpointsJson()?.let { raw ->
                    runCatching { PTunnelFeedService.parse(raw).endpoints }.getOrNull()
                }.orEmpty()
            val storedEndpoint = storedId?.let { parseStoredEndpoint(it) }
            val effective = PTunnelConnect.effectiveList(
                when {
                    storedEndpoint == null -> cached
                    cached.any { it.id == storedEndpoint.id } -> cached
                    else -> listOf(storedEndpoint) + cached
                },
            )
            val candidates = PTunnelRecoveryPolicy.recoveryCandidates(
                effective,
                excludeEndpointId,
            )
            if (candidates.isEmpty()) return false
            val startId = when {
                startAtFeedHead -> candidates.first().id
                excludeEndpointId != null && excludeEndpointId == storedId ->
                    candidates.first().id
                else -> storedId
            }
            // v5.8.9 probe-first (Phoenix R1/R2/R4), shared helper with
            // the ViewModel walk: probe rounds pick the responders, one
            // tunnel attempt per responder (last-connected first when it
            // answered), re-roll up to 3 empty rounds. The mid-walk
            // network-loss rule is the helper's shouldContinue: stop
            // WITHOUT exhausting, so the next network-return trigger
            // re-runs the walk.
            val prober = PTunnelProber.fromBaseConf(baseConf)
            val context = ptunnelStore.appContext
            val result = PTunnelProbeWalk.run(
                candidates = candidates,
                startId = startId,
                prober = prober,
                shouldContinue = {
                    PTunnelUnderlyingNetwork.hasUsableUnderlyingNetwork(context) &&
                        (!requireDesired ||
                            if (desiredAtStart) {
                                PTunnelWalkGuard.desiredOn
                            } else {
                                !PTunnelWalkGuard.manualOverride
                            })
                },
                attempt = { walkAttempt ->
                    if (requireDesired &&
                        !(if (desiredAtStart) {
                            PTunnelWalkGuard.desiredOn
                        } else {
                            !PTunnelWalkGuard.manualOverride
                        })
                    ) {
                        return@run PTunnelProbeWalk.AttemptOutcome.ABORT
                    }
                    val candidate = walkAttempt.endpoint
                    val config =
                        try {
                            PTunnelConnect.buildConfig(
                                baseConf,
                                candidate,
                                walkAttempt.localPort,
                            )
                        } catch (e: Exception) {
                            PTunnelDiagnostics.report(context, "connect", candidate, e)
                            null
                        }
                    if (config == null) {
                        PTunnelProbeWalk.AttemptOutcome.FAILED
                    } else {
                        tunnelCoordinator.startTunnel(config)
                        if (awaitBootHandshake()) {
                            ptunnelStore.saveConnectedEndpoint(candidate.id)
                            Timber.d("P-Tunnel boot auto: connected ${candidate.id}")
                            PTunnelProbeWalk.AttemptOutcome.CONNECTED
                        } else {
                            tunnelCoordinator.stopTunnel(PTunnelConnect.PTUNNEL_TUNNEL_ID)
                            PTunnelDiagnostics.report(
                                context,
                                "connect",
                                candidate,
                                TimeoutException("handshake timeout"),
                                handshakeElapsedMs = BOOT_HANDSHAKE_TIMEOUT_MS,
                            )
                            PTunnelProbeWalk.AttemptOutcome.FAILED
                        }
                    }
                },
            )
            return when (result) {
                is PTunnelProbeWalk.Result.Connected -> {
                    PTunnelWalkGuard.exhausted = false
                    Timber.i(
                        "P-Tunnel walk ($reason): connected ${result.endpoint.id}",
                    )
                    true
                }
                PTunnelProbeWalk.Result.Exhausted -> {
                    PTunnelWalkGuard.exhausted = true
                    Timber.i("P-Tunnel walk ($reason): no endpoint connected, exhausted")
                    true
                }
                PTunnelProbeWalk.Result.Aborted -> {
                    // Network lost / manual OFF mid-walk: stop without
                    // exhausting — the next trigger re-runs the walk.
                    Timber.i("P-Tunnel walk ($reason): aborted without exhausting")
                    true
                }
            }
        } finally {
            PTunnelWalkGuard.release()
        }
    }

    /**
     * Same handshake rule as the ViewModel walk: backend Healthy, or a
     * peer handshake timestamp at or after this attempt started, within
     * [BOOT_HANDSHAKE_TIMEOUT_MS] (must match the ViewModel's
     * PTUNNEL_HANDSHAKE_TIMEOUT_MS).
     */
    private suspend fun awaitBootHandshake(): Boolean {
        val attemptStartSec = System.currentTimeMillis() / 1000
        val deadline = System.currentTimeMillis() + BOOT_HANDSHAKE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val active =
                tunnelCoordinator.backendStatus.value
                    .activeTunnels[PTunnelConnect.PTUNNEL_TUNNEL_ID]
            if (active != null) {
                val healthy = active.transportState is Tunnel.State.Up.Healthy
                val handshakeLanded =
                    active.activeConfig?.peers?.any { peer ->
                        val last = peer.lastHandshakeSeconds
                        last != null && last >= attemptStartSec - 2
                    } == true
                if (healthy || handshakeLanded) return true
            }
            delay(250)
        }
        return false
    }

    private companion object {
        /** Max wait for usable internet at boot before the single-start fallback. */
        const val BOOT_NETWORK_WAIT_MS = 120_000L

        /** Per-candidate handshake wait for the boot walk (same as the ViewModel walk). */
        const val BOOT_HANDSHAKE_TIMEOUT_MS = 5_000L
    }
}

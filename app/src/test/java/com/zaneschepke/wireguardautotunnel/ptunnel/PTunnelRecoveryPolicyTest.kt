package com.zaneschepke.wireguardautotunnel.ptunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5.8.11 Pro-logic merge policy tests. Negative controls are built
 * in: every "must act" assertion is paired with the gated variant
 * that must not act, so a policy that always answers NONE (the old
 * v5.8.10 behaviour: no detector, no desired recovery, no feed
 * recheck) fails this suite, and a policy that always acts fails
 * the gated halves.
 */
class PTunnelRecoveryPolicyTest {

    private fun ep(ip: String) = EndpointInfo(ip, 500)

    // --- Desired-ON backend-gone recovery ---

    @Test
    fun `desired tunnel gone on usable network recovers even with auto off`() {
        // Auto state is not even an input: manual desired-ON alone
        // drives recovery. Old behaviour returned nothing here.
        assertEquals(
            PTunnelRecoveryPolicy.BackendGoneAction.RECOVER,
            PTunnelRecoveryPolicy.backendGoneAction(
                desiredOn = true,
                backendHasPTunnel = false,
                otherTunnelActive = false,
                usableNetwork = true,
                exhausted = false,
                walkBusy = false,
                hasVpnPermission = true,
            ),
        )
    }

    @Test
    fun `manual off never recovers`() {
        assertEquals(
            PTunnelRecoveryPolicy.BackendGoneAction.NONE,
            PTunnelRecoveryPolicy.backendGoneAction(
                desiredOn = false,
                backendHasPTunnel = false,
                otherTunnelActive = false,
                usableNetwork = true,
                exhausted = false,
                walkBusy = false,
                hasVpnPermission = true,
            ),
        )
    }

    @Test
    fun `offline exhausted busy and permissionless all wait without recovering`() {
        val base = { usable: Boolean, exhausted: Boolean, busy: Boolean, perm: Boolean ->
            PTunnelRecoveryPolicy.backendGoneAction(
                desiredOn = true,
                backendHasPTunnel = false,
                otherTunnelActive = false,
                usableNetwork = usable,
                exhausted = exhausted,
                walkBusy = busy,
                hasVpnPermission = perm,
            )
        }
        val none = PTunnelRecoveryPolicy.BackendGoneAction.NONE
        assertEquals(none, base(false, false, false, true))
        assertEquals(none, base(true, true, false, true))
        assertEquals(none, base(true, false, true, true))
        assertEquals(none, base(true, false, false, false))
    }

    @Test
    fun `other tunnel takeover clears desired instead of stealing back`() {
        assertEquals(
            PTunnelRecoveryPolicy.BackendGoneAction.TAKEOVER_CLEAR_DESIRED,
            PTunnelRecoveryPolicy.backendGoneAction(
                desiredOn = true,
                backendHasPTunnel = false,
                otherTunnelActive = true,
                usableNetwork = true,
                exhausted = false,
                walkBusy = false,
                hasVpnPermission = true,
            ),
        )
    }

    // --- Stall detector ---

    private fun sample(
        state: PTunnelRecoveryPolicy.StallState,
        nowMs: Long,
        usable: Boolean = true,
        guard: Boolean = false,
        handshakeAgeMs: Long? = 180_000L,
        rx: Long,
        tx: Long,
        prevRx: Long,
        prevTx: Long,
    ) = PTunnelRecoveryPolicy.stallSample(
        state, nowMs, usable, guard, handshakeAgeMs, rx, tx, prevRx, prevTx,
    )

    @Test
    fun `tx growing rx flat old handshake declares dead after the window`() {
        var state = PTunnelRecoveryPolicy.StallState()
        var verdict = sample(state, 0L, rx = 100, tx = 100, prevRx = 100, prevTx = 50)
        assertFalse(verdict.dead)
        state = verdict.state
        verdict = sample(
            state, PTunnelRecoveryPolicy.STALL_WINDOW_MS,
            rx = 100, tx = 300, prevRx = 100, prevTx = 200,
        )
        assertTrue(verdict.dead)
    }

    @Test
    fun `idle tunnel with ancient handshake is never declared dead`() {
        var state = PTunnelRecoveryPolicy.StallState()
        // Tx never grows: no traffic attempted, handshake age alone
        // must not kill it, however long the samples run.
        for (t in 0L..600_000L step 10_000L) {
            val verdict = sample(
                state, t, handshakeAgeMs = 3_600_000L,
                rx = 100, tx = 100, prevRx = 100, prevTx = 100,
            )
            assertFalse("idle sample at $t declared dead", verdict.dead)
            state = verdict.state
        }
    }

    @Test
    fun `offline and guard samples reset the stall window`() {
        var state = PTunnelRecoveryPolicy.StallState()
        state = sample(state, 0L, rx = 100, tx = 100, prevRx = 100, prevTx = 50).state
        // Offline sample in the middle: window resets, so the sample
        // after the window length is a fresh window, not a death.
        state = sample(
            state, 10_000L, usable = false,
            rx = 100, tx = 200, prevRx = 100, prevTx = 100,
        ).state
        val afterOffline = sample(
            state, 10_000L + PTunnelRecoveryPolicy.STALL_WINDOW_MS,
            rx = 100, tx = 400, prevRx = 100, prevTx = 300,
        )
        assertFalse(afterOffline.dead)

        state = sample(
            PTunnelRecoveryPolicy.StallState(), 0L,
            rx = 100, tx = 100, prevRx = 100, prevTx = 50,
        ).state
        state = sample(
            state, 10_000L, guard = true,
            rx = 100, tx = 200, prevRx = 100, prevTx = 100,
        ).state
        val afterGuard = sample(
            state, 10_000L + PTunnelRecoveryPolicy.STALL_WINDOW_MS,
            rx = 100, tx = 400, prevRx = 100, prevTx = 300,
        )
        assertFalse(afterGuard.dead)
    }

    @Test
    fun `rx growth and fresh handshake both reset the stall window`() {
        var state = sample(
            PTunnelRecoveryPolicy.StallState(), 0L,
            rx = 100, tx = 100, prevRx = 100, prevTx = 50,
        ).state
        val rxGrew = sample(
            state, PTunnelRecoveryPolicy.STALL_WINDOW_MS,
            rx = 500, tx = 300, prevRx = 100, prevTx = 200,
        )
        assertFalse(rxGrew.dead)

        state = sample(
            PTunnelRecoveryPolicy.StallState(), 0L,
            rx = 100, tx = 100, prevRx = 100, prevTx = 50,
        ).state
        val freshHandshake = sample(
            state, PTunnelRecoveryPolicy.STALL_WINDOW_MS,
            handshakeAgeMs = 5_000L,
            rx = 100, tx = 300, prevRx = 100, prevTx = 200,
        )
        assertFalse(freshHandshake.dead)
    }

    // --- Restart guard lifetime ---

    @Test
    fun `guard suppresses until handshake lands then clears early`() {
        val until = 30_000L
        val baseline = 100L
        assertTrue(
            PTunnelRecoveryPolicy.guardActive(10_000L, until, baseline, 100L),
        )
        // Handshake after the restart baseline: guard clears at once,
        // it does not wait for the timeout (vc125 lifetime rule).
        assertFalse(
            PTunnelRecoveryPolicy.guardActive(10_000L, until, baseline, 105L),
        )
    }

    @Test
    fun `guard always escapes at timeout without a handshake`() {
        val until = 30_000L
        assertFalse(
            PTunnelRecoveryPolicy.guardActive(30_000L, until, 100L, 100L),
        )
        assertTrue(
            PTunnelRecoveryPolicy.guardTimedOut(30_000L, until, 100L, 100L),
        )
        assertFalse(
            PTunnelRecoveryPolicy.guardTimedOut(30_000L, until, 100L, 105L),
        )
        assertFalse(
            PTunnelRecoveryPolicy.guardTimedOut(29_999L, until, 100L, 100L),
        )
    }

    // --- Network switch walk ---

    @Test
    fun `wifi to cellular with stale handshake switch-walks`() {
        assertTrue(
            PTunnelRecoveryPolicy.shouldSwitchWalk(
                prevNetworkType = "Wifi",
                newNetworkType = "Cellular",
                wantUp = true,
                backendHasPTunnel = true,
                usableNetwork = true,
                walkBusy = false,
                handshakeAgeMs = 60_000L,
            ),
        )
        assertTrue(
            PTunnelRecoveryPolicy.shouldSwitchWalk(
                prevNetworkType = "Cellular",
                newNetworkType = "Wifi",
                wantUp = true,
                backendHasPTunnel = true,
                usableNetwork = true,
                walkBusy = false,
                handshakeAgeMs = null,
            ),
        )
    }

    @Test
    fun `switch walk gated by fresh handshake same type disconnect and wantUp`() {
        val base = { prev: String?, new: String, want: Boolean, age: Long? ->
            PTunnelRecoveryPolicy.shouldSwitchWalk(
                prev, new, want,
                backendHasPTunnel = true,
                usableNetwork = true,
                walkBusy = false,
                handshakeAgeMs = age,
            )
        }
        assertFalse(base("Wifi", "Cellular", true, 2_000L))
        assertFalse(base("Wifi", "Wifi", true, 60_000L))
        assertFalse(base("Wifi", "Disconnected", true, 60_000L))
        assertFalse(base("Disconnected", "Cellular", true, 60_000L))
        assertFalse(base("Wifi", "Cellular", false, 60_000L))
        assertFalse(base(null, "Cellular", true, 60_000L))
    }

    // --- Feed change / scanner publish ---

    @Test
    fun `new publish rechecks when desired and disconnected`() {
        assertEquals(
            PTunnelRecoveryPolicy.FeedChangeAction.RECHECK_WALK,
            PTunnelRecoveryPolicy.feedChangeAction(
                prevIdentity = "162.159.192.1:500",
                newIdentity = "162.159.195.9:500,162.159.192.1:500",
                desiredOn = true,
                backendHasPTunnel = false,
                usableNetwork = true,
                walkBusy = false,
                hasVpnPermission = true,
            ),
        )
    }

    @Test
    fun `new publish never disturbs a live tunnel and baseline is not a change`() {
        assertEquals(
            PTunnelRecoveryPolicy.FeedChangeAction.CLEAR_EXHAUSTED_ONLY,
            PTunnelRecoveryPolicy.feedChangeAction(
                prevIdentity = "162.159.192.1:500",
                newIdentity = "162.159.195.9:500",
                desiredOn = true,
                backendHasPTunnel = true,
                usableNetwork = true,
                walkBusy = false,
                hasVpnPermission = true,
            ),
        )
        assertEquals(
            PTunnelRecoveryPolicy.FeedChangeAction.NONE,
            PTunnelRecoveryPolicy.feedChangeAction(
                prevIdentity = null,
                newIdentity = "162.159.195.9:500",
                desiredOn = true,
                backendHasPTunnel = false,
                usableNetwork = true,
                walkBusy = false,
                hasVpnPermission = true,
            ),
        )
        assertEquals(
            PTunnelRecoveryPolicy.FeedChangeAction.NONE,
            PTunnelRecoveryPolicy.feedChangeAction(
                prevIdentity = "162.159.195.9:500",
                newIdentity = "162.159.195.9:500",
                desiredOn = true,
                backendHasPTunnel = false,
                usableNetwork = true,
                walkBusy = false,
                hasVpnPermission = true,
            ),
        )
    }

    @Test
    fun `feed identity preserves published order`() {
        val a = ep("162.159.192.1")
        val b = ep("162.159.195.9")
        assertEquals(
            "162.159.195.9:500,162.159.192.1:500",
            PTunnelRecoveryPolicy.feedIdentity(listOf(b, a)),
        )
        assertTrue(
            PTunnelRecoveryPolicy.feedIdentity(listOf(a, b)) !=
                PTunnelRecoveryPolicy.feedIdentity(listOf(b, a)),
        )
    }

    // --- Dead endpoint exclusion ---

    @Test
    fun `dead endpoint excluded precisely with single-endpoint fallback`() {
        val a = ep("162.159.192.1")
        val b = ep("162.159.195.9")
        assertEquals(
            listOf(b),
            PTunnelRecoveryPolicy.recoveryCandidates(listOf(a, b), a.id),
        )
        assertEquals(
            listOf(a, b),
            PTunnelRecoveryPolicy.recoveryCandidates(listOf(a, b), null),
        )
        assertEquals(
            listOf(a),
            PTunnelRecoveryPolicy.recoveryCandidates(listOf(a), a.id),
        )
    }

    // --- Handshake-never detector (field case 2026-12-21) ---

    @Test
    fun `handshake never on usable network dies after window`() {
        val first = PTunnelRecoveryPolicy.noHandshakeSample(
            sinceMs = null, nowMs = 0L, backendHasPTunnel = true,
            wantUp = true, usableNetwork = true, guardActive = false,
            handshakeNever = true,
        )
        assertFalse(first.dead)
        val early = PTunnelRecoveryPolicy.noHandshakeSample(
            sinceMs = first.sinceMs, nowMs = 10_000L,
            backendHasPTunnel = true, wantUp = true,
            usableNetwork = true, guardActive = false,
            handshakeNever = true,
        )
        assertFalse(early.dead)
        val late = PTunnelRecoveryPolicy.noHandshakeSample(
            sinceMs = first.sinceMs, nowMs = 12_000L,
            backendHasPTunnel = true, wantUp = true,
            usableNetwork = true, guardActive = false,
            handshakeNever = true,
        )
        assertTrue(late.dead)
    }

    @Test
    fun `handshake never gated by offline guard unwanted landed`() {
        // Negative controls: each gate alone must reset, never die.
        for ((usable, guard, want, never) in listOf(
            listOf(false, false, true, true),
            listOf(true, true, true, true),
            listOf(true, false, false, true),
            listOf(true, false, true, false),
        )) {
            val verdict = PTunnelRecoveryPolicy.noHandshakeSample(
                sinceMs = 0L, nowMs = 60_000L, backendHasPTunnel = true,
                wantUp = want, usableNetwork = usable,
                guardActive = guard, handshakeNever = never,
            )
            assertFalse(verdict.dead)
            assertEquals(null, verdict.sinceMs)
        }
    }

    // --- SIM identity switch / return / offline 1h / retry ---

    @Test
    fun `identity switch walk fires on SIM change only when gated in`() {
        assertTrue(
            PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                "Cellular:rmnet0:1", "Cellular:rmnet1:2",
                wantUp = true, backendHasPTunnel = true,
                usableNetwork = true, walkBusy = false,
                handshakeAgeMs = 30_000L,
            ),
        )
        // Negative controls: same identity, baseline, offline, busy,
        // fresh handshake, unwanted.
        assertFalse(
            PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                "Cellular:rmnet0:1", "Cellular:rmnet0:1",
                true, true, true, false, 30_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                null, "Cellular:rmnet1:2", true, true, true, false, 30_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                "Cellular:rmnet0:1", null, true, true, false, false, 30_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                "Cellular:rmnet0:1", "Cellular:rmnet1:2",
                true, true, true, true, 30_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                "Cellular:rmnet0:1", "Cellular:rmnet1:2",
                true, true, true, false, 1_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldIdentitySwitchWalk(
                "Cellular:rmnet0:1", "Cellular:rmnet1:2",
                false, true, true, false, 30_000L,
            ),
        )
    }

    @Test
    fun `offline timer stops only after one hour manual desired`() {
        val first = PTunnelRecoveryPolicy.offlineSample(
            null, 0L, desiredManual = true, usableNetwork = false,
        )
        assertFalse(first.stop)
        assertFalse(
            PTunnelRecoveryPolicy.offlineSample(
                first.sinceMs, 3_599_000L, true, false,
            ).stop,
        )
        assertTrue(
            PTunnelRecoveryPolicy.offlineSample(
                first.sinceMs, 3_600_000L, true, false,
            ).stop,
        )
        // Negative controls: return resets, auto-only never stops.
        val returned = PTunnelRecoveryPolicy.offlineSample(
            first.sinceMs, 3_600_000L, true, true,
        )
        assertFalse(returned.stop)
        assertEquals(null, returned.sinceMs)
        assertFalse(
            PTunnelRecoveryPolicy.offlineSample(
                0L, 7_200_000L, desiredManual = false, usableNetwork = false,
            ).stop,
        )
    }

    @Test
    fun `return restart immediate after long outage stale only on flap`() {
        assertTrue(PTunnelRecoveryPolicy.shouldReturnRestart(5_000L, 0L))
        assertTrue(PTunnelRecoveryPolicy.shouldReturnRestart(60_000L, 0L))
        assertFalse(PTunnelRecoveryPolicy.shouldReturnRestart(2_000L, 0L))
        assertTrue(PTunnelRecoveryPolicy.shouldReturnRestart(2_000L, null))
        assertTrue(PTunnelRecoveryPolicy.shouldReturnRestart(2_000L, 30_000L))
    }

    @Test
    fun `stop on no internet 5s confirm gated`() {
        assertTrue(
            PTunnelRecoveryPolicy.shouldStopOnNoInternet(
                true, true, true, false, 5_000L,
            ),
        )
        // Negative controls: toggle off, auto off, return inside
        // window (usable), manual/stopped tunnel, window not met.
        assertFalse(
            PTunnelRecoveryPolicy.shouldStopOnNoInternet(
                true, false, true, false, 60_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldStopOnNoInternet(
                false, true, true, false, 60_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldStopOnNoInternet(
                true, true, true, true, 60_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldStopOnNoInternet(
                true, true, false, false, 60_000L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldStopOnNoInternet(
                true, true, true, false, 4_999L,
            ),
        )
    }

    @Test
    fun `exhausted retry cadence gated`() {
        assertTrue(
            PTunnelRecoveryPolicy.shouldExhaustedRetry(
                true, false, true, true, false, true, null, 0L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldExhaustedRetry(
                true, false, true, true, false, true, 0L, 30_000L,
            ),
        )
        assertTrue(
            PTunnelRecoveryPolicy.shouldExhaustedRetry(
                true, false, true, true, false, true, 0L, 60_000L,
            ),
        )
        // Negative controls: manual off, connected, offline, busy.
        assertFalse(
            PTunnelRecoveryPolicy.shouldExhaustedRetry(
                false, false, true, true, false, true, null, 0L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldExhaustedRetry(
                true, true, true, true, false, true, null, 0L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldExhaustedRetry(
                true, false, false, true, false, true, null, 0L,
            ),
        )
        assertFalse(
            PTunnelRecoveryPolicy.shouldExhaustedRetry(
                true, false, true, true, true, true, null, 0L,
            ),
        )
    }
}

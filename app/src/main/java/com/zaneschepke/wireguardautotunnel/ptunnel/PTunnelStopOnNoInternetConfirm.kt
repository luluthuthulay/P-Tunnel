package com.zaneschepke.wireguardautotunnel.ptunnel

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Shared 5s confirm for every P-Tunnel stop-on-no-internet path
 * (user 2026-12-21: toggle ON only, Pro-like 5s wait; internet return
 * inside the window cancels the stop).
 *
 * One pending job app-wide: the ViewModel watcher/observer and the
 * service watcher/observer all funnel here, so duplicate triggers
 * keep the earliest start (continuous-no-usable is measured from the
 * first trigger) and only one stop can fire. Live usable caps are
 * polled through the window, so a return cancels even if the
 * triggering observer never re-emits. At fire time [gatesStillHold]
 * re-reads auto + toggle + tunnel-active; any gate off (toggle OFF,
 * auto OFF, manual OFF/takeover already stopped the tunnel) cancels.
 */
object PTunnelStopOnNoInternetConfirm {

    private var pending: Job? = null

    @Synchronized
    fun schedule(
        scope: CoroutineScope,
        context: Context,
        gatesStillHold: suspend () -> Boolean,
        stop: suspend () -> Unit,
    ) {
        if (pending?.isActive == true) return
        val appContext = context.applicationContext
        pending = scope.launch {
            try {
                var waitedMs = 0L
                while (waitedMs < PTunnelRecoveryPolicy.STOP_ON_NO_INTERNET_CONFIRM_MS) {
                    if (PTunnelUnderlyingNetwork.hasUsableUnderlyingNetwork(appContext)) {
                        Timber.i("P-Tunnel stop-on-no-internet: internet returned, stop cancelled")
                        return@launch
                    }
                    delay(POLL_MS)
                    waitedMs += POLL_MS
                }
                val usable =
                    PTunnelUnderlyingNetwork.hasUsableUnderlyingNetwork(appContext)
                if (usable || !gatesStillHold()) {
                    Timber.i("P-Tunnel stop-on-no-internet: gates changed, stop cancelled")
                    return@launch
                }
                Timber.i("P-Tunnel stop-on-no-internet: 5s no usable internet, stopping")
                stop()
            } finally {
                synchronized(this@PTunnelStopOnNoInternetConfirm) {
                    if (pending === coroutineContext[Job]) pending = null
                }
            }
        }
    }

    private const val POLL_MS = 500L
}

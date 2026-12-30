package slop.miho.chumpy.core

import android.app.Application
import android.content.Context
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import com.vauth.foxyvpn.data.AppLogger
import com.vauth.foxyvpn.data.model.ConnectionState
import com.vauth.foxyvpn.vpn.FoxyVpnService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The tunnel link the UI, widget and tile share. FoxyVPN's [FoxyVpnService] runs in this
 * same process, so the old AIDL round-trip is replaced by direct reads of the service's
 * state flows; the public surface (Chumpy's [TunnelStatus] with its four states,
 * connect/disconnect, counters and delay probes) stays the same so every existing caller
 * keeps working unchanged.
 */
class TunnelClient(context: Context) {
    internal companion object {
        const val MAX_PARALLEL_DELAY_TESTS = 25
    }

    private val context: Application = context.applicationContext as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val status: StateFlow<TunnelStatus> =
        combine(FoxyVpnService.state, FoxyVpnService.lastError) { state, error -> map(state, error) }
            .stateIn(scope, SharingStarted.Eagerly, map(FoxyVpnService.state.value, FoxyVpnService.lastError.value))

    /**
     * Legacy binder slot, kept for the regression tests that inject a fake AIDL service:
     * when it is null (the normal app) every call talks to the in-process Foxy engine.
     */
    @Volatile
    private var service: ITunnelService? = null

    private val trafficLock = Any()
    private var previousRx = 0L
    private var previousTx = 0L
    private var previousSampleAt = 0L

    private fun map(state: ConnectionState, error: String?): TunnelStatus =
        when (state) {
            ConnectionState.DISCONNECTED -> TunnelStatus(TunnelState.DOWN, error)
            ConnectionState.CONNECTING -> TunnelStatus(TunnelState.CONNECTING, error)
            ConnectionState.CONNECTED -> TunnelStatus(TunnelState.UP, error)
        }

    /** Kept for callers that bind/unbind the link; the in-process engine needs neither. */
    fun bind() = Unit

    fun unbind() = Unit

    /**
     * Whether the status flow already carries the engine's truth. In-process it always
     * does, so the widget never waits on a binder handshake.
     */
    fun isServiceConnected(): Boolean = true

    /** Starts (or reloads) FoxyVPN's sing-box tunnel with the candidate the caller saved. */
    fun connect() {
        FoxyVpnService.start(context)
    }

    fun disconnect() {
        FoxyVpnService.stop(context)
    }

    /** Wall-clock millis of the last transition to UP, or null while not connected. */
    fun connectedAtMillis(): Long? {
        FoxyVpnService.connectedAtElapsedMs.value?.let { startedAtElapsed ->
            val elapsed = (SystemClock.elapsedRealtime() - startedAtElapsed).coerceAtLeast(0L)
            return System.currentTimeMillis() - elapsed
        }
        return null
    }

    /**
     * Traffic counters in the shape the stats loop expects: bytes down/up since the
     * previous query, the interval they cover, and the session's cumulative received /
     * sent totals (index 3 and 4).
     */
    fun trafficBytes(): LongArray? {
        service?.let { remote ->
            return try {
                remote.trafficBytes()
            } catch (_: RemoteException) {
                null
            }
        }
        val stats = FoxyVpnService.vpnLiveStats.value
        val now = SystemClock.elapsedRealtime()
        synchronized(trafficLock) {
            val rx = stats.rxBytes.coerceAtLeast(0L)
            val tx = stats.txBytes.coerceAtLeast(0L)
            val reset = rx < previousRx || tx < previousTx
            val down = if (reset) rx else rx - previousRx
            val up = if (reset) tx else tx - previousTx
            val elapsed = if (previousSampleAt == 0L || reset) {
                1_000L
            } else {
                (now - previousSampleAt).coerceAtLeast(1L)
            }
            previousRx = rx
            previousTx = tx
            previousSampleAt = now
            return longArrayOf(down, up, elapsed, rx, tx)
        }
    }

    /**
     * A delay measurement for a rendered per-server config. The Foxy path measures a
     * server's TCP handshake directly (see MainViewModel), so the config-based probe only
     * serves the legacy binder injected by the regression tests.
     */
    suspend fun measureDelay(configJson: String, testUrl: String, retryTimeout: Boolean = true): Long? {
        if (service == null) return null
        val first = probeOnce(configJson, testUrl)
        if (first != DelayProbe.RETRY_TIMEOUT || !retryTimeout) return first?.takeIf { it >= 0 }
        currentCoroutineContext().ensureActive()
        return probeOnce(configJson, DelayProbe.BACKUP_URL)?.takeIf { it >= 0 }
    }

    private suspend fun probeOnce(configJson: String, testUrl: String): Long? {
        val remote = service ?: return null
        val binder = remote.asBinder()
        val result = CompletableDeferred<Long?>()
        val deathRecipient = IBinder.DeathRecipient { result.complete(null) }
        val callback = object : IDelayResult.Stub() {
            override fun onResult(delayMillis: Long) {
                result.complete(delayMillis)
            }
        }
        return try {
            binder.linkToDeath(deathRecipient, 0)
            try {
                remote.measureDelay(configJson, testUrl, callback)
                withTimeoutOrNull(60_000L) { result.await() }
            } finally {
                runCatching { binder.unlinkToDeath(deathRecipient, 0) }
            }
        } catch (_: RemoteException) {
            null
        }
    }

    /**
     * Delay through the running tunnel (the probe path for Home's ping chip and the
     * stats screen's loss buckets). Null while not connected or the engine is down.
     */
    fun measureLiveDelay(testUrl: String): Long? {
        service?.let { remote ->
            return try {
                remote.measureLiveDelay(testUrl).takeIf { it >= 0 }
            } catch (_: RemoteException) {
                null
            }
        }
        if (FoxyVpnService.state.value != ConnectionState.CONNECTED) return null
        val measured = runBlocking {
            withTimeoutOrNull(12_000L) { FoxyVpnService.pingNow() }
        } ?: return null
        return measured.toLong().takeIf { it >= 0 }
    }

    /** The engine in use, for the about screen's version row. */
    fun coreVersion(): String? {
        service?.let { remote ->
            return try {
                remote.coreVersion()
            } catch (_: RemoteException) {
                null
            }
        }
        return "sing-box (libbox)"
    }

    /** The tail of the engine's captured log, or null while there is nothing to show. */
    fun coreLogs(): String? {
        service?.let { remote ->
            return try {
                remote.coreLogs()
            } catch (_: RemoteException) {
                null
            }
        }
        return AppLogger.entries.value
            .takeLast(200)
            .joinToString("\n") { "${it.tag}: ${it.message}" }
            .ifEmpty { null }
    }
}

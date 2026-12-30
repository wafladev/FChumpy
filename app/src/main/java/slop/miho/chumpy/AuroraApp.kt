package slop.miho.chumpy

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.res.Configuration
import android.os.Build
import com.vauth.foxyvpn.data.ControlPlaneHttp
import com.vauth.foxyvpn.data.CrashReporter
import com.vauth.foxyvpn.data.EdgeScanner
import com.vauth.foxyvpn.data.FoxyRemoteConfig
import com.vauth.foxyvpn.data.FxaAuthRepository
import com.vauth.foxyvpn.data.GuardianClient
import com.vauth.foxyvpn.data.ProxyStateStore
import com.vauth.foxyvpn.data.RelayerConfig
import com.vauth.foxyvpn.data.ServerListClient
import com.vauth.foxyvpn.data.SettingsStore
import com.vauth.foxyvpn.data.TokenStore
import com.vauth.foxyvpn.data.UpstreamProxyConfig
import java.io.File
import slop.miho.chumpy.core.TunnelClient
import slop.miho.chumpy.widget.OrbWidget

/**
 * The app's one process. Chumpy's UI, widget, tile and the FoxyVPN backend all live
 * here together: the account session drives the server directory (bridged into the
 * profile store by [slop.miho.chumpy.foxy.FoxyDirectory]) and the sing-box tunnel runs
 * in [com.vauth.foxyvpn.vpn.FoxyVpnService].
 */
class ChumpyApp : Application() {

    lateinit var tokenStore: TokenStore
        internal set
    lateinit var proxyStateStore: ProxyStateStore
        internal set
    lateinit var settingsStore: SettingsStore
        internal set
    lateinit var guardianClient: GuardianClient
        internal set
    lateinit var serverListClient: ServerListClient
        internal set
    lateinit var authRepository: FxaAuthRepository
        internal set

    override fun onCreate() {
        super.onCreate()
        slop.miho.chumpy.core.LocalProxy.init(this)
        val processName = currentProcessName()
        if (processName.endsWith(":probe")) return

        CrashReporter.install(this)
        CrashReporter.replayLastCrashIfAny(this)

        tokenStore = TokenStore(this)
        tokenStore.refreshSessionState()
        proxyStateStore = ProxyStateStore(this)
        settingsStore = SettingsStore(this)
        ControlPlaneHttp.bootstrapDnsConfigProvider = {
            settingsStore.bootstrapDnsProvider to settingsStore.effectiveBootstrapDohUrl
        }
        ControlPlaneHttp.upstreamProxyProvider = {
            if (settingsStore.upstreamProxyEnabled && settingsStore.upstreamProxyHost.isNotBlank()) {
                UpstreamProxyConfig(
                    type = settingsStore.upstreamProxyType,
                    host = settingsStore.upstreamProxyHost,
                    port = settingsStore.upstreamProxyPort,
                    username = settingsStore.upstreamProxyUsername,
                    password = settingsStore.upstreamProxyPassword,
                )
            } else null
        }
        EdgeScanner.upstreamProxyProvider = ControlPlaneHttp.upstreamProxyProvider
        EdgeScanner.bootstrapDnsConfigProvider = ControlPlaneHttp.bootstrapDnsConfigProvider
        ControlPlaneHttp.relayerConfigProvider = {
            RelayerConfig(
                provider = settingsStore.relayerProvider,
                customUrl = settingsStore.customRelayerUrl,
                relayedEndpoints = settingsStore.relayedEndpoints,
                availableRelayers = FoxyRemoteConfig.current.relayers,
                failoverCodes = FoxyRemoteConfig.current.failoverCodes,
            )
        }
        FoxyRemoteConfig.init(this)
        FoxyRemoteConfig.triggerRefresh()
        guardianClient = GuardianClient()
        serverListClient = ServerListClient(this)
        authRepository = FxaAuthRepository(tokenStore)
        createNotificationChannels()

        // Chumpy's own store and services (the subscription/profile database and the
        // shared tunnel link the UI, widget and tile observe).
        Graph.init(this)
        tunnelClient = TunnelClient(this)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val vpnChannel =
            NotificationChannel(
                VPN_NOTIFICATION_CHANNEL_ID,
                "VPN status",
                NotificationManager.IMPORTANCE_LOW,
            )
        val updateChannel =
            NotificationChannel(
                UPDATE_NOTIFICATION_CHANNEL_ID,
                "App updates",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        manager.createNotificationChannel(vpnChannel)
        manager.createNotificationChannel(updateChannel)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        OrbWidget.tell(this)
    }

    private fun currentProcessName(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            File("/proc/self/cmdline").readText().trimEnd('\u0000')
        }

    companion object {
        /** The main process's shared tunnel link. */
        lateinit var tunnelClient: TunnelClient
            private set

        const val VPN_NOTIFICATION_CHANNEL_ID = "foxyvpn_status"
        const val UPDATE_NOTIFICATION_CHANNEL_ID = "foxyvpn_updates"
    }
}

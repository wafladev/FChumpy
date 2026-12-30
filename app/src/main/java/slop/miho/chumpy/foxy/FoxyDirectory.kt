package slop.miho.chumpy.foxy

import android.content.Context
import com.vauth.foxyvpn.data.ProxyStateStore
import com.vauth.foxyvpn.data.ServerListClient
import com.vauth.foxyvpn.data.model.ProxyCandidate
import com.vauth.foxyvpn.data.model.VpnCountry
import com.vauth.foxyvpn.data.model.countryCodeToEmojiFlag
import com.vauth.foxyvpn.data.model.displayName
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import slop.miho.chumpy.Graph
import slop.miho.chumpy.core.CoreConfigFile
import slop.miho.chumpy.db.ProfileEntity
import slop.miho.chumpy.db.ProfileType
import slop.miho.chumpy.db.SubscriptionEntity
import slop.miho.chumpy.db.computeLinkKey

/**
 * Bridges FoxyVPN's server directory (country -> city -> edge nodes) into Chumpy's
 * profile store, so the untouched Chumpy servers screen, widget and selection logic
 * keep working on top of the account-driven directory.
 *
 * One synthetic subscription holds one profile per city (the same granularity FoxyVPN's
 * own list offers): selecting a profile saves a random edge candidate of that city in
 * [ProxyStateStore], which is exactly what FoxyVpnService resolves on connect.
 */
object FoxyDirectory {
    const val SUBSCRIPTION_ID = "foxy-account"
    const val SUBSCRIPTION_NAME = "Mozilla VPN"

    private const val PROFILE_PREFIX = "foxy:"

    private val mutex = Mutex()
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    data class Entry(
        val profileId: String,
        val countryCode: String,
        val cityCode: String,
        val label: String,
        val host: String,
        val port: Int,
    )

    fun profileId(countryCode: String, cityCode: String): String =
        PROFILE_PREFIX + countryCode.uppercase(Locale.ROOT) + ":" + cityCode.uppercase(Locale.ROOT)

    fun parseProfileId(id: String): Pair<String, String>? {
        if (!id.startsWith(PROFILE_PREFIX)) return null
        val rest = id.substring(PROFILE_PREFIX.length)
        val parts = rest.split(':', limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
        return parts[0] to parts[1]
    }

    fun entries(countries: List<VpnCountry>): List<Entry> {
        val out = ArrayList<Entry>()
        for (country in countries) {
            val flag = countryCodeToEmojiFlag(country.code)
            for (city in country.cities) {
                val candidate =
                    ServerListClient.candidatesForCity(countries, country.code, city.code)
                        .firstOrNull() ?: continue
                val cityName = city.name.ifBlank { city.code }
                val label = buildString {
                    if (flag.isNotEmpty()) {
                        append(flag)
                        append(' ')
                    }
                    append(country.displayName)
                    if (cityName.isNotBlank() &&
                        !cityName.equals(country.displayName, ignoreCase = true)
                    ) {
                        append(" \u00b7 ")
                        append(cityName)
                    }
                }
                out.add(
                    Entry(
                        profileId = profileId(country.code, city.code),
                        countryCode = country.code,
                        cityCode = city.code,
                        label = label,
                        host = candidate.host,
                        port = candidate.port,
                    )
                )
            }
        }
        return out
    }

    private fun profileFrom(entry: Entry, order: Long, template: ProfileEntity?): ProfileEntity {
        val base =
            ProfileEntity(
                id = entry.profileId,
                subscriptionId = SUBSCRIPTION_ID,
                type = ProfileType.HTTP,
                remarks = entry.label,
                order = order,
                server = entry.host,
                serverPort = entry.port,
                network = "tcp",
                security = "tls",
                pinned = template?.pinned ?: false,
                concealed = template?.concealed ?: false,
                lastUsedAt = template?.lastUsedAt,
                testDelayMillis = template?.testDelayMillis,
                lastTestAt = template?.lastTestAt,
            )
        return base.copy(linkKey = base.computeLinkKey())
    }

    /**
     * Loads the directory (cache first, then a fresh fetch when stale or [force]) and
     * rewrites the synthetic subscription's profiles, preserving each profile's
     * pin/conceal/ping/last-used state by id.
     */
    suspend fun sync(app: slop.miho.chumpy.ChumpyApp, force: Boolean = false): Result<Unit> =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                _refreshing.value = true
                try {
                    val client = app.serverListClient
                    var countries = client.loadCachedCountries()
                    var fetched = false
                    val needsFetch = force || countries.isEmpty() || !client.hasFreshCache()
                    var failure: Throwable? = null
                    if (needsFetch) {
                        try {
                            countries = client.fetchCountries()
                            fetched = true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            failure = error
                        }
                    }
                    if (!app.tokenStore.hasSession.value) {
                        // Signed out while the fetch was in flight: the directory belongs
                        // to the session and must not be written back after the clear.
                        _error.value = null
                        return@withContext Result.failure(IllegalStateException("Not signed in"))
                    }
                    if (countries.isNotEmpty()) {
                        apply(app, countries, fetched)
                        _error.value = null
                        Result.success(Unit)
                    } else {
                        // Nothing cached and the fetch failed: still put the account's
                        // subscription row in the list, so its refresh button stays on
                        // screen as the retry for the very first sync.
                        ensureSubscriptionRow()
                        val message =
                            failure?.message ?: "Failed to load server list"
                        _error.value = message
                        Result.failure(failure ?: IllegalStateException(message))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    _error.value = error.message ?: "Failed to load server list"
                    Result.failure(error)
                } finally {
                    _refreshing.value = false
                }
            }
        }

    private suspend fun apply(
        app: slop.miho.chumpy.ChumpyApp,
        countries: List<VpnCountry>,
        fetched: Boolean,
    ) {
        val dao = Graph.database.subscriptionDao()
        val profileDao = Graph.database.profileDao()
        val now = System.currentTimeMillis()
        val previous = dao.byId(SUBSCRIPTION_ID)
        val subscription =
            SubscriptionEntity(
                id = SUBSCRIPTION_ID,
                name = SUBSCRIPTION_NAME,
                url = "",
                createdAt = previous?.createdAt ?: now,
                lastUpdateAttempt = now,
                lastUpdateSuccess =
                    if (fetched) now else previous?.lastUpdateSuccess ?: now,
                autoUpdate = false,
                pinned = true,
            )
        dao.upsert(subscription)
        val existing = profileDao.bySubscriptionOnce(SUBSCRIPTION_ID).associateBy { it.id }
        val rows =
            entries(countries).mapIndexed { index, entry ->
                profileFrom(entry, index.toLong(), existing[entry.profileId])
            }
        profileDao.replaceProfiles(SUBSCRIPTION_ID, rows)
    }

    private suspend fun ensureSubscriptionRow() {
        val dao = Graph.database.subscriptionDao()
        if (dao.byId(SUBSCRIPTION_ID) != null) return
        val now = System.currentTimeMillis()
        dao.upsert(
            SubscriptionEntity(
                id = SUBSCRIPTION_ID,
                name = SUBSCRIPTION_NAME,
                url = "",
                createdAt = now,
                lastUpdateAttempt = now,
                lastUpdateSuccess = 0L,
                autoUpdate = false,
                pinned = true,
            )
        )
    }

    /** Removes the synthetic account subscription and its profiles (cascade). */
    suspend fun clear() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                runCatching {
                    Graph.database.subscriptionDao().delete(SUBSCRIPTION_ID)
                }
                _error.value = null
            }
        }
    }

    /**
     * Picks the edge candidate for [profile] (random within its city, like FoxyVPN's
     * own picker) and stores it where FoxyVpnService reads the selection from.
     */
    suspend fun saveSelection(
        app: slop.miho.chumpy.ChumpyApp,
        profile: ProfileEntity,
    ): Boolean = withContext(Dispatchers.IO) {
        val candidate = resolveCandidate(app, profile) ?: return@withContext false
        runCatching { app.proxyStateStore.save(candidate) }.isSuccess
    }

    suspend fun resolveCandidate(
        app: slop.miho.chumpy.ChumpyApp,
        profile: ProfileEntity,
        random: Boolean = true,
    ): ProxyCandidate? = withContext(Dispatchers.IO) {
        val parsed = parseProfileId(profile.id)
        val countryCode = parsed?.first ?: return@withContext null
        val cityCode = parsed.second
        val countries = app.serverListClient.loadCachedCountries()
        val candidates =
            if (countries.isNotEmpty()) {
                ServerListClient.candidatesForCity(countries, countryCode, cityCode)
            } else {
                emptyList()
            }
        val chosen = if (random) candidates.randomOrNull() else candidates.firstOrNull()
        if (chosen != null) return@withContext chosen
        if (profile.server.isNotBlank() && profile.serverPort in 1..65_535) {
            val name =
                countries.firstOrNull { it.code.equals(countryCode, ignoreCase = true) }?.let {
                    it.displayName
                } ?: countryCode
            return@withContext ProxyCandidate(
                host = profile.server,
                port = profile.serverPort,
                countryCode = countryCode.uppercase(Locale.ROOT),
                countryName = name,
                cityCode = cityCode,
            )
        }
        null
    }

    /**
     * Records the profile the tunnel is connecting with in Chumpy's hand-off snapshot:
     * the widget, Home's identity chips and the tile read the active profile from it.
     */
    fun writeSession(context: Context, profile: ProfileEntity) {
        synchronized(CoreConfigFile) {
            CoreConfigFile.write(
                context.applicationContext,
                "foxy",
                profile.remarks.ifEmpty { profile.server },
                SUBSCRIPTION_NAME,
                profile.id,
                profile.subscriptionId,
                profile.server,
            )
        }
    }

    fun clearSession(context: Context) {
        synchronized(CoreConfigFile) { CoreConfigFile.clear(context.applicationContext) }
    }

}

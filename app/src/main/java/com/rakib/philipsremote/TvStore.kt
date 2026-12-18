package com.rakib.philipsremote

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address

/** Saves the TV address and pairing credentials on the phone. */
class TvStore(context: Context) {
    private val prefs = context.getSharedPreferences("tv", Context.MODE_PRIVATE)

    var host: String
        get() = prefs.getString("host", "") ?: ""
        set(v) = prefs.edit().putString("host", v).apply()
    var name: String
        get() = prefs.getString("name", "") ?: ""
        set(v) = prefs.edit().putString("name", v).apply()
    var user: String
        get() = prefs.getString("user", "") ?: ""
        set(v) = prefs.edit().putString("user", v).apply()
    var password: String
        get() = prefs.getString("password", "") ?: ""
        set(v) = prefs.edit().putString("password", v).apply()
    /** "jointspace" (Philips API, port 1926) or "atv" (Google Android TV Remote, ports 6466/6467). */
    var protocol: String
        get() = prefs.getString("protocol", "jointspace") ?: "jointspace"
        set(v) = prefs.edit().putString("protocol", v).apply()
    var mac: String
        get() = prefs.getString("mac", "") ?: ""
        set(v) = prefs.edit().putString("mac", v).apply()

    /** MAC in the TV's certificate (its wired MAC); used to work out the Wi-Fi MAC for wake-up. */
    var certMac: String
        get() = prefs.getString("certMac", "") ?: ""
        set(v) = prefs.edit().putString("certMac", v).apply()

    val isAtv get() = protocol == "atv"
    var atvPaired: Boolean
        get() = prefs.getBoolean("atvPaired", false)
        set(v) = prefs.edit().putBoolean("atvPaired", v).apply()

    val isPaired get() = host.isNotBlank() && (if (isAtv) atvPaired else user.isNotBlank() && password.isNotBlank())

    fun clearPairing() {
        user = ""; password = ""; atvPaired = false
    }
}

/** A Philips TV found on the network. */
data class FoundTv(val host: String, val name: String, val atv: Boolean)

object TvFinder {
    /** The phone's IPv4 address on the current Wi-Fi, e.g. 192.168.1.23. */
    fun phoneIp(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }?.hostAddress
    }

    /**
     * Finds TVs on the phone's Wi-Fi: checks every address of the /24 subnet for the Philips
     * JointSpace port (1926) or the Android TV Remote port (6466), then asks each hit for its name.
     * JointSpace is preferred when both answer (it also does Ambilight). Returns null if the phone has no Wi-Fi address.
     */
    suspend fun scan(context: Context): List<FoundTv>? = withContext(Dispatchers.IO) {
        val ip = phoneIp(context) ?: return@withContext null
        val prefix = ip.substringBeforeLast('.')
        val gate = Semaphore(64)
        coroutineScope {
            val hosts = (1..254).map { n ->
                async {
                    val candidate = "$prefix.$n"
                    gate.withPermit {
                        when {
                            candidate == ip -> null
                            PhilipsTvClient.isPortOpen(candidate, timeoutMs = 500) -> candidate to false
                            PhilipsTvClient.isPortOpen(candidate, port = 6466, timeoutMs = 500) -> candidate to true
                            else -> null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
            hosts.map { (h, atv) ->
                async {
                    val name = (if (atv) null else runCatching { PhilipsTvClient(h).getSystem().optString("name") }.getOrNull())
                        ?.ifBlank { null } ?: AtvRemote.fetchName(h) ?: "Philips TV"
                    FoundTv(h, name, atv)
                }
            }.awaitAll()
        }
    }
}

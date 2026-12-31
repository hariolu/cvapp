package com.cvapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL

/**
 * A house's door for guests: a small server on the house's own network with one
 * page on it, the lights of the rooms somebody was given for as long as they
 * stay (CV Admin → Household). A guest has no login and no remote access. The
 * page answers to a key kept on the phone, and only on that network.
 *
 * Nobody types the door's address in. A guest Wi-Fi's router says where it is
 * (http://<router>/cv.json), and the same page in the phone's browser hands it
 * over in a link: cvha://guest?door=<address>&k=<key>.
 */
object GuestDoor {

    /** An open door: its address, and what the guest Wi-Fi is called there. */
    data class Found(val door: String, val wifi: String)

    /** What a link brought: the door, and the key that opens the page at once. */
    data class Link(val door: String, val key: String)

    private const val LINK_HOST = "guest"
    private const val TIMEOUT_MS = 1_500
    /** The answers are a line of JSON; whatever says more is something else. */
    private const val ANSWER_MAX = 2_048

    /** cvha://guest?door=…&k=…, or null when the link is not one of these. */
    fun link(uri: Uri?): Link? {
        if (uri == null || !uri.scheme.equals(BuildConfig.LINK_SCHEME, ignoreCase = true)) return null
        if (!uri.host.equals(LINK_HOST, ignoreCase = true)) return null
        val door = address(runCatching { uri.getQueryParameter("door") }.getOrNull()) ?: return null
        val key = runCatching { uri.getQueryParameter("k") }.getOrNull().orEmpty()
        return Link(door, key.takeIf { KEY.matches(it) }.orEmpty())
    }

    private val KEY = Regex("[A-Za-z0-9_-]{16,64}")

    /**
     * A door's address as this app takes it: plain http on a private IPv4
     * address. The page is never anywhere else, so a link that says otherwise
     * is somebody else's.
     */
    fun address(text: String?): String? {
        val uri = runCatching { Uri.parse(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals("http", ignoreCase = true) || uri.userInfo != null) return null
        val host = uri.host ?: return null
        val parts = host.split('.').map { p -> p.takeIf { it.length in 1..3 && it.all(Char::isDigit) }?.toInt() ?: return null }
        if (parts.size != 4 || parts.any { it > 255 }) return null
        val own = parts[0] == 10 || parts[0] == 192 && parts[1] == 168 || parts[0] == 172 && parts[1] in 16..31
        if (!own) return null
        return "http://$host" + if (uri.port > 0) ":${uri.port}" else ""
    }

    /** The Wi-Fi this phone is on. The door is asked over it even where Android prefers mobile data. */
    fun wifi(context: Context): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        }
    }

    /**
     * The door on this Wi-Fi: where its router says, else [saved], the one this
     * phone used last. Null when neither answers as one.
     */
    suspend fun find(context: Context, saved: String? = null): Found? {
        val net = wifi(context) ?: return null
        val router = context.getSystemService(ConnectivityManager::class.java)?.getLinkProperties(net)?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        val said = router?.let { address(read(net, "http://$it/cv.json")?.optString("door")) }
        return listOfNotNull(said, address(saved)).distinct().firstNotNullOfOrNull { ask(net, it) }
    }

    /** Whether a door answers at [door]. */
    private suspend fun ask(net: Network, door: String): Found? {
        val answer = read(net, "$door/ping") ?: return null
        return if (answer.optString("cv") == "guest") Found(door, answer.optString("wifi")) else null
    }

    private suspend fun read(net: Network, url: String): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = net.openConnection(URL(url)) as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.useCaches = false
            conn.instanceFollowRedirects = false
            try {
                if (conn.responseCode != 200) return@runCatching null
                val text = conn.inputStream.use { input ->
                    val buffer = ByteArray(ANSWER_MAX)
                    var n = 0
                    while (n < buffer.size) {
                        val got = input.read(buffer, n, buffer.size - n)
                        if (got < 0) break
                        n += got
                    }
                    String(buffer, 0, n, Charsets.UTF_8)
                }
                JSONObject(text)
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }
}

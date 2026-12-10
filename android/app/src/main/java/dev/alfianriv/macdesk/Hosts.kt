package dev.alfianriv.macdesk

import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** A paired Mac. Addresses are tried in order (LAN first, then VPN); a Bonjour hit goes in front. */
data class Host(val name: String, val addresses: List<String>, val port: Int, val token: String, val mac: String? = null) {
    val id: String get() = SecureChannel.decodeToken(token)?.let { SecureChannel.hostId(it) } ?: ""

    fun toJson(): JSONObject = JSONObject().put("name", name).put("addresses", JSONArray(addresses))
        .put("port", port).put("token", token).put("mac", mac)

    companion object {
        fun fromJson(o: JSONObject) = Host(
            o.getString("name"),
            List(o.getJSONArray("addresses").length()) { o.getJSONArray("addresses").getString(it) },
            o.getInt("port"),
            o.getString("token"),
            o.optString("mac").ifEmpty { null },
        )

        /** macdesk://pair?n=Name&a=192.168.1.5,100.64.0.2&p=7070&t=<base64url secret> */
        fun fromPairUri(uri: Uri): Host? {
            if (uri.scheme != "macdesk" || uri.host != "pair") return null
            val token = uri.getQueryParameter("t") ?: return null
            if (SecureChannel.decodeToken(token) == null) return null
            return Host(
                name = uri.getQueryParameter("n") ?: "Mac",
                addresses = uri.getQueryParameter("a")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
                port = uri.getQueryParameter("p")?.toIntOrNull() ?: 7070,
                token = token,
                mac = uri.getQueryParameter("m"),
            )
        }
    }
}

class HostStore(private val prefs: SharedPreferences) {
    fun all(): List<Host> {
        val arr = JSONArray(prefs.getString("hosts", "[]"))
        return List(arr.length()) { Host.fromJson(arr.getJSONObject(it)) }
    }

    /** Insert or replace (same secret = same Mac). */
    fun save(host: Host) = write(all().filter { it.id != host.id } + host)

    fun remove(host: Host) = write(all().filter { it.id != host.id })

    private fun write(hosts: List<Host>) =
        prefs.edit().putString("hosts", JSONArray(hosts.map { it.toJson() }).toString()).apply()
}

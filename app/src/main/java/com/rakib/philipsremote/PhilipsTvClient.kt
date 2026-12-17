package com.rakib.philipsremote

import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Client for the Philips JointSpace API, version 6, used by Philips Android TVs from 2016 on
 * (including the 55PUS8107/12, a 2017 model).
 *
 * - The API listens on HTTPS port 1926 with a self-signed certificate.
 * - Requests are authenticated with HTTP Digest auth. The user name is a random device id that
 *   this app makes up, the password is the auth_key the TV hands out during pairing.
 * - Pairing: POST /6/pair/request -> TV shows a 4 digit PIN -> POST /6/pair/grant with an HMAC
 *   signature over (timestamp + PIN).
 *
 * The protocol follows the community documentation in eslavnov/pylips and the Home Assistant
 * "philips_js" integration; Philips does not publish it officially.
 */
class PhilipsTvClient(
    val host: String,
    var user: String = "",
    var password: String = "",
    private val apiVersion: Int = 6,
    private val port: Int = 1926,
) {
    private val base get() = "https://$host:$port/$apiVersion/"

    // ---------- Pairing ----------

    data class PairingSession(val deviceId: String, val authKey: String, val timestamp: Long)

    /** Step 1: asks the TV to show a PIN. Returns the data needed for step 2. */
    fun startPairing(): PairingSession {
        val deviceId = randomId(16)
        val body = JSONObject()
            .put("scope", JSONArray(listOf("read", "write", "control")))
            .put("device", deviceSpec(deviceId))
        val resp = request("POST", "pair/request", body.toString(), auth = false)
        val json = JSONObject(resp.body)
        if (json.optString("error_id") != "SUCCESS") {
            throw TvException("TV refused pairing: ${resp.body}")
        }
        return PairingSession(deviceId, json.getString("auth_key"), json.getLong("timestamp"))
    }

    /** Step 2: confirms the PIN shown on the TV. On success, [user]/[password] are set. */
    fun finishPairing(session: PairingSession, pin: String) {
        val auth = JSONObject()
            .put("auth_AppId", "1")
            .put("pin", pin)
            .put("auth_timestamp", session.timestamp)
            .put("auth_signature", signature(session.timestamp, pin))
        val body = JSONObject()
            .put("auth", auth)
            .put("device", deviceSpec(session.deviceId))
        user = session.deviceId
        password = session.authKey
        val resp = request("POST", "pair/grant", body.toString(), auth = true)
        if (resp.code !in 200..299) {
            user = ""; password = ""
            throw TvException("Pairing failed (HTTP ${resp.code}). Check the PIN and try again.")
        }
    }

    private fun deviceSpec(deviceId: String) = JSONObject()
        .put("device_name", "Android phone")
        .put("device_os", "Android")
        .put("app_name", "Philips Remote")
        .put("type", "native")
        .put("app_id", "com.rakib.philipsremote")
        .put("id", deviceId)

    // ---------- Commands ----------

    /** Sends a remote key, e.g. "VolumeUp". See [Keys] for names. */
    fun sendKey(key: String) {
        post("input/key", JSONObject().put("key", key))
    }

    fun getPowerState(): String =
        JSONObject(get("powerstate")).optString("powerstate", "Unknown")

    fun setPowerState(on: Boolean) {
        post("powerstate", JSONObject().put("powerstate", if (on) "On" else "Standby"))
    }

    data class Volume(val current: Int, val min: Int, val max: Int, val muted: Boolean)

    fun getVolume(): Volume {
        val j = JSONObject(get("audio/volume"))
        return Volume(j.optInt("current"), j.optInt("min"), j.optInt("max", 60), j.optBoolean("muted"))
    }

    fun setVolume(level: Int, muted: Boolean = false) {
        post("audio/volume", JSONObject().put("current", level).put("muted", muted))
    }

    fun getAmbilightPower(): Boolean =
        JSONObject(get("ambilight/power")).optString("power").equals("On", ignoreCase = true)

    fun setAmbilightPower(on: Boolean) {
        post("ambilight/power", JSONObject().put("power", if (on) "On" else "Off"))
    }

    /** styleName: FOLLOW_VIDEO / FOLLOW_AUDIO / FOLLOW_COLOR; menuSetting e.g. STANDARD, VIVID, HOT_LAVA. */
    fun setAmbilightStyle(styleName: String, menuSetting: String) {
        post(
            "ambilight/currentconfiguration",
            JSONObject().put("styleName", styleName).put("isExpert", false).put("menuSetting", menuSetting),
        )
    }

    /** Returns the TV's system info, or an empty object if the TV wants auth for it. Throws if unreachable. */
    fun getSystem(): JSONObject =
        runCatching { JSONObject(request("GET", "system", null, auth = false).body) }
            .getOrElse { if (it is TvException) throw it else JSONObject() }

    /** Best effort: the TV's MAC address (for Wake-on-LAN), from GET /6/network/devices. Null if not offered. */
    fun getMac(): String? = runCatching {
        val arr = JSONArray(get("network/devices"))
        (0 until arr.length()).map { arr.getJSONObject(it) }
            .sortedBy { if (it.optString("type").equals("Wifi", true)) 0 else 1 }
            .map { it.optString("mac") }.firstOrNull { it.count { c -> c == ':' } == 5 }
    }.getOrNull()

    fun get(path: String): String = checked(request("GET", path, null, auth = true))
    fun post(path: String, body: JSONObject): String = checked(request("POST", path, body.toString(), auth = true))

    private fun checked(r: Response): String {
        if (r.code == 401) throw TvException("Not paired (TV said 401). Pair again in Settings.")
        if (r.code !in 200..299) throw TvException("TV answered HTTP ${r.code}: ${r.body.take(200)}")
        return r.body
    }

    // ---------- HTTP with Digest auth ----------

    class Response(val code: Int, val body: String, val wwwAuthenticate: String?)

    private var challenge: DigestChallenge? = null
    private var nonceCount = 0

    @Synchronized
    fun request(method: String, path: String, body: String?, auth: Boolean): Response {
        val url = base + path
        var authHeader = if (auth) challenge?.let { buildAuth(it, method, url) } else null
        var resp = rawRequest(method, url, body, authHeader)
        if (auth && resp.code == 401 && resp.wwwAuthenticate != null) {
            challenge = DigestChallenge.parse(resp.wwwAuthenticate!!)
            nonceCount = 0
            authHeader = challenge?.let { buildAuth(it, method, url) }
            resp = rawRequest(method, url, body, authHeader)
        }
        return resp
    }

    private fun buildAuth(c: DigestChallenge, method: String, url: String): String {
        nonceCount++
        val uri = URL(url).path
        val cnonce = randomId(16)
        val nc = String.format("%08x", nonceCount)
        val response = digestResponse(user, password, c.realm, method, uri, c.nonce, c.qop, nc, cnonce)
        val sb = StringBuilder("Digest ")
        sb.append("username=\"$user\", realm=\"${c.realm}\", nonce=\"${c.nonce}\", uri=\"$uri\", ")
        sb.append("response=\"$response\", algorithm=MD5")
        if (c.qop != null) sb.append(", qop=auth, nc=$nc, cnonce=\"$cnonce\"")
        if (c.opaque != null) sb.append(", opaque=\"${c.opaque}\"")
        return sb.toString()
    }

    private fun rawRequest(method: String, url: String, body: String?, authHeader: String?): Response {
        val conn = URL(url).openConnection() as HttpURLConnection
        if (conn is HttpsURLConnection) {
            // The TV uses a self-signed certificate; trust it for this local connection only.
            conn.sslSocketFactory = trustAllFactory
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        }
        conn.connectTimeout = 3000
        conn.readTimeout = 5000
        conn.requestMethod = method
        conn.setRequestProperty("Content-Type", "application/json")
        if (authHeader != null) conn.setRequestProperty("Authorization", authHeader)
        try {
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return Response(code, text, conn.getHeaderField("WWW-Authenticate"))
        } catch (e: java.io.IOException) {
            throw TvException("Can't reach the TV at $host (${e.message}). Is it on and on the same Wi-Fi?", e)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /**
         * Shared HMAC key that Philips' own apps use for the pairing signature. Published in
         * eslavnov/pylips and the Home Assistant philips_js integration.
         */
        private const val PAIRING_SECRET_B64 =
            "JCqdN5AcnAHgJYseUn7ER5k3qgtemfUvMRghQpTfTZq7Cvv8EPQPqfz6dDxPQPSu4gKFPWkJGw32zyASgJkHwCjU"

        /** base64( hex( HMAC-SHA1(secret, timestamp + pin) ) ) */
        fun signature(timestamp: Long, pin: String): String {
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(Base64.getDecoder().decode(PAIRING_SECRET_B64), "HmacSHA1"))
            val hex = mac.doFinal("$timestamp$pin".toByteArray()).toHex()
            return Base64.getEncoder().encodeToString(hex.toByteArray())
        }

        fun digestResponse(
            user: String, pass: String, realm: String, method: String, uri: String,
            nonce: String, qop: String?, nc: String, cnonce: String,
        ): String {
            val ha1 = md5("$user:$realm:$pass")
            val ha2 = md5("$method:$uri")
            return if (qop != null) md5("$ha1:$nonce:$nc:$cnonce:auth:$ha2") else md5("$ha1:$nonce:$ha2")
        }

        private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).toHex()
        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

        private fun randomId(len: Int): String {
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val rnd = SecureRandom()
            return (1..len).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
        }

        private val trustAllFactory: SSLSocketFactory by lazy {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
            SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }.socketFactory
        }

        /** True if something answers on the JointSpace port of [ip]. */
        fun isPortOpen(ip: String, port: Int = 1926, timeoutMs: Int = 400): Boolean = try {
            Socket().use { it.connect(InetSocketAddress(ip, port), timeoutMs); true }
        } catch (e: Exception) {
            false
        }

        /**
         * Wake-on-LAN magic packet. Helps switch the TV on from standby when
         * "Switch on with Wi-Fi (WoWLAN)" is enabled on the TV. [mac] like "AA:BB:CC:DD:EE:FF".
         */
        fun sendWakeOnLan(mac: String, broadcast: String = "255.255.255.255") {
            val macBytes = mac.split(":", "-").map { it.toInt(16).toByte() }
            require(macBytes.size == 6) { "MAC address must have 6 parts" }
            val packet = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) packet[i] = 0xFF.toByte()
            for (i in 6 until packet.size) packet[i] = macBytes[(i - 6) % 6]
            DatagramSocket().use { s ->
                s.broadcast = true
                val addr = InetAddress.getByName(broadcast)
                s.send(DatagramPacket(packet, packet.size, addr, 9))
                s.send(DatagramPacket(packet, packet.size, addr, 7))
            }
        }
    }
}

class TvException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Key names accepted by POST /6/input/key. */
object Keys {
    const val STANDBY = "Standby"
    const val VOLUME_UP = "VolumeUp"
    const val VOLUME_DOWN = "VolumeDown"
    const val MUTE = "Mute"
    const val CHANNEL_UP = "ChannelStepUp"
    const val CHANNEL_DOWN = "ChannelStepDown"
    const val UP = "CursorUp"
    const val DOWN = "CursorDown"
    const val LEFT = "CursorLeft"
    const val RIGHT = "CursorRight"
    const val OK = "Confirm"
    const val BACK = "Back"
    const val HOME = "Home"
    const val SOURCE = "Source"
    const val OPTIONS = "Options"
    const val INFO = "Info"
    const val PLAY_PAUSE = "PlayPause"
    const val REWIND = "Rewind"
    const val FAST_FORWARD = "FastForward"
    const val STOP = "Stop"
    const val AMBILIGHT = "AmbilightOnOff"
    const val WATCH_TV = "WatchTV"
    const val RED = "RedColour"
    const val GREEN = "GreenColour"
    const val YELLOW = "YellowColour"
    const val BLUE = "BlueColour"
    fun digit(n: Int) = "Digit$n"
}

/** Holds a DIGEST challenge from WWW-Authenticate. */
data class DigestChallenge(val realm: String, val nonce: String, val qop: String?, val opaque: String?) {
    companion object {
        fun parse(header: String): DigestChallenge? {
            if (!header.trim().startsWith("Digest", ignoreCase = true)) return null
            val params = Regex("""(\w+)=(?:"([^"]*)"|([^,\s]+))""").findAll(header)
                .associate { it.groupValues[1].lowercase() to (it.groupValues[2].ifEmpty { it.groupValues[3] }) }
            val qop = params["qop"]?.split(",")?.map { it.trim() }?.firstOrNull { it == "auth" }
            return DigestChallenge(params["realm"] ?: "", params["nonce"] ?: return null, qop, params["opaque"])
        }
    }
}

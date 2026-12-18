package com.rakib.philipsremote

import android.content.Context
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URL
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Google "Android TV Remote" protocol v2, the one the official Google TV app uses.
 * Works on Philips Android TVs where the Philips JointSpace API (port 1926) is switched off.
 *
 * - The phone has its own self-signed certificate (made once, kept in the app's private storage).
 * - Pairing, port 6467: TLS with that certificate, a few protobuf messages, the TV shows a
 *   6-character code, the app sends back SHA-256(client key, server key, code). After that the
 *   TV trusts this certificate.
 * - Commands, port 6466: TLS with the same certificate, a short configure handshake, ping/pong,
 *   then one key-inject message per button press (Android KEYCODE_* numbers).
 *
 * Message layout follows the protocol descriptors in the open source androidtvremote2 package.
 */
object AtvIdentity {
    private const val KEY_FILE = "atv_key.der"
    private const val CERT_FILE = "atv_cert.der"

    @Volatile private var cached: Pair<PrivateKey, X509Certificate>? = null

    /** The phone's key and certificate, created on first use. */
    @Synchronized
    fun get(context: Context): Pair<PrivateKey, X509Certificate> {
        cached?.let { return it }
        val dir = context.filesDir
        val keyF = java.io.File(dir, KEY_FILE)
        val certF = java.io.File(dir, CERT_FILE)
        val cf = CertificateFactory.getInstance("X.509")
        if (keyF.exists() && certF.exists()) {
            runCatching {
                val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyF.readBytes()))
                val cert = cf.generateCertificate(certF.inputStream()) as X509Certificate
                return (key to cert).also { cached = it }
            }
        }
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpg.generateKeyPair()
        val der = SelfSignedCert.build(kp.public.encoded, kp.private, "Philips Remote")
        val cert = cf.generateCertificate(der.inputStream()) as X509Certificate
        keyF.writeBytes(kp.private.encoded)
        certF.writeBytes(cert.encoded)
        return (kp.private to cert).also { cached = it }
    }

    fun sslContext(context: Context): SSLContext {
        val (key, cert) = get(context)
        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("me", key, CharArray(0), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, CharArray(0)) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(TrustAll), SecureRandom()) }
    }
}

/** The TV uses a self-signed certificate; trust it for this local connection only. */
object TrustAll : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}

/** Builds a minimal DER X.509 v3 self-signed certificate (SHA256withRSA). */
object SelfSignedCert {
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }
    private fun tlv(tag: Int, body: ByteArray) = byteArrayOf(tag.toByte()) + len(body.size) + body
    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun set(vararg parts: ByteArray) = tlv(0x31, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    private val SHA256_RSA = byteArrayOf(0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)
    private val CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
    private fun time(d: Date): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(0x17, f.format(d).toByteArray())
    }

    fun build(publicKeyInfo: ByteArray, key: PrivateKey, commonName: String): ByteArray {
        val algId = seq(SHA256_RSA, byteArrayOf(0x05, 0x00))
        val name = seq(set(seq(CN, tlv(0x0c, commonName.toByteArray()))))
        val now = System.currentTimeMillis()
        val validity = seq(time(Date(now - 86_400_000L)), time(Date(now + 20L * 365 * 86_400_000L)))
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val version = tlv(0xa0, int(BigInteger.valueOf(2)))
        val tbs = seq(version, int(serial), algId, name, validity, name, publicKeyInfo)
        val sig = Signature.getInstance("SHA256withRSA").run { initSign(key); update(tbs); sign() }
        return seq(tbs, algId, tlv(0x03, byteArrayOf(0) + sig))
    }
}

/** Tiny protobuf writer/reader, enough for the handful of messages this protocol uses. */
class Pb {
    private val out = ByteArrayOutputStream()
    fun varint(field: Int, v: Long) = apply { key(field, 0); raw(v) }
    fun bytes(field: Int, b: ByteArray) = apply { key(field, 2); raw(b.size.toLong()); out.write(b) }
    fun str(field: Int, s: String) = bytes(field, s.toByteArray())
    fun msg(field: Int, m: Pb) = bytes(field, m.toBytes())
    fun toBytes(): ByteArray = out.toByteArray()
    private fun key(field: Int, type: Int) = raw(((field shl 3) or type).toLong())
    private fun raw(v: Long) {
        var x = v
        while (x and 0x7fL.inv() != 0L) { out.write(((x and 0x7f) or 0x80).toInt()); x = x ushr 7 }
        out.write(x.toInt())
    }

    companion object {
        /** Parses one message into field number -> list of values (Long for varints, ByteArray for bytes). */
        fun parse(b: ByteArray): Map<Int, List<Any>> {
            val res = mutableMapOf<Int, MutableList<Any>>()
            var i = 0
            fun vr(): Long {
                var r = 0L; var s = 0
                while (true) { val c = b[i++].toInt() and 0xff; r = r or ((c and 0x7f).toLong() shl s); s += 7; if (c < 0x80) return r }
            }
            while (i < b.size) {
                val k = vr(); val f = (k ushr 3).toInt()
                val v: Any = when ((k and 7).toInt()) {
                    0 -> vr()
                    2 -> { val l = vr().toInt(); b.copyOfRange(i, i + l).also { i += l } }
                    1 -> { i += 8; 0L }
                    5 -> { i += 4; 0L }
                    else -> throw TvException("Bad message from TV")
                }
                res.getOrPut(f) { mutableListOf() }.add(v)
            }
            return res
        }

        fun send(o: OutputStream, msg: ByteArray) {
            val p = ByteArrayOutputStream()
            var x = msg.size
            while (x >= 0x80) { p.write((x and 0x7f) or 0x80); x = x ushr 7 }
            p.write(x); p.write(msg)
            o.write(p.toByteArray()); o.flush()
        }

        fun read(i: InputStream): ByteArray {
            var len = 0; var s = 0
            while (true) {
                val c = i.read(); if (c < 0) throw java.io.EOFException("TV closed the connection")
                len = len or ((c and 0x7f) shl s); s += 7; if (c < 0x80) break
            }
            val buf = ByteArray(len); var n = 0
            while (n < len) { val r = i.read(buf, n, len - n); if (r < 0) throw java.io.EOFException("TV closed the connection"); n += r }
            return buf
        }
    }
}

private fun Map<Int, List<Any>>.sub(f: Int) = (this[f]?.firstOrNull() as? ByteArray)?.let { Pb.parse(it) }
private fun Map<Int, List<Any>>.num(f: Int) = this[f]?.firstOrNull() as? Long

private fun openTls(context: Context, host: String, port: Int, timeoutMs: Int = 4000): SSLSocket {
    val raw = java.net.Socket()
    try {
        raw.connect(InetSocketAddress(host, port), timeoutMs)
    } catch (e: Exception) {
        raw.close()
        throw TvException("Can't reach the TV at $host. Is it on and on the same Wi-Fi?", e)
    }
    val s = AtvIdentity.sslContext(context).socketFactory.createSocket(raw, host, port, true) as SSLSocket
    s.soTimeout = 10_000
    s.startHandshake()
    return s
}

/** Pairing on port 6467. Keep the object alive between [start] and [finish]. */
class AtvPairing(private val context: Context, val host: String) {
    private var sock: SSLSocket? = null

    private fun outer() = Pb().varint(1, 2).varint(2, 200)

    private fun exchange(msg: Pb, expectField: Int) {
        val s = sock ?: throw TvException("Not connected")
        Pb.send(s.outputStream, msg.toBytes())
        val r = Pb.parse(Pb.read(s.inputStream))
        val status = r.num(2) ?: 200
        if (status != 200L) throw TvException(if (status == 402L) "That code didn't work." else "TV refused pairing (status $status)")
        if (r[expectField] == null) throw TvException("Unexpected answer from the TV during pairing")
    }

    /** Asks the TV to show a 6-character code. */
    fun start() {
        close()
        sock = openTls(context, host, 6467)
        val enc = Pb().varint(1, 3).varint(2, 6) // hexadecimal, 6 symbols
        exchange(outer().msg(10, Pb().str(1, "atvremote").str(2, "Philips Remote (Android)")), 11)
        exchange(outer().msg(20, Pb().msg(1, enc).varint(3, 1)), 20)
        exchange(outer().msg(30, Pb().msg(1, enc).varint(2, 1)), 31)
    }

    /** Sends the code shown on the TV. Throws if it's wrong. */
    fun finish(code: String) {
        val c = code.trim().uppercase()
        require(c.length == 6 && c.all { it in "0123456789ABCDEF" }) { "The code has 6 characters (0-9, A-F)." }
        val s = sock ?: throw TvException("Pairing timed out. Tap 'Show a new code'.")
        val clientKey = AtvIdentity.get(context).second.publicKey as RSAPublicKey
        val serverCert = s.session.peerCertificates.first() as X509Certificate
        val serverKey = serverCert.publicKey as RSAPublicKey
        // Philips puts the TV's MAC in the certificate name, e.g. CN=atvremote/38:64:07:33:75:7F.
        AtvRemote.lastPairedMac = Regex("([0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5})").find(serverCert.subjectX500Principal.name)?.value
        fun BigInteger.bytes(): ByteArray = toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(clientKey.modulus.bytes()); md.update(clientKey.publicExponent.bytes())
        md.update(serverKey.modulus.bytes()); md.update(serverKey.publicExponent.bytes())
        md.update(c.substring(2).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        val hash = md.digest()
        if ((hash[0].toInt() and 0xff) != c.substring(0, 2).toInt(16)) throw TvException("That code didn't work.")
        try {
            exchange(outer().msg(40, Pb().bytes(1, hash)), 41)
        } finally {
            close()
        }
    }

    fun close() {
        runCatching { sock?.close() }; sock = null
    }
}

/**
 * Remote control connection on port 6466. One long-lived connection: it answers the TV's pings,
 * notices a dead connection (no message from the TV for 20 s; the TV pings about every 5 s) and,
 * while [keepAlive] is on, reconnects by itself with a growing pause (1 s up to 15 s).
 */
class AtvRemote(private val context: Context, val host: String) {
    enum class State { Disconnected, Connecting, Connected }

    private val _state = kotlinx.coroutines.flow.MutableStateFlow(State.Disconnected)
    val state: kotlinx.coroutines.flow.StateFlow<State> = _state

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var sock: SSLSocket? = null
    private var ready = false
    private val lock = Object()
    private val connectLock = Object()
    private var reconnectJob: kotlinx.coroutines.Job? = null
    private var backoffMs = 1000L

    /** True while the remote screen is open: keep the connection up and reconnect when it drops. */
    @Volatile var keepAlive = false
        set(v) {
            field = v
            if (v) scheduleReconnect(0) else reconnectJob?.cancel()
        }

    /** What the TV last said about its screen: true = on, false = standby, null = unknown. */
    @Volatile var isOn: Boolean? = null
        private set

    val isConnected get() = sock != null && ready

    /** Connects if needed. Throws if the TV can't be reached or refuses this phone. */
    fun ensureConnected() {
        if (isConnected) return
        synchronized(connectLock) {
            if (isConnected) return
            _state.value = State.Connecting
            try {
                connect()
                backoffMs = 1000L
                _state.value = State.Connected
            } catch (e: Exception) {
                _state.value = State.Disconnected
                throw e
            }
        }
    }

    private fun connect() {
        closeSocket()
        val s = openTls(context, host, 6466)
        s.soTimeout = 20_000
        sock = s; ready = false
        Thread({ readLoop(s) }, "atv-remote-reader").apply { isDaemon = true }.start()
        synchronized(lock) {
            val until = System.currentTimeMillis() + 5000
            while (!ready && sock === s) {
                val left = until - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
        }
        if (!ready) {
            closeSocket()
            throw TvException("The TV didn't accept this phone. Connect it again from Settings.")
        }
    }

    private fun readLoop(s: SSLSocket) {
        try {
            val features = 1L or 2L or 32L or 64L // ping, key, power, volume
            while (true) {
                val m = Pb.parse(Pb.read(s.inputStream))
                val reply: Pb? = when {
                    m[1] != null -> {
                        val supported = m.sub(1)?.num(1) ?: features
                        Pb().msg(1, Pb().varint(1, features and supported).msg(2,
                            Pb().varint(3, 1).str(4, "1").str(5, "atvremote").str(6, "1.0.0")))
                    }
                    m[2] != null -> Pb().msg(2, Pb().varint(1, features))
                    m[8] != null -> Pb().msg(9, Pb().varint(1, m.sub(8)?.num(1) ?: 0))
                    m[40] != null -> {
                        isOn = (m.sub(40)?.num(1) ?: 0L) != 0L
                        synchronized(lock) { ready = true; lock.notifyAll() }
                        null
                    }
                    else -> null
                }
                if (reply != null) synchronized(this) { Pb.send(s.outputStream, reply.toBytes()) }
            }
        } catch (_: Exception) {
        } finally {
            val wasCurrent: Boolean
            synchronized(lock) {
                wasCurrent = sock === s
                if (wasCurrent) { sock = null; ready = false }
                lock.notifyAll()
            }
            runCatching { s.close() }
            if (wasCurrent) {
                _state.value = State.Disconnected
                if (keepAlive) scheduleReconnect(backoffMs)
            }
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var wait = delayMs
            while (keepAlive && !isConnected) {
                if (wait > 0) kotlinx.coroutines.delay(wait)
                if (!keepAlive) break
                try {
                    ensureConnected()
                } catch (_: Exception) {
                    backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                    wait = backoffMs
                }
            }
        }
    }

    /** Drops the current connection (for example after the Wi-Fi network changed) and reconnects. */
    fun reconnectNow() {
        closeSocket()
        backoffMs = 1000L
        if (keepAlive) scheduleReconnect(0)
    }

    /** Sends one key press. [keyCode] is an Android KEYCODE_* number. Reconnects and resends once if needed. */
    fun sendKey(keyCode: Int) {
        for (attempt in 0..1) {
            try {
                ensureConnected()
                val s = sock ?: throw TvException("Not connected")
                synchronized(this) {
                    Pb.send(s.outputStream, Pb().msg(10, Pb().varint(1, keyCode.toLong()).varint(2, 3)).toBytes())
                }
                return
            } catch (e: Exception) {
                closeSocket()
                if (attempt == 1) throw (e as? TvException ?: TvException("Lost the connection to the TV (${e.message})", e))
            }
        }
    }

    private fun closeSocket() {
        val s = synchronized(lock) { sock.also { sock = null; ready = false } }
        runCatching { s?.close() }
        _state.value = State.Disconnected
    }

    fun close() {
        keepAlive = false
        closeSocket()
    }

    companion object {
        @Volatile var lastPairedMac: String? = null

        const val KEY_POWER = 26
        const val KEY_SLEEP = 223
        const val KEY_WAKEUP = 224

        /** Android key codes for the JointSpace key names used by the UI. */
        val keyMap = mapOf(
            Keys.STANDBY to 26, Keys.VOLUME_UP to 24, Keys.VOLUME_DOWN to 25, Keys.MUTE to 164,
            Keys.CHANNEL_UP to 166, Keys.CHANNEL_DOWN to 167,
            Keys.UP to 19, Keys.DOWN to 20, Keys.LEFT to 21, Keys.RIGHT to 22, Keys.OK to 23,
            Keys.BACK to 4, Keys.HOME to 3, Keys.SOURCE to 178, Keys.OPTIONS to 82, Keys.INFO to 165,
            Keys.PLAY_PAUSE to 85, Keys.WATCH_TV to 170,
            Keys.RED to 183, Keys.GREEN to 184, Keys.YELLOW to 185, Keys.BLUE to 186,
        ) + (0..9).associate { Keys.digit(it) to 7 + it }

        /** The TV's name from its Cast setup endpoint (HTTPS 8443), or null. */
        fun fetchName(host: String): String? = runCatching {
            val c = URL("https://$host:8443/setup/eureka_info?params=name").openConnection() as HttpsURLConnection
            c.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAll), SecureRandom()) }.socketFactory
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            c.connectTimeout = 2000; c.readTimeout = 3000
            try { JSONObject(c.inputStream.bufferedReader().readText()).optString("name").ifBlank { null } } finally { c.disconnect() }
        }.getOrNull()
    }
}


/** Keeps one [AtvRemote] for the whole app, so the connection survives screen changes. */
object RemoteHolder {
    @Volatile private var remote: AtvRemote? = null

    @Synchronized
    fun get(context: Context, host: String): AtvRemote {
        remote?.let { if (it.host == host) return it; it.close() }
        return AtvRemote(context.applicationContext, host).also { remote = it }
    }

    fun current(): AtvRemote? = remote

    @Synchronized
    fun reset() {
        remote?.close(); remote = null
    }
}

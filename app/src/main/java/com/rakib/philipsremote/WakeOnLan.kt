package com.rakib.philipsremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Wake-on-LAN for switching the TV on from deep standby. The TV must have
 * "Switch on with Wi-Fi (WoWLAN)" turned on, otherwise it ignores these packets.
 */
object WakeOnLan {

    /**
     * MAC addresses worth waking: the saved one, the one in the TV's certificate, and the next one up
     * from each. Philips puts the wired MAC in the certificate, and the Wi-Fi MAC is usually that
     * number + 1 (on the 55PUS8107: ...:7F wired, ...:80 Wi-Fi). Older versions of this app saved
     * the wired MAC as "the MAC", hence the +1 for the saved one too.
     */
    fun candidateMacs(saved: String, certMac: String): List<String> {
        val out = mutableListOf<String>()
        fun norm(m: String): String? {
            val hex = m.uppercase().replace(":", "").replace("-", "")
            return if (Regex("^[0-9A-F]{12}$").matches(hex)) hex.chunked(2).joinToString(":") else null
        }
        fun next(m: String?): String? {
            val n = norm(m ?: return null) ?: return null
            val v = java.math.BigInteger(n.replace(":", ""), 16).add(java.math.BigInteger.ONE)
            return v.toString(16).padStart(12, '0').uppercase().chunked(2).joinToString(":")
        }
        listOf(saved, certMac, next(certMac), next(saved)).forEach { m ->
            m?.let(::norm)?.let { if (it !in out) out += it }
        }
        return out
    }

    private fun packet(mac: String): ByteArray {
        val b = mac.split(":").map { it.toInt(16).toByte() }
        return ByteArray(6) { 0xFF.toByte() } + (0 until 16).flatMap { b }.toByteArray()
    }

    /** The Wi-Fi network, so the packets don't go out over mobile data. */
    private fun wifiNetwork(cm: ConnectivityManager): Network? =
        cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }

    /** Subnet broadcast of the Wi-Fi network, e.g. 192.168.2.255, from its address and prefix. */
    private fun subnetBroadcast(cm: ConnectivityManager, network: Network?): InetAddress? {
        val lp = cm.getLinkProperties(network ?: return null) ?: return null
        val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null
        val ip = la.address.address
        val prefix = la.prefixLength
        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        val ipInt = ip.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
        val bc = ipInt or mask.inv()
        return InetAddress.getByAddress(byteArrayOf((bc ushr 24).toByte(), (bc ushr 16).toByte(), (bc ushr 8).toByte(), bc.toByte()))
    }

    /**
     * Sends a burst of magic packets (5 rounds over about 3 s) for every MAC to 255.255.255.255,
     * the subnet broadcast and the TV's last IP, on ports 9 and 7. Holds a multicast lock so the
     * phone's Wi-Fi doesn't filter them, and sends on the Wi-Fi network.
     */
    fun send(context: Context, macs: List<String>, tvIp: String?) {
        if (macs.isEmpty()) return
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val mlock = wifi?.createMulticastLock("tv-remote-wol")?.apply { setReferenceCounted(false) }
        runCatching { mlock?.acquire() }
        try {
            val net = cm?.let(::wifiNetwork)
            val targets = buildList {
                add(InetAddress.getByName("255.255.255.255"))
                cm?.let { subnetBroadcast(it, net) }?.let(::add)
                if (!tvIp.isNullOrBlank()) runCatching { InetAddress.getByName(tvIp) }.getOrNull()?.let(::add)
            }.distinct()
            DatagramSocket().use { s ->
                s.broadcast = true
                runCatching { net?.bindSocket(s) }
                repeat(5) { round ->
                    for (mac in macs) {
                        val p = packet(mac)
                        for (t in targets) for (port in intArrayOf(9, 7)) {
                            runCatching { s.send(DatagramPacket(p, p.size, t, port)) }
                        }
                    }
                    if (round < 4) Thread.sleep(700)
                }
            }
        } finally {
            runCatching { mlock?.release() }
        }
    }
}

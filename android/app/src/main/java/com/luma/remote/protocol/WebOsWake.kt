package com.luma.remote.protocol

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** A user-initiated Wake-on-LAN packet on the local network only. */
internal object WebOsWake {
    fun address(raw:String):String? {
        val hex = raw.trim().replace(":","").replace("-","").uppercase()
        if (!hex.matches(Regex("[0-9A-F]{12}")) || hex == "000000000000" || hex.take(2).toInt(16) and 1 != 0) return null
        return hex.chunked(2).joinToString(":")
    }

    fun packet(mac:String):ByteArray {
        val bytes = requireNotNull(address(mac)).split(":").map { it.toInt(16).toByte() }
        return ByteArray(102) { i -> if (i<6) 0xff.toByte() else bytes[i%6] }
    }

    fun send(mac:String) {
        val bytes = packet(mac)
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.send(DatagramPacket(bytes,bytes.size,InetAddress.getByName("255.255.255.255"),9))
        }
    }
}

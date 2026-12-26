package com.gmvpn.engine.hiddify

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Picks a free IPv4 loopback port for Hiddify Core's local gRPC control plane.
 * The pinned Core's FFI does not expose GrpcListenAddress, so port 0 cannot be
 * used by the caller to discover the actual bound port.
 */
object HiddifyGrpcEndpoint {
    fun reserveLoopbackPort(): Int =
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            socket.localPort
        }

    fun listenAddress(port: Int): String {
        require(port in 1..65535) { "Hiddify gRPC port is out of range" }
        return "127.0.0.1:$port"
    }

    fun baseUrl(listenAddress: String): String {
        require(listenAddress.startsWith("127.0.0.1:")) {
            "Hiddify gRPC endpoint must be bound to IPv4 loopback"
        }
        return "http://$listenAddress"
    }
}

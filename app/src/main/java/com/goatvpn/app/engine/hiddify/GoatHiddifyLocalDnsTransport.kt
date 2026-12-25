package com.goatvpn.app.engine.hiddify

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import com.hiddify.core.LocalDNSExchangeResult
import com.hiddify.core.LocalDNSLookupResult
import com.hiddify.core.LocalDNSTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Resolves bootstrap and local DNS requests on GoatVPN's selected physical
 * network, never on ConnectivityManager.activeNetwork (which may be the VPN).
 *
 * Mirrors the pinned Hiddify Android host contract: raw DNS exchange on API 29+
 * and address lookup on all supported API levels.
 */
internal class GoatHiddifyLocalDnsTransport(
    private val physicalNetwork: () -> Network?,
) : LocalDNSTransport {

    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    override suspend fun exchange(message: ByteArray): LocalDNSExchangeResult {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Raw DNS exchange requires Android 10 or newer"
        }
        val network = requirePhysicalNetwork()
        return query(
            onAnswer = { answer: ByteArray, rcode ->
                LocalDNSExchangeResult(answer, rcode, 0)
            },
            onErrno = { errno ->
                LocalDNSExchangeResult(ByteArray(0), 0, errno)
            },
        ) { signal, callback ->
            DnsResolver.getInstance().rawQuery(
                network,
                message,
                DnsResolver.FLAG_NO_RETRY,
                Dispatchers.IO.asExecutor(),
                signal,
                callback,
            )
        }
    }

    override suspend fun lookup(network: String, domain: String): LocalDNSLookupResult {
        val physical = requirePhysicalNetwork()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return try {
                LocalDNSLookupResult(
                    physical.getAllByName(domain).mapNotNull { it.hostAddress },
                    0,
                    0,
                )
            } catch (_: UnknownHostException) {
                LocalDNSLookupResult(emptyList(), RCODE_NXDOMAIN, 0)
            }
        }

        val recordType = when {
            network.endsWith("4") -> DnsResolver.TYPE_A
            network.endsWith("6") -> DnsResolver.TYPE_AAAA
            else -> null
        }
        return query(
            onAnswer = { answer: Collection<InetAddress>, rcode ->
                LocalDNSLookupResult(answer.mapNotNull { it.hostAddress }, rcode, 0)
            },
            onErrno = { errno ->
                LocalDNSLookupResult(emptyList(), 0, errno)
            },
        ) { signal, callback ->
            if (recordType != null) {
                DnsResolver.getInstance().query(
                    physical,
                    domain,
                    recordType,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback,
                )
            } else {
                DnsResolver.getInstance().query(
                    physical,
                    domain,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback,
                )
            }
        }
    }

    /**
     * Hiddify's DefaultNetworkListener suspends DNS callers while a physical
     * network handover is in progress. Do the same here instead of turning a
     * brief Wi-Fi/cellular gap into a permanent DNS failure. Core cancellation
     * cancels this wait when the DNS request times out or is abandoned.
     */
    private suspend fun requirePhysicalNetwork(): Network {
        while (true) {
            physicalNetwork()?.let { return it }
            delay(100L)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any, R> query(
        onAnswer: (T, Int) -> R,
        onErrno: (Int) -> R,
        start: (CancellationSignal, DnsResolver.Callback<T>) -> Unit,
    ): R = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        start(
            signal,
            object : DnsResolver.Callback<T> {
                override fun onAnswer(answer: T, rcode: Int) {
                    if (continuation.isActive) continuation.resume(onAnswer(answer, rcode))
                }

                override fun onError(error: DnsResolver.DnsException) {
                    if (!continuation.isActive) return
                    val cause = error.cause
                    if (cause is ErrnoException) {
                        continuation.resume(onErrno(cause.errno))
                    } else {
                        continuation.resumeWithException(error)
                    }
                }
            },
        )
    }

    private companion object {
        const val RCODE_NXDOMAIN = 3
    }
}

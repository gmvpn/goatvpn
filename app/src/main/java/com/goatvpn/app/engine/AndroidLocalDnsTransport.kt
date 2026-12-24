package com.goatvpn.app.engine

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import android.system.OsConstants
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.Func
import io.nekohasekai.libbox.LocalDNSTransport
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android's physical-network-bound resolver for sing-box's `local` DNS server.
 *
 * The system resolver is not allowed to choose the VPN itself as its upstream.
 * Every query is bound to the current non-VPN Android Network, like Hiddify's
 * LocalResolver, and cancellation is forwarded to DnsResolver.
 */
internal class AndroidLocalDnsTransport(
    private val networkProvider: () -> Network?
) : LocalDNSTransport {

    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    override fun lookup(context: ExchangeContext, network: String, domain: String) {
        val physical = networkProvider()
        if (physical == null) {
            context.errnoCode(OsConstants.ENETUNREACH)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                val answers = physical.getAllByName(domain)
                    .filter { address ->
                        when {
                            network.endsWith("4") -> address.address.size == 4
                            network.endsWith("6") -> address.address.size == 16
                            else -> true
                        }
                    }
                context.success(answers.joinToString("\n") { it.hostAddress.orEmpty() })
            } catch (_: UnknownHostException) {
                context.errorCode(RCODE_NXDOMAIN)
            } catch (_: Exception) {
                context.errnoCode(OsConstants.EIO)
            }
            return
        }

        val signal = CancellationSignal()
        val finished = AtomicBoolean(false)
        val done = CountDownLatch(1)
        context.onCancel(cancellationCallback(signal, done, finished))

        val callback = object : DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                if (!finished.compareAndSet(false, true)) return
                if (rcode != 0) {
                    context.errorCode(rcode)
                } else {
                    context.success(answer.joinToString("\n") { it.hostAddress.orEmpty() })
                }
                done.countDown()
            }

            override fun onError(error: DnsResolver.DnsException) {
                if (!finished.compareAndSet(false, true)) return
                val cause = error.cause
                if (cause is ErrnoException) {
                    context.errnoCode(cause.errno)
                } else {
                    // DnsException.code is an Android resolver error category
                    // (ERROR_PARSE / ERROR_SYSTEM), not a DNS response RCODE.
                    // Preserve that distinction instead of passing it to errorCode().
                    val errno = if (error.code == DnsResolver.ERROR_PARSE) {
                        OsConstants.EPROTO
                    } else {
                        OsConstants.EIO
                    }
                    context.errnoCode(errno)
                }
                done.countDown()
            }
        }

        try {
            val type = when {
                network.endsWith("4") -> DnsResolver.TYPE_A
                network.endsWith("6") -> DnsResolver.TYPE_AAAA
                else -> null
            }
            if (type != null) {
                DnsResolver.getInstance().query(
                    physical, domain, type, DnsResolver.FLAG_NO_RETRY,
                    DNS_EXECUTOR, signal, callback
                )
            } else {
                DnsResolver.getInstance().query(
                    physical, domain, DnsResolver.FLAG_NO_RETRY,
                    DNS_EXECUTOR, signal, callback
                )
            }
        } catch (_: Exception) {
            if (finished.compareAndSet(false, true)) {
                context.errnoCode(OsConstants.EIO)
                done.countDown()
            }
        }
        awaitResult(done, signal, finished, context)
    }

    override fun exchange(context: ExchangeContext, message: ByteArray) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            context.errnoCode(OsConstants.EOPNOTSUPP)
            return
        }
        val physical = networkProvider()
        if (physical == null) {
            context.errnoCode(OsConstants.ENETUNREACH)
            return
        }

        val signal = CancellationSignal()
        val finished = AtomicBoolean(false)
        val done = CountDownLatch(1)
        context.onCancel(cancellationCallback(signal, done, finished))

        val callback = object : DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) {
                if (!finished.compareAndSet(false, true)) return
                context.rawSuccess(answer)
                done.countDown()
            }

            override fun onError(error: DnsResolver.DnsException) {
                if (!finished.compareAndSet(false, true)) return
                val cause = error.cause
                if (cause is ErrnoException) {
                    context.errnoCode(cause.errno)
                } else {
                    // DnsException.code is an Android resolver error category
                    // (ERROR_PARSE / ERROR_SYSTEM), not a DNS response RCODE.
                    // Preserve that distinction instead of passing it to errorCode().
                    val errno = if (error.code == DnsResolver.ERROR_PARSE) {
                        OsConstants.EPROTO
                    } else {
                        OsConstants.EIO
                    }
                    context.errnoCode(errno)
                }
                done.countDown()
            }
        }

        try {
            DnsResolver.getInstance().rawQuery(
                physical, message, DnsResolver.FLAG_NO_RETRY,
                DNS_EXECUTOR, signal, callback
            )
        } catch (_: Exception) {
            if (finished.compareAndSet(false, true)) {
                context.errnoCode(OsConstants.EIO)
                done.countDown()
            }
        }
        awaitResult(done, signal, finished, context)
    }

    private fun cancellationCallback(
        signal: CancellationSignal,
        done: CountDownLatch,
        finished: AtomicBoolean
    ): Func {
        return java.lang.reflect.Proxy.newProxyInstance(
            Func::class.java.classLoader,
            arrayOf(Func::class.java)
        ) { _, method, _ ->
            if (method.name.equals("invoke", ignoreCase = true) && finished.compareAndSet(false, true)) {
                signal.cancel()
                done.countDown()
            }
            null
        } as Func
    }

    private fun awaitResult(
        done: CountDownLatch,
        signal: CancellationSignal,
        finished: AtomicBoolean,
        context: ExchangeContext
    ) {
        try {
            done.await()
        } catch (_: InterruptedException) {
            signal.cancel()
            if (finished.compareAndSet(false, true)) context.errnoCode(OsConstants.EINTR)
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val RCODE_NXDOMAIN = 3
        val DNS_EXECUTOR: Executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "GoatVPN-LocalDNS").apply { isDaemon = true }
        }
    }
}

package com.goatvpn.app

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndependentTestTopologyTest {

    private open class FakeWorker(override val id: String) : IndependentTestTopology.CoreWorker {
        override suspend fun test(request: IndependentTestTopology.TestRequest) =
            IndependentTestTopology.TestOutcome(
                configId = request.configId,
                status = "PASS",
                downloadKbps = 512.0,
                networkEpoch = request.networkEpoch,
                workerId = id,
                startedAtMs = 10L,
                completedAtMs = 20L
            )

        override suspend fun shutdown(): Boolean = true
    }

    private fun topology() = IndependentTestTopology(
        activeVpnTest = { request ->
            IndependentTestTopology.TestOutcome(
                request.configId, "PASS", 700.0, networkEpoch = request.networkEpoch,
                workerId = "MAIN_VPN", startedAtMs = 10L, completedAtMs = 20L
            )
        },
        activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
        reverseWorker = FakeWorker("REVERSE"),
        workers = listOf(FakeWorker("A"), FakeWorker("B"), FakeWorker("C"))
    )

    private fun request(id: String, epoch: Long = 0L) =
        IndependentTestTopology.TestRequest(id, "config://$id", "TEST", epoch)

    @Test
    fun threeWayReservesThreeDistinctWorkersAndAcceptsOnlyCompleteResults() = runBlocking {
        val result = topology().runThreeWay(
            request("active"), request("reverse"), request("general")
        )
        assertTrue(result.valid)
        assertEquals("A", result.active.workerId)
        assertEquals("B", result.reverse.workerId)
        assertEquals("C", result.general.workerId)
    }

    @Test
    fun activeLightweightAndGeneralMayRunForTheSameConfigAtTheSameTime() = runBlocking {
        val activeEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val generalEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val topology = IndependentTestTopology(
            activeVpnTest = { request ->
                activeEntered.complete(Unit)
                generalEntered.await()
                IndependentTestTopology.TestOutcome(
                    request.configId, "PASS", 700.0, networkEpoch = request.networkEpoch,
                    workerId = "MAIN_VPN", startedAtMs = 10L, completedAtMs = 20L
                )
            },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = FakeWorker("REVERSE"),
            workers = listOf(FakeWorker("A"), FakeWorker("B"), FakeWorker("C"))
        )
        coroutineScope {
            val active = async { topology.runActive(request("same-config")) }
            val general = async {
                activeEntered.await()
                generalEntered.complete(Unit)
                topology.runGeneral(request("same-config"))
            }
            assertEquals("PASS", active.await().status)
            assertEquals("PASS", general.await().status)
        }
    }

    @Test
    fun reverseLightweightAndThreeWayUseIndependentCoreLanesForSameReserveConfig() = runBlocking {
        val reverseEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reverseWorker = object : FakeWorker("REVERSE") {
            override suspend fun test(request: IndependentTestTopology.TestRequest): IndependentTestTopology.TestOutcome {
                reverseEntered.complete(Unit)
                delay(60L)
                return super.test(request)
            }
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = reverseWorker,
            workers = listOf(FakeWorker("A"), FakeWorker("B"), FakeWorker("C"))
        )
        coroutineScope {
            val light = async { topology.runReverse(request("same-reserve")) }
            reverseEntered.await()
            val comparison = async {
                topology.runThreeWay(
                    request("active-candidate"),
                    request("same-reserve"),
                    request("general-candidate")
                )
            }
            assertEquals("PASS", light.await().status)
            val result = comparison.await()
            assertTrue(result.valid)
            assertEquals("B", result.reverse.workerId)
        }
    }

    @Test
    fun activeRecoveryUsesDedicatedCoreWhileThreeWayOwnsAllPoolWorkers() = runBlocking {
        val threeWayEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseThreeWay = kotlinx.coroutines.CompletableDeferred<Unit>()
        val activeRecoveryEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val enteredPoolWorkers = java.util.concurrent.atomic.AtomicInteger(0)

        fun blockingPoolWorker(id: String) = object : FakeWorker(id) {
            override suspend fun test(
                request: IndependentTestTopology.TestRequest
            ): IndependentTestTopology.TestOutcome {
                if (enteredPoolWorkers.incrementAndGet() == 3) threeWayEntered.complete(Unit)
                releaseThreeWay.await()
                return super.test(request)
            }
        }
        val recoveryWorker = object : FakeWorker("ACTIVE_RECOVERY") {
            override suspend fun test(
                request: IndependentTestTopology.TestRequest
            ): IndependentTestTopology.TestOutcome {
                activeRecoveryEntered.complete(Unit)
                return super.test(request)
            }
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = recoveryWorker,
            reverseWorker = FakeWorker("REVERSE"),
            workers = listOf(
                blockingPoolWorker("A"),
                blockingPoolWorker("B"),
                blockingPoolWorker("C")
            )
        )

        coroutineScope {
            val comparison = async {
                topology.runThreeWay(
                    request("three-way-active"),
                    request("three-way-reverse"),
                    request("three-way-general")
                )
            }
            threeWayEntered.await()
            try {
                val recovery = async { topology.runPriorityFull(request("recovery")) }
                activeRecoveryEntered.await()
                assertEquals("ACTIVE_RECOVERY", recovery.await().workerId)
            } finally {
                releaseThreeWay.complete(Unit)
            }
            assertTrue(comparison.await().valid)
        }
    }

    @Test
    fun networkChangeInvalidatesOldRequests() = runBlocking {
        val topology = topology()
        topology.onNetworkChanged()
        val result = runCatching { topology.runGeneral(request("old", epoch = 0L)) }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("STALE_NETWORK_EPOCH") == true)
    }

    @Test
    fun threeWayRejectsDuplicateConfigIds() = runBlocking {
        val result = runCatching {
            topology().runThreeWay(request("same"), request("same"), request("third"))
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("DUPLICATE_OR_EMPTY_CONFIG_ID") == true)
    }

    @Test
    fun reverseLightweightClassificationIsPreservedForCoreShortCircuit() {
        assertEquals(
            "REVERSE_LIGHT",
            IndependentTestTopology.normalizeReverseKind("REVERSE_LIGHT")
        )
        assertEquals(
            "RESERVE",
            IndependentTestTopology.normalizeReverseKind("")
        )
    }

    @Test
    fun reverseLightUrlTestCanBeValidWithoutThroughput() {
        val outcome = IndependentTestTopology.TestOutcome(
            configId = "reverse-light",
            status = "PASS",
            downloadKbps = null,
            networkEpoch = 0L,
            workerId = "REVERSE",
            startedAtMs = 10L,
            completedAtMs = 20L,
            latencyMs = 45L
        )
        assertTrue(outcome.valid)
    }

    @Test
    fun remoteWorkerProcessDeathIsNeverReturnedToTheReusablePoolWithoutConfirmedShutdown() = runBlocking {
        val dead = object : FakeWorker("REVERSE") {
            override suspend fun test(request: IndependentTestTopology.TestRequest): IndependentTestTopology.TestOutcome {
                throw IllegalStateException("REMOTE_PROCESS_DIED")
            }
            override suspend fun shutdown(): Boolean = false
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = dead,
            workers = listOf(FakeWorker("A"), FakeWorker("B"), FakeWorker("C"))
        )
        val first = topology.runReverse(request("process-death"))
        assertEquals("INCONCLUSIVE", first.status)
        assertEquals(IndependentTestTopology.WorkerState.POISONED,
            topology.workerStateSnapshot()["REVERSE"])
        val second = runCatching { topology.runReverse(request("must-not-reuse")) }
        assertTrue(second.isFailure)
        assertEquals(IndependentTestTopology.WorkerState.POISONED,
            topology.workerStateSnapshot()["REVERSE"])
    }

    @Test
    fun failedIdleShutdownPoisonsWorker() = runBlocking {
        val poisoned = object : FakeWorker("A") {
            override suspend fun shutdown(): Boolean = false
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = FakeWorker("REVERSE"),
            workers = listOf(poisoned, FakeWorker("B"), FakeWorker("C")),
            clock = { 0L },
            idleShutdownMs = 1L
        )
        topology.runGeneral(request("warm"))
        topology.shutdownIdleWorkers(nowMs = 10L)
        assertEquals(
            IndependentTestTopology.WorkerState.POISONED,
            topology.workerStateSnapshot()["A"]
        )
    }
    @Test
    fun cancellationStillRunsNativeWorkerShutdownBeforeReleasingLane() = runBlocking {
        val shutdownCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val reverse = object : FakeWorker("REVERSE") {
            override suspend fun test(request: IndependentTestTopology.TestRequest): IndependentTestTopology.TestOutcome {
                throw kotlinx.coroutines.CancellationException("simulated preemption")
            }
            override suspend fun shutdown(): Boolean {
                shutdownCalls.incrementAndGet()
                delay(10L)
                return true
            }
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = reverse,
            workers = listOf(FakeWorker("A"), FakeWorker("B"), FakeWorker("C"))
        )

        val result = runCatching { topology.runReverse(request("cancelled")) }
        assertTrue(result.isFailure)
        assertEquals(1, shutdownCalls.get())
        assertEquals(IndependentTestTopology.WorkerState.STOPPED, topology.workerStateSnapshot()["REVERSE"])
    }

    @Test
    fun poisonedReverseWorkerIsReconciledAndReusedAfterConfirmedShutdown() = runBlocking {
        val testCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val shutdownCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val reverse = object : FakeWorker("REVERSE") {
            override suspend fun test(request: IndependentTestTopology.TestRequest): IndependentTestTopology.TestOutcome {
                if (testCalls.incrementAndGet() == 1) error("simulated transient worker failure")
                return super.test(request)
            }
            override suspend fun shutdown(): Boolean = shutdownCalls.incrementAndGet() >= 2
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = reverse,
            workers = listOf(FakeWorker("A"), FakeWorker("B"), FakeWorker("C"))
        )

        val first = topology.runReverse(request("first"))
        assertEquals("INCONCLUSIVE", first.status)
        assertEquals(IndependentTestTopology.WorkerState.POISONED, topology.workerStateSnapshot()["REVERSE"])

        val second = topology.runReverse(request("second"))
        assertEquals("PASS", second.status)
        assertEquals(2, testCalls.get())
        assertEquals(2, shutdownCalls.get())
        assertEquals(IndependentTestTopology.WorkerState.IDLE, topology.workerStateSnapshot()["REVERSE"])
    }

    @Test
    fun twoGeneralRequestsUseTwoDistinctPoolWorkersConcurrently() = runBlocking {
        val slowA = object : FakeWorker("A") {
            override suspend fun test(request: IndependentTestTopology.TestRequest): IndependentTestTopology.TestOutcome {
                delay(100L)
                return super.test(request)
            }
        }
        val slowB = object : FakeWorker("B") {
            override suspend fun test(request: IndependentTestTopology.TestRequest): IndependentTestTopology.TestOutcome {
                delay(100L)
                return super.test(request)
            }
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = FakeWorker("REVERSE"),
            workers = listOf(slowA, slowB, FakeWorker("C"))
        )
        val workerIds = coroutineScope {
            listOf(
                async { topology.runGeneral(request("general-1")).workerId },
                async { topology.runGeneral(request("general-2")).workerId }
            ).awaitAll()
        }
        assertEquals(setOf("A", "B"), workerIds.toSet())
    }

    @Test
    fun threeWayIsDeferredWhenMemoryGuardRejectsIt() = runBlocking {
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = FakeWorker("REVERSE"),
            workers = listOf(FakeWorker("A"), FakeWorker("B"), FakeWorker("C")),
            canRunThreeWay = { false }
        )
        val result = runCatching {
            topology.runThreeWay(request("active"), request("reverse"), request("general"))
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("THREE_WAY_DEFERRED_LOW_MEMORY") == true)
        assertEquals(
            IndependentTestTopology.WorkerState.IDLE,
            topology.workerStateSnapshot()["A"]
        )
    }

    @Test
    fun generalWorkerConcurrencyFollowsLiveMemoryLimit() = runBlocking {
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        val peak = java.util.concurrent.atomic.AtomicInteger(0)
        fun measuredWorker(id: String) = object : FakeWorker(id) {
            override suspend fun test(request: IndependentTestTopology.TestRequest): IndependentTestTopology.TestOutcome {
                val now = active.incrementAndGet()
                peak.updateAndGet { previous -> maxOf(previous, now) }
                try {
                    delay(80L)
                    return super.test(request)
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val topology = IndependentTestTopology(
            activeVpnTest = { error("not used") },
            activeRecoveryWorker = FakeWorker("ACTIVE_RECOVERY"),
            reverseWorker = FakeWorker("REVERSE"),
            workers = listOf(measuredWorker("A"), measuredWorker("B"), measuredWorker("C")),
            generalConcurrencyLimit = { 1 }
        )
        coroutineScope {
            listOf(
                async { topology.runGeneral(request("general-memory-1")) },
                async { topology.runGeneral(request("general-memory-2")) }
            ).awaitAll()
        }
        assertEquals(1, peak.get())
    }

}

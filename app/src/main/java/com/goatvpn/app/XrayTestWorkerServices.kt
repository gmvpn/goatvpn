package com.goatvpn.app

/** Dedicated Hiddify test Core hosted in :hiddify_reverse. */
class XrayTestReverseService : XrayTestService() {
    override val testCoreName = "hiddify-reverse-test"
    override val testSocksPort = 12338
    override val testHttpPort = 16761
}

/** Pool worker A; process and local ports are exclusive to this Core. */
class XrayTestWorkerAService : XrayTestService() {
    override val testCoreName = "hiddify-worker-a"
    override val testSocksPort = 12335
    override val testHttpPort = 16758
}

/** Pool worker B; process and local ports are exclusive to this Core. */
class XrayTestWorkerBService : XrayTestService() {
    override val testCoreName = "hiddify-worker-b"
    // 12336/16759 are reserved by the separate Probe app's Hiddify Core.
    // Android loopback ports are shared across app processes, so the two apps
    // must not claim the same listener ports.
    override val testSocksPort = 12339
    override val testHttpPort = 16762
}

/** Pool worker C; process and local ports are exclusive to this Core. */
class XrayTestWorkerCService : XrayTestService() {
    override val testCoreName = "hiddify-worker-c"
    override val testSocksPort = 12337
    override val testHttpPort = 16760
}

/** Dedicated Active health/recovery Core; never borrowed by General or Three-way. */
class XrayTestActiveRecoveryService : XrayTestService() {
    override val testCoreName = "hiddify-active-recovery"
    override val testSocksPort = 12340
    override val testHttpPort = 16763
}

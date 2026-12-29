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
    override val testSocksPort = 12336
    override val testHttpPort = 16759
}

/** Pool worker C; process and local ports are exclusive to this Core. */
class XrayTestWorkerCService : XrayTestService() {
    override val testCoreName = "hiddify-worker-c"
    override val testSocksPort = 12337
    override val testHttpPort = 16760
}

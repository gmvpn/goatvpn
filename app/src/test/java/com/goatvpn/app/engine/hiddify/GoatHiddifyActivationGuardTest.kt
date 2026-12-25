package com.goatvpn.app.engine.hiddify

import org.junit.Assert.assertTrue
import org.junit.Test

class GoatHiddifyActivationGuardTest {
    @Test
    fun permitsHiddifyWhenLegacyTunIsNotEstablished() {
        GoatHiddifyActivationGuard.requireNoLegacyTun(legacyTunOpen = false)
        assertTrue(true)
    }

    @Test(expected = IllegalStateException::class)
    fun refusesHiddifyWhenLegacyTunIsStillEstablished() {
        GoatHiddifyActivationGuard.requireNoLegacyTun(legacyTunOpen = true)
    }
}

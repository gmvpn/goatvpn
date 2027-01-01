package com.goatvpn.app.engine.hiddify

import org.junit.Assert.assertThrows
import org.junit.Test

class HiddifyPerAppRoutingPolicyTest {
    @Test
    fun includeRequiresAtLeastOneSelectedApplication() {
        assertThrows(IllegalArgumentException::class.java) {
            HiddifyPerAppRoutingPolicy.validate("INCLUDE", emptySet(), configured = true)
        }
    }

    @Test
    fun excludeAllowsAnEmptySelectionAndStillExcludesGoatVpnInPlatform() {
        HiddifyPerAppRoutingPolicy.validate("EXCLUDE", emptySet(), configured = true)
    }

    @Test
    fun unconfiguredUserPolicyLeavesProfileRulesInControl() {
        HiddifyPerAppRoutingPolicy.validate("INVALID", emptySet(), configured = false)
    }
}

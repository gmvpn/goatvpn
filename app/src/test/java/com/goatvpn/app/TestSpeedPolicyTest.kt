package com.goatvpn.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestSpeedPolicyTest {

    @Test
    fun managedRolesRequireFullPassAndMinimumFortyKbps() {
        assertTrue(TestSpeedPolicy.isFullRolePass("PASS", 40.0, false, false, false))
        assertTrue(TestSpeedPolicy.isFullRolePass("pass", 100.0, false, false, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("PASS", 39.99, false, false, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("SLOW", 900.0, false, false, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("FAIL", 900.0, false, false, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("PASS", null, false, false, false))
    }

    @Test
    fun failedInconclusiveAndCancelledResultsCannotBecomeRoles() {
        assertFalse(TestSpeedPolicy.isFullRolePass("PASS", 500.0, true, false, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("PASS", 500.0, false, true, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("PASS", 500.0, false, false, true))
    }

    @Test
    fun generalSlowObservationMayScheduleComparisonButCannotPassRolePolicy() {
        assertTrue(TestSpeedPolicy.isGeneralMeasurementUsable("SLOW", 80.0, false, false, false))
        assertTrue(TestSpeedPolicy.isGeneralMeasurementUsable("PASS", 80.0, false, false, false))
        assertFalse(TestSpeedPolicy.isGeneralMeasurementUsable("SLOW", 20.0, false, false, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("SLOW", 80.0, false, false, false))
    }

    @Test
    fun nonFiniteSpeedsAreRejected() {
        assertFalse(TestSpeedPolicy.isFullRolePass("PASS", Double.NaN, false, false, false))
        assertFalse(TestSpeedPolicy.isFullRolePass("PASS", Double.POSITIVE_INFINITY, false, false, false))
    }
}

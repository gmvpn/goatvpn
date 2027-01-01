package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcore.OutboundGroup
import com.hiddify.core.api.v2.hcore.OutboundGroupList
import com.hiddify.core.api.v2.hcore.OutboundInfo
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddifyOutboundSelectionTest {
    @Test
    fun followsRootSelectorAndNestedSelectedGroupInsteadOfFastestUnrelatedGroup() {
        val snapshot = OutboundGroupList(
            items = listOf(
                OutboundGroup(
                    tag = "select",
                    selected = "auto",
                    items = listOf(OutboundInfo(tag = "auto", is_group = true, group_selected_tag = "proxy-b")),
                ),
                OutboundGroup(
                    tag = "auto",
                    selected = "proxy-b",
                    items = listOf(
                        OutboundInfo(tag = "proxy-a", url_test_delay = 20, is_selected = false),
                        OutboundInfo(tag = "proxy-b", url_test_delay = 80, is_selected = true),
                    ),
                ),
                OutboundGroup(
                    tag = "unrelated",
                    selected = "fast",
                    items = listOf(OutboundInfo(tag = "fast", url_test_delay = 1, is_selected = true)),
                ),
            ),
        )

        assertEquals("proxy-b", HiddifyOutboundSelection.selected(snapshot)?.tag)
    }

    @Test
    fun urlTestResultMustChangeAfterRequestToBeFresh() {
        val before = OutboundInfo(tag = "proxy-a", url_test_time = Instant.ofEpochSecond(100L), url_test_delay = 45)
        assertEquals(false, HiddifyOutboundSelection.isFresh(before, before))
        assertEquals(true, HiddifyOutboundSelection.isFresh(
            before, OutboundInfo(tag = "proxy-a", url_test_time = Instant.ofEpochSecond(101L), url_test_delay = 45)
        ))
        assertEquals(true, HiddifyOutboundSelection.isFresh(
            before, OutboundInfo(tag = "proxy-b", url_test_time = Instant.ofEpochSecond(101L), url_test_delay = 45)
        ))
        assertEquals(false, HiddifyOutboundSelection.isFresh(
            before, OutboundInfo(tag = "proxy-b", url_test_time = Instant.ofEpochSecond(99L), url_test_delay = 45)
        ))
        assertEquals(false, HiddifyOutboundSelection.isFresh(
            OutboundInfo(tag = "proxy-a", url_test_time = null, url_test_delay = 45),
            OutboundInfo(tag = "proxy-b", url_test_time = Instant.ofEpochSecond(101L), url_test_delay = 45)
        ))
        assertEquals(false, HiddifyOutboundSelection.isFresh(before, null))
        assertEquals(false, HiddifyOutboundSelection.isFresh(null, before))
        assertEquals(false, HiddifyOutboundSelection.isFresh(
            before, OutboundInfo(tag = "proxy-b", url_test_time = before.url_test_time, url_test_delay = 12)
        ))
    }

    @Test
    fun rejectsHiddifyUnavailableAndOutOfRangeUrlTestDelays() {
        for (delay in listOf(null, -1, 0, HiddifyOutboundSelection.URL_TEST_DELAY_UNAVAILABLE)) {
            assertFalse("delay=$delay must not be accepted", HiddifyOutboundSelection.isValidUrlTestDelay(delay))
        }
        assertTrue(HiddifyOutboundSelection.isValidUrlTestDelay(1))
        assertTrue(HiddifyOutboundSelection.isValidUrlTestDelay(65_534))
    }

    @Test
    fun returnsNullWhenNoRootOrSelectedOutboundIsAvailable() {
        val snapshot = OutboundGroupList(
            items = listOf(OutboundGroup(tag = "select", selected = "", items = emptyList())),
        )

        assertNull(HiddifyOutboundSelection.selected(snapshot))
    }
    @Test
    fun neverFallsBackToASelectedMemberOfAnUnrelatedGroup() {
        val snapshot = OutboundGroupList(
            items = listOf(
                OutboundGroup(tag = "select", selected = "", items = emptyList()),
                OutboundGroup(
                    tag = "unrelated",
                    selected = "fast",
                    items = listOf(OutboundInfo(tag = "fast", url_test_delay = 1, is_selected = true)),
                ),
            ),
        )

        assertNull(HiddifyOutboundSelection.selected(snapshot))
    }

}

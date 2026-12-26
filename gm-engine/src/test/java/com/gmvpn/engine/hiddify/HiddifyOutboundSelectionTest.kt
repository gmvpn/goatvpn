package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcore.OutboundGroup
import com.hiddify.core.api.v2.hcore.OutboundGroupList
import com.hiddify.core.api.v2.hcore.OutboundInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HiddifyOutboundSelectionTest {
    @Test
    fun followsRootSelectorAndNestedSelectedGroupInsteadOfFastestUnrelatedGroup() {
        val snapshot = OutboundGroupList(
            items = listOf(
                OutboundGroup(
                    tag = "select",
                    selected = "auto",
                    items = listOf(OutboundInfo(tag = "auto", isGroup = true, groupSelectedTag = "proxy-b")),
                ),
                OutboundGroup(
                    tag = "auto",
                    selected = "proxy-b",
                    items = listOf(
                        OutboundInfo(tag = "proxy-a", urlTestDelay = 20, isSelected = false),
                        OutboundInfo(tag = "proxy-b", urlTestDelay = 80, isSelected = true),
                    ),
                ),
                OutboundGroup(
                    tag = "unrelated",
                    selected = "fast",
                    items = listOf(OutboundInfo(tag = "fast", urlTestDelay = 1, isSelected = true)),
                ),
            ),
        )

        assertEquals("proxy-b", HiddifyOutboundSelection.selected(snapshot)?.tag)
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
                    items = listOf(OutboundInfo(tag = "fast", urlTestDelay = 1, isSelected = true)),
                ),
            ),
        )

        assertNull(HiddifyOutboundSelection.selected(snapshot))
    }

}

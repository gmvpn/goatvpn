package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcore.OutboundGroupList
import com.hiddify.core.api.v2.hcore.OutboundInfo

/**
 * Resolves the outbound selected by Hiddify's root selector.
 *
 * The Core may expose several unrelated selector groups (e.g. "select",
 * DNS/direct, and route-specific groups). UrlTestActive follows the root
 * selector named "select", then follows a selected nested group through
 * group_selected_tag. It must not report the fastest member of another group.
 */
object HiddifyOutboundSelection {
    const val ROOT_SELECTOR_TAG = "select"

    // Hiddify uses the maximum uint16 value when UrlTest has no usable delay.
    const val URL_TEST_DELAY_UNAVAILABLE = 65_535
    const val INVALID_URL_TEST_DELAY_REASON = "HIDDIFY_CORE_URLTEST_INVALID_DELAY"

    fun isValidUrlTestDelay(delayMs: Int?): Boolean =
        delayMs != null && delayMs in 1 until URL_TEST_DELAY_UNAVAILABLE

    /** True only when the stream reports a result different from the snapshot read before UrlTestActive. */
    fun isFresh(previous: OutboundInfo?, candidate: OutboundInfo?): Boolean {
        if (previous == null || candidate == null) return false
        // Only Core's URL-test timestamp proves a new probe occurred. A changed
        // selector/tag, delay, or error can be caused by unrelated state updates.
        val previousTime = previous.url_test_time ?: return false
        val candidateTime = candidate.url_test_time ?: return false
        return candidateTime.isAfter(previousTime)
    }

    fun selected(
        snapshot: OutboundGroupList,
        rootSelectorTag: String = ROOT_SELECTOR_TAG,
    ): OutboundInfo? {
        val rootGroup = snapshot.items.firstOrNull { it.tag == rootSelectorTag } ?: return null
        val all = snapshot.items.flatMap { it.items }
        val byTag = all.associateBy { it.tag }
        var currentTag = rootGroup.selected.takeIf { it.isNotBlank() }

        val visited = mutableSetOf<String>()
        while (!currentTag.isNullOrBlank() && visited.add(currentTag)) {
            val current = byTag[currentTag] ?: break
            if (!current.is_group) return current

            val nestedTag = current.group_selected_tag
            if (nestedTag.isNullOrBlank() || nestedTag == currentTag) return current
            currentTag = nestedTag
        }

        // If the selector's selected tag is temporarily absent, fall back only
        // to a member selected by that same root group, never another selector.
        return rootGroup.items.firstOrNull { it.is_selected && !it.is_group }
            ?: rootGroup.items.firstOrNull { it.is_selected }
    }
}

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

    fun selected(
        snapshot: OutboundGroupList,
        rootSelectorTag: String = ROOT_SELECTOR_TAG,
    ): OutboundInfo? {
        val all = snapshot.items.flatMap { it.items }
        val byTag = all.associateBy { it.tag }
        var currentTag = snapshot.items
            .firstOrNull { it.tag == rootSelectorTag }
            ?.selected
            ?.takeIf { it.isNotBlank() }

        val visited = mutableSetOf<String>()
        while (!currentTag.isNullOrBlank() && visited.add(currentTag)) {
            val current = byTag[currentTag] ?: break
            if (!current.isGroup) return current

            val nestedTag = current.groupSelectedTag
            if (nestedTag.isBlank() || nestedTag == currentTag) return current
            currentTag = nestedTag
        }

        return all.firstOrNull { it.isSelected && !it.isGroup }
            ?: all.firstOrNull { it.isSelected }
    }
}

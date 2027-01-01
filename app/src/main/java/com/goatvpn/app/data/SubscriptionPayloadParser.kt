package com.goatvpn.app.data

/**
 * Splits subscription feeds without breaking native multi-line profiles.
 *
 * URI links remain one-entry-per-line. Clash/sing-box YAML, JSON documents and
 * WireGuard profiles are retained as complete blocks so Hiddify Core receives
 * the original document rather than isolated YAML/JSON fragments.
 */
internal object SubscriptionPayloadParser {
    fun split(text: String): List<IndexedValue<String>> {
        val lines = text.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
        val entries = mutableListOf<IndexedValue<String>>()
        var index = 0

        while (index < lines.size) {
            val current = lines[index]
            val trimmed = current.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed == "---") {
                index++
                continue
            }

            when {
                isYamlDocumentStart(trimmed) || isWireGuardStart(trimmed) -> {
                    val start = index
                    val block = StringBuilder()
                    while (index < lines.size) {
                        val candidate = lines[index]
                        val candidateTrimmed = candidate.trim()
                        if (index > start && (
                                candidateTrimmed == "---" ||
                                    isShareUri(candidateTrimmed) ||
                                    (candidate == candidate.trimStart() && isYamlDocumentStart(candidateTrimmed)) ||
                                    (candidate == candidate.trimStart() && isWireGuardStart(candidateTrimmed))
                            )
                        ) break
                        if (block.isNotEmpty()) block.append('\n')
                        block.append(candidate)
                        index++
                    }
                    val value = block.toString().trimEnd()
                    if (value.isNotBlank()) entries += IndexedValue(start + 1, value)
                }

                trimmed.startsWith("{") || trimmed.startsWith("[") -> {
                    val collected = collectJson(lines, index)
                    if (collected != null) {
                        entries += IndexedValue(index + 1, collected.first)
                        index = collected.second
                    } else {
                        // An incomplete JSON document must not be reinterpreted
                        // as a sequence of unrelated proxy lines.
                        index = lines.size
                    }
                }

                isShareUri(trimmed) -> {
                    entries += IndexedValue(index + 1, current.trim())
                    index++
                }

                else -> index++
            }
        }
        return entries.distinctBy { it.value }
    }

    private fun isYamlDocumentStart(value: String): Boolean {
        val lower = value.lowercase()
        return lower.startsWith("proxies:") ||
            lower.startsWith("outbounds:") ||
            lower.startsWith("endpoints:")
    }

    private fun isWireGuardStart(value: String): Boolean =
        value.equals("[Interface]", ignoreCase = true)

    private fun isShareUri(value: String): Boolean =
        Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(value)

    /** Returns the complete JSON text and the first line after the document. */
    private fun collectJson(lines: List<String>, start: Int): Pair<String, Int>? {
        val output = StringBuilder()
        var depth = 0
        var opened = false
        var inString = false
        var escaped = false

        for (lineIndex in start until lines.size) {
            val line = lines[lineIndex]
            if (output.isNotEmpty()) output.append('\n')
            output.append(line)
            for (char in line) {
                if (inString) {
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> inString = false
                    }
                } else {
                    when (char) {
                        '"' -> inString = true
                        '{', '[' -> {
                            depth++
                            opened = true
                        }
                        '}', ']' -> depth--
                    }
                }
            }
            if (opened && depth == 0 && !inString) {
                return output.toString().trimEnd() to (lineIndex + 1)
            }
        }
        return null
    }
}

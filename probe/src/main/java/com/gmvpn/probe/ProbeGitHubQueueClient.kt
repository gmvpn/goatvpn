package com.gmvpn.probe

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.security.MessageDigest
import java.util.TimeZone

class ProbeGitHubQueueClient(context: Context) {
    data class Job(
        val issueNumber: Int,
        val jobId: String,
        val linkHash: String,
        val configLink: String,
        val leaseSeconds: Long,
        val queuedAtEpochMs: Long
    )

    data class QueueStatus(
        val queued: Int,
        val claimed: Int,
        val updatedAtEpochMs: Long
    )

    private val appContext = context.applicationContext
    private val store = ProbeSecureStore(appContext)
    private val repository = "gmvpn/gmvpn-backend"

    fun hasCredential(): Boolean = !store.loadToken().isNullOrBlank()

    fun pollAndClaim(): Job? {
        val token = store.loadToken() ?: throw IllegalStateException(
            "Configure a limited GitHub Probe token first"
        )
        val issues = request(
            "GET",
            "/issues?state=open&labels=probe%3Aqueued%2Cprobe%3Ajob&sort=created&direction=asc&per_page=20",
            token
        ) as? JSONArray ?: return null

        for (index in 0 until issues.length()) {
            val issue = issues.optJSONObject(index) ?: continue
            val payload = parseJobPayload(issue.optString("body")) ?: continue
            val issueNumber = issue.optInt("number", -1)
            if (issueNumber <= 0) continue
            val jobId = payload.optString("job_id")
            val linkHash = payload.optString("link_hash")
            val configLink = payload.optString("config_link")
            val requiredTests = payload.optJSONArray("required_tests")
            if (payload.optInt("schema_version", -1) != 1 ||
                jobId.isBlank() || linkHash.isBlank() || configLink.isBlank() ||
                payload.optString("protocol").isBlank() ||
                requiredTests == null || requiredTests.length() != 2 ||
                requiredTests.optString(0) != "HEALTH" ||
                requiredTests.optString(1) != "SPEED" ||
                md5(configLink) != linkHash
            ) {
                Log.w(TAG, "PROBE_JOB_REJECTED_INVALID_PAYLOAD issue=$issueNumber")
                continue
            }
            val job = Job(
                issueNumber = issueNumber,
                jobId = jobId,
                linkHash = linkHash,
                configLink = configLink,
                leaseSeconds = payload.optLong("lease_seconds", 900L).coerceIn(120L, 3600L),
                queuedAtEpochMs = runCatching {
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .parse(issue.optString("created_at"))?.time
                        ?: System.currentTimeMillis()
                }.getOrDefault(System.currentTimeMillis())
            )

            val claimedLabels = request(
                "POST", "/issues/$issueNumber/labels", token,
                JSONObject().put("labels", JSONArray().put("probe:claimed"))
            ) as? JSONArray ?: continue
            val ownsClaim = (0 until claimedLabels.length()).any {
                claimedLabels.optJSONObject(it)?.optString("name") == "probe:claimed"
            }
            if (!ownsClaim) continue
            request("DELETE", "/issues/$issueNumber/labels/probe%3Aqueued", token)

            val claim = JSONObject()
                .put("probe_id", store.probeId())
                .put("lease_until", isoTime(System.currentTimeMillis() + job.leaseSeconds * 1000L))
                .put("claimed_at", isoTime(System.currentTimeMillis()))
            request(
                "POST", "/issues/$issueNumber/comments", token,
                JSONObject().put("body", CLAIM_MARKER + claim.toString())
            )
            // If more than one phone races for the same issue, the earliest
            // still-valid claim comment wins. This prevents both phones from
            // executing the same job after their label updates overlap.
            val comments = request(
                "GET", "/issues/$issueNumber/comments?per_page=100", token
            ) as? JSONArray ?: continue
            val activeClaims = mutableListOf<Pair<String, String>>()
            val now = isoTime(System.currentTimeMillis())
            for (commentIndex in 0 until comments.length()) {
                val comment = comments.optJSONObject(commentIndex) ?: continue
                val commentBody = comment.optString("body")
                if (!commentBody.startsWith(CLAIM_MARKER)) continue
                val claimData = runCatching {
                    JSONObject(commentBody.removePrefix(CLAIM_MARKER))
                }.getOrNull() ?: continue
                val lease = claimData.optString("lease_until")
                if (lease > now) {
                    activeClaims.add(
                        comment.optString("created_at") to claimData.optString("probe_id")
                    )
                }
            }
            val winner = activeClaims.minByOrNull { it.first }?.second
            if (winner != store.probeId()) {
                Log.i(TAG, "PROBE_JOB_CLAIM_LOST issue=$issueNumber")
                continue
            }
            Log.i(TAG, "PROBE_JOB_CLAIMED issue=$issueNumber job=${job.jobId}")
            return job
        }
        return null
    }

    /**
     * Read the current open Probe queue without claiming or changing any job.
     * Completed issues are excluded even if stale queue labels remain attached.
     */
    fun fetchQueueStatus(): QueueStatus {
        val token = store.loadToken() ?: throw IllegalStateException(
            "Configure a limited GitHub Probe token first"
        )
        val queuedIssues = listQueueIssueNumbers("probe%3Aqueued", token)
        val claimedIssues = listQueueIssueNumbers("probe%3Aclaimed", token)
        // A brief label-transition race can expose an issue in both queries.
        // Count it as claimed so the active total is never double-counted.
        val queuedOnly = queuedIssues - claimedIssues
        return QueueStatus(
            queued = queuedOnly.size,
            claimed = claimedIssues.size,
            updatedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun listQueueIssueNumbers(encodedStateLabel: String, token: String): Set<Int> {
        val issueNumbers = linkedSetOf<Int>()
        for (page in 1..20) {
            val issues = request(
                "GET",
                "/issues?state=open&labels=${encodedStateLabel}%2Cprobe%3Ajob&per_page=100&page=$page",
                token
            ) as? JSONArray ?: break
            for (index in 0 until issues.length()) {
                val issue = issues.optJSONObject(index) ?: continue
                val labels = issue.optJSONArray("labels") ?: JSONArray()
                val completed = (0 until labels.length()).any { labelIndex ->
                    labels.optJSONObject(labelIndex)?.optString("name") == "probe:completed"
                }
                if (!completed) {
                    val number = issue.optInt("number", -1)
                    if (number > 0) issueNumbers.add(number)
                }
            }
            if (issues.length() < 100) break
        }
        return issueNumbers
    }

    fun persistAndSubmit(issueNumber: Int, result: JSONObject): Boolean {
        val comment = RESULT_MARKER + result.toString()
        store.savePendingReport(issueNumber, comment)
        return retryPendingReport()
    }

    fun retryPendingReport(): Boolean {
        val pending = store.loadPendingReport() ?: return true
        val token = store.loadToken() ?: return false
        val issueNumber = pending.first
        val comment = pending.second
        val existingComments = request(
            "GET", "/issues/$issueNumber/comments?per_page=100", token
        ) as? JSONArray
        val alreadyPosted = existingComments?.let { comments ->
            (0 until comments.length()).any {
                comments.optJSONObject(it)?.optString("body") == comment
            }
        } == true
        if (!alreadyPosted) {
            request(
                "POST", "/issues/$issueNumber/comments", token,
                JSONObject().put("body", comment)
            )
        }
        request(
            "POST", "/issues/$issueNumber/labels", token,
            JSONObject().put("labels", JSONArray().put("probe:completed"))
        )
        request("DELETE", "/issues/$issueNumber/labels/probe%3Aclaimed", token)
        store.clearPendingReport()
        Log.i(TAG, "PROBE_RESULT_SUBMITTED issue=$issueNumber")
        return true
    }

    private fun md5(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
    }

    private fun isoTime(epochMs: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(epochMs))
    }

    private fun parseJobPayload(body: String): JSONObject? {
        val marker = "<!-- GMVPN_PROBE_JOB "
        val start = body.indexOf(marker)
        if (start < 0) return null
        val jsonStart = start + marker.length
        val end = body.indexOf(" -->", jsonStart)
        if (end < 0) return null
        return runCatching { JSONObject(body.substring(jsonStart, end)) }.getOrNull()
    }

    private fun request(
        method: String,
        path: String,
        token: String,
        body: JSONObject? = null
    ): Any? {
        var connection: HttpURLConnection? = null
        try {
            connection = URL("https://api.github.com/repos/$repository$path")
                .openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = 12_000
            connection.readTimeout = 15_000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("User-Agent", "GMVPN-Probe/1.0")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use {
                    it.write(body.toString().toByteArray(StandardCharsets.UTF_8))
                }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val response = stream?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }.orEmpty()
            if (status !in 200..299) {
                throw IllegalStateException("GitHub API HTTP $status: ${response.take(300)}")
            }
            if (response.isBlank()) return null
            return if (response.trimStart().startsWith("[")) {
                JSONArray(response)
            } else {
                JSONObject(response)
            }
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    companion object {
        private const val TAG = "GMVPNProbeQueue"
        private const val RESULT_MARKER = "GMVPN_PROBE_RESULT "
        private const val CLAIM_MARKER = "GMVPN_PROBE_CLAIM "
    }
}

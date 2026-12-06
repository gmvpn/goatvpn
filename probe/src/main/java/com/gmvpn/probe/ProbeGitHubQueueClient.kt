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
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class ProbeGitHubQueueClient(context: Context) {
    data class Job(
        val issueNumber: Int,
        val jobId: String,
        val linkHash: String,
        val configLink: String,
        val leaseSeconds: Long
    )

    private val appContext = context.applicationContext
    private val store = ProbeSecureStore(appContext)
    private val repository = "gmvpn/gmvpn-backend"

    fun hasCredential(): Boolean = !store.loadToken().isNullOrBlank()

    /** Reads backend scheduler state and creates one Issues-only wake-up when due. */
    fun pollSchedulerAndRequestRun(): String {
        val token = store.loadToken() ?: throw IllegalStateException(
            "Configure a limited GitHub Probe token first"
        )
        val statusIssues = request(
            "GET",
            "/issues?state=open&labels=gmvpn%3Ascheduler-status&per_page=10",
            token
        ) as? JSONArray ?: return "Scheduler status is not available yet"

        var scheduler: JSONObject? = null
        for (index in 0 until statusIssues.length()) {
            val issue = statusIssues.optJSONObject(index) ?: continue
            val body = issue.optString("body")
            val marker = "<!-- GMVPN_SCHEDULER_STATUS "
            val start = body.indexOf(marker)
            if (start < 0) continue
            val jsonStart = start + marker.length
            val end = body.indexOf(" -->", jsonStart)
            if (end <= jsonStart) continue
            scheduler = runCatching {
                JSONObject(body.substring(jsonStart, end))
            }.getOrNull()
            if (scheduler != null) break
        }
        val state = scheduler ?: return requestSchedulerStatusRefresh(token)
        var staleRun = false
        if (state.optString("run_status", "idle") == "running") {
            val startedAt = parseIsoMillis(state.optString("last_run_started_at"))
            val staleAfterMs = TimeUnit.HOURS.toMillis(6)
            staleRun = startedAt != null &&
                System.currentTimeMillis() - startedAt >= staleAfterMs
            if (!staleRun) return "Backend operation is already running"
            Log.w(TAG, "BACKEND_SCHEDULER_STALE_RUN detected; requesting recovery")
        }

        val nextRunAt = state.optString("next_run_at")
        val dueAt = parseIsoMillis(nextRunAt)
        if (!staleRun) {
            if (dueAt == null) {
                return "Backend scheduler has not published a next-run time"
            }
            if (System.currentTimeMillis() < dueAt) {
                return "Backend next run: $nextRunAt"
            }
        }

        val pendingIssues = request(
            "GET",
            "/issues?state=open&labels=gmvpn%3Aforce-run-request&per_page=10",
            token
        ) as? JSONArray ?: return "Could not inspect pending backend wake-up requests"
        val lastFinishedAt = parseIsoMillis(state.optString("last_test_finished_at"))
        for (index in 0 until pendingIssues.length()) {
            val issue = pendingIssues.optJSONObject(index) ?: continue
            val body = issue.optString("body")
            val isForceRequest = body.contains("<!-- GMVPN_FORCE_RUN_REQUEST ")
            val isStatusRefresh = body.contains("<!-- GMVPN_SCHEDULER_STATUS_REFRESH ")
            if (!isForceRequest && !isStatusRefresh) continue
            val createdAt = parseIsoMillis(issue.optString("created_at"))
            if (lastFinishedAt != null && createdAt != null && lastFinishedAt >= createdAt) {
                // The backend has already completed a cycle after this request.
                // Its status publisher will close this fulfilled Issue. Do not
                // create another request during the short interval before that
                // close is visible, or a duplicate force-run could be queued.
                return "Previous Probe request was already fulfilled; waiting for backend cleanup (#" +
                    issue.optInt("number") + ")"
            }
            return "A forced backend request is already pending (#" +
                issue.optInt("number") + ")"
        }

        ensureWakeupLabel(token)
        val requestId = java.util.UUID.randomUUID().toString()
        val requestedAt = isoTime(System.currentTimeMillis())
        val payload = JSONObject()
            .put("schema_version", 1)
            .put("request_id", requestId)
            .put("requested_at", requestedAt)
        val body = "Probe requested a scheduled backend cycle.\n\n" +
            "<!-- GMVPN_FORCE_RUN_REQUEST " + payload.toString() + " -->"
        val created = request(
            "POST",
            "/issues",
            token,
            JSONObject()
                .put("title", "GMVPN Force Run Request | " + requestId.take(12))
                .put("body", body)
                .put("labels", JSONArray().put("gmvpn:force-run-request"))
        ) as? JSONObject ?: throw IllegalStateException(
            "GitHub did not return the created backend wake-up request"
        )
        val number = created.optInt("number", -1)
        Log.i(TAG, "BACKEND_FORCE_RUN_REQUESTED issue=$number request=$requestId")
        return "Backend force-run requested (#$number)"
    }

    private fun requestSchedulerStatusRefresh(token: String): String {
        val pending = request(
            "GET",
            "/issues?state=open&labels=gmvpn%3Aforce-run-request&per_page=10",
            token
        ) as? JSONArray ?: return "Could not inspect scheduler refresh requests"
        for (index in 0 until pending.length()) {
            val issue = pending.optJSONObject(index) ?: continue
            val body = issue.optString("body")
            if (body.contains("<!-- GMVPN_FORCE_RUN_REQUEST ") ||
                body.contains("<!-- GMVPN_SCHEDULER_STATUS_REFRESH ")
            ) {
                return "Scheduler refresh/request already pending (#" +
                    issue.optInt("number") + ")"
            }
        }

        ensureWakeupLabel(token)
        val requestId = java.util.UUID.randomUUID().toString()
        val requestedAt = isoTime(System.currentTimeMillis())
        val payload = JSONObject()
            .put("schema_version", 1)
            .put("request_id", requestId)
            .put("requested_at", requestedAt)
        val body = "Probe requested a scheduler status refresh (not a forced run).\n\n" +
            "<!-- GMVPN_SCHEDULER_STATUS_REFRESH " + payload.toString() + " -->"
        val created = request(
            "POST",
            "/issues",
            token,
            JSONObject()
                .put("title", "GMVPN Scheduler Status Refresh | " + requestId.take(12))
                .put("body", body)
                .put("labels", JSONArray().put("gmvpn:force-run-request"))
        ) as? JSONObject ?: throw IllegalStateException(
            "GitHub did not return the scheduler refresh request"
        )
        val number = created.optInt("number", -1)
        Log.i(TAG, "BACKEND_SCHEDULER_REFRESH_REQUESTED issue=$number request=$requestId")
        return "Requested scheduler status refresh (#$number)"
    }

    private fun ensureWakeupLabel(token: String) {
        val labels = request("GET", "/labels?per_page=100", token) as? JSONArray
            ?: throw IllegalStateException("Could not inspect GitHub issue labels")
        for (index in 0 until labels.length()) {
            if (labels.optJSONObject(index)?.optString("name") == "gmvpn:force-run-request") {
                return
            }
        }
        try {
            request(
                "POST",
                "/labels",
                token,
                JSONObject()
                    .put("name", "gmvpn:force-run-request")
                    .put("color", "fbca04")
                    .put("description", "One-shot backend wake-up request created by Probe")
            )
        } catch (error: Exception) {
            // Another workflow may have created the label between GET and POST.
            val refreshed = request("GET", "/labels?per_page=100", token) as? JSONArray
            val exists = refreshed?.let { list ->
                (0 until list.length()).any {
                    list.optJSONObject(it)?.optString("name") == "gmvpn:force-run-request"
                }
            } == true
            if (!exists) throw error
        }
    }

    private fun parseIsoMillis(value: String): Long? {
        if (value.isBlank()) return null
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.timeZone = TimeZone.getTimeZone("UTC")
                format.isLenient = false
                format.parse(value)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    fun pollAndClaim(): Job? {
        val token = store.loadToken() ?: throw IllegalStateException(
            "Configure a limited GitHub Probe token first"
        )
        val issues = request(
            "GET",
            "/issues?state=open&labels=probe%3Aqueued%2Cprobe%3Ajob&per_page=5",
            token
        ) as? JSONArray ?: return null

        for (index in 0 until issues.length()) {
            val issue = issues.optJSONObject(index) ?: continue
            val payload = parseJobPayload(issue.optString("body")) ?: continue
            val issueNumber = issue.optInt("number", -1)
            if (issueNumber <= 0) continue
            val job = Job(
                issueNumber = issueNumber,
                jobId = payload.optString("job_id"),
                linkHash = payload.optString("link_hash"),
                configLink = payload.optString("config_link"),
                leaseSeconds = payload.optLong("lease_seconds", 900L).coerceIn(120L, 3600L)
            )
            if (job.jobId.isBlank() || job.linkHash.isBlank() || job.configLink.isBlank()) continue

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
        request(
            "POST", "/issues/$issueNumber/comments", token,
            JSONObject().put("body", comment)
        )
        request(
            "POST", "/issues/$issueNumber/labels", token,
            JSONObject().put("labels", JSONArray().put("probe:completed"))
        )
        request("DELETE", "/issues/$issueNumber/labels/probe%3Aclaimed", token)
        store.clearPendingReport()
        Log.i(TAG, "PROBE_RESULT_SUBMITTED issue=$issueNumber")
        return true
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

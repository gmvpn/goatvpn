package com.gmvpn.probe

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal fun backendCycleNeedsResume(runStatus: String, operationStatus: String): Boolean {
    return runStatus.trim().equals("yielded", ignoreCase = true) ||
        operationStatus.trim().equals("cycle_yielded_pending_resume", ignoreCase = true)
}

class ProbeGitHubQueueClient(context: Context, private val isNetworkReady: () -> Boolean = { true }) {
    data class Config(
        val jobId: String,
        val linkHash: String,
        val protocol: String,
        val configLink: String,
        val configSha256: String? = null
    )
    data class Job(val issueNumber: Int, val batchId: String, val configs: List<Config>, val leaseSeconds: Long, val queuedAtEpochMs: Long)

    private val appContext = context.applicationContext
    private val store = ProbeSecureStore(appContext)
    private val repository = "gmvpn/gmvpn-backend"
    fun hasCredential(): Boolean = runCatching { !store.loadToken().isNullOrBlank() }.getOrDefault(false)

    /** Validates the exact account and permissions required by the backend wake-up path. */
    fun validateCredential(): String {
        val token = store.loadToken()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("GitHub token is missing")
        val user = request("GET", "https://api.github.com/user", token) as? JSONObject
            ?: throw IllegalStateException("GitHub identity response is invalid")
        val login = user.optString("login")
        if (!login.equals("gmvpn", ignoreCase = true)) {
            throw IllegalStateException(
                "This token belongs to @$login. Backend wake-up Issues must be created by @gmvpn."
            )
        }

        // Actions: Read is required to distinguish a completed run from stale scheduler metadata.
        request("GET", "https://api.github.com/repos/$repository/actions/runs?per_page=1", token)
            as? JSONObject ?: throw IllegalStateException("GitHub Actions read permission is unavailable")
        request("GET", "/issues?state=open&per_page=1", token)

        // Prove Issues: Write by creating and immediately closing an unmarked Issue.
        // The wake-up workflow ignores it because it has neither supported marker.
        val probeIssue = request(
            "POST", "/issues", token,
            JSONObject()
                .put("title", "GMVPN Probe token permission check")
                .put("body", "GMVPN_PROBE_TOKEN_PERMISSION_CHECK — temporary issue; safe to close.")
        ) as? JSONObject ?: throw IllegalStateException("GitHub Issues write permission is unavailable")
        val issueNumber = probeIssue.optInt("number", -1)
        if (issueNumber <= 0) throw IllegalStateException("GitHub did not return the permission-check Issue number")
        request("PATCH", "/issues/$issueNumber", token,
            JSONObject().put("state", "closed").put("state_reason", "not_planned"))
        ProbeCrashLog.mark(appContext, "GITHUB_TOKEN_VALIDATED login=$login permissions=issues_read_write,actions_read")
        return "GitHub token verified: @$login; Issues read/write and Actions read are available."
    }

    /**
     * Independent backend watchdog. The Probe device checks the authoritative
     * scheduler Issue and creates a one-shot force request when the due time
     * has passed. This is deliberately separate from Probe queue work.
     */
    fun checkBackendSchedulerAndWake(): String {
        val token = store.loadToken() ?: return "watchdog_skipped_no_token"
        // Never enqueue a recovery request while the real backend workflow is active,
        // even if its scheduler-status Issue is temporarily missing or malformed.
        if (hasActiveBackendWorkflow(token)) return "watchdog_backend_actively_running"
        val statusItems = request(
            "GET",
            "/issues?state=open&labels=gmvpn%3Ascheduler-status&per_page=10",
            token
        ) as? JSONArray ?: return "watchdog_status_unavailable"
        val statusIssue = (0 until statusItems.length())
            .mapNotNull { statusItems.optJSONObject(it) }
            .firstOrNull { it.optJSONObject("pull_request") == null }
            ?: return ensureSchedulerStatusRefresh(token, "missing")

        val body = statusIssue.optString("body")
        val marker = "<!-- GMVPN_SCHEDULER_STATUS "
        val markerStart = body.indexOf(marker)
        if (markerStart < 0) return ensureSchedulerStatusRefresh(token, "marker_missing")
        val jsonStart = markerStart + marker.length
        val jsonEnd = body.indexOf(" -->", jsonStart)
        if (jsonEnd < 0) return ensureSchedulerStatusRefresh(token, "marker_unterminated")
        val status = runCatching { JSONObject(body.substring(jsonStart, jsonEnd)) }
            .getOrNull() ?: return ensureSchedulerStatusRefresh(token, "json_invalid")

        val now = System.currentTimeMillis()
        val runStatus = status.optString("run_status", "idle").lowercase(Locale.US)
        val operationStatus = status.optString("operation_status", "").lowercase(Locale.US)
        val resumePending = backendCycleNeedsResume(runStatus, operationStatus)
        val startedAt = parseEpoch(status.optString("last_run_started_at"))

        // A stale status field is not authoritative. Cross-check the actual
        // Actions run list; if no backend workflow is active, recover a run
        // marker older than two minutes instead of waiting six hours.
        val staleRunning = runStatus == "running" &&
            (startedAt <= 0L || now - startedAt >= TimeUnit.MINUTES.toMillis(2L))
        val nextRunAt = parseEpoch(status.optString("next_run_at"))
        // A yielded cycle is not a completed cycle: wake immediately after the
        // previous Actions workflow is terminal, even though its ordinary
        // next_run_at may still be 15 minutes in the future.
        val due = resumePending || staleRunning || (
            runStatus != "running" && (nextRunAt <= 0L || now >= nextRunAt)
        )
        if (!due) return "watchdog_not_due"

        val openRequests = request(
            "GET",
            "/issues?state=open&labels=gmvpn%3Aforce-run-request&per_page=100",
            token
        ) as? JSONArray ?: return "watchdog_requests_unavailable"
        val pending = (0 until openRequests.length())
            .mapNotNull { openRequests.optJSONObject(it) }
            .filter { it.optJSONObject("pull_request") == null }
            .filter { it.optString("body").contains("<!-- GMVPN_FORCE_RUN_REQUEST ") }

        val retryAfterMs = TimeUnit.MINUTES.toMillis(30L)
        val recentPending = pending.firstOrNull { issue ->
            val created = parseEpoch(issue.optString("created_at"))
            created <= 0L || now - created < retryAfterMs
        }
        if (recentPending != null) return "watchdog_request_pending"

        // A request older than 30 minutes may have been lost/cancelled before
        // the reusable workflow could finish. Retire it and issue a fresh
        // event. SQLite's atomic lease remains the final duplicate-run guard.
        pending.forEach { issue ->
            request(
                "PATCH",
                "/issues/" + issue.optInt("number"),
                token,
                JSONObject().put("state", "closed").put("state_reason", "not_planned")
            )
        }

        val requestId = java.util.UUID.randomUUID().toString()
        val requestedAt = isoTime(now)
        val requestBody = "Probe watchdog detected an overdue backend cycle.\n\n" +
            "<!-- GMVPN_FORCE_RUN_REQUEST " +
            JSONObject().put("schema_version", 1)
                .put("request_id", requestId)
                .put("requested_at", requestedAt) + " -->"
        request(
            "POST",
            "/issues",
            token,
            JSONObject()
                .put("title", "GMVPN Force Run Request | " + requestId.take(12))
                .put("body", requestBody)
                .put("labels", JSONArray().put("gmvpn:force-run-request"))
        )
        Log.w(TAG, "BACKEND_SCHEDULER_WATCHDOG_WAKE_REQUESTED request=" + requestId + " staleRunning=" + staleRunning + " resumePending=" + resumePending + " runStatus=" + runStatus)
        return "watchdog_wake_requested"
    }

    private fun hasActiveBackendWorkflow(token: String): Boolean {
        val response = request(
            "GET",
            "https://api.github.com/repos/$repository/actions/runs?per_page=50",
            token
        ) as? JSONObject ?: throw IllegalStateException("GitHub Actions run list is unavailable")
        val runs = response.optJSONArray("workflow_runs") ?: JSONArray()
        return (0 until runs.length()).any { index ->
            val run = runs.optJSONObject(index) ?: return@any false
            val path = run.optString("path")
            val status = run.optString("status")
            (path.endsWith("/scheduled-backend.yml") ||
                path.endsWith("/probe-backend-wakeup.yml")) &&
                (status == "queued" || status == "in_progress" || status == "waiting" || status == "pending" || status == "requested")
        }
    }

    /** Repairs missing or corrupt scheduler metadata through the existing wake-up workflow. */
    private fun ensureSchedulerStatusRefresh(token: String, reason: String): String {
        val now = System.currentTimeMillis()
        val openRequests = request(
            "GET",
            "/issues?state=open&labels=gmvpn%3Aforce-run-request&per_page=100",
            token
        ) as? JSONArray ?: return "watchdog_status_refresh_unavailable"
        val marker = "<!-- GMVPN_SCHEDULER_STATUS_REFRESH "
        val pending = (0 until openRequests.length()).mapNotNull { openRequests.optJSONObject(it) }
            .filter { it.optJSONObject("pull_request") == null }
            .filter {
                val body = it.optString("body")
                body.contains(marker) || body.contains("<!-- GMVPN_FORCE_RUN_REQUEST ")
            }
        val recent = pending.firstOrNull { issue ->
            val created = parseEpoch(issue.optString("created_at"))
            created <= 0L || now - created < TimeUnit.MINUTES.toMillis(30L)
        }
        if (recent != null) return "watchdog_status_refresh_pending"
        pending.forEach { issue ->
            request("PATCH", "/issues/" + issue.optInt("number"), token,
                JSONObject().put("state", "closed").put("state_reason", "not_planned"))
        }

        val requestId = java.util.UUID.randomUUID().toString()
        val refreshBody = "Probe requests scheduler status recovery (reason=$reason).\n\n" +
            marker + JSONObject()
                .put("schema_version", 1)
                .put("request_id", requestId)
                .put("requested_at", isoTime(now)) + " -->"
        request("POST", "/issues", token,
            JSONObject()
                .put("title", "GMVPN Scheduler Status Refresh | " + requestId.take(12))
                .put("body", refreshBody)
                .put("labels", JSONArray().put("gmvpn:force-run-request")))
        ProbeCrashLog.mark(appContext, "SCHEDULER_STATUS_REFRESH_REQUESTED reason=$reason request=$requestId")
        return "watchdog_status_refresh_requested"
    }

    fun pollAndClaim(): Job? {
        val token = store.loadToken() ?: throw IllegalStateException("Configure a limited GitHub Probe token first")
        // GitHub defaults to newest-first and a small first page. Walk every
        // page oldest-first so older queued batches cannot be starved.
        val issues = mutableListOf<JSONObject>()
        var page = 1
        while (true) {
            val pageItems = request(
                "GET",
                "/issues?state=open&labels=probe%3Aqueued%2Cprobe%3Ajob&sort=created&direction=asc&per_page=100&page=$page",
                token
            ) as? JSONArray ?: break
            for (index in 0 until pageItems.length()) {
                pageItems.optJSONObject(index)?.let { issues.add(it) }
            }
            if (pageItems.length() < 100) break
            page++
        }
        for (issue in issues) {
            val payload = parseJobPayload(issue.optString("body")) ?: continue
            val issueNumber = issue.optInt("number", -1)
            if (issueNumber <= 0) continue
            val configs = mutableListOf<Config>()
            val batchId: String
            when (payload.optInt("schema_version", -1)) {
                2, 3 -> {
                    batchId = payload.optString("batch_id")
                    val items = payload.optJSONArray("items") ?: continue
                    if (batchId.isBlank() || items.length() !in 1..20 || payload.optString("execution_order") != "sequential") continue
                    val seen = mutableSetOf<String>()
                    var invalid = false
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i)
                        val config = item?.let { parseConfig(it, payload.optInt("schema_version")) }
                        if (config == null || !seen.add(config.linkHash)) { invalid = true; break }
                        configs.add(config)
                    }
                    if (invalid) continue
                }
                1 -> {
                    val config = parseConfig(payload, 1) ?: continue
                    batchId = config.jobId
                    configs.add(config)
                }
                else -> continue
            }
            val job = Job(issueNumber, batchId, configs,
                payload.optLong("lease_seconds", 3600L).coerceIn(120L, 7200L),
                runCatching {
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .parse(issue.optString("created_at"))?.time ?: System.currentTimeMillis()
                }.getOrDefault(System.currentTimeMillis()))
            var claimLabelTouched = false
            try {
                val labels = request("POST", "/issues/$issueNumber/labels", token,
                    JSONObject().put("labels", JSONArray().put("probe:claimed"))) as? JSONArray ?: continue
                if ((0 until labels.length()).none { labels.optJSONObject(it)?.optString("name") == "probe:claimed" }) continue
                claimLabelTouched = true
                request("DELETE", "/issues/$issueNumber/labels/probe%3Aqueued", token)
                val claimedAt = System.currentTimeMillis()
                val claim = JSONObject().put("batch_id", batchId).put("probe_id", store.probeId())
                    .put("lease_until", isoTime(claimedAt + job.leaseSeconds * 1000L))
                    .put("claimed_at", isoTime(claimedAt))
                request("POST", "/issues/$issueNumber/comments", token, JSONObject().put("body", CLAIM_MARKER + claim))
                val comments = request("GET", "/issues/$issueNumber/comments?per_page=100", token) as? JSONArray
                    ?: throw IllegalStateException("Could not verify Probe claim ownership")
                if (winningActiveClaim(comments, batchId)?.optString("probe_id") != store.probeId()) {
                    Log.i(TAG, "PROBE_BATCH_CLAIM_LOST issue=$issueNumber")
                    if (winningActiveClaim(comments, batchId) == null) rollbackUnownedClaim(issueNumber, batchId, token)
                    continue
                }
                Log.i(TAG, "PROBE_BATCH_CLAIMED issue=$issueNumber configs=${configs.size}")
                return job
            } catch (error: Exception) {
                if (claimLabelTouched) runCatching { rollbackUnownedClaim(issueNumber, batchId, token) }
                throw error
            }
        }
        return null
    }

    private fun rollbackUnownedClaim(issueNumber: Int, batchId: String, token: String) {
        val comments = request("GET", "/issues/$issueNumber/comments?per_page=100", token) as? JSONArray
            ?: throw IllegalStateException("Cannot safely roll back an unverified Probe claim")
        if (winningActiveClaim(comments, batchId) != null) return
        request("DELETE", "/issues/$issueNumber/labels/probe%3Aclaimed", token)
        request("POST", "/issues/$issueNumber/labels", token,
            JSONObject().put("labels", JSONArray().put("probe:queued")))
    }

    private fun parseConfig(item: JSONObject, schemaVersion: Int): Config? {
        val jobId = item.optString("job_id")
        val linkHash = item.optString("link_hash")
        val link = item.optString("config_link")
        val protocol = item.optString("protocol")
        val tests = item.optJSONArray("required_tests")
        val sha256 = item.optString("config_sha256").takeIf { it.isNotBlank() && it != "null" }
        val testsValid = if (schemaVersion >= 3) {
            tests != null && tests.length() == 1 && tests.optString(0) == "SPEED"
        } else {
            tests != null && tests.length() == 2 &&
                tests.optString(0) == "HEALTH" && tests.optString(1) == "SPEED"
        }
        if (
            jobId.isBlank() || linkHash.isBlank() || link.isBlank() || protocol.isBlank() ||
            !testsValid
        ) return null
        if (schemaVersion >= 3 && sha256 == null) {
            Log.e(TAG, "CONFIG_INTEGRITY_MISMATCH job=$jobId reason=MISSING_SHA256")
            return null
        }
        if (!ProbeConfigIntegrity.matches(link, linkHash, sha256)) {
            Log.e(TAG, "CONFIG_INTEGRITY_MISMATCH job=$jobId expectedSha256=" + (sha256 ?: "legacy"))
            return null
        }
        return Config(jobId, linkHash, protocol, link, sha256)
    }

    /**
     * Confirms that this device still owns the earliest non-expired claim.
     * A checkpoint alone is never sufficient authority to resume a batch.
     */
    fun hasActiveClaim(issueNumber: Int, batchId: String, probeId: String): Boolean {
        val token = store.loadToken() ?: return false
        val comments = request("GET", "/issues/$issueNumber/comments?per_page=100", token) as? JSONArray ?: return false
        return winningActiveClaim(comments, batchId)?.optString("probe_id") == probeId
    }

    /**
     * Appends a lease renewal. Each renewal is a fresh, timestamped claim
     * comment, so results remain verifiable after the original lease expires.
     */
    fun renewClaim(job: Job, probeId: String): Boolean {
        val token = store.loadToken() ?: return false
        val comments = request("GET", "/issues/${job.issueNumber}/comments?per_page=100", token) as? JSONArray ?: return false
        if (winningActiveClaim(comments, job.batchId)?.optString("probe_id") != probeId) return false
        val now = System.currentTimeMillis()
        val claim = JSONObject()
            .put("batch_id", job.batchId)
            .put("probe_id", probeId)
            .put("claimed_at", isoTime(now))
            .put("lease_until", isoTime(now + job.leaseSeconds * 1000L))
        request("POST", "/issues/${job.issueNumber}/comments", token,
            JSONObject().put("body", CLAIM_MARKER + claim))
        return hasActiveClaim(job.issueNumber, job.batchId, probeId)
    }

    private fun winningActiveClaim(comments: JSONArray, batchId: String): JSONObject? {
        val now = System.currentTimeMillis()
        val active = mutableListOf<Pair<Long, JSONObject>>()
        for (i in 0 until comments.length()) {
            val comment = comments.optJSONObject(i) ?: continue
            val body = comment.optString("body")
            if (!body.startsWith(CLAIM_MARKER)) continue
            val claim = runCatching { JSONObject(body.removePrefix(CLAIM_MARKER)) }.getOrNull() ?: continue
            if (claim.optString("batch_id") != batchId) continue
            val leaseUntil = parseEpoch(claim.optString("lease_until"))
            if (leaseUntil <= now) continue
            val createdAt = parseEpoch(comment.optString("created_at"))
            active.add(createdAt to claim)
        }
        return active.minByOrNull { it.first }?.second
    }

    private fun parseEpoch(value: String): Long {
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss.SSSX", "yyyy-MM-dd'T'HH:mm:ssX")) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .parse(value)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }

    fun persistAndSubmit(issueNumber: Int, batchId: String, results: JSONArray): Boolean {
        val probeId = store.probeId()
        val report = JSONObject().put("batch_id", batchId).put("probe_id", probeId).put("results", results)
        store.savePendingReport(issueNumber, batchId, probeId, BATCH_RESULT_MARKER + report)
        return retryPendingReport()
    }

    fun retryPendingReport(): Boolean {
        val pending = store.loadPendingReportDetails() ?: return !store.hasPendingReport()
        val token = store.loadToken() ?: return false
        val issueNumber = pending.issueNumber
        val comment = pending.comment
        val comments = request("GET", "/issues/$issueNumber/comments?per_page=100", token) as? JSONArray
            ?: return false
        val owner = winningActiveClaim(comments, pending.batchId)?.optString("probe_id")
        if (owner != pending.probeId) {
            // A report may already have been committed by a previous attempt.
            // Retire local state only when GitHub proves that the issue moved on.
            val issue = request("GET", "/issues/$issueNumber", token) as? JSONObject
            val labelNames = issueLabelNames(issue)
            val isRequeuedOrFinished = issue?.optString("state") == "closed" ||
                labelNames.contains("probe:queued") || labelNames.contains("probe:completed")
            if (owner != null || isRequeuedOrFinished) {
                store.clearPendingReport()
                store.clearActiveBatch()
                Log.w(TAG, "PROBE_STALE_PENDING_REPORT_DISCARDED issue=$issueNumber owner=$owner labels=$labelNames")
                return true
            }
            Log.w(TAG, "PROBE_PENDING_REPORT_WAITING_FOR_CLAIM issue=$issueNumber owner=none")
            return false
        }

        var reportExists = (0 until comments.length()).any { comments.optJSONObject(it)?.optString("body") == comment }
        if (!reportExists) {
            request("POST", "/issues/$issueNumber/comments", token, JSONObject().put("body", comment))
            val verifiedComments = request("GET", "/issues/$issueNumber/comments?per_page=100", token) as? JSONArray
                ?: return false
            reportExists = (0 until verifiedComments.length()).any {
                verifiedComments.optJSONObject(it)?.optString("body") == comment
            }
        }
        if (!reportExists) {
            Log.e(TAG, "PROBE_REPORT_COMMENT_NOT_VERIFIED issue=$issueNumber batch=${pending.batchId}")
            return false
        }
        ProbeCrashLog.mark(appContext, "PROBE_REPORT_COMMENT_VERIFIED issue=$issueNumber batch=${pending.batchId}")

        if (!hasActiveClaim(issueNumber, pending.batchId, pending.probeId)) return false
        if (!ensureIssueLabelPresent(issueNumber, "probe:completed", token)) return false
        if (!hasActiveClaim(issueNumber, pending.batchId, pending.probeId)) return false
        if (!ensureIssueLabelAbsent(issueNumber, "probe:claimed", token)) return false

        store.clearPendingReport()
        store.clearActiveBatch()
        Log.i(TAG, "PROBE_BATCH_RESULT_SUBMITTED issue=$issueNumber batch=${pending.batchId}")
        ProbeCrashLog.mark(appContext, "PROBE_BATCH_RESULT_SUBMITTED issue=$issueNumber batch=${pending.batchId} reportVerified=true completedLabel=true claimedLabelAbsent=true")
        return true
    }

    private fun issueLabelNames(issue: JSONObject?): Set<String> {
        val labels = issue?.optJSONArray("labels") ?: JSONArray()
        return (0 until labels.length()).mapNotNull { labels.optJSONObject(it)?.optString("name") }.toSet()
    }

    private fun ensureIssueLabelPresent(issueNumber: Int, label: String, token: String): Boolean {
        var issue = request("GET", "/issues/$issueNumber", token) as? JSONObject ?: return false
        if (label !in issueLabelNames(issue)) {
            request("POST", "/issues/$issueNumber/labels", token,
                JSONObject().put("labels", JSONArray().put(label)))
            issue = request("GET", "/issues/$issueNumber", token) as? JSONObject ?: return false
        }
        val present = label in issueLabelNames(issue)
        ProbeCrashLog.mark(appContext, "PROBE_ISSUE_LABEL_VERIFY issue=$issueNumber label=$label present=$present")
        return present
    }

    private fun ensureIssueLabelAbsent(issueNumber: Int, label: String, token: String): Boolean {
        val path = "/issues/$issueNumber/labels/" + java.net.URLEncoder.encode(label, "UTF-8").replace("+", "%20")
        try {
            request("DELETE", path, token)
        } catch (error: GitHubApiException) {
            if (error.statusCode != 404) {
                // A failed DELETE can still have reached GitHub. Verify the
                // authoritative issue state before deciding whether to retry.
                val issueAfterFailure = runCatching {
                    request("GET", "/issues/$issueNumber", token) as? JSONObject
                }.getOrNull()
                if (issueAfterFailure == null || label in issueLabelNames(issueAfterFailure)) throw error
            } else {
                Log.i(TAG, "PROBE_ISSUE_LABEL_ALREADY_ABSENT issue=$issueNumber label=$label")
            }
        }
        val issue = request("GET", "/issues/$issueNumber", token) as? JSONObject ?: return false
        val absent = label !in issueLabelNames(issue)
        ProbeCrashLog.mark(appContext, "PROBE_ISSUE_LABEL_VERIFY issue=$issueNumber label=$label absent=$absent")
        if (!absent) Log.e(TAG, "PROBE_ISSUE_LABEL_STILL_PRESENT issue=$issueNumber label=$label")
        return absent
    }

    private fun md5(value: String): String = ProbeConfigIntegrity.legacyMd5(value)
    private fun isoTime(epochMs: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(epochMs))
    }
    private fun parseJobPayload(body: String): JSONObject? {
        val marker = "<!-- GMVPN_PROBE_JOB "
        val start = body.indexOf(marker)
        if (start < 0) return null
        val from = start + marker.length
        val end = body.indexOf(" -->", from)
        if (end < 0) return null
        return runCatching { JSONObject(body.substring(from, end)) }.getOrNull()
    }
    private class GitHubApiException(
        val method: String,
        val path: String,
        val statusCode: Int,
        val responseBody: String,
        val requestId: String?,
        val rateLimitRemaining: String?,
        val retryAfter: String?
    ) : IllegalStateException(
        "GitHub API $method $path returned HTTP $statusCode" +
            (requestId?.let { " requestId=$it" } ?: "") +
            (rateLimitRemaining?.let { " rateLimitRemaining=$it" } ?: "") +
            (retryAfter?.let { " retryAfter=$it" } ?: "") +
            ": ${responseBody.take(700)}"
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .retryOnConnectionFailure(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private fun request(method: String, path: String, token: String, body: JSONObject? = null): Any? {
        check(isNetworkReady()) { "Direct non-VPN Wi-Fi/mobile network is not verified; GitHub request blocked before $method $path" }
        val startedNs = System.nanoTime()
        try {
            val requestUrl = if (path.startsWith("https://")) path
                else "https://api.github.com/repos/$repository$path"
            val jsonMediaType = "application/json; charset=utf-8".toMediaType()
            val requestBody = body?.toString()?.toRequestBody(jsonMediaType)
            val actualBody = when (method.uppercase(Locale.US)) {
                "GET", "HEAD" -> null
                "DELETE" -> requestBody
                else -> requestBody ?: ByteArray(0).toRequestBody(jsonMediaType)
            }
            val httpRequest = Request.Builder()
                .url(requestUrl)
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer $token")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "GMVPN-Probe/1.0")
                .method(method.uppercase(Locale.US), actualBody)
                .build()

            httpClient.newCall(httpRequest).execute().use { response ->
                val responseText = response.body?.string().orEmpty()
                check(isNetworkReady()) {
                    "Direct non-VPN network was lost during GitHub request $method $path"
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
                if (!response.isSuccessful) {
                    val failure = GitHubApiException(
                        method, path, response.code, responseText,
                        response.header("X-GitHub-Request-Id"),
                        response.header("X-RateLimit-Remaining"),
                        response.header("Retry-After")
                    )
                    Log.e(TAG, "GITHUB_API_REQUEST_FAILED method=$method path=$path status=${response.code} elapsedMs=$elapsedMs " +
                        "requestId=${failure.requestId} rateLimitRemaining=${failure.rateLimitRemaining} retryAfter=${failure.retryAfter} body=${responseText.take(700)}")
                    throw failure
                }
                Log.d(TAG, "GITHUB_API_REQUEST_OK method=$method path=$path status=${response.code} elapsedMs=$elapsedMs responseBytes=${responseText.toByteArray().size}")
                if (responseText.isBlank()) return null
                return if (responseText.trimStart().startsWith("[")) JSONArray(responseText) else JSONObject(responseText)
            }
        } catch (error: GitHubApiException) {
            throw error
        } catch (error: Exception) {
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            Log.e(TAG, "GITHUB_API_TRANSPORT_FAILED method=$method path=$path elapsedMs=$elapsedMs " +
                "type=${error.javaClass.simpleName} message=${error.message.orEmpty().take(500)}", error)
            throw IllegalStateException(
                "GitHub API $method $path transport failed: ${error.javaClass.simpleName}: ${error.message.orEmpty().take(500)}",
                error
            )
        }
    }

    companion object {
        private const val TAG = "GMVPNProbeQueue"
        private const val CLAIM_MARKER = "GMVPN_PROBE_CLAIM "
        private const val BATCH_RESULT_MARKER = "GMVPN_PROBE_BATCH_RESULT "
    }
}

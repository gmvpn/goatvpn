package com.goatvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.goatvpn.app.data.DatabaseProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

private data class DiagnosticSnapshot(
    val vpnStatus: String = "UNKNOWN",
    val vpnServiceRunning: Boolean = false,
    val activeId: String = "—",
    val reserveId: String = "—",
    val poolCount: Int = 0,
    val network: String = "UNKNOWN",
    val processId: Int = android.os.Process.myPid(),
    val logBytes: Long = 0L
)

@Composable
fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var events by remember { mutableStateOf<List<DiagnosticLogger.Event>>(emptyList()) }
    var snapshot by remember { mutableStateOf(DiagnosticSnapshot()) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("ALL") }
    var selectedLevel by remember { mutableStateOf("ALL") }
    var selectedProcess by remember { mutableStateOf("ALL") }
    var live by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(true) }
    var selectedEvent by remember { mutableStateOf<DiagnosticLogger.Event?>(null) }
    var showClearConfirmation by remember { mutableStateOf(false) }
    var exportPayload by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var pathDiagnosticRunning by remember { mutableStateOf(false) }
    var pathDiagnosticSummary by remember { mutableStateOf("") }

    fun refreshEvents() {
        scope.launch {
            loading = events.isEmpty()
            events = DiagnosticLogger.loadRecent(3000)
            loading = false
        }
    }

    fun refreshSnapshot() {
        scope.launch {
            snapshot = loadDiagnosticSnapshot(context)
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-ndjson")
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { output ->
                            output.write(exportPayload.toByteArray(Charsets.UTF_8))
                        } ?: error("Unable to open selected destination")
                    }
                }
                notice = if (result.isSuccess) {
                    "Diagnostic export saved"
                } else {
                    "Export failed: ${result.exceptionOrNull()?.message}"
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        DiagnosticLogger.initialize(context)
        events = DiagnosticLogger.loadRecent(3000)
        snapshot = loadDiagnosticSnapshot(context)
        loading = false
    }

    LaunchedEffect(live) {
        while (live) {
            events = DiagnosticLogger.loadRecent(3000)
            snapshot = loadDiagnosticSnapshot(context)
            loading = false
            delay(1800L)
        }
    }

    val categories = listOf(
        "ALL", "SYSTEM", "VPN", "BOOTSTRAP", "SCHEDULER", "TEST",
        "ACTIVE", "RESERVE", "OPTIMIZATION", "GENERAL", "IPV6",
        "API", "WORKER", "DATABASE", "NETWORK", "DNS", "BRIDGE",
        "XRAY_CORE", "NETWORK_PATH_DIAGNOSTICS"
    )

    val filteredEvents = remember(events, searchQuery, selectedCategory, selectedLevel, selectedProcess) {
        events.filter { event ->
            val categoryMatch = selectedCategory == "ALL" ||
                event.category.equals(selectedCategory, ignoreCase = true)
            val levelMatch = selectedLevel == "ALL" ||
                event.level.equals(selectedLevel, ignoreCase = true)
            val processMatch = when (selectedProcess) {
                "MAIN" -> !event.process.endsWith(":xray_test")
                "XRAY_TEST" -> event.process.endsWith(":xray_test")
                else -> true
            }
            val queryMatch = searchQuery.isBlank() ||
                event.event.contains(searchQuery, ignoreCase = true) ||
                event.message.contains(searchQuery, ignoreCase = true) ||
                event.category.contains(searchQuery, ignoreCase = true) ||
                event.module.contains(searchQuery, ignoreCase = true) ||
                event.process.contains(searchQuery, ignoreCase = true) ||
                event.id.contains(searchQuery, ignoreCase = true) ||
                event.rawJson.contains(searchQuery, ignoreCase = true)
            categoryMatch && levelMatch && processMatch && queryMatch
        }
    }

    val taskSnapshot = remember(events) {
        val latestStart = events
            .filter { it.event == "TEST_TASK_STARTED" }
            .maxByOrNull { it.timestamp }
        if (latestStart == null) {
            "Idle" to "0"
        } else {
            val taskId = diagnosticField(latestStart, "taskId")
            val latestFinish = events
                .filter { it.event == "TEST_TASK_FINISHED" && diagnosticField(it, "taskId") == taskId }
                .maxByOrNull { it.timestamp }
            val running = latestFinish == null || latestFinish.timestamp < latestStart.timestamp
            val taskName = diagnosticField(latestStart, "taskName") ?: "Unknown task"
            val queueRemaining = diagnosticField(latestStart, "queueRemaining") ?: "—"
            (if (running) taskName else "Idle") to queueRemaining
        }
    }
    val latestError = events.firstOrNull { it.level == "ERROR" }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("DIAGNOSTIC LOGS", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text(
                    "Cross-process event timeline",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )
            }
            TextButton(onClick = onBack) { Text("BACK") }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SnapshotMetric("VPN", snapshot.vpnStatus, Modifier.weight(1f))
            SnapshotMetric("POOL", "${snapshot.poolCount}/50", Modifier.weight(1f))
            SnapshotMetric("EVENTS", events.size.toString(), Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SnapshotLine("Active", snapshot.activeId)
                SnapshotLine("Reserve", snapshot.reserveId)
                SnapshotLine("VPN Service", if (snapshot.vpnServiceRunning) "Running" else "Stopped")
                SnapshotLine("Direct Network", snapshot.network)
                SnapshotLine("Scheduler Task", taskSnapshot.first)
                SnapshotLine("Queue Remaining", taskSnapshot.second)
                SnapshotLine("Last Error", latestError?.event ?: "None")
                SnapshotLine("Main PID", snapshot.processId.toString())
                SnapshotLine("Log storage", formatBytes(snapshot.logBytes))
            }
        }

        Spacer(Modifier.height(9.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Text(
                    "IPv4 / IPv6 PATH COMPARISON",
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
                Text(
                    "Runs DNS A/AAAA, pinned-IP TCP, verified TLS/SNI and HTTP tests over Active, Reserve and General. Diagnostic only; it does not change server selection.",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = {
                        if (pathDiagnosticRunning) return@Button
                        scope.launch {
                            pathDiagnosticRunning = true
                            pathDiagnosticSummary = ""
                            notice = "Running three-path network diagnostics..."
                            val healthClient = XrayHealthClient(context)
                            val testClient = XrayTestClient(context, onResult = {})
                            try {
                                if (!GoatVpnService.isVpnServiceActive() ||
                                    GoatVpnService.getCurrentStatus() != GoatVpnService.STATUS_CORE_RUNNING
                                ) {
                                    error("Connect GoatVPN first. Active path diagnostics require a running VPN tunnel.")
                                }
                                val repository = com.goatvpn.app.data.ConfigRepository(context)
                                val active = repository.getActiveConfig()
                                    ?: error("No current Active config is saved")
                                val reserve = repository.getReserveConfig()

                                if (!healthClient.connectAndAwaitReady(15_000L)) {
                                    error("Active/Reserve diagnostic service is not ready")
                                }
                                if (!testClient.connectAndAwaitReady(15_000L)) {
                                    error("General diagnostic service is not ready")
                                }

                                val report = NetworkPathDiagnosticsCoordinator(
                                    healthClient = healthClient,
                                    testClient = testClient
                                ).run(
                                    activeConfigId = active.id,
                                    reserveConfigId = reserve?.id,
                                    reserveShareLink = reserve?.config,
                                    generalConfigId = active.id,
                                    generalShareLink = active.config,
                                    timeoutPerPathMs = 300_000L
                                )
                                pathDiagnosticSummary = buildString {
                                    appendLine("Run ID: ${report.testRunId}")
                                    appendLine("Active: ${report.active.status}")
                                    appendLine("Reserve: ${report.reserve.status}")
                                    append("General: ${report.general.status}")
                                }
                                notice = "Path diagnostics finished. Filter NETWORK_PATH_DIAGNOSTICS to inspect every stage."
                            } catch (error: Exception) {
                                notice = "Path diagnostics could not complete: ${error.message ?: error.javaClass.simpleName}"
                            } finally {
                                healthClient.disconnect()
                                testClient.disconnect()
                                pathDiagnosticRunning = false
                                refreshEvents()
                            }
                        }
                    },
                    enabled = !pathDiagnosticRunning,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (pathDiagnosticRunning) "RUNNING..." else "RUN THREE-PATH TEST")
                }
                if (pathDiagnosticSummary.isNotBlank()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(9.dp),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        SelectionContainer {
                            Text(
                                pathDiagnosticSummary,
                                modifier = Modifier.padding(9.dp),
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(9.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = {
                refreshEvents()
                refreshSnapshot()
            }) { Text("REFRESH") }
            OutlinedButton(onClick = {
                scope.launch {
                    exportPayload = DiagnosticLogger.exportJsonl(50_000)
                    if (exportPayload.isBlank()) {
                        notice = "There are no diagnostic events to export"
                    } else {
                        exportLauncher.launch("goatvpn-diagnostics.jsonl")
                    }
                }
            }) { Text("EXPORT") }
            OutlinedButton(onClick = { showClearConfirmation = true }) { Text("CLEAR") }
            Spacer(Modifier.weight(1f))
            FilterChip(
                selected = live,
                onClick = { live = !live },
                label = { Text(if (live) "LIVE ON" else "LIVE OFF") }
            )
        }

        if (notice.isNotBlank()) {
            Text(
                notice,
                color = MaterialTheme.colorScheme.primary,
                fontSize = 11.sp,
                modifier = Modifier.padding(vertical = 4.dp)
            )
        }

        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Search event, ID, module, reason...") }
        )

        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ALL", "INFO", "WARN", "ERROR", "DEBUG").forEach { level ->
                FilterChip(
                    selected = selectedLevel == level,
                    onClick = { selectedLevel = level },
                    label = { Text(level, fontSize = 10.sp) }
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ALL", "MAIN", "XRAY_TEST").forEach { process ->
                FilterChip(
                    selected = selectedProcess == process,
                    onClick = { selectedProcess = process },
                    label = { Text(process, fontSize = 10.sp) }
                )
            }
        }

        androidx.compose.foundation.lazy.LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(categories) { category ->
                FilterChip(
                    selected = selectedCategory == category,
                    onClick = { selectedCategory = category },
                    label = { Text(category, fontSize = 10.sp) }
                )
            }
        }

        Spacer(Modifier.height(7.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "EVENT TIMELINE",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "${filteredEvents.size} shown",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        HorizontalDivider(modifier = Modifier.padding(top = 5.dp))

        if (loading && events.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth().weight(1f),
                color = Color.Transparent
            ) {
                Text("Loading diagnostics...", modifier = Modifier.padding(20.dp))
            }
        } else if (filteredEvents.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth().weight(1f),
                color = Color.Transparent
            ) {
                Text(
                    "No matching events. Check the filters or wait for new activity.",
                    modifier = Modifier.padding(20.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(filteredEvents, key = { it.id }) { event ->
                    DiagnosticEventCard(event = event, onClick = { selectedEvent = event })
                }
            }
        }
    }

    selectedEvent?.let { event ->
        val pretty = runCatching { JSONObject(event.rawJson).toString(2) }
            .getOrDefault(event.rawJson)
        Dialog(onDismissRequest = { selectedEvent = null }) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(event.event, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(
                        "${event.time} · ${event.level} · ${event.category}",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "${event.module} · ${event.process} · PID ${event.pid}",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Session: ${event.sessionId}",
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.outline
                    )
                    Spacer(Modifier.height(10.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(360.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        SelectionContainer {
                            Text(
                                pretty,
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                as android.content.ClipboardManager
                            clipboard.setPrimaryClip(
                                android.content.ClipData.newPlainText("GoatVPN event", pretty)
                            )
                            selectedEvent = null
                        }) { Text("COPY") }
                        TextButton(onClick = { selectedEvent = null }) { Text("CLOSE") }
                    }
                }
            }
        }
    }

    if (showClearConfirmation) {
        AlertDialog(
            onDismissRequest = { showClearConfirmation = false },
            title = { Text("Clear diagnostic logs?") },
            text = { Text("This removes the saved diagnostic event files. It does not change VPN settings, configs, or connection state.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirmation = false
                    scope.launch {
                        DiagnosticLogger.clearAll()
                        events = emptyList()
                        notice = "Diagnostic logs cleared"
                        snapshot = loadDiagnosticSnapshot(context)
                    }
                }) { Text("CLEAR LOGS") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmation = false }) { Text("CANCEL") }
            }
        )
    }
}

@Composable
private fun SnapshotMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(Modifier.padding(9.dp)) {
            Text(label, fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
private fun SnapshotLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun DiagnosticEventCard(event: DiagnosticLogger.Event, onClick: () -> Unit) {
    val levelColor = when (event.level) {
        "ERROR" -> MaterialTheme.colorScheme.error
        "WARN", "WARNING" -> Color(0xFFFFA726)
        "DEBUG" -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> Color(0xFF45B98B)
    }
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(horizontal = 11.dp, vertical = 9.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(event.time, fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(event.level, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = levelColor)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                event.event,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (event.message.isNotBlank()) {
                Text(
                    event.message,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "${event.category} · ${event.module} · ${event.process} · #${event.pid}",
                fontSize = 9.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text("ID: ${event.id}", fontSize = 8.sp, color = MaterialTheme.colorScheme.outline)
        }
    }
}

private suspend fun loadDiagnosticSnapshot(context: Context): DiagnosticSnapshot =
    withContext(Dispatchers.IO) {
        runCatching {
            // Read-only snapshot: opening Diagnostics must not create or mutate
            // Bootstrap state or any VPN/config record.
            val dao = DatabaseProvider.getDatabase(context).configDao()
            val state = dao.getBootstrapState()
            val count = dao.getConfigCount()
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
            val directNetwork = manager?.allNetworks?.firstOrNull { network ->
                val capabilities = manager.getNetworkCapabilities(network)
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
            val networkName = directNetwork?.let { network ->
                val capabilities = manager?.getNetworkCapabilities(network)
                when {
                    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Cellular"
                    else -> "Other validated network"
                }
            } ?: "No validated direct network"
            DiagnosticSnapshot(
                vpnStatus = GoatVpnService.getCurrentStatus(),
                vpnServiceRunning = GoatVpnService.isVpnServiceActive(),
                activeId = state?.activeConfigId ?: "—",
                reserveId = state?.reserveConfigId ?: "—",
                poolCount = count,
                network = networkName,
                processId = android.os.Process.myPid(),
                logBytes = DiagnosticLogger.storageBytes()
            )
        }.getOrDefault(DiagnosticSnapshot())
    }


private fun diagnosticField(event: DiagnosticLogger.Event, key: String): String? =
    runCatching {
        JSONObject(event.rawJson).optJSONObject("fields")?.let { fields ->
            if (!fields.has(key) || fields.isNull(key)) null else fields.optString(key)
        }
    }.getOrNull()

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

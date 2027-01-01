package com.goatvpn.app

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goatvpn.app.engine.hiddify.GoatHiddifyNetworkSettings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GoatVpnSettingsScreen(
    preferences: SharedPreferences,
    onBack: () -> Unit,
    onPerApp: () -> Unit,
    onLogs: () -> Unit,
    onSave: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var settings by remember { mutableStateOf(GoatHiddifyNetworkSettings.load(context)) }
    var systemProxy by remember { mutableStateOf(preferences.getBoolean("system_proxy_enabled", false)) }
    var saveError by remember { mutableStateOf<String?>(null) }

    fun update(change: GoatHiddifyNetworkSettings.() -> GoatHiddifyNetworkSettings) {
        settings = settings.change()
        saveError = null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(onClick = {
                        runCatching {
                            settings.validate()
                            settings.save(context, preferences)
                            preferences.edit().putBoolean("system_proxy_enabled", systemProxy).apply()
                        }.onSuccess {
                            saveError = null
                            onSave()
                        }.onFailure {
                            saveError = it.message ?: "Invalid setting"
                        }
                    }) { Text("SAVE") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            SettingsSection("General", "Core-wide defaults and network identity", Icons.Filled.Settings) {
                SettingsDropdown("Region", settings.region, listOf(
                    "other" to "Other", "ir" to "Iran", "cn" to "China", "ru" to "Russia",
                    "af" to "Afghanistan", "id" to "Indonesia"
                )) { update { copy(region = it) } }
                SettingsDropdown("Default proxy strategy", settings.defaultProxy, listOf(
                    "lowest" to "Lowest latency", "first" to "First in profile"
                )) { update { copy(defaultProxy = it) } }
                SettingsSwitch("Block QUIC", "Reject QUIC-bound proxy traffic so apps fall back to TCP.", settings.blockQuic) {
                    update { copy(blockQuic = it) }
                }
                SettingsDropdown("Default outbound", settings.defaultOutbound, listOf(
                    "proxy" to "Proxy", "direct" to "Direct", "block" to "Block"
                )) { update { copy(defaultOutbound = it) } }
                SettingsDropdown("Core log level", settings.logLevel, GoatHiddifyNetworkSettings.LOG_LEVELS.map { it to it.uppercase() }) {
                    update { copy(logLevel = it) }
                }
            }

            SettingsSection("Chain", "Multi-hop and extra-security profiles", Icons.Filled.NetworkCheck) {
                Text(
                    "Chain configuration is not enabled yet. It requires profile selection, credential storage and Core hop lifecycle integration; showing active switches before those pieces exist would be misleading.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SettingsSection("Routing", "How unmatched traffic and filtered proxy rules are handled", Icons.Filled.Route) {
                SettingsAction("Per-App routing", "Choose apps that bypass the VPN or apps that alone use it.", Icons.Filled.Apps, onPerApp)
                SettingsSwitch("Strict proxy filter", "Block a filtered rule when its proxy filter cannot be applied.", settings.strictProxyFilter) {
                    update { copy(strictProxyFilter = it) }
                }
                SettingsSwitch("Resolve destination", "Resolve destinations when routing rules need an IP address.", settings.resolveDestination) {
                    update { copy(resolveDestination = it) }
                }
            }

            SettingsSection("DNS", "Remote and direct resolvers used by Hiddify Core", Icons.Filled.Tune) {
                SettingsText("Remote DNS address", settings.remoteDnsAddress, "Example: tcp://8.8.8.8") {
                    update { copy(remoteDnsAddress = it) }
                }
                SettingsDropdown("Remote DNS domain strategy", settings.remoteDnsDomainStrategy, dnsStrategies) {
                    update { copy(remoteDnsDomainStrategy = it) }
                }
                SettingsSwitch("Remote DNS only", "Do not use fallback resolvers for proxied domain lookups.", settings.remoteDnsOnly) {
                    update { copy(remoteDnsOnly = it) }
                }
                SettingsText("Direct DNS address", settings.directDnsAddress, "Example: udp://1.1.1.1") {
                    update { copy(directDnsAddress = it) }
                }
                SettingsDropdown("Direct DNS domain strategy", settings.directDnsDomainStrategy, dnsStrategies) {
                    update { copy(directDnsDomainStrategy = it) }
                }
                SettingsSwitch("Fake DNS", "Enable Hiddify Core fake DNS responses.", settings.enableFakeDns) {
                    update { copy(enableFakeDns = it) }
                }
                SettingsSwitch("Independent DNS cache", "Keep DNS cache entries independent between routing contexts.", settings.independentDnsCache) {
                    update { copy(independentDnsCache = it) }
                }
                SettingsDropdown("IP family preference", settings.ipv6Mode, listOf(
                    "ipv4_only" to "IPv4 only", "prefer_ipv4" to "Prefer IPv4", "prefer_ipv6" to "Prefer IPv6"
                )) { update { copy(ipv6Mode = it) } }
            }

            SettingsSection("Inbound", "Android TUN and local network behavior", Icons.Filled.Security) {
                SettingsSwitch("System HTTP proxy", "Expose the active profile's HTTP proxy to Android system apps. Reconnect may be required.", systemProxy) {
                    systemProxy = it
                }
                SettingsDropdown("TUN implementation", settings.tunImplementation, listOf(
                    "sing15" to "sing-box (sing15)", "system" to "System", "gvisor" to "gVisor", "mixed" to "Mixed"
                )) { update { copy(tunImplementation = it) } }
                SettingsText("MTU", settings.mtu.toString(), "576–9000") {
                    update { copy(mtu = it.toIntOrNull() ?: settings.mtu) }
                }
                SettingsSwitch("Strict route", "Apply strict route handling to the Android TUN.", settings.strictRoute) {
                    update { copy(strictRoute = it) }
                }
                SettingsSwitch("Network bonding", "Allow Core to use multiple physical networks. This can consume mobile data while Wi-Fi is active.", settings.networkBonding) {
                    update { copy(networkBonding = it) }
                }
                SettingsSwitch("Auto redirect", "Core option retained for parity; the Android TUN backend does not use Linux nftables auto-redirect.", settings.autoRedirect, enabled = false) {}
                SettingsText("Route exclusion ranges", settings.routeExcludeAddress.joinToString(", "), "IP or CIDR, comma-separated") { value ->
                    update { copy(routeExcludeAddress = value.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }) }
                }
                SettingsSwitch("Find process", "Identify the owning process for Core connection diagnostics. Adds a lookup per connection.", settings.findProcess) {
                    update { copy(findProcess = it) }
                }
            }

            SettingsSection("TLS Tricks", "Fragment TLS handshakes on networks that inspect or filter SNI", Icons.Filled.Security) {
                SettingsSwitch("Enable TLS fragmentation", "Split TLS handshake writes using the selected fragmentation method.", settings.enableTlsFragment) {
                    update { copy(enableTlsFragment = it) }
                }
                SettingsDropdown("Fragment packets", settings.fragmentPackets, GoatHiddifyNetworkSettings.FRAGMENT_PACKETS.map { it to it }) {
                    update { copy(fragmentPackets = it) }
                }
                SettingsText("Fragment size", settings.fragmentSize, "Example: 10-100") {
                    update { copy(fragmentSize = it) }
                }
                SettingsText("Fragment sleep", settings.fragmentSleep, "Example: 50-200 ms") {
                    update { copy(fragmentSleep = it) }
                }
                SettingsText("Fragment max delay (ms)", settings.fragmentMaxDelayMs.toString(), "0 uses Core default") {
                    update { copy(fragmentMaxDelayMs = it.toIntOrNull() ?: settings.fragmentMaxDelayMs) }
                }
                SettingsSwitch("Mixed SNI case", "Randomize letter case in the TLS server name.", settings.mixedSniCase) {
                    update { copy(mixedSniCase = it) }
                }
                SettingsText("SNI spoof name", settings.spoofSni, "Leave empty to disable SNI spoofing") {
                    update { copy(spoofSni = it) }
                }
                SettingsDropdown("SNI spoof method", settings.spoofMethod, listOf(
                    "fake-ttl" to "Fake TTL (Android)", "embed" to "Embed extension",
                    "wrong-sequence" to "Wrong sequence (requires raw packet support)"
                )) { update { copy(spoofMethod = it) } }
                SettingsText("SNI spoof TTL", settings.spoofTtl.toString(), "0 uses Core default; fake-ttl only") {
                    update { copy(spoofTtl = it.toIntOrNull() ?: settings.spoofTtl) }
                }
                Text(
                    "TLS padding is intentionally omitted because the pinned Core does not currently apply it. Raw-packet spoof methods are not recommended on Android.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SettingsSection("Logs", "Diagnostics and runtime logs", Icons.Filled.Description) {
                SettingsAction("Open diagnostics", "View GoatVPN and Hiddify Core diagnostic logs.", Icons.Filled.Description, onLogs)
            }

            SettingsSection("About", "Build and native engine information", Icons.Filled.Info) {
                Text("GoatVPN ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.SemiBold)
                Text("Hiddify Core ${BuildConfig.HIDDIFY_CORE_COMMIT}", style = MaterialTheme.typography.bodySmall)
                Text("Settings are sent through Hiddify Core's ChangeHiddifySettings RPC. TUN-related values are also applied by the Android VPN platform.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private val dnsStrategies = listOf(
    "" to "Auto", "prefer_ipv4" to "Prefer IPv4", "prefer_ipv6" to "Prefer IPv6",
    "ipv4_only" to "IPv4 only", "ipv6_only" to "IPv6 only"
)

@Composable
private fun SettingsSection(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider()
            content()
        }
    }
}

@Composable
private fun SettingsSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun SettingsText(label: String, value: String, hint: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        supportingText = { Text(hint) },
        singleLine = true
    )
}

@Composable
private fun SettingsDropdown(
    label: String,
    value: String,
    choices: List<Pair<String, String>>,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        androidx.compose.foundation.layout.Box {
            TextButton(onClick = { expanded = true }) {
                Text(choices.firstOrNull { it.first == value }?.second ?: value)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                choices.forEach { (key, title) ->
                    DropdownMenuItem(text = { Text(title) }, onClick = {
                        onSelect(key)
                        expanded = false
                    })
                }
            }
        }
    }
}

@Composable
private fun SettingsAction(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit
) {
    androidx.compose.material3.OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Icon(icon, contentDescription = null)
        Spacer(Modifier.padding(horizontal = 4.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
            Text(title)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
    }
}

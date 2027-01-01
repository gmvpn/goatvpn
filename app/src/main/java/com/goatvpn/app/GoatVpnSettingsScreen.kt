package com.goatvpn.app

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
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
                    "af" to "Afghanistan", "id" to "Indonesia", "tr" to "Turkey", "br" to "Brazil"
                )) { selectedRegion ->
                    update {
                        copy(
                            region = selectedRegion,
                            directDnsAddress = when {
                                selectedRegion == "cn" && directDnsAddress == "1.1.1.1" -> "https://223.5.5.5/dns-query"
                                selectedRegion != "cn" && region == "cn" && directDnsAddress == "https://223.5.5.5/dns-query" -> "1.1.1.1"
                                else -> directDnsAddress
                            }
                        )
                    }
                }
                SettingsText("GitHub proxy", settings.githubProxy, "Optional HTTP(S) proxy for Core's GitHub and jsDelivr fallback.") {
                    update { copy(githubProxy = it) }
                }
                SettingsDropdown("Default proxy strategy", settings.defaultProxy, listOf(
                    "lowest" to "Lowest latency", "stable" to "Stable", "spread" to "Spread", "first-alive" to "First responding", "gaming" to "Gaming", "streaming" to "Streaming", "speed" to "Fastest download"
                )) { update { copy(defaultProxy = it) } }
                SettingsSwitch("Block QUIC", "Reject QUIC-bound proxy traffic so apps fall back to TCP.", settings.blockQuic) {
                    update { copy(blockQuic = it) }
                }
                SettingsDropdown("Default outbound", settings.defaultOutbound, listOf(
                    "proxy" to "Proxy", "direct" to "Direct", "block" to "Block"
                )) { update { copy(defaultOutbound = it) } }
                SettingsDropdown("Unowned TUN traffic", settings.unownedTun, listOf(
                    "" to "Off", "block" to "Block", "bypass" to "Bypass"
                )) { update { copy(unownedTun = it) } }
                SettingsDropdown("Core log level", settings.logLevel, GoatHiddifyNetworkSettings.LOG_LEVELS.map { it to it.uppercase() }) {
                    update { copy(logLevel = it) }
                }
            }

            SettingsSection("Chain", "Route traffic through an additional WARP or Psiphon hop", Icons.Filled.NetworkCheck) {
                SettingsDropdown("Chain status", settings.chainStatus, listOf(
                    "off" to "Off",
                    "extra_security" to "Extra Security (before the main profile)",
                    "unblocker" to "Unblocker (after the main profile)"
                )) { update { copy(chainStatus = it) } }
                if (settings.chainStatus == "extra_security") {
                    SettingsDropdown("Extra Security hop", settings.extraSecurityMode, chainModes) {
                        update { copy(extraSecurityMode = it) }
                    }
                    if (settings.extraSecurityMode == "psiphon") {
                        SettingsText("Psiphon region", settings.extraSecurityPsiphonRegion, "auto or a two-letter country code") {
                            update { copy(extraSecurityPsiphonRegion = it) }
                        }
                        SettingsDropdown("Psiphon protocol", settings.extraSecurityPsiphonProtocolMode, psiphonProtocols) {
                            update { copy(extraSecurityPsiphonProtocolMode = it) }
                        }
                        SettingsText("Psiphon OSL root URL", settings.extraSecurityPsiphonOslRootUrl, "Leave empty for the built-in default") {
                            update { copy(extraSecurityPsiphonOslRootUrl = it) }
                        }
                    } else {
                        SettingsText("WARP license key", settings.extraSecurityWarpLicenseKey, "Optional Cloudflare WARP license key") {
                            update { copy(extraSecurityWarpLicenseKey = it) }
                        }
                        SettingsText("WARP MTU", settings.extraSecurityWarpMtu.toString(), "0 uses Core's mode default") {
                            update { copy(extraSecurityWarpMtu = it.toIntOrNull() ?: 0) }
                        }
                    }
                } else if (settings.chainStatus == "unblocker") {
                    SettingsDropdown("Unblocker hop", settings.unblockerMode, chainModes) { selectedMode ->
                        update {
                            copy(
                                unblockerMode = selectedMode,
                                unblockerWarpEndpoint = if (selectedMode == "warp_masque" && unblockerWarpEndpoint == "custom") "scan" else unblockerWarpEndpoint
                            )
                        }
                    }
                    if (settings.unblockerMode == "psiphon") {
                        SettingsText("Psiphon region", settings.unblockerPsiphonRegion, "auto or a two-letter country code") {
                            update { copy(unblockerPsiphonRegion = it) }
                        }
                        SettingsDropdown("Psiphon protocol", settings.unblockerPsiphonProtocolMode, psiphonUnblockerProtocols) {
                            update { copy(unblockerPsiphonProtocolMode = it) }
                        }
                        if (settings.unblockerPsiphonProtocolMode == "inproxy") {
                            SettingsText("Conduit pairing ID", settings.unblockerPsiphonConduitPairingId, "Personal Conduit compartment ID") {
                                update { copy(unblockerPsiphonConduitPairingId = it) }
                            }
                        }
                        SettingsText("Psiphon OSL root URL", settings.unblockerPsiphonOslRootUrl, "Leave empty for the built-in default") {
                            update { copy(unblockerPsiphonOslRootUrl = it) }
                        }
                        SettingsSwitch("Beast mode", "Start the Psiphon unblocker with a deeper, more aggressive search.", settings.unblockerPsiphonBeastMode) {
                            update { copy(unblockerPsiphonBeastMode = it) }
                        }
                    } else {
                        val warpEndpointOptions = if (settings.unblockerMode == "warp_masque") {
                            listOf("scan" to "Scan for a working endpoint", "profile" to "Cloudflare assigned endpoint")
                        } else {
                            listOf("scan" to "Scan for a working endpoint", "profile" to "Cloudflare assigned endpoint", "custom" to "Custom endpoint")
                        }
                        SettingsDropdown("WARP endpoint source", settings.unblockerWarpEndpoint, warpEndpointOptions) {
                            update { copy(unblockerWarpEndpoint = it) }
                        }
                        if (settings.unblockerMode == "warp_auto") {
                            Text("A custom endpoint is used for WireGuard legs; MASQUE uses its own endpoint.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        SettingsText("WARP license key", settings.unblockerWarpLicenseKey, "Optional Cloudflare WARP license key") {
                            update { copy(unblockerWarpLicenseKey = it) }
                        }
                        if (settings.unblockerWarpEndpoint == "custom") {
                            SettingsText("WARP clean IP / hostname", settings.unblockerWarpCleanIp, "Literal endpoint address or hostname") {
                                update { copy(unblockerWarpCleanIp = it) }
                            }
                            SettingsText("WARP clean port", settings.unblockerWarpCleanPort.toString(), "1–65535") {
                                update { copy(unblockerWarpCleanPort = it.toIntOrNull() ?: 0) }
                            }
                        }
                        SettingsText("WARP MTU", settings.unblockerWarpMtu.toString(), "0 uses Core's mode default") {
                            update { copy(unblockerWarpMtu = it.toIntOrNull() ?: 0) }
                        }
                    }
                }
                SettingsSwitch("Keep Psiphon server", "Prefer the last working Psiphon server after reconnects.", settings.psiphonKeepServer) {
                    update { copy(psiphonKeepServer = it) }
                }
                Text(
                    "Chain mode changes the traffic path and can increase latency or make a connection unavailable. Profile-based hops and advanced WARP scanner/MASQUE/AWG tuning are not exposed in this first Android settings surface.",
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
                SettingsMultilineText(
                    "Custom routing rules (Core JSON)",
                    settings.routeRuleJson,
                    """{"rules":[{"list_order":1,"enabled":true,"name":"Direct example","outbound":"direct","domain_suffix":["example.com"]}]}"""
                ) { update { copy(routeRuleJson = it) } }
                Text(
                    "Rules are evaluated by list_order. Supported conditions include domain, IP/CIDR, port, protocol, network, process and package. When custom rules are enabled they replace Core's built-in region/LAN/ad rules. Invalid JSON is rejected before saving.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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
                SettingsText("Direct DNS address", settings.directDnsAddress, "Example: 1.1.1.1") {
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
                SettingsSwitch(
                    "System HTTP proxy",
                    "Expose the active profile's HTTP proxy to Android system apps. Reconnect may be required.",
                    systemProxy,
                    enabled = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                ) { systemProxy = it }
                SettingsDropdown("TUN implementation", settings.tunImplementation, listOf(
                    "sing15" to "sing-box (sing15)", "system" to "System", "gvisor" to "gVisor", "mixed" to "Mixed"
                )) { update { copy(tunImplementation = it) } }
                SettingsText("MTU", settings.mtu.toString(), "576–9000") {
                    update { copy(mtu = it.toIntOrNull() ?: 0) }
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
                    update { copy(fragmentMaxDelayMs = it.toIntOrNull() ?: 0) }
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
                    update { copy(spoofTtl = it.toIntOrNull() ?: 0) }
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

private val chainModes = listOf(
    "warp_auto" to "WARP Auto",
    "warp" to "WARP WireGuard",
    "warp_masque" to "WARP MASQUE",
    "warp_awg" to "WARP AmneziaWG",
    "psiphon" to "Psiphon"
)
private val psiphonProtocols = listOf("auto" to "Auto", "direct" to "Direct", "cdn" to "CDN")
private val psiphonUnblockerProtocols = psiphonProtocols + ("inproxy" to "Conduit / In-proxy")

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
private fun SettingsMultilineText(
    label: String,
    value: String,
    hint: String,
    onChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        supportingText = { Text(hint) },
        minLines = 5,
        maxLines = 10,
        singleLine = false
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
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
            Text(title)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
    }
}

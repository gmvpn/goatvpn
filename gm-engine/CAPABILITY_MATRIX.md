# Unified engine and protocol capability matrix

Canonical status matrix for GoatVPN, Probe, and GMVPN Backend. This document separates parser/adapter coverage from native-core validation and real network acceptance. A protocol is not supported merely because its link can be parsed.

## Pinned runtimes

| Component | sing-box | Xray | Runtime selection |
|---|---|---|---|
| GoatVPN Android | libbox 1.14.9 | Xray Core 26.10.31 (gmvpn/libXray@05e464c33d252ee50d4259a4f909ea6c56dbabbb) | EngineRoutePlanner selects the adapter-compatible Core. Xray and sing-box tests run in isolated services/processes; both are available for production VPN startup. |
| Probe Android | sing-box 1.14.9 | Xray native/JNI runtime hosted by GoatVPN's ProbeXrayService | sing-box primary; Xray used for native Xray inputs and when the sing-box representation is unavailable. Native startup failure is not silently retried in the other Core. |
| GMVPN Backend | pinned sing-box 1.14.9 executable | pinned Xray executable | sing-box first for representable share links/native sing-box inputs; native Xray formats and unsupported sing-box representations use Xray. |

## Evidence levels

- Adapter: parser/normalizer can produce a canonical descriptor.
- Render: component can generate the target engine's native config.
- Native validation: pinned engine accepts the generated config.
- Runtime: engine starts and a proxied request transfers data.
- Device acceptance: verified on the target Android device/carrier, including DNS, UDP, IPv4/IPv6, TUN and lifecycle.

Adapter, Render, or CI native validation alone do not prove live-server connectivity.

## Protocol matrix

"Conditional" means the project has a parser/adapter and Core execution path, but exact option combinations still require native validation and live-device acceptance.

| Protocol / format | GoatVPN connection | GoatVPN automatic tests | Probe | Backend | Notes |
|---|---|---|---|---|---|
| VLESS | Conditional, sing-box or Xray | sing-box runner when losslessly representable; Xray path otherwise | Conditional, sing-box primary / Xray fallback | Conditional, sing-box primary / Xray fallback | TLS, Reality, flow and transport combinations require fixtures. |
| VMess URI | Conditional, sing-box or Xray | sing-box runner or Xray converter for legacy/native-compatible forms | Conditional; legacy VMess decoder plus Xray fallback | Conditional | Legacy Base64 VMess with unsupported alterId remains unsupported. |
| Trojan | Conditional, sing-box or Xray | sing-box runner or Xray path according to adapter | Conditional | Conditional | TLS and transport options require validation. |
| Shadowsocks | Conditional, sing-box or Xray | sing-box runner or Xray path according to adapter | Conditional | Conditional | Plugin support is option/runtime dependent. |
| Hysteria v1 | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | UDP and TLS options require live tests. |
| Hysteria2 | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | Obfuscation, port hopping and bandwidth fields are conditional. |
| TUIC | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | UDP/QUIC live validation required. |
| AnyTLS | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | Native config validation required. |
| ShadowTLS | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | Version and credential combinations are conditional. |
| WireGuard URI / wg-quick | sing-box endpoint | WireGuard adapter and native sing-box test runner | Conditional, sing-box endpoint | Conditional, sing-box endpoint | URI and wg-quick parsing do not prove tunnel operation. |
| SOCKS4/5 | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | Authentication variants require fixtures. |
| HTTP/HTTPS proxy | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | HTTPS proxy TLS options require fixtures. |
| SSH | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | Key formats and host-key options require validation. |
| NaiveProxy | sing-box | Extended sing-box adapter and native sing-box test runner | Conditional, sing-box | Conditional, sing-box | Native runtime validation required. |
| MASQUE | Xray auxiliary route | Xray test converter and isolated Xray test service | Conditional, Xray native auxiliary service | Conditional, Xray native adapter/runtime | Do not infer support for every MASQUE/WARP mode. |
| XHTTP / SplitHTTP | Xray auxiliary route where libXray accepts the exact URI/options | Xray share-link converter and isolated Xray test service | Conditional through Xray share-link conversion | Conditional through Xray adapter | Validate exact Xray transport settings. |
| Clash / Clash.Meta YAML | Supported converted subset | Clash YAML adapter to sing-box and native sing-box test runner | Supported converted subset to sing-box | Supported converted subset to sing-box | Not full Clash semantics; groups/rules requiring unsupported lossless conversion are rejected. |
| Native sing-box JSON / outbound YAML | sing-box | Native sing-box config adapter and isolated sing-box test runner | Native config classification and sing-box execution | Native config adapter and sing-box execution | Routes, DNS and endpoints are validated by pinned libbox; test ingress is isolated. |
| Native Xray JSON / outbound YAML | Xray | Native Xray JSON/YAML conversion, preserved routing and isolated Xray test service | Native config classification and Xray execution | Native config adapter and Xray execution | Original routing is retained for app tests; production and test paths enforce a proxy fallback. |
| SSR | Unsupported | Not collected; direct/manual input is INCONCLUSIVE/unsupported | Unsupported | Unsupported | Excluded from scraper ingestion because neither pinned Core adapter supports SSR. Never downgrade SSR to Shadowsocks. |
| AmneziaWG | Unsupported | INCONCLUSIVE/unsupported | Unsupported | Unsupported | Stock integration does not establish support. |

## Current implementation gaps

### GoatVPN
- Production connection and automatic testing both have sing-box and Xray paths.
- Xray native JSON and Xray outbound YAML are accepted by the test converter; MASQUE is combined with standard Xray share links without passing the URI directly to libXray's standard converter.
- Native Xray test routing preserves supplied routing rules, remaps their inbound tags to the isolated SOCKS inbound, and adds a proxy fallback. Production Native Xray routing adds the same selected-proxy fallback.
- Native sing-box production routing now sets the selected proxy as route.final and replaces an unqualified catch-all direct route, while retaining domain/network-specific rules.
- The sing-box automated runner accepts native sing-box JSON, Clash YAML, WireGuard and extended URI adapters when they can be converted without loss.
- The shared extended sing-box adapter now combines standard VLESS/VMess/Trojan/Shadowsocks/Hysteria2 descriptors with TUIC, AnyTLS, ShadowTLS, Hysteria v1, SOCKS, HTTP(S), SSH, NaiveProxy and WireGuard URI entries into one selector config. Probe uses the same standard descriptor renderer for mixed subscriptions rather than failing the whole subscription after the first non-standard URI.
- The `shadowsocks://` alias is normalized to the canonical `ss://` form at ingestion and in Android subscription normalization; payload data is preserved.
- The exact Core version/adapter acceptance is not proof of every option combination or live endpoint. Protocol fixture coverage and physical Redmi Note 9S / Irancell acceptance remain required.
- XHTTP and KCP/mKCP-style links that are not representable by sing-box 1.14.9 are routed to the pinned Xray auxiliary path where the exact transport parameters are accepted; this is covered by shared XHTTP/KCP fallback fixtures. Do not infer support for other KCP header variants or arbitrary Xray transport fields without native-core validation.
- Separate IPv4/IPv6 capability comparison and switching still require independent end-to-end device validation.

### Probe
- Probe has sing-box primary and Xray auxiliary execution paths, including native JSON and Xray YAML classification.
- Probe's URI pipeline now handles mixed standard and extended sing-box subscriptions as one native selector configuration; every line must be representable or the whole subscription is rejected.
- Probe result contract: `status` mirrors Health; `speed_status` is independent. Speed must be SKIPPED unless Health passes. Backend enforces this contract.
- Xray execution depends on the compatible GoatVPN APK providing ProbeXrayService, signed with the same certificate.
- Confirm protocol-specific UDP/QUIC, DNS, IPv4/IPv6 and stop/restart behavior on the physical device before advertising full runtime support.

### Backend
- Backend has sing-box and Xray execution paths for supported URI, YAML and native JSON formats.
- Explicit native Xray configs route to Xray; supported sing-box/legacy inputs use sing-box first and may use Xray only when the representation is unsupported.
- INCONCLUSIVE must not increase failure streaks or be published as a bad server.
- SSR is excluded from new scraper ingestion; historical SSR rows remain unsupported and must not be published as PASS.

## Required acceptance record per protocol

For each fixture, record each engine separately:
1. Source fixture ID and sanitized input format.
2. Parser result and canonical protocol/feature descriptor.
3. Renderer result and exact native config schema/version.
4. Native check/config validation result.
5. Selected engine and selection reason.
6. Native process start/ready/stop result.
7. Proxied DNS A and AAAA resolution.
8. IPv4 and IPv6 connectivity independently.
9. TCP and UDP/QUIC behavior where applicable.
10. Download target, bytes transferred, elapsed time and measured speed.
11. Cancellation, timeout, concurrent request isolation and cleanup.
12. Production TUN, socket protect, app bypass, engine switch, rollback and crash recovery on Android.
13. Exact app/backend commit, core versions, device, Android version, carrier, and redacted diagnostics.

Never convert a missing engine, unsupported feature, invalid fixture, direct network outage or test harness failure into a remote endpoint FAIL.

## Shared native-core fixture matrix

The canonical 18-entry fixture manifest is maintained in `gmvpn/gmvpn-engine/fixtures/extended-protocol-matrix.json`. GoatVPN, Probe and Backend carry byte-identical test copies; CI compares each copy to the canonical manifest before testing. GoatVPN tests both the shared `:gm-engine` adapters and Probe's compatibility facades against this matrix.

Backend CI additionally converts each fixture through the same parser path used by production (extended adapter first, then the legacy canonical descriptor adapter) and validates the resulting configuration with the pinned sing-box 1.14.9 or Xray 26.10.31 executable. This is schema acceptance only; no live endpoint is contacted by CI.

Clash YAML remains a deliberately bounded subset. The converter supports nested `select` groups and ordered `DOMAIN`, `DOMAIN-SUFFIX`, `DOMAIN-KEYWORD`, `IP-CIDR`, `IP-CIDR6`, `SRC-IP-CIDR`, `NETWORK`, `DST-PORT`, `SRC-PORT`, and final `MATCH/FINAL` rules. Unsupported group types/rules, providers, DNS, TUN, listeners, scripts and sub-rules fail closed. Native sing-box JSON/YAML remains the path for full native sing-box semantics.

## Cross-project conformance gate

The canonical sanitized 23-case input matrix is maintained in
`gmvpn/gmvpn-engine/fixtures/extended-protocol-matrix.json`. GoatVPN's
`:gm-engine` tests, Probe tests, and GMVPN Backend tests consume byte-identical
copies. Android CI compares both Android copies with the canonical fixture;
Backend CI compares its copy with the same pinned revision.

The matrix covers VLESS/VMess/Trojan/Shadowsocks, Hysteria v1/v2, TUIC,
AnyTLS, ShadowTLS, SOCKS/HTTP, SSH, NaiveProxy, WireGuard endpoint, MASQUE,
XHTTP, KCP, Reality spiderX, HTTPUpgrade, nested Clash selectors/rules, and
native sing-box/Xray JSON.
Backend CI validates the generated documents with the pinned sing-box 1.14.9
and Xray Core 26.10.31 binaries (18 sing-box and 5 Xray cases in the latest
successful run; 222 backend tests passed). Android CI runs the parser and engine-routing
unit tests and builds both APKs. These checks prove schema/adapter consistency,
not connectivity to a live endpoint; device-level DNS, UDP/QUIC, TUN, network
binding and lifecycle acceptance remains a separate required step.

Clash YAML is still not full Clash/Mihomo parity. The current converter preserves nested select-group graphs and the common domain/IP/network/port rule subset listed above. It rejects unsupported rule types (including GEOIP/GEOSITE/RULE-SET), provider sections, DNS, TUN, listeners, scripts, sub-rules, unsupported group types and unresolved members rather than silently discarding them. Full native sing-box JSON/YAML remains the preferred lossless format for sing-box-specific policy.

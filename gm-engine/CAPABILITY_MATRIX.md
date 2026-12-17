# Unified engine and protocol capability matrix

Canonical status matrix for GoatVPN, Probe, and GMVPN Backend. This document separates parser/adapter coverage from native-core validation and real network acceptance. A protocol is not supported merely because its link can be parsed.

## Pinned runtimes

| Component | sing-box | Xray | Runtime selection |
|---|---|---|---|
| GoatVPN Android | libbox 1.14.9 | Xray Core 26.10.31 (gmvpn/libXray@05e464c33d252ee50d4259a4f909ea6c56dbabbb) | Production routing is engine-aware; standard sing-box share-link automated tests now use a dedicated :singbox_test process. Native JSON/YAML/WireGuard and IPv6 automation are not yet dual-engine. |
| Probe Android | sing-box 1.14.9 | Xray native/JNI runtime | sing-box first; Xray fallback when the sing-box descriptor cannot be parsed/rendered/validated. |
| GMVPN Backend | pinned sing-box 1.14.9 executable | pinned Xray executable | sing-box first for supported legacy/native sing-box descriptors; explicit native Xray inputs use Xray; unsupported-core fallback is limited to adapter-representation failures. |

## Evidence levels

- Adapter: parser/normalizer can produce a canonical descriptor.
- Render: component can generate the target engine's native config.
- Native validation: pinned engine accepts the generated config.
- Runtime: engine starts and a proxied request transfers data.
- Device acceptance: verified on the target Android device/carrier, including DNS, UDP, IPv4/IPv6, TUN and lifecycle.

Adapter, Render, or CI native validation alone do not prove live-server connectivity.

## Protocol matrix

Status is deliberately conservative. Conditional means support depends on specific transport/options and the pinned native engine accepting the result. Not proven means there is no sufficient evidence to advertise full support.

| Protocol / format | GoatVPN connection | GoatVPN automatic tests | Probe | Backend | Notes |
|---|---|---|---|---|---|
| VLESS | Conditional | sing-box test runner for adapter-accepted share links; no direct-control FAIL verdict yet | Conditional, sing-box primary | Conditional, sing-box primary | TLS, Reality, flow and transport combinations must be validated individually. |
| VMess URI | Conditional | sing-box test runner for adapter-accepted share links; legacy/incompatible forms remain separate | Conditional; legacy VMess can use Xray fallback | Conditional | Legacy Base64 VMess conversion is distinct from native Xray JSON. |
| Trojan | Conditional | sing-box test runner for adapter-accepted share links; no direct-control FAIL verdict yet | Conditional, sing-box primary | Conditional, sing-box primary | TLS and transport options are engine-validated. |
| Shadowsocks | Conditional | sing-box test runner for adapter-accepted share links; no direct-control FAIL verdict yet | Conditional, sing-box primary | Conditional, sing-box primary | Plugin support is option/runtime dependent. |
| Hysteria v1 | sing-box route | Not yet proven by share-link test adapter; INCONCLUSIVE if not representable | Conditional, sing-box | Conditional, sing-box | UDP and TLS options need live tests. |
| Hysteria2 | sing-box route | sing-box test runner for adapter-accepted share links; no direct-control FAIL verdict yet | Conditional, sing-box | Conditional, sing-box | Obfuscation, port hopping and bandwidth fields are conditional. |
| TUIC | sing-box route | INCONCLUSIVE until dedicated URI/native-config test adapter is added | Conditional, sing-box | Conditional, sing-box | UDP/QUIC live validation required. |
| AnyTLS | sing-box route | INCONCLUSIVE until dedicated URI/native-config test adapter is added | Conditional, sing-box | Conditional, sing-box | Native config validation required. |
| ShadowTLS | sing-box route | INCONCLUSIVE until dedicated URI/native-config test adapter is added | Conditional, sing-box | Conditional, sing-box | Version and credential combinations are conditional. |
| WireGuard | sing-box endpoint route | INCONCLUSIVE until wg-quick/native endpoint test adapter is added | Conditional, sing-box endpoint | Conditional, sing-box endpoint | URI and wg-quick parsing do not prove tunnel operation. |
| SOCKS4/5 | Conditional | Xray path only | Conditional, sing-box | Conditional, sing-box | Authentication variants require fixtures. |
| HTTP/HTTPS proxy | Conditional | Xray path only | Conditional, sing-box | Conditional, sing-box | TLS proxy options require fixtures. |
| SSH | sing-box adapter | INCONCLUSIVE in Xray-only test client | Conditional, sing-box | Conditional, sing-box | Key formats and host-key options require validation. |
| NaiveProxy | sing-box adapter | INCONCLUSIVE in Xray-only test client | Conditional, sing-box | Conditional, sing-box | Native runtime validation required. |
| MASQUE | Xray auxiliary route | Xray test path | Not proven in Probe | Xray native adapter/runtime path | Do not infer support for every MASQUE/WARP mode. |
| XHTTP / SplitHTTP | Xray auxiliary route where converter supports it | Xray test path | Not proven as a complete Probe feature | Not proven as a complete Backend feature | Validate exact Xray transport settings. |
| Clash / Clash.Meta YAML | Supported subset only | Depends on generated Xray-compatible output; otherwise INCONCLUSIVE | Supported subset to sing-box | Supported subset to sing-box | Groups and only explicitly converted proxy types; not full Clash semantics. |
| Native sing-box JSON | sing-box | INCONCLUSIVE until lossless native-config-to-SOCKS test adapter is added | Conditional | Conditional | Supplied route/DNS/endpoints may be normalized for local test inlet. |
| Native Xray JSON | Xray | Xray test path | Not proven for every native schema | Conditional | Native schema is retained and validated by Xray. |
| SSR | Unsupported | INCONCLUSIVE/unsupported | Unsupported | Unsupported | Never downgrade SSR to Shadowsocks. |
| AmneziaWG | Unsupported | INCONCLUSIVE/unsupported | Unsupported | Unsupported | Stock integration does not establish support. |

## Current implementation gaps

### GoatVPN
- Production connection routing has sing-box and Xray engine paths.
- Standard share links accepted by the pinned sing-box adapter are now routed from XrayTestClient through SingBoxAutomatedTestRunner and the isolated :singbox_test process. The runtime accepts only a loopback SOCKS inbound and explicitly rejects TUN inbounds.
- The sing-box test path shares the existing test-slot mutex and Active Health preemption hook. Cancellation interrupts the active measurement and requests native shutdown.
- Current sing-box test scope is standard adapter-accepted share links rendered by ShareLinkParser + SingBoxRenderer. Native sing-box JSON, Clash YAML, WireGuard configs, extended URI forms and other unsupported inputs still return INCONCLUSIVE rather than being incorrectly tested by Xray.
- The current sing-box runner performs a proxied health request and up to two download targets. It does not yet perform an independent direct-cellular control; therefore a failed proxy test is INCONCLUSIVE, never FAIL. Speed PASS/SLOW is provisional until direct-control parity is implemented.
- The separate sing-box IPv6 capability test and the IPv4/IPv6 comparison/switch flow remain unimplemented.
- Physical Redmi Note 9S / Irancell acceptance remains pending.
- Physical Redmi Note 9S / Irancell acceptance remains pending.

### Probe
- Probe has sing-box primary and Xray fallback execution paths.
- A PASS must require native startup plus a proxied HTTP transfer; parser or config-check success is not a PASS.
- Confirm protocol-specific UDP/QUIC, DNS, IPv4/IPv6 and stop/restart behavior on the physical device before advertising full runtime support.

### Backend
- Backend app/tester.py has sing-box and Xray execution paths.
- Explicit native Xray configs route to Xray; supported sing-box/legacy inputs use sing-box first and may use Xray only for an unsupported representation.
- INCONCLUSIVE must not increase failure streaks or be published as a bad server.
- Backend docs must describe this actual dual-core behavior; the older BACKEND_SINGBOX_SHADOW.md title/status is historical and must not be used as the current architecture statement.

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

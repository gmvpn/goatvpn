# Probe multi-engine capability matrix

Status is based on the implementation in this branch (not on live-device results). Primary runtime is the pinned sing-box Android binding **1.14.9**. Auxiliary runtime is the repository-pinned libXray AAR (**Xray Core 26.10.31**, commit `a4a3dff5b20c2faae567b742c172c7b95e75c083`). Probe runs a local SOCKS inbound and does not create a TUN interface. sing-box is preferred when the GM parser/renderer can represent the link; Xray is selected only after local sing-box capability conversion fails. A native start/connectivity failure is not retried in another engine.

## Engine routing

| Stage | Behavior |
|---|---|
| Primary | GM parser + sing-box renderer + `Libbox.checkConfig` + libbox runtime. |
| Auxiliary | libXray share-link conversion + Xray runtime for links not representable by the current GM/sing-box adapter. |
| Fallback boundary | Fallback occurs only during local parse/descriptor/render capability evaluation. A sing-box native startup, SOCKS readiness, health, or speed failure is reported as that engine's result and is not hidden by retrying Xray. |
| Common measurement path | Both engines expose a local SOCKS5 listener; the existing cellular-bound Health and Speed measurement code is shared. |
| Shutdown | The selected engine receives its native stop call; Probe verifies the SOCKS listener has closed. Unverified shutdown poisons the process test slot. |

## Protocols

| Protocol / link form | Parser / adapter | Renderer / runtime | Current scope and limitations |
|---|---|---|---|
| VLESS URI | Supported | Supported, subject to sing-box validation | UUID, TLS, Reality, Vision flow, packet encoding, selected multiplex options and supported transports. Reality requires valid public key / short ID inputs. |
| VMess URI | Supported | Supported, subject to sing-box validation | UUID, alterId, cipher, TLS, selected transport, packet encoding, global padding and authenticated length. Cipher and TLS are parsed separately. |
| Legacy VMess Base64(JSON) | Local compatibility decoder | Adapted to canonical descriptor, then sing-box | Does not invoke or package Xray. Only fields represented by the adapter and renderer are accepted. |
| Trojan URI | Supported | Supported, subject to sing-box validation | Password + TLS, selected transports and multiplex options. TLS is required. |
| Shadowsocks SIP002 / legacy URI | Supported | Supported, subject to sing-box validation | Method/password, password-only compatibility form, selected plugin metadata and multiplex options. Plugin compatibility depends on the exact plugin and options supported by libbox. |
| Hysteria2 / hy2 URI | Supported | sing-box primary; libXray fallback available | Userpass/auth, TLS, SNI/fingerprint/ALPN, Salamander and Gecko obfuscation fields, bandwidth hints, certificate pins, ECH, fragmentation and port hopping where accepted by the selected runtime. |
| SOCKS URI (`socks://`) | libXray share-link converter | Xray 26.10.31 auxiliary | Optional username/password; converted to Xray SOCKS outbound. |
| Xray share-link transport variants | libXray share-link converter | Xray 26.10.31 auxiliary | Xray converter supports RAW/TCP, mKCP, WebSocket, gRPC, HTTPUpgrade and XHTTP/SplitHTTP fields accepted by the pinned Xray core; exact options are validated by the converter and Core. |
| Full sing-box JSON/YAML config, single outbound JSON, outbound JSON array | Native config adapter | sing-box 1.14.9 primary | Preserves supplied DNS, endpoints, rule sets and route options; replaces inbound with local SOCKS, prepends a Probe-only route rule, and validates with `Libbox.checkConfig`. |
| Clash / Clash.Meta YAML | Safe YAML converter | sing-box 1.14.9 primary | Converts supported proxy nodes and the first usable proxy group into native outbounds/selector; unsupported proxy types fail explicitly. |
| Full Xray JSON config | Native JSON adapter | Xray 26.10.31 auxiliary | Preserves Xray config sections and outbounds; replaces inbound with local SOCKS and prepends an inbound-specific route rule to the first proxy outbound. |
| TUIC, AnyTLS, ShadowTLS, Hysteria v1, WireGuard (`wg://`) | Extended URI adapter | sing-box 1.14.9 primary | Maps credentials, TLS, ALPN, SNI, fingerprint, congestion control, relay mode, obfuscation, WireGuard keys/peer/address/reserved fields; final schema validation is performed by libbox. |
| SOCKS4/5, HTTP(S), SSH, NaiveProxy | Extended URI adapter | sing-box 1.14.9 primary | Parses URI credentials and protocol-specific options; NaiveProxy availability depends on the Android libbox build including its optional feature. |
| Full Xray JSON config | libXray share converter | Xray 26.10.31 auxiliary | Accepts Xray JSON containing `outbounds`, projects buildable outbounds through the pinned Xray config builder, and uses the first resulting outbound as the default test route. |

## Transport and feature coverage

| Feature | Status | Notes |
|---|---|---|
| TCP / raw / none | Supported | Normalized to sing-box TCP transport. |
| WebSocket | Supported | Path, host and selected early-data options. |
| gRPC | Supported with restrictions | Service name supported; unsupported authority/mode combinations are rejected. |
| HTTP / H2 transport | Supported with restrictions | HTTP header mode is limited; unsupported header types are rejected. |
| HTTPUpgrade | Supported | Path and host. |
| QUIC transport | Parsed/rendered for supported protocol combinations | Must pass sing-box config validation; this does not mean every protocol can use QUIC. |
| TLS | Supported | Selected SNI, fingerprint, ALPN, insecure, version and ECH options. |
| Reality | VLESS only | VMess/Trojan Reality is not advertised as supported. |
| Multiplex | Selected sing-box modes/options | Conflicting limits and unsupported combinations are rejected. |
| Hysteria2 port hopping / obfuscation | Selected fields supported | Exact options are validated by renderer and embedded libbox. |
| XHTTP / SplitHTTP | Not supported by GM descriptor renderer | Routed to Xray auxiliary when the Xray share-link converter accepts the link; also available through full Xray JSON. |
| ShadowsocksR (SSR) | Not supported | Not supported by either current share-link adapter; never converted to ordinary Shadowsocks. |
| WireGuard endpoints, Snell, Tor, Tailcat and other remaining sing-box outbound/endpoint types | Full sing-box JSON only | Their native JSON configurations can be passed to libbox; dedicated URI adapters are not yet implemented. |

## Parser behavior

- Unknown query parameters are rejected as `UNSUPPORTED_FEATURE`; they are not silently discarded.
- Conflicting repeated scalar query values and conflicting credential/TLS sources are rejected.
- Repeated ALPN values are preserved.
- A successful parse/render is not a connectivity or speed-test PASS. The embedded sing-box validator and the actual network test remain separate stages.
- Protocol support is conditional on the descriptor being valid for sing-box 1.14.9 and on the remote server's configuration.

## Auxiliary Xray runtime

The GoatVPN APK packages the pinned `app/libs/libXray.aar` and exposes `ProbeXrayService` in the isolated `:probe_xray_engine` process under a signature permission. The separate Probe APK packages libbox only and calls that helper over Messenger IPC. This APK boundary also avoids the duplicate gomobile `go.Seq` class found when both AARs were placed in one APK. Install GoatVPN and Probe signed with the same certificate to enable Xray fallback; the selected cellular `Network` is passed to the helper and bound before Xray starts. The Xray converter/runtime remains authoritative for which Xray links and options it accepts; a successful conversion is not proof that a remote endpoint is reachable.

**Coverage is not yet complete for every sing-box/Xray protocol or subscription dialect.** URI adapters cover common VLESS, VMess, Trojan, Shadowsocks, Hysteria/Hysteria2, TUIC, AnyTLS, ShadowTLS, SOCKS, HTTP(S), SSH, NaiveProxy and WireGuard forms. Full native JSON/YAML configs can carry additional sing-box/Xray outbound types, including Snell, Tor, Tailcat and Xray-specific extensions, subject to the pinned runtime build. Clash YAML conversion currently handles common proxy nodes and the first usable group; less common Clash fields/types need additional adapters. SSR and AmneziaWG are not supported by the current stock runtime integration.

## Validation status

| Validation layer | Evidence in this branch | Status |
|---|---|---|
| Parser / renderer unit tests | `:probe:testDebugUnitTest`, including protocol, transport, rejection and normalization cases | CI passed for commit `9c6a67a13b6e53abb3da8a9f50fa0d1835fcd754` (2026-12-16). Re-run after any new commit. |
| Probe APK assembly | `:probe:assembleDebug` | CI passed for the same commit. |
| Emulator / instrumentation | No verified result recorded in this matrix | Not established. |
| Redmi Note 9S + Irancell runtime | Requires installation and execution on the physical device | Not yet performed / not verifiable from GitHub CI. |

## Physical-device acceptance checklist

Run on Redmi Note 9S (Android 12) with Irancell mobile data, Wi-Fi disabled, and the Probe build installed:

1. Capture device model, Android API, app version, build commit and active network transport.
2. Test at least one known-good link for each supported protocol family: VLESS Reality, VMess URI, legacy VMess JSON, Trojan TLS, Shadowsocks, and Hysteria2.
3. For each case record parse result, renderer audit result, `Libbox.checkConfig` result, native service start/stop, SOCKS readiness, health-204 result, download bytes/speed, and final verdict.
4. Test negative fixtures: SSR, XHTTP, unknown query key, invalid Reality key/short ID, conflicting scalar parameters, and malformed credentials. Each must fail explicitly without starting a core.
5. Repeat start/stop cycles and verify that no stale SOCKS listener or poisoned native process is left behind.
6. Verify cellular binding before, during and after each test; abort fail-closed if the cellular network is lost.
7. Export the redacted diagnostic log and attach it with the exact APK/commit used.

A CI-green build is not a substitute for this device acceptance run.

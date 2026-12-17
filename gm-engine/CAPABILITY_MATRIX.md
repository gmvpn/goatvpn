# Probe sing-box capability matrix

Status is based on the implementation in this branch (not on the main branch and not on live-device results). Runtime target is the pinned sing-box Android binding **1.14.9**. Probe runs a local SOCKS inbound and does not create a TUN interface.

## Protocols

| Protocol / link form | Parser / adapter | Renderer / runtime | Current scope and limitations |
|---|---|---|---|
| VLESS URI | Supported | Supported, subject to sing-box validation | UUID, TLS, Reality, Vision flow, packet encoding, selected multiplex options and supported transports. Reality requires valid public key / short ID inputs. |
| VMess URI | Supported | Supported, subject to sing-box validation | UUID, alterId, cipher, TLS, selected transport, packet encoding, global padding and authenticated length. Cipher and TLS are parsed separately. |
| Legacy VMess Base64(JSON) | Local compatibility decoder | Adapted to canonical descriptor, then sing-box | Does not invoke or package Xray. Only fields represented by the adapter and renderer are accepted. |
| Trojan URI | Supported | Supported, subject to sing-box validation | Password + TLS, selected transports and multiplex options. TLS is required. |
| Shadowsocks SIP002 / legacy URI | Supported | Supported, subject to sing-box validation | Method/password, password-only compatibility form, selected plugin metadata and multiplex options. Plugin compatibility depends on the exact plugin and options supported by libbox. |
| Hysteria2 / hy2 URI | Supported | Supported, subject to sing-box validation | Userpass/auth, TLS, SNI/fingerprint/ALPN, Salamander and Gecko obfuscation fields, bandwidth hints, certificate pins, ECH, fragmentation and port hopping where accepted by sing-box 1.14.9. |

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
| XHTTP / SplitHTTP | Not supported | Explicitly rejected; no silent downgrade. |
| ShadowsocksR (SSR) | Not supported | Explicitly rejected; not converted to ordinary Shadowsocks. |
| TUIC, WireGuard, AnyTLS, ShadowTLS and other unlisted protocols | Not implemented by this parser/renderer | Do not assume generic sing-box support implies Probe support. |

## Parser behavior

- Unknown query parameters are rejected as `UNSUPPORTED_FEATURE`; they are not silently discarded.
- Conflicting repeated scalar query values and conflicting credential/TLS sources are rejected.
- Repeated ALPN values are preserved.
- A successful parse/render is not a connectivity or speed-test PASS. The embedded sing-box validator and the actual network test remain separate stages.
- Protocol support is conditional on the descriptor being valid for sing-box 1.14.9 and on the remote server's configuration.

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

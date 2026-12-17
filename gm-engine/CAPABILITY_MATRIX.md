# Probe and GoatVPN engine capability matrix

This matrix distinguishes adapter support from native validation and real connectivity. A successful parse/render is not a runtime PASS.

## Runtime and process boundary

- Primary: sing-box Android binding **1.14.9**.
- Auxiliary: Xray Core **26.10.31**, pinned libXray source `05e464c33d252ee50d4259a4f909ea6c56dbabbb`.
- GoatVPN APK packages `libbox.so`, `libXray.so` and `libxray_jni.so` for arm64-v8a.
- Xray JNI runs in the GoatVpnService process. sing-box Go runtime runs in `:singbox_engine`; AIDL passes the host-owned TUN FD and socket-protection calls.
- GoatVPN Active routing and engine-aware rollback are now wired to `EngineRoutePlanner`.
- The Active/Reserve/General test scheduler is still Xray-based. Sing-box-only/native inputs are now returned as INCONCLUSIVE by the Xray-only candidate and IPv6 test client; these results are not persisted as FAIL, but those configs cannot be promoted until a sing-box-native test path is added.
- The Xray-specific IP-family selector is intentionally paused while sing-box is Active; sing-box-aware IPv4/IPv6 switching remains open.

## Share-link and subscription adapters

| Input / protocol | Adapter | Target engine | Current status / caveat |
|---|---|---|---|
| VLESS | `ShareLinkParser` + `SingBoxRenderer` | sing-box primary | Common TLS/Reality/transport combinations; XHTTP/SplitHTTP routes to Xray when renderer rejects it. |
| VMess URI | shared URI parser | sing-box primary | Legacy Base64(JSON) VMess is routed to Xray converter. |
| Trojan | shared URI parser | sing-box primary | TLS options validated by libbox. |
| Shadowsocks | shared URI parser | sing-box primary | Plugin support depends on exact libbox feature/options. |
| Hysteria2 / hy2 | shared URI parser | sing-box primary | Obfuscation, port hopping and TLS are runtime-validated. |
| TUIC | extended URI parser | sing-box primary | Invalid/unknown options rejected; not sent to Xray. |
| AnyTLS | extended URI parser | sing-box primary | Native config validated by libbox. |
| ShadowTLS | extended URI parser | sing-box primary | Version/password combinations validated by libbox. |
| Hysteria v1 | extended URI parser | sing-box primary | TLS/obfuscation/rate fields validated by libbox. |
| SOCKS4/5, HTTP(S) | extended URI parser | sing-box primary | Credentials and TLS settings retained. |
| SSH | extended URI parser | sing-box primary | Password/private-key and host-key options supported by adapter. |
| NaiveProxy | extended URI parser | sing-box primary | Native config validated by libbox. |
| WireGuard URI / wg-quick | extended URI and wg-quick parsers | sing-box endpoint | Endpoint selector and DNS detour are adapted for production TUN. |
| Clash / Clash.Meta YAML | safe YAML parser | sing-box primary | Common supported proxy subset; unsupported proxy/transport types fail explicitly. |
| MASQUE URI | extended Xray adapter | Xray auxiliary | Converted to Xray-native JSON; valid mixed MASQUE + Xray-compatible share links are merged; pinned Xray core must accept it. |
| XHTTP / SplitHTTP share links | Xray converter | Xray auxiliary | Used when sing-box adapter cannot preserve the requested transport. |
| Base64 subscriptions | shared normalizer | then per-entry routing | Standard and URL-safe Base64; no silent partial extraction. |
| Mixed common + extended sing-box subscription | shared subscription adapter | sing-box primary | Merges outbound/endpoint nodes under a selector; unsupported entries reject the entire conversion. |
| ShadowsocksR (SSR) | unsupported | neither | Explicitly rejected; never downgraded to Shadowsocks. |

## Native configuration formats

| Format | Route | Notes |
|---|---|---|
| Native sing-box JSON | sing-box | Outbounds, endpoints, selectors, DNS and route rules preserved; source inbounds replaced by the app-owned TUN inbound. |
| Native sing-box outbound array / endpoint-only config | sing-box | Endpoint-only WireGuard gets a selector wrapper; libbox validates before start. |
| Native Xray JSON | Xray | Xray outbound schema retained; TUN inbound, fd and app DNS policy injected. |
| Mixed sing-box `type` and Xray `protocol` schema | reject | Ambiguous configs are not guessed. |

## Production lifecycle status

| Capability | State |
|---|---|
| sing-box process isolation | Implemented; physical validation pending |
| TUN FD duplication through AIDL | Implemented; physical validation pending |
| `VpnService.protect()` callback from sing-box process | Implemented; physical validation pending |
| libbox config check before start | Implemented |
| Active engine selection and engine-aware rollback | Implemented |
| sing-box status counters | CommandClient bridge implemented |
| Redacted sing-box logs in diagnostics | Implemented |
| Engine-aware automatic/manual config tests | Not yet implemented |
| sing-box IPv4/IPv6 comparison/switch | Not yet implemented |
| Physical Redmi Note 9S / Irancell acceptance | Not yet completed |

## Acceptance requirements

For each advertised protocol, keep a fixture and record parse, render, native validation, engine selection, native start/stop, TUN ownership, socket protection, DNS A/AAAA, IPv4/IPv6, UDP, download bytes/speed, per-app bypass, engine switch, rollback and crash recovery. Attach the exact APK commit and redacted diagnostics.

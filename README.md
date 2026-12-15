# GoatVPN

Android VPN application written in Kotlin.

## Bootstrap Manager

Bootstrap is the only component responsible for selecting, validating, promoting, and replacing the two persistent config roles.

- **Active** is the only config used by the live VPN core.
- **Reserve** is the single validated fallback candidate.
- All remaining configs belong to the General Pool. There is no multi-entry Standby queue.

The role IDs are persisted in Room (`bootstrap_state`). Config test history is retained independently of role changes.

### Foreground test coordination

All foreground config tests are submitted through `TestCoordinator` and the process-wide `ProcessTestGate`.

Priority order:

1. Active Health / Active recovery
2. Reserve health and failover
3. Reserve discovery
4. Three-way optimization
5. General scan
6. IPv6 maintenance

A three-way optimization (Active, Reserve, General candidate) is submitted as one sequential task. Lower-priority tests cannot run between its measurements. An Active recovery may preempt it. The direct network fingerprint is checked during comparison; a network change invalidates the performance comparison.

### Active Health and result classification

Active Health tests the active tunnel in this order:

1. Cloudflare download through the Active proxy
2. CacheFly download through the same Active proxy if Cloudflare did not pass
3. Direct download over a validated physical non-VPN network if neither proxy target passed

The client timeout allows the complete three-stage health sequence to finish.

- PASS outranks SLOW.
- FAIL, or INCONCLUSIVE with `directHealthy=true`, is evidence against the tested config.
- INCONCLUSIVE with an unhealthy or unknown direct connection is a network/infrastructure uncertainty. It must not increment config failure counters, evict the config, or clear a role.

A valid Active or Reserve must meet the 40 KB/s minimum eligibility floor. General configs are evicted after three consecutive General failures or when their newest valid measured speed is below 40 KB/s. Active and Reserve are protected from pool eviction.

### Initial connection and reconnect

On first connection, or when a previously saved Active cannot be restored:

1. A saved Reserve is validated first and promoted if healthy.
2. If it is unavailable or fails, General candidates are considered using their latest Local/General outcomes and Backend rank.
3. The first healthy candidate becomes Active immediately.
4. Reserve discovery continues separately after Active is established.

On reconnect, persisted history is retained. A saved Active is restored only as a candidate and receives an immediate Active Health check. A saved Reserve receives an early validation check. Speed samples older than one hour are not treated as fresh performance measurements for ranking or adaptive thresholds.

### Background maintenance

WorkManager schedules:

- an immediate, unique maintenance run on app launch;
- a periodic one-hour maintenance run (subject to Android scheduling, Doze, battery restrictions, and force-stop behavior).

A Room-backed maintenance queue and cursor preserve unfinished work between worker executions. A process-wide mutex serializes Worker runs. The process-wide test gate also coordinates VPN-off maintenance with foreground VPN startup; a foreground VPN request preempts background testing.

Backend API/control-plane HTTP requests (excluding the subscription feed) use the protected physical network. Subscription downloads first use the active Android VPN Network and retry through the protected physical network only if the VPN-bound request fails.

### Backend API contract expected by the Android client

The app currently calls:

- `GET /health`
- `POST /api/v1/devices/register`
- `GET /api/v1/configs/best?limit=...&exclude_ids=...&cursor=...`

The config endpoint is expected to return an `items` array and, when pagination is available, a `next_cursor` (or `nextCursor`) value. Each config item should include `id`, `config`, `protocol`, and preferably `rank`, `probe_latency_ms`, `download_speed_kbps`, and `test_duration_ms`.

**Backend compatibility is not yet verified from source.** The Android client sends `exclude_ids` and `cursor`, but the server must implement and return those fields for complete paging beyond the first page. The configured base URL is currently a private-LAN HTTP endpoint sent through the app's protected raw-socket client. Keep that endpoint and its Bearer token on a trusted LAN only; use HTTPS whenever the Backend is reachable over an untrusted network. Subscription downloads use HTTPS: the client tries the active VPN tunnel first and uses a protected direct-network fallback only after a tunnel failure.

## Build

The GitHub Actions workflow builds the debug APK with:

```bash
./gradlew --no-daemon :app:assembleDebug
```

The Bootstrap Manager and its foreground test coordinator are present on `main`.

### Throughput engine and IP-family selection

- Full Active Speed, Reserve/General config throughput tests, three-way comparisons, and the Active IP-family selector use the libXray `downloadTest` RPC engine for comparable proxy-path measurements.
- Lightweight Active/Reserve health probes remain small HTTP checks bound to the Android VPN Network or the isolated Reserve SOCKS proxy. They are liveness checks, not throughput-ranking measurements.
- New Active configs start with `ForceIPv4`. The isolated IP-family selector may request a switch only after two consecutive comparisons in which both IPv4 and IPv6 completed the full 16 KiB sample and one family measured more than 10% faster. Any failed, partial, skipped, or cancelled sample is inconclusive and cannot trigger a switch.
- The selector runs in its own Android process (`:xray_ip_selector`), separate from the live VPN Core, the full-test process, and the health process.
- The main scheduler retains its existing priority and cadence: Active recovery/health, Reserve health/discovery, three-way optimization every five minutes, General scan hourly, and low-priority IPv6 maintenance.

Android's platform HTTP stack permits cleartext only for the local Xray metrics listener at loopback. The custom protected-socket Backend client can still reach a private-LAN HTTP endpoint; that endpoint must remain on a trusted LAN, while any remote/untrusted Backend deployment must use HTTPS. Subscription downloads use HTTPS: the client tries the active VPN tunnel first and uses a protected direct-network fallback only after a tunnel failure.

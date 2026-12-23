# GMVPN Probe — GitHub mobile job queue

Probe is a separate Android application/module. It does not use the main GoatVPN app's VPN service or configuration state.

## Queue contract

The private `gmvpn/gmvpn-backend` repository is the queue transport. The scheduled Backend creates GitHub Issues with labels:

- `probe:queued`: available for a Probe device
- `probe:claimed`: leased to one Probe device
- `probe:completed`: Health/Speed result submitted
- `probe:job`: identifies a GMVPN Probe job

Each issue contains a machine-readable payload with `job_id`, `link_hash`, `config_link`, `protocol`, and required stages `HEALTH` then `SPEED`.

Before testing, the Probe process binds to a validated direct Internet network supplied by Android: **Wi-Fi or cellular data** (including IranCell and MCI/ همراه اول). The request explicitly requires `NET_CAPABILITY_NOT_VPN`; VPN transports are rejected. The controller verifies that the process remains bound to that exact `Network`, that Android still reports Internet validation, and that the route is not a VPN before each test/request and during download loops. GitHub queue calls, libXray native sockets, and Xray tests therefore use the selected underlying Wi-Fi/mobile network rather than the user's personal VPN tunnel. The app never falls back to the default route.

If Wi-Fi or mobile data is lost or changes, the controller remains fail-closed and reacquires a validated direct Wi-Fi/cellular network. It never calls `bindProcessToNetwork(null)` during network-loss recovery (that could restore the default route, including a personal VPN). Manual tests remain queued across temporary network handovers. The process binding is released only after the Probe service and its worker threads have stopped.

## Credential setup

Create a fine-grained personal access token for **only** `gmvpn/gmvpn-backend` with **Issues: Read and write** permission. Do not use the Actions token, a classic full-scope token, or a token with Contents/Actions access.

Paste the token into Probe and select **Save encrypted GitHub Probe token**. Probe encrypts the credential and any unsent result with an AES-GCM key held by Android Keystore. The token is not written to logs or source code. Revoke/rotate it in GitHub if the device is lost.

## Job lifecycle

1. Probe polls the issue queue every 30 seconds while the foreground service is bound to validated direct Wi-Fi or cellular Internet. It fetches all pages oldest-first (100 issues per page), so older queued work is not starved by newer issues.
2. It claims one issue and posts a 60-minute lease comment. Before each config in a batch it verifies ownership and appends a lease renewal. A saved local checkpoint is resumed only while the same Probe still owns a live claim; otherwise the checkpoint is discarded and the backend requeues the expired job.
3. It runs Health and Speed sequentially in one core session. Health retains its existing SOCKS-based request path. Sing-box Speed uses the Probe-specific native libbox method and calls the selected Outbound.DialContext directly; Xray Speed retains its existing SOCKS-based path. Health and Speed are independent, so Speed is still measured when Health fails. The complete sequence has a strict 120-second per-config hard timeout; timeout or unverified core shutdown is INCONCLUSIVE and blocks another core start.
4. Verdicts are tri-state and match Backend semantics:
   - **PASS**: Health's proxied HTTP 204 and complete 8 KiB transfer both succeed. This is the acceptance verdict.
   - **FAIL**: both independent proxy targets fail while the direct Internet control succeeds.
   - **INCONCLUSIVE**: direct connectivity/path cannot be verified, a stage times out, or Xray infrastructure/shutdown is uncertain.
   - Speed is a separate metric. Sing-box uses Hiddify Core's Cloudflare GET algorithm with a fixed 1 MiB target, 32 KiB read buffer, 1-second/quarter-size warm-up, warm-up exclusion rule, and 30s + size/256 KiB timeout (34 seconds for 1 MiB). Xray retains the legacy 256 KiB SOCKS-based speed test. There is no minimum-speed threshold in the Probe verdict.
   - A confirmed Health PASS remains the overall PASS even if Speed fails or times out; its Speed verdict is retained separately. Speed is skipped only if the per-config deadline or an infrastructure failure prevents the stage from starting.
5. Probe posts one structured result comment with overall/Health/Speed verdicts, speed, TTFB, duration, failure reason, probe ID, and network metadata (WIFI/CELLULAR, process binding and VPN bypass).
6. The result is encrypted locally before upload. If upload fails, it remains pending and is retried on later queue polls.
7. Backend validates the job/config hash, winning claim and Probe ID, schema version, verdict combination, result timestamp, and verified process-bound direct-network metadata (Wi-Fi or cellular, with VPN bypass) before importing the result into `probe_results`. The result does not overwrite the Backend Xray test record. Only a fresh Probe Health PASS associated with the latest Backend Xray PASS can authorize subscription publication; Speed remains an independent metric.
8. Backend requeues an expired/abandoned claim. If a batch report is only partly valid, accepted results remain stored, the incomplete issue is closed as rejected, and only missing/invalid config jobs are released for fresh job IDs and claims. Replayed identical results are treated idempotently.

## Build

From the repository root:

```bash
./gradlew --no-daemon :probe:assembleDebug
```

The Probe build downloads the custom sing-box v1.14.9 AAR from the public GitHub Release keyed to the exact native Go patch SHA-256. Gradle verifies the AAR checksum before compiling; it does not silently fall back to the stock libbox, which lacks the direct-outbound Probe method.

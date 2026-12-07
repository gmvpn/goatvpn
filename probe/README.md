# GMVPN Probe — GitHub mobile job queue

Probe is a separate Android application/module. It does not use the main GoatVPN app's VPN service or configuration state.

## Queue contract

The private `gmvpn/gmvpn-backend` repository is the queue transport. The scheduled Backend creates GitHub Issues with labels:

- `probe:queued`: available for a Probe device
- `probe:claimed`: leased to one Probe device
- `probe:completed`: Health/Speed result submitted
- `probe:job`: identifies a GMVPN Probe job

Each issue contains a machine-readable payload with `job_id`, `link_hash`, `config_link`, `protocol`, and required stages `HEALTH` then `SPEED`.

The Probe process must first bind to the verified IranCell mobile-data network (PLMN 43235), explicitly requiring Android's `NET_CAPABILITY_NOT_VPN`. The controller rejects VPN transports, verifies the process is still bound to that exact cellular `Network`, and checks the binding/carrier before each probe request and transfer. All GitHub queue calls, libXray native sockets, and Xray tests then use that process-bound underlying cellular network rather than the personal VPN tunnel. The app does not fall back to Wi-Fi, the default route, or a VPN.

If cellular is lost, the controller keeps the process fail-closed, clears the stale network callback so a new cellular request can be made, and blocks testing until a fresh direct IranCell network is acquired and verified. It never calls `bindProcessToNetwork(null)` during a network-loss recovery (that would restore the default route). The process binding is released only after the Probe service and its worker threads have stopped.

## Credential setup

Create a fine-grained personal access token for **only** `gmvpn/gmvpn-backend` with **Issues: Read and write** permission. Do not use the Actions token, a classic full-scope token, or a token with Contents/Actions access.

Paste the token into Probe and select **Save encrypted GitHub Probe token**. Probe encrypts the credential and any unsent result with an AES-GCM key held by Android Keystore. The token is not written to logs or source code. Revoke/rotate it in GitHub if the device is lost.

## Job lifecycle

1. Probe polls the issue queue every 30 seconds while the foreground service is connected to IranCell. It fetches all pages oldest-first (100 issues per page), so older queued work is not starved by newer issues.
2. It claims one issue and posts a 60-minute lease comment. Before each config in a batch it verifies ownership and appends a lease renewal. A saved local checkpoint is resumed only while the same Probe still owns a live claim; otherwise the checkpoint is discarded and the backend requeues the expired job.
3. It runs Health; Speed runs only after Health passes. Xray is started/stopped for each stage. The complete Health+Speed sequence has a strict 120-second per-config hard timeout; timeout or unverified Xray shutdown is INCONCLUSIVE and blocks another core start.
4. Verdicts are tri-state and match Backend semantics:
   - **PASS**: Health's proxied HTTP 204 and complete 8 KiB transfer both succeed. This is the acceptance verdict.
   - **FAIL**: both independent proxy targets fail while the direct IranCell control succeeds.
   - **INCONCLUSIVE**: direct connectivity/path cannot be verified, a stage times out, or Xray infrastructure/shutdown is uncertain.
   - Speed is a separate metric: a complete 256 KiB proxy transfer is Speed PASS; incomplete/failed proxy transfers with healthy direct control are Speed FAIL; an unavailable direct control is Speed INCONCLUSIVE. There is no minimum-speed threshold.
   - A confirmed Health PASS remains the overall PASS even if Speed fails or times out; its Speed verdict is retained separately. Speed is SKIPPED only when Health did not PASS.
5. Probe posts one structured result comment with overall/Health/Speed verdicts, speed, TTFB, duration, failure reason, probe ID, and cellular metadata.
6. The result is encrypted locally before upload. If upload fails, it remains pending and is retried on later queue polls.
7. Backend validates the job/config hash, winning claim and Probe ID, schema version, verdict combination, result timestamp, and verified process-bound IranCell metadata before importing the result into `probe_results`. The result does not overwrite the Backend Xray test record. Only a fresh Probe Health PASS associated with the latest Backend Xray PASS can authorize subscription publication; Speed remains an independent metric.
8. Backend requeues an expired/abandoned claim. If a batch report is only partly valid, accepted results remain stored, the incomplete issue is closed as rejected, and only missing/invalid config jobs are released for fresh job IDs and claims. Replayed identical results are treated idempotently.

## Build

From the repository root:

```bash
./gradlew --no-daemon :probe:assembleDebug
```

# GMVPN Probe — three-worker Hiddify Core queue

Probe is a separate Android application/module. It does not use GoatVPN's VPN service or configuration state. The coordinator owns the GitHub queue and selects one validated direct Wi-Fi/cellular network. Three dedicated Android worker processes perform proxy downloads concurrently.

## Parallel execution model

- A backend batch remains one leased queue job. Probe preserves its config order and processes it in groups of up to three.
- Each group is dispatched concurrently to three isolated Android processes: `:probe_core_1`, `:probe_core_2`, and `:probe_core_3`.
- Each process owns one Hiddify Core runtime, PlatformInterface, gRPC endpoint, listener ports, config/temp/working directories, network binding, and diagnostics identity. No native Core instance is shared between workers.
- Each worker's first assigned profile uses Core Start. Later profiles assigned to that same worker use Hiddify's official HotReload path. A rejected/uncertain HotReload follows the Core's verified stop/restart safety path; an unverified Core is never reused.
- Worker ports and filesystem paths are unique. Each worker receives a one-third share of the former per-Core memory budget (one twelfth of device RAM), preventing three independent quarter-RAM limits from overcommitting the device.
- The coordinator waits for all results in a group before advancing the durable checkpoint. If a worker group times out, the checkpoint remains at the beginning of that group and the group is retried; partial results are not accidentally attributed to the next configs.
- The three worker results are reassembled in original queue order, checkpointed locally, and submitted through the existing authenticated backend batch-report path. Each result includes the job/config identity, SHA-256 when available, shared parallel run ID, worker ID/PID, Download verdict/bytes/speed/TTFB/duration, and the worker's verified network metadata.
- Manual tests are deferred until the automatic batch finishes and the worker processes have acknowledged Core shutdown. Worker processes also have an idle timeout as a recovery guard if the coordinator disappears.

## Download verdict

Automatic queue testing is Download-only. Health is explicitly `SKIPPED` and is not a publication gate. Each proxy is tested using the pinned Hiddify Core official DownloadTest with a fixed **512 KiB** target. A result is PASS/FAIL/INCONCLUSIVE according to the existing Probe speed policy and independent direct-network control; local parser, setup, network-binding, or Core lifecycle uncertainty is INCONCLUSIVE rather than a false proxy failure.

## Direct network and isolation

Before dispatch, the coordinator binds to one Android-validated direct Internet network: Wi-Fi or cellular (including MCI and MTN). Each worker independently binds to that same physical network and verifies its network ID, transport, subscription ID, process binding, and VPN bypass before and after the download. VPN transports are excluded. A handover invalidates measurements rather than silently switching routes.

Each worker process has its own Hiddify platform bridge and DNS transport bound to its selected physical Network. It does not create a second VPN/TUN interface. Worker logs include the shared run ID, worker ID, PID, and per-config identity; share links and credentials remain redacted by the diagnostics logger.

## Queue and recovery

1. Probe polls the backend GitHub Issues queue while the coordinator foreground service is bound to a validated direct network.
2. It claims one batch and renews the lease while work is running.
3. It validates each saved config fingerprint before dispatch.
4. It runs groups of up to three downloads concurrently, checkpoints only complete groups, and preserves earlier completed groups if a later group must retry.
5. After all configs complete, it submits the complete ordered result array using the existing backend report endpoint. Failed uploads remain encrypted locally for retry.
6. If a worker fails independently, that config is reported INCONCLUSIVE while the other workers' results remain valid. If the group itself times out or ownership/network validation is lost, the current group is not checkpointed as complete.

## Credential setup

Create a fine-grained personal access token for **only** `gmvpn/gmvpn-backend` with **Issues: Read and write** permission. Do not use the Actions token, a classic full-scope token, or a token with Contents/Actions access.

Paste the token into Probe and select **Save encrypted GitHub Probe token**. Probe encrypts the credential and unsent result with an AES-GCM key held by Android Keystore. The token is not written to logs or source code. Revoke/rotate it in GitHub if the device is lost.

## Build

From the repository root:

```bash
./gradlew --no-daemon :probe:assembleDebug
```

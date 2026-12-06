# GMVPN Probe — GitHub mobile job queue

Probe is a separate Android application/module. It does not use the main GoatVPN app's VPN service or configuration state.

## Queue contract

The `gmvpn/gmvpn-backend` repository is the queue transport. The scheduled Backend creates GitHub Issues with labels:

- `probe:queued`: available for a Probe device
- `probe:claimed`: leased to one Probe device
- `probe:completed`: Health/Speed result submitted
- `probe:job`: identifies a GMVPN Probe job

Each issue contains a machine-readable payload with `job_id`, `link_hash`, `config_link`, `protocol`, and required stages `HEALTH` then `SPEED`.

The Probe process must first bind to the verified IranCell mobile-data network (PLMN 43235). All GitHub queue calls and Xray tests then use that process-bound network. The app does not fall back to Wi-Fi or the personal VPN.

## Credential setup

While signed in as the `gmvpn` repository owner, create a fine-grained personal access token for **only** `gmvpn/gmvpn-backend` with **Issues: Read and write** permission. The wake-up workflow deliberately rejects Issues created by any other account. Do not use the Actions token, a classic full-scope token, or a token with Contents/Actions access.

Paste the token into Probe and select **Save encrypted GitHub Probe token**. Probe encrypts the credential and any unsent result with an AES-GCM key held by Android Keystore. The token is not written to logs or source code. Revoke/rotate it in GitHub if the device is lost.

## Job lifecycle

1. Probe polls the issue queue every 30 seconds while the foreground service is connected to IranCell.
2. It claims one issue and posts a 15-minute lease comment.
3. It runs Health; Speed runs only after Health passes. Xray is started/stopped for each stage.
4. Probe posts one structured result comment with statuses, speed, TTFB, duration, failure reason, probe ID, and cellular metadata.
5. The result is encrypted locally before upload. If upload fails, it remains pending and is retried on later queue polls.
6. Backend imports the result into its separate `probe_results` table. It does not overwrite the Backend Xray test record.
7. Backend requeues an expired/abandoned claim.

## Build

From the repository root:

```bash
./gradlew --no-daemon :probe:assembleDebug
```


## Backend scheduler wake-up

While the foreground service is connected to verified IranCell, Probe also checks the
backend scheduler status every 30 seconds. When SQLite reports that the next cycle is
due, Probe creates one labelled GitHub Issue using the same Issues-only credential.
The backend's `issues.opened` workflow accepts only requests created by the
`gmvpn` repository owner with the dedicated request marker. It calls the existing
scheduled workflow with `force=true`; no Actions token or Contents permission is
stored on the phone.

Open wake-up requests are deduplicated on GitHub. The backend additionally compares
the request creation timestamp with the last completed cycle, so a delayed Actions
runner cannot start a duplicate cycle if Cron already completed the requested work.
The existing SQLite lease remains authoritative and still prevents concurrent runs.

# Unified Xray Core Version

GoatVPN is pinned to the same Xray Core source revision as the GMVPN backend and Android Probe.

- Xray Core release: `26.10.31`
- Xray Core source commit: `a4a3dff5b20c2faae567b742c172c7b95e75c083`
- libXray source tag: `v1.261031.0`
- libXray source: `https://github.com/XTLS/libXray/tree/v1.261031.0`

The machine-readable pin is `toolchain/xray-version.env`. The app currently consumes `app/libs/libXray.aar`; its provenance is recorded in `app/libs/libXray.version`. When changing the Xray pin, rebuild that AAR from the exact libXray tag and update both files together.

The backend Linux release `v26.10.31` and the Xray Core dependency used by libXray `v1.261031.0` resolve to the same Xray Core commit. Platform-specific binaries/wrappers are expected; the underlying core source revision must remain identical.

Do not add sing-box or another fallback core to the production app or Probe. Any config unsupported by the pinned Xray version must be explicitly classified as unsupported rather than silently tested by a different engine.

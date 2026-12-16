# GM Engine source pin

This module vendors the Kotlin renderer from:

- Repository: https://github.com/gmvpn/gmvpn-engine
- Commit: `cd5300f9954eafaa48b02c55cf7c95bcf7d2df51`
- Source path: `engine-kotlin/src/main/kotlin/com/gmvpn/engine/SingBoxRenderer.kt`
- Engine protocol target: sing-box 1.14.9

The vendored source is a temporary build-time integration pin. Update it only from a reviewed GM Engine commit and keep this provenance record synchronized. The Probe shadow adapter renders/validates configuration only; it does not start sing-box or replace Xray.

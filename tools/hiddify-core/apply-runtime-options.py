#!/usr/bin/env python3
"""Apply GoatVPN's small, pinned Hiddify Core runtime-options extension."""

from pathlib import Path


def replace_once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected exactly one source marker, found {count}")
    return source.replace(old, new, 1)


config_path = Path("hiddify-core/v2/config/hiddify_option.go")
config_source = config_path.read_text()
if "func SetRuntimeOptions(" in config_source:
    raise SystemExit("Hiddify config runtime-options patch is already applied")

config_source = replace_once(
    config_source,
    '\t"strings"\n\n\tC "github.com/sagernet/sing-box/constant"',
    '\t"strings"\n\t"sync"\n\n\tC "github.com/sagernet/sing-box/constant"',
    "config sync import",
)
runtime_defaults = """var runtimeOptionsMu sync.RWMutex
var runtimeOptionsSet bool
var runtimeEnableTun bool
var runtimeMixedPort uint16
var runtimeClashApiPort uint16

// SetRuntimeOptions sets per-process defaults before a profile is parsed.
// Android hosts multiple isolated Hiddify processes; each needs its own
// loopback proxy and Clash API ports, while only the production VPN process
// is allowed to create a TUN.
func SetRuntimeOptions(enableTun bool, mixedPort uint16, clashApiPort uint16) {
\truntimeOptionsMu.Lock()
\truntimeEnableTun = enableTun
\truntimeMixedPort = mixedPort
\truntimeClashApiPort = clashApiPort
\truntimeOptionsSet = true
\truntimeOptionsMu.Unlock()
}

"""
config_source = replace_once(
    config_source,
    ')\n\n// The values of HiddifyOptions.DefaultProxy',
    ')\n\n' + runtime_defaults + '// The values of HiddifyOptions.DefaultProxy',
    "config runtime defaults insertion",
)
config_source = replace_once(
    config_source,
    'func DefaultHiddifyOptions() *HiddifyOptions {\n\treturn &HiddifyOptions{',
    'func DefaultHiddifyOptions() *HiddifyOptions {\n\toptions := &HiddifyOptions{',
    "DefaultHiddifyOptions declaration",
)
config_tail = """\t\tUseXrayCoreWhenPossible: false,
\t}
}
"""
runtime_tail = """\t\tUseXrayCoreWhenPossible: false,
\t}
\truntimeOptionsMu.RLock()
\tif runtimeOptionsSet {
\t\toptions.InboundOptions.EnableTun = runtimeEnableTun
\t\toptions.InboundOptions.MixedPort = runtimeMixedPort
\t\toptions.InboundOptions.TProxyPort = 0
\t\toptions.InboundOptions.RedirectPort = 0
\t\toptions.InboundOptions.DirectPort = 0
\t\toptions.InboundOptions.LanSharingPort = 0
\t\toptions.EnableClashApi = runtimeClashApiPort > 0
\t\toptions.ClashApiPort = runtimeClashApiPort
\t\toptions.RouteOptions.BypassLAN = true
\t}
\truntimeOptionsMu.RUnlock()
\treturn options
}
"""
config_source = replace_once(config_source, config_tail, runtime_tail, "DefaultHiddifyOptions runtime override")
config_path.write_text(config_source)

ffi_path = Path("hiddify-core/platform/ffi/core.go")
ffi_source = ffi_path.read_text()
if "func SetRuntimeOptions(" in ffi_source:
    raise SystemExit("Hiddify FFI runtime-options function is already applied")
ffi_source = replace_once(
    ffi_source,
    'import (\n\thcore "github.com/hiddify/hiddify-core/v2/hcore"',
    'import (\n\t"fmt"\n\thcommon "github.com/hiddify/hiddify-core/v2/hcommon"\n\t"github.com/hiddify/hiddify-core/v2/config"\n\thcore "github.com/hiddify/hiddify-core/v2/hcore"',
    "FFI config import",
)
ffi_source = replace_once(
    ffi_source,
    '}\n\n// Setup sets up a core that runs no VPN',
    '}\n\n// SetRuntimeOptions configures Android process-local TUN and loopback ports before Setup/Start.\n// A mixedPort of 0 disables the local mixed listener; a clashApiPort of 0 disables the Clash API.\nfunc SetRuntimeOptions(enableTun bool, mixedPort int32, clashApiPort int32) {\n\tconfig.SetRuntimeOptions(enableTun, uint16(mixedPort), uint16(clashApiPort))\n}\n\n// Setup sets up a core that runs no VPN',
    "FFI runtime-options function insertion",
)
ffi_path.write_text(ffi_source)

# Export Hiddify's official protected-profile parser through gomobile. Parse
# validates the profile and stores the normalized/protected representation at
# configPath; Start then receives that same path, as in Hiddify Next.
ffi_source = ffi_path.read_text()
if "func ParseConfig(" in ffi_source:
    raise SystemExit("Hiddify FFI profile parser is already applied")
ffi_source = replace_once(
    ffi_source,
    'func Start(configPath string, configContent string) error {',
    '''// ParseConfig follows the same protected-profile parser used by Hiddify Next's
 // CoreService.Parse. It validates and normalizes the profile, preserves protected
 // content, and writes the parsed/stored representation to configPath for Start.
 func ParseConfig(configContent string, configPath string, hwid string, password string, unlock bool) (string, error) {
     if configPath == "" {
         return "", fmt.Errorf("Hiddify profile config path is empty")
     }
     response, err := hcore.Parse(libbox.BaseContext(nil), &hcore.ParseRequest{
         Content: configContent,
         ConfigPath: configPath,
         TempPath: configPath,
         Hwid: hwid,
         Password: password,
         Unlock: unlock,
     })
     if err != nil {
         return "", err
     }
     if response == nil {
         return "", fmt.Errorf("Hiddify profile parser returned no response")
     }
     if response.ResponseCode != hcommon.ResponseCode_OK {
         return "", fmt.Errorf("Hiddify profile parser rejected profile (needPassword=%t): %s", response.NeedPassword, response.Message)
     }
     if response.SkippedLinks > 0 {
         hcore.Log(hcore.LogLevel_WARNING, hcore.LogType_CONFIG,
             fmt.Sprintf("Profile parser skipped %d links; first reason: %s", response.SkippedLinks, response.SkippedReason))
     }
     // Content is empty for full-protection profiles by design. In that case
     // Parse has stored the protected source at configPath and Start reads it there.
     return response.Content, nil
 }

 func Start(configPath string, configContent string) error {''',
    "FFI profile parser insertion",
)
if "hcore.Parse(libbox.BaseContext(nil)" not in ffi_source:
    raise SystemExit("Hiddify official protected-profile parser call was not applied")
ffi_path.write_text(ffi_source)

print("Applied Hiddify runtime options and exported Hiddify's official protected-profile parser through Android FFI.")

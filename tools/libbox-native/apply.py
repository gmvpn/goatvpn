#!/usr/bin/env python3
"""Apply GoatVPN's DNS-group extension to the pinned upstream sing-box source."""
from pathlib import Path
import shutil
import sys

root = Path(sys.argv[1] if len(sys.argv) > 1 else "sing-box")
if not (root / "go.mod").is_file():
    raise SystemExit(f"sing-box source not found at {root}")

def replace_once(path: str, old: str, new: str) -> None:
    target = root / path
    source = target.read_text(encoding="utf-8")
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"expected exactly one patch anchor in {path}, found {count}")
    target.write_text(source.replace(old, new, 1), encoding="utf-8")

group_source = Path(__file__).with_name("dns_group.go")
shutil.copyfile(group_source, root / "dns/transport/group.go")
group_test_source = Path(__file__).with_name("dns_group_test.go")
shutil.copyfile(group_test_source, root / "dns/transport/group_goatvpn_test.go")

replace_once(
    "constant/dns.go",
    '\tDNSTypeOpenVPN     = "openvpn"\n',
    '\tDNSTypeOpenVPN    = "openvpn"\n\tDNSTypeGroup      = "group"\n',
)
replace_once(
    "constant/dns.go",
    'const (\n\tDNSProviderAliDNS',
    'const (\n\tDNSGroupModeParallel   = "parallel"\n\tDNSGroupModeSequential = "sequential"\n\tDNSGroupModeStable     = "stable"\n\tDNSGroupModeFastest    = "fastest"\n)\n\nconst (\n\tDNSProviderAliDNS',
)

tick = chr(96)
group_options = "\n".join([
    "type GroupDNSServerOptions struct {",
    '\tServers       []string           ' + tick + 'json:"servers" reference:"dns_server"' + tick,
    '\tMode          string             ' + tick + 'json:"mode,omitempty" enum:"parallel,sequential,stable,fastest"' + tick,
    '\tIgnoreRanges  []badoption.Prefix ' + tick + 'json:"ignore_ranges,omitempty"' + tick,
    '\tErrorTTL      badoption.Duration ' + tick + 'json:"error_ttl,omitempty"' + tick,
    '\tWinTTL        badoption.Duration ' + tick + 'json:"win_ttl,omitempty"' + tick,
    '\tMemberTimeout badoption.Duration ' + tick + 'json:"member_timeout,omitempty"' + tick,
    "}",
])
replace_once(
    "option/dns.go",
    "type FakeIPDNSServerOptions struct {",
    group_options + "\n\ntype FakeIPDNSServerOptions struct {",
)
replace_once(
    "include/registry.go",
    "\ttransport.RegisterHTTPS(registry)\n",
    "\ttransport.RegisterHTTPS(registry)\n\ttransport.RegisterGroup(registry)\n",
)
print("Applied GoatVPN DNS group extension to sing-box v1.14.9")

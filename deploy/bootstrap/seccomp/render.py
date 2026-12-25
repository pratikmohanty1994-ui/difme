#!/usr/bin/env python3
"""ledger-client.json: the container runtime's default sandbox plus io_uring, for the two services that talk to TigerBeetle
(cmd-svc, qry-svc). TigerBeetle's client does its network I/O through io_uring only, and the default profile refuses those
calls, so the client ends the whole process ("io_uring is not available"; cluster run 21, 2026-12-25).

The source is the public default profile (github.com/moby/profiles, Apache-2.0) at a fixed commit. The kubelet hands the file
to runc as it is: "only with capability X" would be read as "always". So those rules are left out (our containers have no
capabilities), and the rules for the kernels and processors we run on are written plainly.

  render.py          write the file from the pinned source (needs the network)
"""
import json
import pathlib
import urllib.request

COMMIT = "8c7b0d245fcc96dcb12ded02e1c2a976933cda90"
SOURCE = f"https://raw.githubusercontent.com/moby/profiles/{COMMIT}/seccomp/default.json"
IO_URING = ["io_uring_enter", "io_uring_register", "io_uring_setup"]
ARCHES = {"amd64", "arm64"}


def render(source):
    rules = []
    for r in source["syscalls"]:
        only, never = r.get("includes", {}), r.get("excludes", {})
        if only.get("caps") or (only.get("arches") and not ARCHES & set(only["arches"])) or (never.get("arches") and ARCHES <= set(never["arches"])):
            continue
        rules.append({k: v for k, v in r.items() if k in ("names", "action", "errnoRet", "args")})
    rules.append({"names": IO_URING, "action": "SCMP_ACT_ALLOW"})
    return {"defaultAction": source["defaultAction"], "defaultErrnoRet": source["defaultErrnoRet"],
            "architectures": ["SCMP_ARCH_X86_64", "SCMP_ARCH_X86", "SCMP_ARCH_X32", "SCMP_ARCH_AARCH64", "SCMP_ARCH_ARM"],
            "syscalls": rules}


if __name__ == "__main__":
    with urllib.request.urlopen(SOURCE, timeout=30) as f:
        profile = render(json.load(f))
    pathlib.Path(__file__).with_name("ledger-client.json").write_text(json.dumps(profile, indent=1) + "\n")

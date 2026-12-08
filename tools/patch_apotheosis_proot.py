#!/usr/bin/env python3
"""Install a host-CPython wrapper that execs the packaged Android PRoot CLI.

The wrapper runs under the already-packaged Android CPython executable, sets
PRoot's app environment, then execs pr-cli. PRoot therefore inherits the
CommunicationMod stdin/stdout pipes directly; no wrapper text can pollute the
agent's line-based protocol.
"""
from __future__ import annotations

import sys
from pathlib import Path

WRAPPER = r'''from __future__ import annotations

import argparse
import os
import sys


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--native-lib-dir", required=True)
    parser.add_argument("--prefix", required=True)
    parser.add_argument("--home", required=True)
    parser.add_argument("--cache", required=True)
    parser.add_argument("--package", required=True)
    parser.add_argument("--data-root", required=True)
    parser.add_argument("--dns-servers", default="")
    parser.add_argument("--job", required=True)
    args = parser.parse_args()

    native_dir = os.path.abspath(args.native_lib_dir)
    data_root = os.path.abspath(args.data_root)
    cli = os.path.join(native_dir, "libpr-cli.so")
    for name in ("libpr-cli.so", "libproot.so", "libproot-loader.so"):
        path = os.path.join(native_dir, name)
        if not os.path.isfile(path):
            raise FileNotFoundError("Packaged PRoot binary is missing: " + path)

    guest_root = "/opt/apotheosis"
    if not args.job.startswith(guest_root + "/"):
        raise ValueError("The agent job path must be inside " + guest_root)
    relative_job = args.job[len(guest_root) + 1:]
    host_job = os.path.join(data_root, relative_job)
    if not os.path.isfile(host_job):
        raise FileNotFoundError("Agent job file is missing: " + host_job)

    env = os.environ.copy()
    env.update({
        "APP_PREFIX": os.path.abspath(args.prefix),
        "APP_HOME": os.path.abspath(args.home),
        "APP_PACKAGE": args.package,
        "PROOT_NO_SECCOMP": "1",
        "PROOT_TMP_DIR": os.path.abspath(args.cache),
        "TMPDIR": os.path.abspath(args.cache),
        "HOME": os.path.abspath(args.home),
        "PATH": os.path.join(os.path.abspath(args.prefix), "bin") + ":/system/bin:/system/xbin",
        "LANG": "C.UTF-8",
        "TERM": "xterm-256color",
    })

    if args.dns_servers:
        env["APP_DNS_SERVERS"] = args.dns_servers

    command = [
        cli,
        "login", "debian",
        "--user", "root",
        "--custom-bind", data_root + ":" + guest_root,
        "--",
        "/usr/bin/env",
        "OMP_NUM_THREADS=2",
        "MKL_NUM_THREADS=2",
        "OPENBLAS_NUM_THREADS=2",
        "PYTHONPATH=" + guest_root + "/python",
        guest_root + "/venv/bin/python",
        "-m", "sts_bridge.agent",
        args.job,
    ]
    os.execve(cli, command, env)


if __name__ == "__main__":
    main()
'''


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("usage: patch_apotheosis_proot.py path/to/site-packages/sts_bridge")
    package_dir = Path(sys.argv[1])
    if not package_dir.is_dir():
        raise SystemExit(f"Apotheosis bridge package directory not found: {package_dir}")
    target = package_dir / "proot_wrapper.py"
    compile(WRAPPER, str(target), "exec")
    target.write_text(WRAPPER, encoding="utf-8")
    print(f"Installed PRoot CommunicationMod wrapper: {target}")


if __name__ == "__main__":
    main()

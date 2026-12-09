#!/usr/bin/env python3
"""Add bounded progress output to the upstream NumPy parity loop without changing its math."""
from __future__ import annotations

import sys
from pathlib import Path


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("usage: patch_apotheosis_greedy_progress.py path/to/site-packages/sts_bridge")
    package_dir = Path(sys.argv[1])
    target = package_dir / "net.py"
    if not target.is_file():
        raise SystemExit(f"Upstream Apotheosis NumPy policy module not found: {target}")

    source = target.read_text(encoding="utf-8")
    start = source.index("def check_parity(")
    end = source.index("\ndef _critics_unrefit(", start)
    section = source[start:end]
    old = "    for i in range(n):\n"
    new = (
        "    print(f\"APOTHEOSIS_GREEDY_PARITY_PROGRESS:0/{n}\", flush=True)\n"
        "    progress_step = max(1, n // 20)\n"
        "    for i in range(n):\n"
        "        if i and (i % progress_step == 0 or i + 1 == n):\n"
        "            print(f\"APOTHEOSIS_GREEDY_PARITY_PROGRESS:{i + 1}/{n}\", flush=True)\n"
    )
    if section.count(old) != 1:
        if "APOTHEOSIS_GREEDY_PARITY_PROGRESS:" in section:
            print("Greedy parity progress is already installed")
            return
        raise SystemExit("Expected exactly one parity observation loop; refusing an unsafe patch")
    section = section.replace(old, new, 1)
    target.write_text(source[:start] + section + source[end:], encoding="utf-8")
    compile(target.read_text(encoding="utf-8"), str(target), "exec")
    print(f"Installed Greedy parity progress reporting: {target}")


if __name__ == "__main__":
    main()

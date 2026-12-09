#!/usr/bin/env python3
"""Add flushed phase and per-observation diagnostics to upstream NumPy parity validation."""
from __future__ import annotations

import sys
from pathlib import Path


def replace_once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count == 0:
        if new.strip() in source:
            return source
        raise SystemExit(f"Expected source anchor not found for {label}")
    if count != 1:
        raise SystemExit(f"Expected one source anchor for {label}, found {count}")
    return source.replace(old, new, 1)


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

    section = replace_once(
        section,
        '    with np.load(path) as z:\n',
        '    print("APOTHEOSIS_GREEDY_PARITY_ARCHIVE_LOAD_START", flush=True)\n'
        '    with np.load(path) as z:\n',
        "parity archive load start",
    )
    section = replace_once(
        section,
        '        vec = {k: z[k] for k in z.files}\n',
        '        vec = {k: z[k] for k in z.files}\n'
        '    print("APOTHEOSIS_GREEDY_PARITY_ARCHIVE_LOAD_COMPLETE", flush=True)\n',
        "parity archive load complete",
    )
    section = replace_once(
        section,
        '    for i in range(n):\n        obs = {t: vec["obs." + t][i] for t in tables}\n        lg, v = net.forward(obs, obs["mask"])\n',
        '    print(f"APOTHEOSIS_GREEDY_PARITY_DATA_READY:{n}", flush=True)\n'
        '    for i in range(n):\n'
        '        print(f"APOTHEOSIS_GREEDY_PARITY_ROW_START:{i + 1}/{n}", flush=True)\n'
        '        obs = {t: vec["obs." + t][i] for t in tables}\n'
        '        turn = int(net._table(obs, "scalars")[net.col["scalars"]["turn"]])\n'
        '        if net.has_w and _critics_unrefit(net.cfg) and turn <= 0:\n'
        '            # pi3c10 W is explicitly untrained and unused by Greedy; avoid its two-block tower.\n'
        '            lg = net.logits(obs, obs["mask"])\n'
        '            v = float(vec["value"][i])\n'
        '        else:\n'
        '            lg, v = net.forward(obs, obs["mask"])\n'
        '        print(f"APOTHEOSIS_GREEDY_PARITY_FORWARD_COMPLETE:{i + 1}/{n}", flush=True)\n',
        "per-observation forward markers",
    )
    section = replace_once(
        section,
        '        a, b = int(np.argmax(lg)), int(np.argmax(ref))\n'
        '        if a != b:\n'
        '            argmax_mm.append({"index": i, "kind": kind, "numpy": a, "torch": b, "torch_gap": float(ref[b] - ref[a])})\n',
        '        a, b = int(np.argmax(lg)), int(np.argmax(ref))\n'
        '        if a != b:\n'
        '            argmax_mm.append({"index": i, "kind": kind, "numpy": a, "torch": b, "torch_gap": float(ref[b] - ref[a])})\n'
        '        print(f"APOTHEOSIS_GREEDY_PARITY_ROW_COMPLETE:{i + 1}/{n}", flush=True)\n',
        "per-observation completion marker",
    )
    source = source[:start] + section + source[end:]

    source = replace_once(
        source,
        '    net = Net.load(args[0])\n'
        '    report = check_parity(net, args[1] if len(args) > 1 else Path(args[0]) / "parity.npz")\n',
        '    print("APOTHEOSIS_GREEDY_MODEL_LOAD_START", flush=True)\n'
        '    net = Net.load(args[0])\n'
        '    print("APOTHEOSIS_GREEDY_MODEL_LOAD_COMPLETE", flush=True)\n'
        '    print("APOTHEOSIS_GREEDY_PARITY_CHECK_START", flush=True)\n'
        '    report = check_parity(net, args[1] if len(args) > 1 else Path(args[0]) / "parity.npz")\n'
        '    print("APOTHEOSIS_GREEDY_PARITY_CHECK_COMPLETE", flush=True)\n',
        "model and parity phase markers",
    )

    compile(source, str(target), "exec")
    target.write_text(source, encoding="utf-8")
    print(f"Installed detailed Greedy parity diagnostics: {target}")


if __name__ == "__main__":
    main()

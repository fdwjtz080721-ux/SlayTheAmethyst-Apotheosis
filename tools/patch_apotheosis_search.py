#!/usr/bin/env python3
"""Patch the pinned upstream Torch search adapter for live combat-exit snapshots.

The upstream adapter creates Lookahead's ExitSnapshots tracker but refuses to
run whenever it exists. The trainer's tracker is designed to observe each new
decision row. The bridge receives those rows one at a time, so observe the
live row before searching it. CombatCharges remains unsupported and is still
rejected explicitly.
"""
from __future__ import annotations

import sys
from pathlib import Path

OLD_GUARD = '''        if self.la.exit_snap is not None or self.la.charges is not None:
            raise ValueError("the combat exit term and the combat charges read trackers of every step of the episode, which "
                             "this backend does not rebuild at a decision: a recipe with combat_exit 'w' and no charges")
'''
NEW_GUARD = '''        if self.la.charges is not None:
            raise ValueError("combat charges read every transition's events and W-price table; this bridge adapter does not "
                             "rebuild that tracker yet")
'''

OLD_LOAD = '''        self.env.load_episode(0, episode)
        for k in ("terminated", "truncated"):
'''
NEW_LOAD = '''        self.env.load_episode(0, episode)
        # The real game presents one settled decision at a time. Keep the
        # trainer's pre-fight snapshot tracker current from every such row;
        # Lookahead uses it to price combat exits in the full recipe.
        if self.la.exit_snap is not None:
            self.la.exit_snap.observe(ring, 0, np.zeros(1, dtype=bool))
        for k in ("terminated", "truncated"):
'''


def replace_once(source: str, old: str, new: str, label: str) -> str:
    if source.count(new):
        return source
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected one upstream anchor, found {count}")
    return source.replace(old, new, 1)


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("usage: patch_apotheosis_search.py path/to/sts_bridge/search_torch.py")
    path = Path(sys.argv[1])
    source = path.read_text(encoding="utf-8")
    source = replace_once(source, OLD_GUARD, NEW_GUARD, "combat tracker guard")
    source = replace_once(source, OLD_LOAD, NEW_LOAD, "live snapshot observation")
    compile(source, str(path), "exec")
    path.write_text(source, encoding="utf-8")
    print(f"Enabled live combat-exit snapshots in {path}; combat_charges remains explicitly unsupported")


if __name__ == "__main__":
    main()

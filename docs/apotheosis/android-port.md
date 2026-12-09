# Apotheosis v1.3.0 Android port — build notes

## Scope

The first Android target is the v1.3.0 Ironclad Greedy policy only. The optional full-search
path and its PyTorch checkpoints are explicitly out of scope for this phase.

## Verified upstream layout

- `crates/sts-engine`: pure Rust Slay the Spire combat simulator.
- `crates/sts-env`: Rust environment, action layout, observations and vector environment.
- `crates/sts-py`: PyO3 + NumPy binding named `sts_env._native`; this is a Python extension,
  not an Android JNI library.
- `python/sts_bridge/net.py`: NumPy implementation of the exported policy network. The
  play-time Greedy choice calls `Net.load(...)` and `net.greedy(observation, mask)`.
- `models/pi3c10/agent.json` and `agent.npz`: the inference checkpoint pair. The release's
  `.pt` files are not the Greedy inference pair and are not included in this phase.
- `mod/SelfStsBridge.jar`: game-side CommunicationMod extension. Its manifest requires
  BaseMod and CommunicationMod.

## Launcher-side findings

The launcher already builds Java mods as separate Gradle modules and bundles required mod JARs
from `app/src/main/assets/components/mods`. Its existing Game Probe is a separate protocol:
it exposes a partial combat snapshot and its command enum does not cover the full set of
screens/actions expected by Apotheosis. It must not be treated as a compatible replacement
for SelfStsBridge.

## First native build gate

`.github/workflows/apotheosis-android-native-check.yml` checks the pinned upstream Rust
simulator crates on the host and type-checks them for `aarch64-linux-android`. This is a
compatibility gate, not yet an APK integration or proof of JNI operation.

## Required next gates

1. Pass the Android arm64 Rust check without changing upstream simulator semantics.
2. Add a small JNI boundary around the Rust environment and expose version/schema metadata.
3. Port the exact Greedy observation encoder and NumPy network forward pass to Rust; verify
   logits/actions against upstream Python parity fixtures before enabling autoplay.
4. Implement the full game-state/action contract using the upstream bridge semantics. Do not
   feed the current partial Game Probe snapshot into the policy.
5. Freeze the author's `data/profile/` as the isolated simulator start profile before any
   device run. Keep it separate from the user's live game save.
6. Build the launcher APK, verify the packaged native library/checkpoint/mod dependencies,
   then test on the target Android device.

No claim of Greedy inference or in-game autoplay should be made until the parity and game
protocol gates pass.

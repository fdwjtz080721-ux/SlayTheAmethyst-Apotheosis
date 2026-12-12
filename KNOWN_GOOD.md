# Known-good baseline register

This file distinguishes a user-observed working build from a fully certified release. Do not mark a row certified without the exact APK and device evidence.

## Candidate A — AI operational, reward confirmation unresolved

- Status: **CANDIDATE — NOT FULLY CERTIFIED**
- Source branch at build: `apotheosis-integration`
- Source commit: `1ea72b14b3885cb77280eea438e1a2c27efc7ef3`
- Commit: `Fix recovery workflow patch matching for paused-game retry`
- Greedy runtime workflow run: [48766410253](https://github.com/fdwjtz080721-ux/SlayTheAmethyst-Apotheosis/actions/runs/48766410253)
- CI result: both runtime bundle and APK packaging jobs completed successfully.
- APK artifact: `SlayTheAmethyst-Apotheosis-Greedy-debug-1ea72b14b3885cb77280eea438e1a2c27efc7ef3`
- APK artifact ID: `16514040673`
- APK artifact size: 152,646,212 bytes
- Runtime payload artifact: `apotheosis-greedy-android-arm64`
- Runtime payload artifact ID: `16512183994`
- Runtime payload size: 86,882,114 bytes
- Artifacts were reported unexpired when audited on 2026-12-12.
- User-observed behavior associated with this baseline: Greedy AI was operational and performed normal actions; at card/reward selection it selected the card but did not complete the confirmation, requiring the player to tap confirm.
- Known limitation: reward confirmation is not accepted as passing the baseline's full interaction criteria.
- Device evidence retained in this repository audit: none yet. The user report is recorded as provenance, not as an independently reproduced test.

### Why this candidate matters

The commit is a concrete, reproducible source/build point with a successful CI-produced APK artifact and matches the described state where the AI engine itself worked while reward confirmation remained the isolated defect. It is the first baseline candidate to re-test, not a claim that all 10 acceptance criteria passed.

### Required next verification

1. Download the exact APK artifact from the Actions run above (do not substitute a newer build).
2. Install it on the same Android device and verify launcher startup, panel default OFF, manual Greedy activation, model loading, real AI action, and win-probability display.
3. Confirm the only known issue is reward confirmation, and record any additional failures honestly.
4. Capture the diagnostic export and screenshots/video; record APK SHA-256 and device/launcher version.
5. Only after the user confirms the observed behavior should a protected `known-good-*` tag be created. Because reward confirmation is currently known to require a manual tap, this candidate must not be described as fully passing the release acceptance criteria.

## Certified baselines

None yet.

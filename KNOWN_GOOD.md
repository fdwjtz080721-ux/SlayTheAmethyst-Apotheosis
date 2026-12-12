# Known-good baseline register

This file distinguishes user-observed behavior, CI build success, and full device certification. Do not mark a row certified without exact APK and device evidence.

## Candidate A — focused Greedy runtime baseline

- Status: **CANDIDATE — PARTIAL BASELINE, NOT RELEASE-CERTIFIED**
- Source branch at build: `apotheosis-integration`
- Source commit: `1ea72b14b3885cb77280eea438e1a2c27efc7ef3`
- Commit: `Fix recovery workflow patch matching for paused-game retry`
- Greedy runtime workflow run: [48766410253](https://github.com/fdwjtz080721-ux/SlayTheAmethyst-Apotheosis/actions/runs/48766410253)
- CI result: runtime bundle and APK packaging jobs completed successfully.
- APK artifact: `SlayTheAmethyst-Apotheosis-Greedy-debug-1ea72b14b3885cb77280eea438e1a2c27efc7ef3`
- APK artifact ID: `16514040673` (152,646,212 bytes)
- Runtime payload artifact ID: `16512183994` (86,882,114 bytes)
- Artifact retention configured by the workflow: 14 days; the artifact was unexpired on 2026-12-12.
- User-reported behavior associated with this candidate: Greedy performed normal actions; at card/reward selection it selected the card but did not complete confirmation, requiring a manual tap.
- Important omissions: this commit predates the in-game control-panel implementation and the W/V win-probability model packaging. It is useful as a narrow AI-runtime comparison point, but it does **not** satisfy the current full product requirements.
- Device evidence in this audit: not independently retained; the user report is provenance, not a reproducible test record.

## Candidate B — player-control panel + W/V model build

- Status: **RECOVERED HISTORICAL CANDIDATE — NOT DEVICE-CERTIFIED**
- Original source commit: `8d143393b241a836f2f3c0193f2962fef0ef52a4`
- Commit: `Verify the player-controlled Greedy panel and default-off lifecycle in CI`
- Historical runtime workflow run: [48779425775](https://github.com/fdwjtz080721-ux/SlayTheAmethyst-Apotheosis/actions/runs/48779425775)
- CI result: successful.
- APK artifact: `SlayTheAmethyst-Apotheosis-Greedy-debug-8d143393b241a836f2f3c0193f2962fef0ef52a4`
- APK artifact ID: `16521851470` (254,864,352 bytes; approximately 243 MiB)
- Runtime payload artifact ID: `16521635466` (189,064,288 bytes)
- Artifact expiration reported by GitHub: 2026-12-25.
- This commit's source includes the in-game player-controlled panel, default-OFF lifecycle checks, the original Greedy policy model, and the original W/V win-probability model paths.
- The CI workflow contains explicit source-level checks for default-OFF/manual-start panel wiring and runtime packaging. These checks do not prove the panel or model display worked on a physical device.
- A preservation branch was created at `archive/apotheosis-panel-wv-candidate-8d143` so this historical implementation is not lost.
- Device result: **NOT CONFIRMED**. Do not assume this APK is the user's reported successful AI build until tested.

### Why Candidate B is important

A comparison of Candidate A and Candidate B shows that Candidate B contains 18 commits beyond Candidate A, including player-controlled startup, the in-game control panel, W/V model packaging, and related bridge/runtime checks. The current `apotheosis-integration` head (`5b85d3de...`) is a different line with only five commits after Candidate A. Its tree no longer contains `ApotheosisControlPanel.java`. This is a concrete branch-history divergence, not yet proof of the exact cause of the user's runtime regression.

## Certified baselines

None yet. Do not create a `known-good-*` tag until one candidate passes the physical-device acceptance checklist in `AUDIT.md`.


### Device test correction — Candidate B rejected

- Updated 2026-12-12 from the user's direct device-test report: Candidate B was tested and the Apotheosis AI did not run. It is therefore **REJECTED AS A WORKING DEVICE CANDIDATE**, despite its successful CI build. Do not ask the user to test this APK again.
- Prior diagnostic evidence associated with this failed control-panel line: CommunicationMod was configured with `runAtGameStart=true`; the child agent started automatically and exited after approximately 1.3 seconds; the generated job lacked `seed_long`; the log then reported `Child process has died`. The control-panel implementation only changes `Advisor.autoplay`; it does not start/restart the agent process.
- Source inspection confirms the historical Candidate B installer writes `runAtGameStart=true` and constructs the shadow job without `seed_long`. The current integration head has since added `seed` and `seed_long`, but still writes `runAtGameStart=true` and does not contain the panel source.
- Consequence: Candidate B is retained only as a historical code reference for W/V packaging and UI experiments, not as a runtime baseline. Candidate A remains the only user-reported working Greedy runtime reference, with its known confirmation defect and missing panel/W/V requirements.
- The earlier `ZipException: invalid stored block lengths` was an APK installation/read failure from a separate test attempt and must not be conflated with the later child-process failure after game launch.


### Device test correction — Candidate A also rejected

- Updated 2026-12-12 from the user's latest direct device-test report: Candidate A was retested and the Apotheosis AI did not run. The earlier historical report that Greedy operated normally except for card confirmation is superseded by this latest test result.
- Candidate A is therefore **NOT A WORKING DEVICE BASELINE**. Candidate B is also rejected based on the user's prior device test. Neither candidate may be described as a known-good or runnable APK.
- Current baseline status: **NO VERIFIED DEVICE-RUNNABLE APK**. CI artifact availability and successful packaging are not runtime evidence.
- Next debugging must start from a fresh, exact-device failure capture and trace the launch chain end-to-end: runtime payload integrity/install, CommunicationMod command/config, child-process creation and exit status, Python module/model imports, bridge handshake, then first live game-state request. Do not select A or B as a code base solely because of the earlier mistaken baseline labels; compare their source only to identify regressions.

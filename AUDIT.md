# Apotheosis Android integration audit

## Scope and safety rules

This audit is for the original Apotheosis v1.3.0 **Greedy** runtime embedded in Slay the Amethyst. It does not authorize changes to the AI policy, model, state semantics, or CommunicationMod protocol.

Until a device-verified baseline is recorded:
- Do not merge functional fixes into the integration baseline.
- Do not rewrite or simplify the original Greedy policy.
- Do not change the meaning or contents of game state sent to the agent.
- Keep experiments on isolated branches and make one narrowly scoped change per commit.
- A successful GitHub Actions build is not proof of successful in-game operation.

## Current repository snapshot (2026-12-12)

- Repository: `fdwjtz080721-ux/SlayTheAmethyst-Apotheosis`
- Integration branch audited: `apotheosis-integration`
- Integration branch head at audit start: `5b85d3de1eb0d05aab2c57eb9266c67c2bce6a38`
- Default branch is `main`; it is not the active integration branch.
- Separate branches exist: `feature/apotheosis-greedy-android`, `greedy-fixes-48766410253`, `codex/apotheosis-greedy-parity-profile`, and `codex/apotheosis-integration-work`.
- No prior root `AUDIT.md`, `KNOWN_GOOD.md`, or `.github/pull_request_template.md` existed on the audited integration branch.
- The debug APK workflow builds and uploads an APK; it does not install or test it on a physical Android device.
- The Greedy runtime workflow builds the Android ARM64 payload and packages it into the launcher APK; its green result proves build/package checks only.

## Baseline acceptance criteria

A commit is **device-verified known-good** only when all required checks are recorded against the exact APK SHA and exact source commit:

1. Launcher starts and a real Slay the Spire run enters combat.
2. Apotheosis and CommunicationMod bridge initialize successfully.
3. In-game AI control panel is present and defaults to OFF.
4. Greedy starts only after the player enables it.
5. The original Greedy policy model loads and performs at least one real decision.
6. Original W/V win-probability models load and the probability display remains visible/non-empty.
7. AI card/reward selection completes, including confirmation, without manual intervention.
8. Turning AI OFF returns control to the player; a new run does not auto-start AI.
9. No loss of control, hang, or agent disappearance during a 30-minute soak test.
10. Disabling AI leaves the game playable.

A check may be marked **PASS**, **FAIL**, or **NOT TESTED**. Never infer PASS from a build log, APK existence, or a previous commit.

## Layered regression matrix

| Layer | Check | Observable evidence | Method | Gate |
|---|---|---|---|---|
| L1 runtime | APK assembles | Actions job and APK artifact | Automated CI | Every PR |
| L1 runtime | Launcher starts and enters combat | Device screenshot + startup log | Manual/semiautomatic | Release candidate |
| L1 runtime | Game remains playable with AI OFF | Complete a normal action/turn | Manual | Release candidate |
| L2 bridge | CommunicationMod/bridge initializes | Explicit initialization log markers | Log parser where available | Every PR |
| L2 bridge | State snapshot matches visible game state | Captured snapshot + matching screenshot | Manual/semiautomatic | Release candidate |
| L3 agent | Greedy child starts and original policy model loads | Agent startup/model-load markers | Automated log check where stable | Every PR |
| L3 agent | Agent performs a real action | Game event + agent decision log | Manual/semiautomatic | Release candidate |
| L3 agent | W/V models load and display remains non-empty | Model-load log + screenshot | Manual/semiautomatic | Release candidate |
| L3 interaction | Reward/card choice auto-confirms | Reward screen transitions without player tap | Manual | Release candidate |
| L3 lifecycle | Panel ON/OFF and default OFF work | Screen recording + logs | Manual | Release candidate |
| L3 lifecycle | 30-minute run without disappearance/hang | Timed observation + diagnostic export | Manual | Weekly / release |

## CI policy

- Every PR: build the debug APK and Greedy runtime bundle; run deterministic source/package checks and log-parser tests that do not require a physical device.
- Every release candidate: execute the full device acceptance checklist and attach evidence.
- Weekly: run the 30-minute lifecycle soak test on the fixed test device.
- CI build success must be labelled **BUILD PASS**, never **DEVICE PASS**.
- If a physical-device runner is unavailable, device-only checks remain explicitly NOT TESTED.

## Audit procedure

1. Preserve every candidate commit and its CI run/artifact identifiers.
2. Select candidates from commit history based on user-reported behavior and source changes; do not assume pass/fail is monotonic across history.
3. For each candidate, retrieve or rebuild the APK from that exact commit, record its SHA-256, install on the same test device, and execute the acceptance criteria.
4. Use adjacent commits for a focused comparison when a regression boundary is suspected.
5. Tag only after all mandatory device checks pass. Never tag a candidate merely because Actions is green.
6. Keep the known-good APK and runtime payload with their source commit and build run.

## First candidate identified

See [KNOWN_GOOD.md](./KNOWN_GOOD.md). The commit currently listed there is a **candidate baseline**, not yet certified by this audit.

## Newly confirmed branch-history divergence

The current `apotheosis-integration` head (`5b85d3de1eb0d05aab2c57eb9266c67c2bce6a38`) is not the same line as the earlier panel-enabled commit `8d143393b241a836f2f3c0193f2962fef0ef52a4`.

- Candidate B (`8d143...`) is 18 commits ahead of Candidate A (`1ea72...`) in its historical line and contains the player-control panel, W/V win-probability model packaging, and source-level lifecycle checks.
- Current integration head (`5b85d3d...`) is a separate line with five commits after Candidate A. Its source tree contains the runtime installer and reward-confirm patch, but **does not contain** `ApotheosisControlPanel.java`.
- Current integration still includes W/V model paths in `ApotheosisRuntimeInstaller.kt`, but absence of the panel source means the currently named integration branch is not a faithful continuation of the earlier panel-enabled candidate.
- A preservation branch, `archive/apotheosis-panel-wv-candidate-8d143`, now points directly to Candidate B. No code was merged or overwritten.

This is the most important audit finding so far: the branch that appears to be the active integration branch has diverged from a more feature-complete historical candidate. Do not merge either line blindly. First compare their complete trees and reproduce the historical APK on the device.

### Exact comparison result

GitHub's compare API reports the two lines as **diverged**: the historical panel/WV candidate is 18 commits ahead and 5 commits behind the current integration head. The 18-commit line adds or changes:
- `ApotheosisControlPanel.java` (added)
- `ApotheosisBossRelicConfirmPatches.java` (added)
- `AmethystRuntimeCompat.java` (panel registration)
- `ApotheosisRuntimeInstaller.kt` (manual-start wiring and W/V model paths)
- `.github/workflows/android-greedy-runtime.yml` (source-level checks and runtime packaging changes)

The current 5-commit line changes the reward confirmation patch, adds W/V model packaging, and adjusts its runtime workflow. These are not interchangeable snapshots. A merge/rebase without a controlled diff review could reintroduce or remove behavior, so the recovered candidate is preserved on its own branch and no merge is attempted in this audit step.


## Latest device-log evidence (2026-12-12)

- The supplied CommunicationMod config at 13:51:57 still has `runAtGameStart=true`; its command invokes `ApotheosisAgentMain` with the Greedy CPython 3.14 prefix and a per-run `job.json` path.
- Current source inspection confirms `ApotheosisRuntimeInstaller.configureCommunicationMod()` unconditionally writes `runAtGameStart=true`. No in-game `ApotheosisControlPanel.java` exists on the current integration head. Thus the current source cannot meet the requested manual-start lifecycle; simply toggling `Advisor.autoplay` is insufficient to start/stop the child process.
- The provided `achievement_sync.log` is achievement-sync polling only; it is not evidence that the Apotheosis agent started. `CommunicationMod/setup.log` is absent at the reported path. The provided agent logcat contains a historical 2026-12-11 03:27 SIGSEGV from the older `libapotheosis_python_exec.so --python-home .../apotheosis-python` probe path, not a timestamp-matched trace for the current 2026-12-12 configuration.
- The current config's command points to `libapotheosis_python.so` / `ApotheosisAgentMain` and the `apotheosis-greedy/python/prefix` tree; do not attribute the older probe SIGSEGV to this newer launch path without matching timestamps and stage logs.
- Current run's child-process creation/exit and bridge handshake remain unobserved in the supplied excerpt. Required instrumentation: timestamped stages before and after process creation, native shim load, CPython initialization, module import, model load, agent loop entry, first UDP/bridge packet, child exit code/signal, plus exact job path and sanitized job fields.

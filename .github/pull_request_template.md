## Scope

- This PR solves only:
- Explicitly out of scope:
- Affected layer: L1 runtime / L2 bridge / L3 agent / UI / diagnostics

## Risk and invariants

- Does this change alter original Apotheosis Greedy policy/model behavior? If yes, stop and justify why this is unavoidable.
- Does this change alter game-state fields, serialization, or their meaning? If yes, stop and document the compatibility contract.
- Does this change alter CommunicationMod protocol or lifecycle? If yes, identify the protocol-level test.
- Feature flag / rollback path (if experimental):

## Evidence

- Source commit / base commit:
- CI workflow run:
- APK artifact (if produced):
- Device tested: yes / no
- Device evidence (logs/screenshots/video):
- APK SHA-256:

## Regression checklist

Mark each item PASS / FAIL / NOT TESTED. Do not infer a device PASS from a green CI build.

- [ ] L1: APK builds
- [ ] L1: launcher starts and enters combat
- [ ] L1: game remains playable with AI OFF
- [ ] L2: Apotheosis/CommunicationMod bridge initializes
- [ ] L2: state snapshot matches visible game state
- [ ] L3: original Greedy model loads
- [ ] L3: original W/V probability models load and display
- [ ] L3: AI performs a real action
- [ ] L3: card/reward choice auto-confirms
- [ ] L3: AI panel defaults OFF and ON/OFF works
- [ ] L3: new run does not auto-start AI
- [ ] L3: 30-minute soak test passes (if release candidate)

## Reviewer note

Keep this PR narrow. Do not bundle unrelated cleanup or speculative compatibility changes. If a check cannot be run, leave it NOT TESTED and explain why.

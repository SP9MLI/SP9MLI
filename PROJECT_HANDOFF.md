# FX-4CR Audio Lab — PROJECT HANDOFF

## Current working point
- Repository: `SP9MLI/SP9MLI`
- Working branch: `feature/waterfall-bt-quality-0.9.11`
- Base version: 0.9.10
- Base VersionCode: 55
- Base commit: `e83eb5c5eb3b9dc5ee7d780566602be52c79e3c6`
- Target version: 0.9.11
- Target VersionCode: 56
- Latest implementation commit at handoff creation: `ed2b508b8f35a4fd5debcc80980dbc3bc80cabe8`
- Build workflow: `.github/workflows/android-apk.yml`
- Artifact name: `FX-4CR-Audio-Lab-0.9.11-debug`

## Requested implementation
1. Waterfall gain default +15 dB on first install.
2. Auto Recovery is always enabled; passive/active mode selector removed.
3. Waterfall speed range 0.1×–1.0×, default 0.5×.
4. Input device names containing `FX-4` are sorted to the top and the `FX-4` substring is bold in the device selector.
5. Settings are persisted when controls change, and restored at startup. This includes input/output selection, playback, Waterfall band, gain, speed and CAT device selection.
6. Waterfall upper frequency defaults to 3000 Hz; band selector remains 0–5000 Hz.
7. Slider areas narrowed slightly. SeekBar thumbs are 34dp; custom band handles are 34dp.
8. Bluetooth audio quality indicator is based on PCM read continuity/read duration and stale-read age. It is not RSSI and must not be described as distance or radio signal strength. It shows percentage, traffic-light colors and an unstable-link warning.
9. CAT protocol/transport logic is not intentionally changed in this iteration. CAT device selection is saved.

## Important engineering constraints
- Preserve actual FX-4CR Bluetooth SCO/HFP audio capture and Waterfall.
- Waterfall and playback consume the same captured PCM.
- Keep continuous route supervision and automatic recovery.
- Screen orientation must not stop audio capture.
- Do not change CAT behavior while working on Waterfall/audio.
- Validate on a real FX-4CR; Android SCO routing and stream quality cannot be fully validated by CI alone.

## Prior build references
- Build #121, version 0.9.9, VersionCode 54, commit `32ac4c63b1afb64155ed81680610e274cca75042`.
- Build #125, version 0.9.10, VersionCode 55, commit `e83eb5c5eb3b9dc5ee7d780566602be52c79e3c6`. This is the base for this branch.

## Resume instruction
In a new ChatGPT conversation, provide this file or the link to it and say:
“Wznawiamy FX-4CR Audio Lab od branch feature/waterfall-bt-quality-0.9.11. Sprawdź najnowszy commit i GitHub Actions, a potem kontynuuj.”

Do not mark 0.9.11 as a stable reference until the user tests the APK and confirms the result.

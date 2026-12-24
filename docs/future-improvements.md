# Harbor — Future Improvements & Roadmap

Current roadmap after completing **In-App Firmware Sound Editors** (Emulator + Physical FM-1 + Offline Mirror), **Direct Rust `usbdevfs` UAC1 Hardware Recording** (10-ch `h1` + 44.1 kHz SLOOP/Felucca), **Studio Session Simultaneous Recording**, and the **Icon-First UI & Visual Onboarding Revamp**.

Items are grouped by area and priority. Pick any bundle to plan and implement next.

---

## 1. In-App Sound Editors (Next High-Impact Polish)
- **Detached `<a download>` export hook & Permissions API shim (`editor_midi_shim.js`)**: Wrap `HTMLAnchorElement.prototype.click` so editors that trigger programmatic downloads without appending `<a>` to the DOM still route cleanly to Android SAF, and stub `navigator.permissions.query({ name: "midi" })` → `"granted"`.
- **Automatic offline fallback on flaky Wi-Fi (`EditorScreen.kt`)**: In `WebViewClient.onReceivedError` (main frame), automatically switch to the local mirror (`https://editors.harbor.local/`) if saved, plus a manual **Offline / Live** toggle.
- **Physical FM-1 hot-plug / unplug handling (`EditorScreen.kt`, `EditorMidiBridge.kt`)**: Observe `outTargets` live so unplugging a physical FM-1 fires Web MIDI `statechange` (`disconnected`) and plugging it back in auto-reconnects.
- **Auto-detect Physical FM-1 firmware via `ident`**: Match the connected physical FM-1's USB product string (e.g. `FM-1_916`) against `Catalog`'s `ident` regexes to surface a 1-tap **"Open Felucca Editor for your FM-1"** shortcut in `MidiScreen` and `Fm1Companion`.
- **Floating Live FM-1 LCD preview inside `EditorScreen`**: Optional mini-LCD PiP chip (reusing `harbor.lcdImage`) so you can watch the emulated FM-1's 240×240 screen react while editing patches.
- **Audition mini-keyboard upgrades**: Add **`Oct −` / `Oct +`** and a **`Hold` (latch)** toggle so you can sustain a note/chord hands-free while dragging sliders.
- **Library discoverability & custom editor bookmarks**: Add a **`Has editor`** filter chip and small `Editor` / `Offline` badge on Library cards, and persist trusted custom editor URLs.
- **Landscape collapsible bar**: Allow collapsing `EditorScreen`'s top bar to a tiny corner pill for maximum screen space on desktop-oriented web editors.

---

## 2. Direct USB Audio (UAC1) & Studio Recording
- **Multi-track stem capture for `h1` (10 channels)**: Right now `usb_audio.rs` extracts hardware channels 1–2 (stereo master mix). Add an optional **"Save 4 dry instrument stems"** mode for `h1` that writes channels 3–10 into 4 aligned stereo WAV files alongside the master mix.
- **Live hardware input monitoring (thru)**: Optional low-latency monitoring toggle so you can hear your physical FM-1 through your phone's wired headphones while recording a Studio Session.
- **Studio Session latency alignment**: Optional millisecond offset calibration (or automatic impulse/clock offset) in `WavMixer` so `(Harbor)` and `(FM-1)` stems align tightly on rhythmic loops.
- **Higher-quality resampling in `WavMixer`**: Upgrade `conformToStereo()` from linear interpolation to a small windowed-sinc / cubic filter for any non-44.1 kHz hardware stems (e.g. 48 kHz line-in interfaces).
- **BLE MIDI SysEx chunk tuning**: Use smaller chunks (~256 bytes) when sending large SysEx dumps over Bluetooth LE MIDI vs. USB-C OTG's 1024 bytes.

---

## 3. UI / UX & Playability
- **Two-finger fine-adjust & knob HUD**: Hold a second finger while dragging any encoder or `MASTER` for 4× finer control (`ui-spec.md`), plus an optional value/detent pill so the thumb doesn't obscure feedback.
- **Keybed Hold/Latch & Scale-highlight overlay**:
  - Optional **Hold/Latch** toggle for auditioning drones/arps while tweaking knobs one-handed.
  - Purely visual **Scale highlight** (root + scale dots on keys) without altering firmware behaviour.
- **Silkscreen typography consistency**: Verify bundled Barlow Condensed is applied consistently across all panel silkscreen labels and headings.
- **SMK-37 support (v1.1)**: Full 37-key + 16 RGB pad + 4 fader + pitch/mod wheel layout (`ui-spec.md` §6.10).

---

## 4. Performance & Release Readiness
- **Benchmark `harbor-bench --usb` & USB auto-unplug**: Measure `soc.usb_plug()` CPU delta on Pixel 7 Pro (`Felucca`, `SLOOP`, `SHRUB`). Automatically unplug virtual USB on `EditorScreen` exit if overhead is measurable (or keep always-on for editor firmwares if negligible).
- **Honor upstream `minMhz` clock floors**: Parse `"minMhz"` / `"minMhzPackage"` from `fm1-emu`'s `firmwares.json` so the automatic clock never steps below a firmware's safe minimum.
- **Pre-cached knob skirt & face layers**: Cache each knob's static skirt/face gradient into an `Offscreen` layer or `ImageBitmap` so turning a knob only rotates the pointer/knurl.
- **Thermal / sustained-load awareness**: Listen to Android's `PowerManager.addThermalStatusListener` to relax prime-core pinning or surface a gentle warning during long sessions.
- **Idle / paused engine power saving**: Let the engine thread sleep longer when paused or when no firmware is docked instead of waking every 2 ms to push silence.
- **Profile / Release (R8) verification**: Smoke-test `installProfile` on Pixel 7 Pro across EditorScreen, Offline Mirror, Direct UAC1 recording, and Onboarding to verify R8 rules and release frame pacing.

---

## 5. Utilities & Core Tools
- **Named Save Slots (Snapshots)**: Keep multiple named `.fm1save` snapshots per firmware (e.g. *"Live Set A"*, *"Ambient Bank"*) and switch in one tap.
- **MIDI Monitor & Diagnostics View**: Live scrolling MIDI event log inside **MIDI** (Note, CC, Channel, Clock, SysEx) to debug controllers and MIDI Learn mappings.
- **Recording Trim & Normalize**: Start/end trim handles and peak-normalize inside **Library ▸ Recordings** before sharing or compressing to M4A.
- **Built-in Metronome / Tap-Tempo**: Optional subtle click track (routed outside the recording tap) for practising or recording un-quantized takes.
- **Direct USB-C `.fwsc` Firmware Flasher**: Flash any offline `.fwsc` from **Library ▸ On device** directly to a physical FM-1 over USB-C OTG (with clear safety confirmations).
- **Opt-in Smart Storage Cleanup**: Optional toggle in **Library ▸ Storage** to automatically remove superseded firmware versions on update (only when they have no saved flash).

---

## Recently Completed (Archived from Earlier Roadmap)
- [x] Velocity-sensitive touch keybed, per-firmware Quick Reference, and Recording waveform preview (`470f886`)
- [x] Physical FM-1 Companion: MIDI Out, Dual/Layered mode, 24 PPQN MIDI Clock, FM-1 Hardware preset, Studio Session simultaneous recording & soft-limited stem mixer (`039db34`)
- [x] In-App Firmware Sound Editors (WebView + unified Web MIDI bridge for Emulator & Physical FM-1 + on-demand offline mirroring) (`0161ca8`)
- [x] Direct USB Audio Class 1 (`usbdevfs`) hardware recording in Rust (`h1` 10-ch 44.1 kHz, SLOOP/Felucca native 44.1 kHz) (`1f890c2`)
- [x] Icon-first Play header (green FM-1 silhouette badge, compact MIDI/CPU pills), 3-group icon Overflow menu, icon-compact Editor bar, and visual 3-step Onboarding wizard with `UsageMode` presets

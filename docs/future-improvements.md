# Harbor — Future Improvements & Roadmap Ideas

Ideas collected for future releases, grouped by area. None of these are committed yet; pick items to plan and implement as needed.

---

## 1. UI / UX
- **Two-finger fine-adjust & knob HUD**: Hold a second finger while dragging any encoder or `MASTER` for 4× finer control (`ui-spec.md`), plus an optional value/detent pill so the thumb doesn't obscure feedback.
- **Velocity-sensitive touch keybed**: Optional toggle mapping vertical touch position on each key (top = soft, bottom = loud) for velocity-aware firmwares.
- **Keybed Hold/Latch & Scale-highlight overlay**:
  - Optional **Hold/Latch** toggle for auditioning drones/arps while tweaking knobs one-handed.
  - Purely visual **Scale highlight** (root + scale dots on keys) without altering firmware behaviour.
- **Per-firmware Quick Reference / Button Combo sheet**: Collapsible cheat-sheet drawer on the Play screen (and inside firmware details) documenting `SHIFT + button` combos, knob pages, and MIDI channels for popular firmwares.
- **Recording waveform preview**: Downsampled amplitude waveform rendered behind the inline player's seek bar in **Library ▸ Recordings** for visual scrubbing.
- **Silkscreen typography consistency**: Verify bundled Barlow Condensed is applied consistently across all panel silkscreen labels and headings.

---

## 2. Performance
- **Honor upstream `minMhz` clock floors**: Parse `"minMhz"` / `"minMhzPackage"` from `fm1-emu`'s `firmwares.json` (`364138f+`) so the automatic clock never steps below a firmware's safe minimum, and display the floor in the **Clock** picker.
- **Pre-cached knob skirt & face layers**: Cache each knob's static skirt/face gradient into an `Offscreen` layer or `ImageBitmap` so turning a knob only rotates the pointer/knurl rather than re-issuing gradients and shadows every frame.
- **Thermal / sustained-load awareness**: Listen to Android's `PowerManager.addThermalStatusListener` to surface a subtle warning or relax prime-core pinning automatically if the device starts thermal-throttling during long sessions.
- **Idle / paused engine power saving**: Let the engine thread sleep longer when paused or when no firmware is docked instead of waking every 2 ms to push silence.

---

## 3. Utilities & Core Tools
- **Named Save Slots (Snapshots)**: Keep multiple named `.fm1save` snapshots per firmware (e.g. *"Live Set A"*, *"Ambient Bank"*) and switch between them in one tap instead of only maintaining a single active flash state.
- **MIDI Monitor & Diagnostics View**: Live scrolling MIDI event log inside **MIDI** (Note, CC, Channel, Clock, timestamp/latency) to help debug USB/BLE controllers and MIDI Learn mappings.
- **Recording Trim & Normalize**: Basic start/end trim handles and peak-normalize inside **Library ▸ Recordings** before sharing or compressing to M4A.
- **Built-in Metronome / Tap-Tempo**: Optional subtle click track (routed outside the recording tap) for practising or recording un-quantized takes.
- **Opt-in Smart Storage Cleanup**: Optional toggle in **Library ▸ Storage** to automatically remove superseded firmware versions on update (only when they have no saved flash).

---

## 4. Physical M-VAVE FM-1 Integration
- **Direct USB-C `.fwsc` Firmware Flasher**: Use Android `UsbManager` (USB-C OTG) to flash any offline `.fwsc` from **Library ▸ On device** directly to a physical FM-1 (audition in Harbor first, then flash without a laptop).
- **MIDI Out & Bidirectional Companion**:
  - Drive a physical FM-1 from Harbor's touch keybed over USB-C OTG or BLE MIDI.
  - **Dual / Layered FM-1 mode**: Play the physical FM-1 and Harbor's emulated FM-1 simultaneously (e.g. hardware synth + Harbor drum machine), synced with **MIDI Clock & Transport**.
  - **Built-in FM-1 Hardware MIDI Preset**: Auto-recognize a connected FM-1 and pre-map its controls.
- **Patch & Bank Transfer (`.syx` & Flash Sync)**:
  - Send 32-voice DX7 `.syx` banks or single patches over USB/BLE MIDI SysEx straight to a physical FM-1.
  - Pull/push user flash sectors between the physical FM-1 and Harbor `.fm1save` files where supported by the bootloader/firmware.
- **Hardware Audio Capture & Sample Prep**:
  - Record a physical FM-1 via USB audio interface / line-in straight into Harbor's **Recordings** library (`Music/Harbor`).
  - Trim, normalize, and resample audio into the format expected by FM-1 sampler/wavetable firmwares.
- **Hardware-Paired UX**: Auto-detect a connected FM-1 and show an `"FM-1 connected"` pill in the Play header / Library with quick actions (**Flash**, **Send MIDI**, **Sync Clock**).

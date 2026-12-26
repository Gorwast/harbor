//! Lock-free real-time audio thru & stereo FX bus for routing physical FM-1 UAC1 audio
//! straight into Harbor's AAudio output callback alongside the emulator.
//!
//! Real-time rules: `ThruOut::mix_into` runs inside the AAudio callback — zero allocations,
//! zero locks, zero logging.

use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::Arc;

const RING_FRAMES: usize = 4096;
const MAX_DELAY_FRAMES: usize = 48_000; // 1.0 s @ 48 kHz (pre-allocated once)

pub struct ThruParams {
    pub enabled: AtomicBool,
    pub gain_bits: AtomicU32,
    pub drive_bits: AtomicU32,
    pub delay_mix_bits: AtomicU32,
    pub input_rate: AtomicU32,
}

impl Default for ThruParams {
    fn default() -> Self {
        Self {
            enabled: AtomicBool::new(false),
            gain_bits: AtomicU32::new(1.0f32.to_bits()),
            drive_bits: AtomicU32::new(0.0f32.to_bits()),
            delay_mix_bits: AtomicU32::new(0.0f32.to_bits()),
            input_rate: AtomicU32::new(44_100),
        }
    }
}

impl ThruParams {
    pub fn set(&self, enabled: bool, gain: f32, drive: f32, delay_mix: f32) {
        self.enabled.store(enabled, Ordering::Release);
        self.gain_bits.store(gain.clamp(0.0, 2.0).to_bits(), Ordering::Relaxed);
        self.drive_bits.store(drive.clamp(0.0, 1.0).to_bits(), Ordering::Relaxed);
        self.delay_mix_bits.store(delay_mix.clamp(0.0, 0.75).to_bits(), Ordering::Relaxed);
    }

    pub fn set_input_rate(&self, rate: u32) {
        self.input_rate.store(rate.clamp(8_000, 96_000), Ordering::Relaxed);
    }
}

pub struct ThruProducer {
    ring: rtrb::Producer<[f32; 2]>,
    pub params: Arc<ThruParams>,
}

impl ThruProducer {
    /// Push interleaved 16-bit LE stereo (or mono) PCM frames into the lock-free thru ring.
    pub fn push_i16_le(&mut self, pcm: &[u8], channels: usize) {
        if !self.params.enabled.load(Ordering::Acquire) || channels == 0 {
            return;
        }
        let stride = channels * 2;
        let frames = pcm.len() / stride;
        if frames == 0 {
            return;
        }
        let avail = self.ring.slots();
        let take = frames.min(avail);
        if take == 0 {
            return;
        }
        if let Ok(chunk) = self.ring.write_chunk_uninit(take) {
            let start = frames - take; // keep newest frames if consumer fell behind
            chunk.fill_from_iter((start..frames).map(|f| {
                let off = f * stride;
                let l = i16::from_le_bytes([pcm[off], pcm[off + 1]]) as f32 / 32768.0;
                let r = if channels >= 2 {
                    i16::from_le_bytes([pcm[off + 2], pcm[off + 3]]) as f32 / 32768.0
                } else {
                    l
                };
                [l, r]
            }));
        }
    }
}

pub struct ThruConsumer {
    ring: rtrb::Consumer<[f32; 2]>,
    pub params: Arc<ThruParams>,
    prev: [f32; 2],
    next: [f32; 2],
    pos: f64,
    delay_l: Vec<f32>,
    delay_r: Vec<f32>,
    delay_idx: usize,
}

impl ThruConsumer {
    /// Mix incoming physical FM-1 audio + optional live Rust Stereo FX into `out` (interleaved stereo f32).
    /// Real-time safe: no allocations, no locks, no logging.
    pub fn mix_into(&mut self, out: &mut [f32], out_rate: u32) {
        if !self.params.enabled.load(Ordering::Acquire) || out_rate == 0 {
            // Drain stale samples and clear delay/resampler state so re-enabling starts clean.
            let n = self.ring.slots();
            if n > 0 {
                if let Ok(chunk) = self.ring.read_chunk(n) {
                    chunk.commit_all();
                }
            }
            if !self.delay_l.is_empty() {
                self.delay_l.fill(0.0);
                self.delay_r.fill(0.0);
            }
            self.delay_idx = 0;
            self.prev = [0.0; 2];
            self.next = [0.0; 2];
            self.pos = 1.0;
            return;
        }

        let gain = f32::from_bits(self.params.gain_bits.load(Ordering::Relaxed));
        let drive = f32::from_bits(self.params.drive_bits.load(Ordering::Relaxed));
        let delay_mix = f32::from_bits(self.params.delay_mix_bits.load(Ordering::Relaxed));
        let in_rate = self.params.input_rate.load(Ordering::Relaxed).max(8_000);
        let step = in_rate as f64 / out_rate as f64;
        let frames = out.len() / 2;
        if frames == 0 {
            return;
        }

        // Keep latency tight: if more than ~45 ms has queued, skip excess to stay snappy.
        let max_queued = (in_rate as usize / 22).max(frames * 2);
        let queued = self.ring.slots();
        if queued > max_queued {
            if let Ok(skip) = self.ring.read_chunk(queued - max_queued) {
                skip.commit_all();
            }
        }

        let max_need = (self.pos + step * frames as f64).floor().max(0.0) as usize + 2;
        let avail = self.ring.slots().min(max_need);
        let chunk = if avail > 0 { self.ring.read_chunk(avail).ok() } else { None };
        let (a, b) = chunk.as_ref().map_or((&[][..], &[][..]), |c| c.as_slices());
        let mut consumed = 0usize;

        // Ping-pong delay taps (~260 ms L, ~390 ms R)
        let tap_l = ((out_rate as usize * 260) / 1000).clamp(1, MAX_DELAY_FRAMES - 1);
        let tap_r = ((out_rate as usize * 390) / 1000).clamp(1, MAX_DELAY_FRAMES - 1);
        let drive_k = 1.0 + drive * 3.5;
        let drive_norm = if drive > 0.001 { 1.0 / drive_k.tanh() } else { 1.0 };

        for f in out.chunks_exact_mut(2) {
            while self.pos >= 1.0 {
                self.prev = self.next;
                self.next = if consumed < a.len() {
                    let v = a[consumed];
                    consumed += 1;
                    v
                } else if consumed - a.len() < b.len() {
                    let v = b[consumed - a.len()];
                    consumed += 1;
                    v
                } else {
                    // Gently decay to 0 on brief underrun instead of popping.
                    [self.prev[0] * 0.92, self.prev[1] * 0.92]
                };
                self.pos -= 1.0;
            }
            let t = self.pos as f32;
            let mut l = (self.prev[0] + (self.next[0] - self.prev[0]) * t) * gain;
            let mut r = (self.prev[1] + (self.next[1] - self.prev[1]) * t) * gain;
            self.pos += step;

            // Optional warm tape saturation
            if drive > 0.001 {
                l = (l * drive_k).tanh() * drive_norm;
                r = (r * drive_k).tanh() * drive_norm;
            }

            // Optional stereo ping-pong delay
            if delay_mix > 0.001 {
                let rl_idx = (self.delay_idx + MAX_DELAY_FRAMES - tap_l) % MAX_DELAY_FRAMES;
                let rr_idx = (self.delay_idx + MAX_DELAY_FRAMES - tap_r) % MAX_DELAY_FRAMES;
                let dl = self.delay_l[rl_idx];
                let dr = self.delay_r[rr_idx];
                self.delay_l[self.delay_idx] = (l + dr * 0.42).clamp(-1.5, 1.5);
                self.delay_r[self.delay_idx] = (r + dl * 0.42).clamp(-1.5, 1.5);
                self.delay_idx = (self.delay_idx + 1) % MAX_DELAY_FRAMES;
                l += dl * delay_mix;
                r += dr * delay_mix;
            }

            // Sum with emulator output and soft-limit gently above 0.8
            f[0] = soft_limit(f[0] + l);
            f[1] = soft_limit(f[1] + r);
        }

        if let Some(chunk) = chunk {
            chunk.commit(consumed);
        }
    }
}

#[inline]
fn soft_limit(x: f32) -> f32 {
    let ax = x.abs();
    if ax <= 0.8 {
        x
    } else {
        let excess = (ax - 0.8) / 0.2;
        let shaped = 0.8 + 0.2 * excess.tanh();
        if x >= 0.0 { shaped } else { -shaped }
    }
}

pub fn channel() -> (ThruProducer, ThruConsumer, Arc<ThruParams>) {
    let (prod, cons) = rtrb::RingBuffer::new(RING_FRAMES);
    let params = Arc::new(ThruParams::default());
    (
        ThruProducer { ring: prod, params: params.clone() },
        ThruConsumer {
            ring: cons,
            params: params.clone(),
            prev: [0.0; 2],
            next: [0.0; 2],
            pos: 1.0,
            delay_l: vec![0.0; MAX_DELAY_FRAMES],
            delay_r: vec![0.0; MAX_DELAY_FRAMES],
            delay_idx: 0,
        },
        params,
    )
}

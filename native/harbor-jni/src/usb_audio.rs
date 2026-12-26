//! Direct USB Audio Class 1 (UAC1) isochronous IN capture via Linux `usbdevfs` ioctls on Android.
//!
//! Bypasses Android's AudioFlinger / USB Audio HAL (which caps multichannel USB input at 8 channels
//! and forces 48 kHz resampling on 44.1 kHz synths). Kotlin's `UsbManager` grants the raw USB file
//! descriptor, claims only the Audio Streaming interface (leaving USB-MIDI intact), selects the
//! alternate setting and sampling frequency (`SET_CUR`), and hands the fd here for zero-glitch
//! isochronous URB streaming straight to a 16-bit stereo/mono WAV file.

use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::Arc;
use std::thread::JoinHandle;

#[derive(Clone, Copy, Default)]
pub struct Stats {
    pub running: bool,
    pub frames: u64,
    pub peak: i32,
    pub packets_ok: u64,
    pub packets_empty: u64,
    pub packets_err: u64,
}

#[derive(Default)]
struct SharedStats {
    running: AtomicBool,
    stop: AtomicBool,
    frames: AtomicU64,
    peak: AtomicI32,
    packets_ok: AtomicU64,
    packets_empty: AtomicU64,
    packets_err: AtomicU64,
}

pub struct UsbAudioCapture {
    stats: Arc<SharedStats>,
    thread: Option<JoinHandle<()>>,
}

impl UsbAudioCapture {
    pub fn stats(&self) -> Stats {
        Stats {
            running: self.stats.running.load(Ordering::Acquire),
            frames: self.stats.frames.load(Ordering::Relaxed),
            peak: self.stats.peak.swap(0, Ordering::Relaxed),
            packets_ok: self.stats.packets_ok.load(Ordering::Relaxed),
            packets_empty: self.stats.packets_empty.load(Ordering::Relaxed),
            packets_err: self.stats.packets_err.load(Ordering::Relaxed),
        }
    }

    pub fn stop(mut self) -> Stats {
        self.stats.stop.store(true, Ordering::Release);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
        self.stats()
    }
}

impl Drop for UsbAudioCapture {
    fn drop(&mut self) {
        self.stats.stop.store(true, Ordering::Release);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

/// Extract channels 1 & 2 (stereo master) or channel 1 (mono) from a raw UAC1 PCM packet into
/// 16-bit little-endian output bytes, returning `(frames_extracted, peak_abs_i16)`.
pub fn extract_pcm_to_i16(
    src: &[u8],
    in_channels: usize,
    sample_bytes: usize,
    dst: &mut Vec<u8>,
) -> (u64, i32) {
    if in_channels == 0 || (sample_bytes != 2 && sample_bytes != 3) {
        return (0, 0);
    }
    let in_frame_bytes = in_channels * sample_bytes;
    let frames = src.len() / in_frame_bytes;
    if frames == 0 {
        return (0, 0);
    }
    let out_ch = if in_channels == 1 { 1 } else { 2 };
    dst.reserve(frames * out_ch * 2);
    let mut peak = 0i32;
    for f in 0..frames {
        let base = f * in_frame_bytes;
        for c in 0..out_ch {
            let off = base + c * sample_bytes;
            let s: i16 = if sample_bytes == 2 {
                i16::from_le_bytes([src[off], src[off + 1]])
            } else {
                // 24-bit signed little-endian: take top 16 bits (bytes 1 and 2).
                i16::from_le_bytes([src[off + 1], src[off + 2]])
            };
            let a = (s as i32).abs();
            if a > peak {
                peak = a;
            }
            dst.extend_from_slice(&s.to_le_bytes());
        }
    }
    (frames as u64, peak)
}

pub fn wav_header(sample_rate: u32, channels: u16, data_bytes: u64) -> [u8; 44] {
    let byte_rate = sample_rate * channels as u32 * 2;
    let block_align = channels * 2;
    let data_sz = data_bytes.min(u32::MAX as u64) as u32;
    let riff_sz = data_sz.saturating_add(36);
    let mut h = [0u8; 44];
    h[0..4].copy_from_slice(b"RIFF");
    h[4..8].copy_from_slice(&riff_sz.to_le_bytes());
    h[8..12].copy_from_slice(b"WAVE");
    h[12..16].copy_from_slice(b"fmt ");
    h[16..20].copy_from_slice(&16u32.to_le_bytes());
    h[20..22].copy_from_slice(&1u16.to_le_bytes()); // PCM
    h[22..24].copy_from_slice(&channels.to_le_bytes());
    h[24..28].copy_from_slice(&sample_rate.to_le_bytes());
    h[28..32].copy_from_slice(&byte_rate.to_le_bytes());
    h[32..34].copy_from_slice(&block_align.to_le_bytes());
    h[34..36].copy_from_slice(&16u16.to_le_bytes());
    h[36..40].copy_from_slice(b"data");
    h[40..44].copy_from_slice(&data_sz.to_le_bytes());
    h
}

#[cfg(target_os = "android")]
pub fn start(
    usb_fd: i32,
    wav_fd: i32,
    endpoint: u8,
    max_packet_size: u32,
    sample_rate: u32,
    channels: u32,
    sample_bytes: u32,
    thru: Arc<std::sync::Mutex<crate::thru::ThruProducer>>,
) -> Result<UsbAudioCapture, String> {
    use std::ffi::c_void;
    use std::fs::File;
    use std::io::{BufWriter, Seek, SeekFrom, Write};
    use std::os::fd::FromRawFd;

    const NUM_URBS: usize = 8;
    const PKTS_PER_URB: usize = 16;
    const USBDEVFS_URB_TYPE_ISO: u8 = 0;
    const USBDEVFS_URB_ISO_ASAP: u32 = 0x02;

    // Linux 64-bit usbdevfs ioctl numbers (include/uapi/linux/usbdevice_fs.h).
    const USBDEVFS_SUBMITURB: libc::c_int = 0x8038_550Au32 as libc::c_int;
    const USBDEVFS_DISCARDURB: libc::c_int = 0x0000_550Bu32 as libc::c_int;
    const USBDEVFS_REAPURBNDELAY: libc::c_int = 0x4008_550Du32 as libc::c_int;

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    struct IsoPacketDesc {
        length: u32,
        actual_length: u32,
        status: i32,
    }

    #[repr(C)]
    struct IsoUrb {
        typ: u8,
        endpoint: u8,
        status: i32,
        flags: u32,
        buffer: *mut c_void,
        buffer_length: i32,
        actual_length: i32,
        start_frame: i32,
        number_of_packets: i32,
        error_count: i32,
        signr: u32,
        usercontext: *mut c_void,
        iso_frame_desc: [IsoPacketDesc; PKTS_PER_URB],
    }

    #[cfg(target_pointer_width = "64")]
    const _: () = assert!(std::mem::offset_of!(IsoUrb, iso_frame_desc) == 56);

    // wav_fd < 0 means monitor/thru-only mode (hear FM-1 live through app without writing a WAV).
    // Wrap wav_fd immediately so any early validation Err closes it instead of leaking the fd.
    let wav_file = if wav_fd >= 0 { Some(unsafe { File::from_raw_fd(wav_fd) }) } else { None };

    if usb_fd < 0 {
        return Err("invalid usb file descriptor".into());
    }
    if max_packet_size == 0 || max_packet_size > 4096 || channels == 0 || channels > 32 {
        return Err(format!("invalid UAC1 params: maxp={max_packet_size} ch={channels}"));
    }
    if sample_bytes != 2 && sample_bytes != 3 {
        return Err(format!("unsupported UAC1 sample_bytes={sample_bytes}"));
    }
    let out_ch: u16 = if channels == 1 { 1 } else { 2 };
    if let Ok(p) = thru.lock() {
        p.params.set_input_rate(sample_rate);
    }
    let stats = Arc::new(SharedStats::default());
    stats.running.store(true, Ordering::Release);
    let st = stats.clone();

    let thread = std::thread::Builder::new()
        .name("harbor-uac1".into())
        .spawn(move || {
            unsafe {
                let tid = libc::gettid();
                let _ = libc::setpriority(libc::PRIO_PROCESS, tid as libc::id_t, -16);
            }

            let mut writer = wav_file.map(|f| BufWriter::with_capacity(65_536, f));
            if let Some(w) = writer.as_mut() {
                if w.write_all(&wav_header(sample_rate, out_ch, 0)).is_err() {
                    st.running.store(false, Ordering::Release);
                    return;
                }
            }

            let pkt_len = max_packet_size as usize;
            let urb_buf_len = pkt_len * PKTS_PER_URB;
            let mut buffers: Vec<Vec<u8>> = (0..NUM_URBS).map(|_| vec![0u8; urb_buf_len]).collect();
            let mut urbs: Vec<Box<IsoUrb>> = (0..NUM_URBS)
                .map(|i| {
                    let mut u = Box::new(IsoUrb {
                        typ: USBDEVFS_URB_TYPE_ISO,
                        endpoint,
                        status: 0,
                        flags: USBDEVFS_URB_ISO_ASAP,
                        buffer: buffers[i].as_mut_ptr() as *mut c_void,
                        buffer_length: urb_buf_len as i32,
                        actual_length: 0,
                        start_frame: 0,
                        number_of_packets: PKTS_PER_URB as i32,
                        error_count: 0,
                        signr: 0,
                        usercontext: i as *mut c_void,
                        iso_frame_desc: [IsoPacketDesc {
                            length: max_packet_size,
                            actual_length: 0,
                            status: 0,
                        }; PKTS_PER_URB],
                    });
                    u.buffer = buffers[i].as_mut_ptr() as *mut c_void;
                    u
                })
                .collect();

            let mut in_flight = [false; NUM_URBS];
            let mut submitted_any = false;
            for i in 0..NUM_URBS {
                let rc = unsafe { libc::ioctl(usb_fd, USBDEVFS_SUBMITURB, &mut *urbs[i] as *mut IsoUrb) };
                if rc == 0 {
                    in_flight[i] = true;
                    submitted_any = true;
                } else {
                    log::error!(
                        "uac1: initial SUBMITURB #{i} failed: {}",
                        std::io::Error::last_os_error()
                    );
                    break;
                }
            }

            if !submitted_any {
                st.running.store(false, Ordering::Release);
                return;
            }

            let mut pcm_scratch = Vec::<u8>::with_capacity(urb_buf_len);
            let mut data_bytes = 0u64;

            while !st.stop.load(Ordering::Acquire) {
                let mut pfd = libc::pollfd {
                    fd: usb_fd,
                    events: libc::POLLOUT,
                    revents: 0,
                };
                let prc = unsafe { libc::poll(&mut pfd, 1, 50) };
                if prc < 0 {
                    let err = std::io::Error::last_os_error();
                    if err.kind() == std::io::ErrorKind::Interrupted {
                        continue;
                    }
                    log::error!("uac1: poll failed: {err}");
                    break;
                }
                if (pfd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL)) != 0 {
                    log::warn!("uac1: USB device disconnected (revents={:#x})", pfd.revents);
                    break;
                }
                if prc == 0 {
                    continue;
                }

                // Drain all completed URBs without blocking.
                let mut fatal_urb_err = false;
                loop {
                    let mut reaped: *mut IsoUrb = std::ptr::null_mut();
                    let rc = unsafe { libc::ioctl(usb_fd, USBDEVFS_REAPURBNDELAY, &mut reaped as *mut *mut IsoUrb) };
                    if rc != 0 {
                        let err = std::io::Error::last_os_error();
                        if err.raw_os_error() == Some(libc::EAGAIN) {
                            break;
                        }
                        log::warn!("uac1: REAPURBNDELAY failed: {err}");
                        fatal_urb_err = true;
                        break;
                    }
                    if reaped.is_null() {
                        break;
                    }
                    let idx = unsafe { (*reaped).usercontext as usize };
                    if idx >= NUM_URBS {
                        continue;
                    }
                    in_flight[idx] = false;

                    pcm_scratch.clear();
                    let mut urb_peak = 0i32;
                    let mut urb_frames = 0u64;
                    let mut pkts_ok = 0u64;
                    let mut pkts_empty = 0u64;
                    let mut pkts_err = 0u64;

                    for k in 0..PKTS_PER_URB {
                        let desc = urbs[idx].iso_frame_desc[k];
                        if desc.status != 0 {
                            pkts_err += 1;
                        } else if desc.actual_length == 0 {
                            pkts_empty += 1;
                        } else {
                            pkts_ok += 1;
                            let off = k * pkt_len;
                            let len = (desc.actual_length as usize).min(pkt_len);
                            let slice = &buffers[idx][off..off + len];
                            let (f, pk) = extract_pcm_to_i16(
                                slice,
                                channels as usize,
                                sample_bytes as usize,
                                &mut pcm_scratch,
                            );
                            urb_frames += f;
                            if pk > urb_peak {
                                urb_peak = pk;
                            }
                        }
                        // Reset descriptor for next submission.
                        urbs[idx].iso_frame_desc[k] = IsoPacketDesc {
                            length: max_packet_size,
                            actual_length: 0,
                            status: 0,
                        };
                    }

                    if !pcm_scratch.is_empty() {
                        if let Ok(mut p) = thru.try_lock() {
                            p.push_i16_le(&pcm_scratch, out_ch as usize);
                        }
                        if let Some(w) = writer.as_mut() {
                            if w.write_all(&pcm_scratch).is_ok() {
                                data_bytes += pcm_scratch.len() as u64;
                            }
                        }
                    }
                    if urb_frames > 0 {
                        st.frames.fetch_add(urb_frames, Ordering::Relaxed);
                    }
                    if urb_peak > 0 {
                        st.peak.fetch_max(urb_peak, Ordering::Relaxed);
                    }
                    if pkts_ok > 0 {
                        st.packets_ok.fetch_add(pkts_ok, Ordering::Relaxed);
                    }
                    if pkts_empty > 0 {
                        st.packets_empty.fetch_add(pkts_empty, Ordering::Relaxed);
                    }
                    if pkts_err > 0 {
                        st.packets_err.fetch_add(pkts_err, Ordering::Relaxed);
                    }

                    if !st.stop.load(Ordering::Acquire) {
                        urbs[idx].status = 0;
                        urbs[idx].actual_length = 0;
                        urbs[idx].error_count = 0;
                        let s_rc = unsafe { libc::ioctl(usb_fd, USBDEVFS_SUBMITURB, &mut *urbs[idx] as *mut IsoUrb) };
                        if s_rc == 0 {
                            in_flight[idx] = true;
                        } else {
                            log::warn!("uac1: resubmit URB #{idx} failed: {}", std::io::Error::last_os_error());
                        }
                    }
                }
                if fatal_urb_err || !in_flight.iter().any(|&f| f) {
                    log::warn!("uac1: no URBs remaining in flight; exiting capture loop");
                    break;
                }
            }

            // Discard any remaining in-flight URBs and reap them before freeing buffers.
            for i in 0..NUM_URBS {
                if in_flight[i] {
                    unsafe {
                        let _ = libc::ioctl(usb_fd, USBDEVFS_DISCARDURB, &mut *urbs[i] as *mut IsoUrb);
                    }
                }
            }
            let deadline = std::time::Instant::now() + std::time::Duration::from_millis(250);
            while in_flight.iter().any(|&f| f) && std::time::Instant::now() < deadline {
                let mut reaped: *mut IsoUrb = std::ptr::null_mut();
                let rc = unsafe { libc::ioctl(usb_fd, USBDEVFS_REAPURBNDELAY, &mut reaped as *mut *mut IsoUrb) };
                if rc == 0 && !reaped.is_null() {
                    let idx = unsafe { (*reaped).usercontext as usize };
                    if idx < NUM_URBS {
                        in_flight[idx] = false;
                    }
                } else {
                    std::thread::sleep(std::time::Duration::from_millis(5));
                }
            }

            // Patch WAV header with final byte count and flush (when recording to a file).
            if let Some(mut w) = writer {
                if w.flush().is_ok() {
                    if let Ok(mut file) = w.into_inner() {
                        let _ = file.seek(SeekFrom::Start(0));
                        let _ = file.write_all(&wav_header(sample_rate, out_ch, data_bytes));
                        let _ = file.flush();
                    }
                }
            }
            log::info!(
                "uac1: stopped (frames={}, ok={}, empty={}, err={})",
                st.frames.load(Ordering::Relaxed),
                st.packets_ok.load(Ordering::Relaxed),
                st.packets_empty.load(Ordering::Relaxed),
                st.packets_err.load(Ordering::Relaxed),
            );
            st.running.store(false, Ordering::Release);
        })
        .map_err(|e| format!("spawn uac1 thread: {e}"))?;

    Ok(UsbAudioCapture { stats, thread: Some(thread) })
}

#[cfg(not(target_os = "android"))]
pub fn start(
    _usb_fd: i32,
    _wav_fd: i32,
    _endpoint: u8,
    _max_packet_size: u32,
    _sample_rate: u32,
    _channels: u32,
    _sample_bytes: u32,
    _thru: Arc<std::sync::Mutex<crate::thru::ThruProducer>>,
) -> Result<UsbAudioCapture, String> {
    Err("direct UAC1 capture is only supported on Android".into())
}

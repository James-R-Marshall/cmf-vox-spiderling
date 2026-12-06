//! Vox (`vox.wp2app` v2) — Push-to-Talk Wrist Voice Agent for CMF Watch Pro 2.
//!
//! Direct zero-warmup 16 kHz stereo/mono hardware mic reader -> 8 kHz AGC -> PSRAM-buffered
//! 30 ms IMA ADPCM blocks (`4 KB/s`), streamed reliably over BLE Channel Key `K` to the
//! Android companion app -> Tailscale `AI_spider_mommy` (`cmf-vox-spiderling`).
#![cfg_attr(any(target_os = "none", wp2_sim), no_main, cfg_attr(target_os = "none", no_std))]

#[cfg_attr(not(target_os = "none"), allow(dead_code))]
mod state;
#[cfg_attr(not(target_os = "none"), allow(dead_code))]
mod ui;

#[cfg(not(any(target_os = "none", wp2_sim)))]
fn main() {}

#[cfg(any(target_os = "none", wp2_sim))]
mod device {
    use crate::state::{
        ADPCM_BLOCK_LEN, ADPCM_SAMPLES, Hit, MAX_RECORD_MS, Phase, VoxState, hit_test,
    };
    use crate::ui::render;
    use cmf_wp2_app::adpcm::{self, State as AdpcmState};
    use cmf_wp2_app::{Api, BUTTON, CROWN, MESSAGE, MSG_MAX, PAUSE, RESUME, STORE_MAX, TOUCH_DOWN};
    use cmf_wp2_ui::Surface;
    use cmf_wp2_ui::haptic::{DONE, DOUBLE, Motor, TICK};

    cmf_wp2_app::entry!(main);
    cmf_wp2_app::app_icon!();

    const IDLE_FRAME_MS: u32 = 120;
    const ACTIVE_FRAME_MS: u32 = 20;
    const MAX_BUFFERED_BLOCKS: usize = 320; // ~9.6s full PSRAM ring (39.3 KB in .bss -> total pkg ~98 KB <= 128 KB)

    static mut STATE: VoxState = VoxState::new();
    static mut SAVE_BUF: [u8; 2048] = [0; 2048];
    static mut RAW_MIC: [u8; 512] = [0; 512];
    static mut MIC_ACCUM: [i16; ADPCM_SAMPLES] = [0; ADPCM_SAMPLES];
    static mut REC_BLOCKS: [[u8; ADPCM_BLOCK_LEN]; MAX_BUFFERED_BLOCKS] =
        [[0; ADPCM_BLOCK_LEN]; MAX_BUFFERED_BLOCKS];
    static mut PCM_OUT: [u8; ADPCM_SAMPLES * 2] = [0; ADPCM_SAMPLES * 2];

    struct DirectMic {
        opened_ms: u32,
        raw_bytes: u32,
        channels: u8, // defaults to 2 (physical Watch Pro 2 stereo DMA), switches to 1 if <44 KB/s (QEMU)
        frame_idx: u32,
        half_pair: Option<i32>,
        env: i32,
        gain_q8: i32,
    }

    impl DirectMic {
        fn new(now_ms: u32) -> Self {
            Self {
                opened_ms: now_ms,
                raw_bytes: 0,
                channels: 2,
                frame_idx: 0,
                half_pair: None,
                env: 0,
                gain_q8: 10 * 256,
            }
        }

        fn agc(&mut self, sample: i32) -> i16 {
            let a = sample.abs();
            if a > self.env {
                self.env = a;
            } else {
                self.env = (self.env - ((self.env >> 10) + 1)).max(0);
            }
            let target_gain = if self.env < 80 {
                11 * 256
            } else {
                (22_000 * 256 / self.env).clamp(256, 12 * 256)
            };
            if target_gain < self.gain_q8 {
                self.gain_q8 = target_gain;
            } else {
                self.gain_q8 = (self.gain_q8 + ((target_gain - self.gain_q8) >> 8).max(1)).min(target_gain);
            }
            ((sample * self.gain_q8) >> 8).clamp(-32767, 32767) as i16
        }

        /// Reads all available PCM from `api.mic_read` immediately (zero warmup drop!) and emits 8 kHz samples.
        fn poll(&mut self, api: &Api, mut on_sample_8k: impl FnMut(i16)) -> i32 {
            let raw = unsafe { &mut *&raw mut RAW_MIC };
            let mut peak: i32 = 0;
            loop {
                let n = api.mic_read(raw);
                if n < 0 {
                    return n;
                }
                if n == 0 {
                    break;
                }
                self.raw_bytes = self.raw_bytes.wrapping_add(n as u32);
                let elapsed = api.now().wrapping_sub(self.opened_ms);
                if (300..=1200).contains(&elapsed) && self.raw_bytes > 2048 {
                    let bps = (self.raw_bytes as u64 * 1000) / u64::from(elapsed.max(1));
                    self.channels = if bps > 44_000 { 2 } else { 1 };
                }

                for s_bytes in raw[..(n as usize & !1)].chunks_exact(2) {
                    let ch = (self.frame_idx % u32::from(self.channels)) as u8;
                    self.frame_idx = self.frame_idx.wrapping_add(1);
                    if ch != 0 {
                        continue;
                    }
                    let v = i32::from(i16::from_le_bytes([s_bytes[0], s_bytes[1]]));
                    match self.half_pair.take() {
                        None => self.half_pair = Some(v),
                        Some(prev) => {
                            let out = self.agc((prev + v) / 2);
                            let ao = i32::from(out).abs();
                            if ao > peak {
                                peak = ao;
                            }
                            on_sample_8k(out);
                        }
                    }
                }
                if (n as usize) < raw.len() {
                    break;
                }
            }
            peak
        }
    }

    struct ApiSurface<'a>(&'a Api);

    impl Surface for ApiSurface<'_> {
        fn rect(&mut self, x: i32, y: i32, w: i32, h: i32, c: u16) {
            if w > 0 && h > 0 {
                self.0.rect(
                    x as i16,
                    y as i16,
                    w.min(u16::MAX as i32) as u16,
                    h.min(u16::MAX as i32) as u16,
                    c,
                );
            }
        }
        fn text(&mut self, x: i32, y: i32, s: &str, c: u16) {
            self.0.text(x as i16, y as i16, s, c);
        }
    }

    fn save_state(api: &Api, st: &VoxState) {
        let buf = unsafe { &mut *&raw mut SAVE_BUF };
        let n = st.encode_save(buf);
        if n > 0 && n <= STORE_MAX {
            let _ = api.save(&buf[..n]);
        }
    }

    fn send_reliable(api: &Api, pkt: &[u8], retries: usize) -> bool {
        let mut rc = api.send(pkt);
        for _ in 0..retries {
            if rc != -11 {
                break;
            }
            let _ = api.event(6);
            rc = api.send(pkt);
        }
        rc == 0
    }

    fn flush_pending_blocks(
        api: &Api,
        st: &mut VoxState,
        captured_count: usize,
        flushed_idx: &mut usize,
        max_burst: usize,
        blocking: bool,
    ) {
        let ring = unsafe { &*&raw const REC_BLOCKS };
        let mut sent_now = 0usize;
        while *flushed_idx < captured_count && sent_now < max_burst {
            let mut pkt = [0u8; 4 + ADPCM_BLOCK_LEN];
            pkt[0..3].copy_from_slice(b"V1A");
            pkt[3] = (*flushed_idx & 0xFF) as u8;
            pkt[4..].copy_from_slice(&ring[*flushed_idx]);

            let rc = api.send(&pkt);
            if rc == 0 {
                *flushed_idx += 1;
                sent_now += 1;
                if blocking && sent_now % 2 == 0 {
                    // Pace BLE ATT notifications (~16 ms per 2 blocks) so Zephyr TX buffers never drop frames!
                    let _ = api.event(16);
                }
            } else if rc == -11 && blocking {
                let _ = api.event(16);
                if !send_reliable(api, &pkt, 40) {
                    break;
                }
                *flushed_idx += 1;
                sent_now += 1;
            } else {
                break;
            }
        }
        st.sent_blocks = captured_count as u16;
    }

    fn scale_pcm_in_place(pcm_bytes: &mut [u8], vol_pct: u8) {
        if vol_pct >= 98 {
            return;
        }
        let v = i32::from(vol_pct);
        let q = (v * v) / 100;
        for ch in pcm_bytes.chunks_exact_mut(2) {
            let s = i32::from(i16::from_le_bytes([ch[0], ch[1]]));
            let scaled = ((s * q) / 100).clamp(-32768, 32767) as i16;
            let b = scaled.to_le_bytes();
            ch[0] = b[0];
            ch[1] = b[1];
        }
    }

    fn finish_recording(
        api: &Api,
        st: &mut VoxState,
        mic: &mut Option<DirectMic>,
        captured_count: usize,
        flushed_idx: &mut usize,
        send_end: bool,
    ) {
        if mic.take().is_some() {
            let _ = api.mic_close();
        }
        st.mic_level = 0;
        if send_end {
            st.set_prompt("Sending voice to phone...");
            flush_pending_blocks(api, st, captured_count, flushed_idx, MAX_BUFFERED_BLOCKS, true);
            let _ = api.event(20);
            let b = (captured_count as u16).to_le_bytes();
            let pkt = [b'V', b'1', b'E', st.req_id, b[0], b[1]];
            let _ = send_reliable(api, &pkt, 30);
            st.phase = Phase::Thinking;
            st.set_prompt("Transcribing voice...");
            st.set_reply("Waiting for AI response...");
        } else {
            st.phase = Phase::Idle;
        }
    }

    fn wait_paused(api: &Api) -> bool {
        loop {
            match api.event(u32::MAX).map(|e| e.kind) {
                Some(RESUME) => return true,
                Some(BUTTON) => return false,
                _ => {}
            }
        }
    }

    fn main(api: &'static Api) -> i32 {
        let st = unsafe { &mut *&raw mut STATE };
        *st = VoxState::new();
        {
            let buf = unsafe { &mut *&raw mut SAVE_BUF };
            let n = api.load(buf);
            if n > 0 {
                st.decode_save(&buf[..n as usize]);
            }
        }
        st.init_welcome();

        api.keep_screen_on(true);
        let mut motor = Motor::new(api);
        let mut surf = ApiSurface(api);
        let mut inbox = [0u8; MSG_MAX];

        let mut mic: Option<DirectMic> = None;
        let mut mic_fill: usize = 0;
        let mut captured_blocks: usize = 0;
        let mut flushed_blocks: usize = 0;
        let mut adpcm_enc = AdpcmState::default();
        let mut speaker_opened = false;
        let mut dirty_full = true;
        let mut last_ping_ms = api.now().wrapping_sub(5000);

        let _ = send_reliable(api, &[b'V', b'1', b'P', st.flags_byte()], 5);

        loop {
            let now = api.now();
            st.tick = st.tick.wrapping_add(1);
            motor.update();

            if st.phase == Phase::Idle
                && st.link == crate::state::LinkMode::Waiting
                && now.wrapping_sub(last_ping_ms) >= 3500
            {
                let _ = api.send(&[b'V', b'1', b'P', st.flags_byte()]);
                last_ping_ms = now;
            }

            if st.phase == Phase::Listening {
                if let Some(ref mut m) = mic {
                    let accum = unsafe { &mut *&raw mut MIC_ACCUM };
                    let ring = unsafe { &mut *&raw mut REC_BLOCKS };
                    let peak = m.poll(api, |sample| {
                        if mic_fill < ADPCM_SAMPLES {
                            accum[mic_fill] = sample;
                            mic_fill += 1;
                        }
                        if mic_fill == ADPCM_SAMPLES {
                            if captured_blocks < MAX_BUFFERED_BLOCKS {
                                let _ = adpcm::encode_block(
                                    &mut adpcm_enc,
                                    accum,
                                    &mut ring[captured_blocks],
                                );
                                captured_blocks += 1;
                            }
                            mic_fill = 0;
                        }
                    });
                    if peak < 0 {
                        st.set_prompt("Watch mic busy (close phone call)");
                    } else if peak > 0 {
                        let lvl = ((peak * 100) / 22_000).clamp(8, 100) as u8;
                        st.mic_level = ((u16::from(st.mic_level) + u16::from(lvl)) / 2) as u8;
                    } else {
                        st.mic_level = st.mic_level.saturating_sub(4);
                    }
                    // Paced opportunistic BLE stream (at most 2 blocks per 20ms tick = 100 blk/s max, zero ATT overflow)
                    flush_pending_blocks(api, st, captured_blocks, &mut flushed_blocks, 2, false);
                }

                if captured_blocks >= MAX_BUFFERED_BLOCKS
                    || now.wrapping_sub(st.record_start_ms) >= MAX_RECORD_MS
                {
                    motor.play(DOUBLE);
                    finish_recording(
                        api,
                        st,
                        &mut mic,
                        captured_blocks,
                        &mut flushed_blocks,
                        true,
                    );
                    dirty_full = true;
                }
            }

            if speaker_opened && !st.audio_playing && api.audio_queued() <= 0 {
                let _ = api.audio_close();
                speaker_opened = false;
                dirty_full = true;
            }

            let elapsed_rec = if st.phase == Phase::Listening {
                now.wrapping_sub(st.record_start_ms)
            } else {
                0
            };
            render(&mut surf, st, elapsed_rec, dirty_full);
            dirty_full = false;
            api.show();

            let base_wait = if st.phase == Phase::Idle && !st.audio_playing {
                IDLE_FRAME_MS
            } else {
                ACTIVE_FRAME_MS
            };
            let wait = motor.wait().map_or(base_wait, |mw| mw.min(base_wait)).max(1);

            let Some(e) = api.event(wait) else {
                continue;
            };

            match e.kind {
                BUTTON => {
                    motor.off();
                    if mic.take().is_some() {
                        let _ = api.mic_close();
                    }
                    if speaker_opened {
                        let _ = api.audio_close();
                    }
                    save_state(api, st);
                    return 0;
                }
                PAUSE => {
                    motor.off();
                    if st.phase == Phase::Listening {
                        finish_recording(api, st, &mut mic, captured_blocks, &mut flushed_blocks, false);
                    }
                    if speaker_opened {
                        let _ = api.audio_close();
                        speaker_opened = false;
                        st.audio_playing = false;
                    }
                    save_state(api, st);
                    if !wait_paused(api) {
                        return 0;
                    }
                    dirty_full = true;
                }
                RESUME => {
                    dirty_full = true;
                }
                CROWN if e.delta != 0 => {
                    st.scroll(e.delta);
                    motor.play(TICK);
                    dirty_full = true;
                }
                TOUCH_DOWN => {
                    match hit_test(i32::from(e.x), i32::from(e.y)) {
                        Hit::SpeakerToggle => {
                            st.speaker_on = !st.speaker_on;
                            if !st.speaker_on && speaker_opened {
                                let _ = api.audio_close();
                                speaker_opened = false;
                                st.audio_playing = false;
                            }
                            motor.play(TICK);
                            save_state(api, st);
                            dirty_full = true;
                        }
                        Hit::MainOrb => match st.phase {
                            Phase::Idle => {
                                if speaker_opened {
                                    let _ = api.audio_close();
                                    speaker_opened = false;
                                    st.audio_playing = false;
                                }
                                let rc = api.mic_open();
                                if rc < 0 {
                                    st.set_prompt("Mic unavailable");
                                    st.set_reply("Loader could not open watch microphone.");
                                    motor.play(DOUBLE);
                                } else {
                                    mic = Some(DirectMic::new(api.now()));
                                    mic_fill = 0;
                                    captured_blocks = 0;
                                    flushed_blocks = 0;
                                    adpcm_enc = AdpcmState::default();
                                    st.req_id = st.req_id.wrapping_add(1);
                                    st.tx_seq = 0;
                                    st.sent_blocks = 0;
                                    st.record_start_ms = api.now();
                                    st.phase = Phase::Listening;
                                    st.set_prompt("Listening... speak near wrist");
                                    let _ = send_reliable(
                                        api,
                                        &[b'V', b'1', b'S', st.flags_byte(), st.req_id],
                                        8,
                                    );
                                    motor.play(TICK);
                                }
                                dirty_full = true;
                            }
                            Phase::Listening => {
                                motor.play(DOUBLE);
                                finish_recording(
                                    api,
                                    st,
                                    &mut mic,
                                    captured_blocks,
                                    &mut flushed_blocks,
                                    true,
                                );
                                dirty_full = true;
                            }
                            Phase::Thinking => {
                                st.phase = Phase::Idle;
                                st.set_prompt("Cancelled");
                                motor.play(TICK);
                                dirty_full = true;
                            }
                        },
                        _ => {}
                    }
                }
                MESSAGE => {
                    while let Some(pkt) = api.recv(&mut inbox) {
                        let was_q = pkt.len() >= 3 && &pkt[0..3] == b"V1Q";
                        let (done_txt, audio_blk) = st.on_host_packet(pkt);
                        if was_q {
                            motor.play(TICK);
                        }
                        if done_txt {
                            motor.play(DONE);
                            save_state(api, st);
                        }
                        if let Some(blk) = audio_blk {
                            let pcm_out = unsafe { &mut *&raw mut PCM_OUT };
                            let bytes = adpcm::decode_block(blk, pcm_out);
                            if bytes > 0 {
                                if !speaker_opened && api.audio_open(8) == 0 {
                                    let _ = api.audio_volume(100);
                                    speaker_opened = true;
                                }
                                if speaker_opened {
                                    st.audio_playing = true;
                                    scale_pcm_in_place(&mut pcm_out[..bytes], st.volume_pct);
                                    for _ in 0..8 {
                                        if api.audio_write(&pcm_out[..bytes]) > 0 {
                                            break;
                                        }
                                        let _ = api.event(8);
                                    }
                                }
                            }
                        }
                        dirty_full = true;
                    }
                }
                _ => {}
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use crate::state::{ADPCM_BLOCK_LEN, ADPCM_SAMPLES, Hit, LinkMode, Phase, VoxState, hit_test};
    use crate::ui::{SIZE, render};
    use cmf_wp2_app::adpcm::{self, State as AdpcmState};
    use cmf_wp2_ui::{Count, Fb};

    #[test]
    fn vox_protocol_and_persistence_roundtrip() {
        let mut st = VoxState::new();
        st.init_welcome();
        assert_eq!(hit_test(233, 390), Hit::MainOrb);
        assert_eq!(hit_test(300, 48), Hit::SpeakerToggle);

        st.on_host_packet(b"V1O\x01");
        assert_eq!(st.link, LinkMode::TailscalePc);

        st.phase = Phase::Thinking;
        st.on_host_packet(b"V1QWhat is the Tailscale status?");
        assert_eq!(st.prompt_str(), "What is the Tailscale status?");

        let (done1, _) = st.on_host_packet(b"V1T\x00\x00Tailscale is connected ");
        assert!(!done1);
        let (done2, _) = st.on_host_packet(b"V1T\x01\x01to 100.64.0.1!");
        assert!(done2);
        assert_eq!(st.phase, Phase::Idle);
        assert_eq!(st.reply_str(), "Tailscale is connected to 100.64.0.1!");

        let mut buf = [0u8; 2048];
        let n = st.encode_save(&mut buf);
        assert!(n > 20);
        let mut st2 = VoxState::new();
        assert!(st2.decode_save(&buf[..n]));
        assert_eq!(st2.reply_str(), st.reply_str());
    }

    #[test]
    fn adpcm_block_fits_128_byte_ble_mtu_and_ui_renders_clean() {
        let samples = [1200i16; ADPCM_SAMPLES];
        let mut enc = AdpcmState::default();
        let mut pkt = [0u8; 4 + ADPCM_BLOCK_LEN];
        pkt[0..3].copy_from_slice(b"V1A");
        assert_eq!(pkt.len(), 127);
        assert_eq!(adpcm::encode_block(&mut enc, &samples, &mut pkt[4..]), ADPCM_BLOCK_LEN);

        let mut st = VoxState::new();
        st.init_welcome();
        let mut px = vec![0u16; (SIZE * SIZE) as usize];
        for phase in [Phase::Idle, Phase::Listening, Phase::Thinking] {
            st.phase = phase;
            st.mic_level = 65;
            st.sent_blocks = 42;
            let mut cnt = Count::default();
            render(&mut cnt, &mut st, 2400, true);
            assert!(cnt.rects < 2400, "too many rects: {}", cnt.rects);
            let mut fb = Fb::new(&mut px);
            render(&mut fb, &mut st, 2400, true);
            assert_ne!(fb.at(233, 390), 0);
        }
    }
}

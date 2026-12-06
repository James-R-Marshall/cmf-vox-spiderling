//! Vox (`vox.wp2app`) — Push-to-Talk Wrist Voice Agent for CMF Watch Pro 2.
//!
//! Captures 8 kHz AGC-leveled speech via `cmf_wp2_app::mic::Voice`, encodes 30 ms IMA ADPCM
//! blocks (`4 KB/s`), streams them over BLE Channel Key `K` to the Android companion app
//! (which relays over Tailscale to the Home PC AI server or falls back to on-phone AI),
//! displays Crown-scrollable `Inter Medium 20px` answers, and optionally speaks responses
//! through the watch's built-in speaker (`Api::audio_open(8)`).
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
    use cmf_wp2_app::mic::Voice;
    use cmf_wp2_app::{Api, BUTTON, CROWN, MESSAGE, MSG_MAX, PAUSE, RESUME, STORE_MAX, TOUCH_DOWN};
    use cmf_wp2_ui::Surface;
    use cmf_wp2_ui::haptic::{DONE, DOUBLE, Motor, TICK};

    cmf_wp2_app::entry!(main);
    cmf_wp2_app::app_icon!();

    const IDLE_FRAME_MS: u32 = 120;
    const ACTIVE_FRAME_MS: u32 = 25;

    // Large buffers live in `.bss` (`static mut`), never on the 8 KiB watch thread stack,
    // and inside the app block so `audio_write` accepts `&PCM_OUT`.
    static mut STATE: VoxState = VoxState::new();
    static mut SAVE_BUF: [u8; 2048] = [0; 2048];
    static mut MIC_ACCUM: [i16; ADPCM_SAMPLES] = [0; ADPCM_SAMPLES];
    static mut PCM_OUT: [u8; ADPCM_SAMPLES * 2] = [0; ADPCM_SAMPLES * 2];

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

    fn send_packet(api: &Api, pkt: &[u8]) -> bool {
        let mut rc = api.send(pkt);
        for _ in 0..15 {
            if rc != -11 {
                break;
            }
            let _ = api.event(4);
            rc = api.send(pkt);
        }
        rc == 0
    }

    fn scale_pcm_in_place(pcm_bytes: &mut [u8], vol_pct: u8) {
        if vol_pct >= 98 {
            return;
        }
        // Quadratic curve per speaker-tuning.md so Crown/volume steps sound linear
        let v = i32::from(vol_pct);
        let q = (v * v) / 100; // 0..100
        for ch in pcm_bytes.chunks_exact_mut(2) {
            let s = i32::from(i16::from_le_bytes([ch[0], ch[1]]));
            let scaled = ((s * q) / 100).clamp(-32768, 32767) as i16;
            let b = scaled.to_le_bytes();
            ch[0] = b[0];
            ch[1] = b[1];
        }
    }

    fn stop_recording(api: &Api, st: &mut VoxState, voice: &mut Option<Voice>, send_end: bool) {
        if voice.take().is_some() {
            Voice::stop(api);
        }
        st.mic_level = 0;
        if send_end {
            let b = st.sent_blocks.to_le_bytes();
            let pkt = [b'V', b'1', b'E', st.req_id, b[0], b[1]];
            let _ = send_packet(api, &pkt);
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

        let mut voice: Option<Voice> = None;
        let mut mic_fill: usize = 0;
        let mut adpcm_enc = AdpcmState::default();
        let mut speaker_opened = false;
        let mut dirty_full = true;
        let mut last_ping_ms = api.now().wrapping_sub(5000);

        // Send initial presence ping to phone/PC bridge
        let _ = send_packet(api, &[b'V', b'1', b'P', st.flags_byte()]);

        loop {
            let now = api.now();
            st.tick = st.tick.wrapping_add(1);
            motor.update();

            // Periodic bridge presence ping while idle & unlinked
            if st.phase == Phase::Idle
                && st.link == crate::state::LinkMode::Waiting
                && now.wrapping_sub(last_ping_ms) >= 3500
            {
                let _ = send_packet(api, &[b'V', b'1', b'P', st.flags_byte()]);
                last_ping_ms = now;
            }

            // Pump microphone if recording!
            if st.phase == Phase::Listening {
                if let Some(ref mut v) = voice {
                    let accum = unsafe { &mut *&raw mut MIC_ACCUM };
                    let mut peak: i32 = 0;
                    let _ = v.pump(api, |sample| {
                        let a = i32::from(sample).abs();
                        if a > peak {
                            peak = a;
                        }
                        if mic_fill < ADPCM_SAMPLES {
                            accum[mic_fill] = sample;
                            mic_fill += 1;
                        }
                        if mic_fill == ADPCM_SAMPLES {
                            let mut pkt = [0u8; 4 + ADPCM_BLOCK_LEN];
                            pkt[0..3].copy_from_slice(b"V1A");
                            pkt[3] = st.tx_seq;
                            let written = adpcm::encode_block(&mut adpcm_enc, accum, &mut pkt[4..]);
                            if written == ADPCM_BLOCK_LEN && send_packet(api, &pkt) {
                                st.tx_seq = st.tx_seq.wrapping_add(1);
                                st.sent_blocks = st.sent_blocks.saturating_add(1);
                            }
                            mic_fill = 0;
                        }
                    });
                    let lvl = ((peak * 100) / 22_000).clamp(5, 100) as u8;
                    st.mic_level = ((u16::from(st.mic_level) * 2 + u16::from(lvl)) / 3) as u8;
                }

                if now.wrapping_sub(st.record_start_ms) >= MAX_RECORD_MS {
                    motor.play(DOUBLE);
                    stop_recording(api, st, &mut voice, true);
                    dirty_full = true;
                }
            }

            // Check if speaker finished playing queued audio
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
                    if voice.take().is_some() {
                        Voice::stop(api);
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
                        stop_recording(api, st, &mut voice, false);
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
                                let (v, rc) = Voice::start(api);
                                if rc < 0 {
                                    st.set_prompt("Mic unavailable");
                                    st.set_reply("Loader could not open watch microphone.");
                                    motor.play(DOUBLE);
                                } else {
                                    voice = Some(v);
                                    mic_fill = 0;
                                    adpcm_enc = AdpcmState::default();
                                    st.req_id = st.req_id.wrapping_add(1);
                                    st.tx_seq = 0;
                                    st.sent_blocks = 0;
                                    st.record_start_ms = api.now();
                                    st.phase = Phase::Listening;
                                    st.set_prompt("Listening... speak near wrist");
                                    let _ = send_packet(
                                        api,
                                        &[b'V', b'1', b'S', st.flags_byte(), st.req_id],
                                    );
                                    motor.play(TICK);
                                }
                                dirty_full = true;
                            }
                            Phase::Listening => {
                                motor.play(DOUBLE);
                                stop_recording(api, st, &mut voice, true);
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
        assert_eq!(pkt.len(), 127); // strictly <= 128 B MSG_MAX!
        assert_eq!(adpcm::encode_block(&mut enc, &samples, &mut pkt[4..]), ADPCM_BLOCK_LEN);

        let mut st = VoxState::new();
        st.init_welcome();
        let mut px = vec![0u16; (SIZE * SIZE) as usize];
        for phase in [Phase::Idle, Phase::Listening, Phase::Thinking] {
            st.phase = phase;
            st.mic_level = 65;
            let mut cnt = Count::default();
            render(&mut cnt, &mut st, 2400, true);
            assert!(cnt.rects < 2400, "too many rects: {}", cnt.rects);
            let mut fb = Fb::new(&mut px);
            render(&mut fb, &mut st, 2400, true);
            assert_ne!(fb.at(233, 390), 0);
        }
    }
}

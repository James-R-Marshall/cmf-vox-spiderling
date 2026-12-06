//! Pure Vox state machine, wire protocol (`V1*`), word-wrapping, and NAND persistence (`no_std`, zero FPU).

pub const SAVE_MAGIC: u32 = 0x564F_5831; // "VOX1"
pub const PROMPT_CAP: usize = 160;
pub const REPLY_CAP: usize = 1536;
pub const ADPCM_SAMPLES: usize = 240; // 30 ms @ 8 kHz -> 3 + 120 = 123 B block (`V1A` + seq + 123 = 127 B <= 128 B!)
pub const ADPCM_BLOCK_LEN: usize = 3 + ADPCM_SAMPLES / 2; // 123 bytes
pub const MAX_RECORD_MS: u32 = 15_000; // 15s max per voice turn (~60 KB total)

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum LinkMode {
    Waiting,
    TailscalePc,
    PhoneLocal,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Phase {
    Idle,
    Listening,
    Thinking,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Hit {
    SpeakerToggle,
    MainOrb,
    TextCard,
    None,
}

pub const ORB_CX: i32 = 233;
pub const ORB_CY: i32 = 390;
pub const ORB_R: i32 = 44;

pub fn hit_test(x: i32, y: i32) -> Hit {
    let dx = x - ORB_CX;
    let dy = y - ORB_CY;
    if dx * dx + dy * dy <= (ORB_R + 14) * (ORB_R + 14) {
        return Hit::MainOrb;
    }
    if (236..=382).contains(&x) && (28..=68).contains(&y) {
        return Hit::SpeakerToggle;
    }
    if (72..=334).contains(&y) {
        return Hit::TextCard;
    }
    Hit::None
}

pub struct VoxState {
    pub phase: Phase,
    pub link: LinkMode,
    pub speaker_on: bool,
    pub volume_pct: u8,
    pub req_id: u8,
    pub tx_seq: u8,
    pub sent_blocks: u16,
    pub record_start_ms: u32,
    pub mic_level: u8, // 0..=100 VU meter
    pub scroll_line: usize,
    pub total_lines: usize,
    pub tick: u32,
    pub audio_playing: bool,

    pub prompt_buf: [u8; PROMPT_CAP],
    pub prompt_len: usize,

    pub reply_buf: [u8; REPLY_CAP],
    pub reply_len: usize,
}

impl VoxState {
    pub const fn new() -> Self {
        Self {
            phase: Phase::Idle,
            link: LinkMode::Waiting,
            speaker_on: true,
            volume_pct: 85,
            req_id: 0,
            tx_seq: 0,
            sent_blocks: 0,
            record_start_ms: 0,
            mic_level: 0,
            scroll_line: 0,
            total_lines: 0,
            tick: 0,
            audio_playing: false,
            prompt_buf: [0; PROMPT_CAP],
            prompt_len: 0,
            reply_buf: [0; REPLY_CAP],
            reply_len: 0,
        }
    }

    pub fn init_welcome(&mut self) {
        if self.reply_len == 0 {
            self.set_prompt("Tap the mic orb below to speak");
            self.set_reply(
                "Vox links over BLE Key K to your Android phone, relaying voice to your Home PC over Tailscale (or local phone AI offline).",
            );
        }
    }

    pub fn prompt_str(&self) -> &str {
        utf8_prefix(&self.prompt_buf[..self.prompt_len])
    }

    pub fn reply_str(&self) -> &str {
        utf8_prefix(&self.reply_buf[..self.reply_len])
    }

    pub fn set_prompt(&mut self, s: &str) {
        let n = clamp_utf8(s.as_bytes(), PROMPT_CAP);
        self.prompt_buf[..n].copy_from_slice(&s.as_bytes()[..n]);
        self.prompt_len = n;
    }

    pub fn set_reply(&mut self, s: &str) {
        let n = clamp_utf8(s.as_bytes(), REPLY_CAP);
        self.reply_buf[..n].copy_from_slice(&s.as_bytes()[..n]);
        self.reply_len = n;
        self.scroll_line = 0;
    }

    pub fn append_reply(&mut self, bytes: &[u8], reset: bool) {
        if reset {
            self.reply_len = 0;
            self.scroll_line = 0;
        }
        let room = REPLY_CAP.saturating_sub(self.reply_len);
        let take = clamp_utf8(bytes, room);
        if take > 0 {
            self.reply_buf[self.reply_len..self.reply_len + take].copy_from_slice(&bytes[..take]);
            self.reply_len += take;
        }
    }

    pub fn scroll(&mut self, delta: i16) {
        let max_scroll = self.total_lines.saturating_sub(6);
        if delta > 0 {
            self.scroll_line = (self.scroll_line + 1).min(max_scroll);
        } else if delta < 0 {
            self.scroll_line = self.scroll_line.saturating_sub(1);
        }
    }

    pub fn flags_byte(&self) -> u8 {
        u8::from(self.speaker_on)
    }

    /// Encode settings + last Q&A into `out` (`<= 2048 B`, well within `STORE_MAX = 4096 B`).
    pub fn encode_save(&self, out: &mut [u8]) -> usize {
        let p_len = self.prompt_len.min(PROMPT_CAP);
        let r_len = self.reply_len.min(REPLY_CAP);
        let needed = 12 + p_len + r_len;
        if out.len() < needed {
            return 0;
        }
        out[0..4].copy_from_slice(&SAVE_MAGIC.to_le_bytes());
        out[4] = u8::from(self.speaker_on);
        out[5] = self.volume_pct;
        out[6] = self.req_id;
        out[7] = 0;
        out[8..10].copy_from_slice(&(p_len as u16).to_le_bytes());
        out[10..12].copy_from_slice(&(r_len as u16).to_le_bytes());
        out[12..12 + p_len].copy_from_slice(&self.prompt_buf[..p_len]);
        out[12 + p_len..12 + p_len + r_len].copy_from_slice(&self.reply_buf[..r_len]);
        needed
    }

    pub fn decode_save(&mut self, raw: &[u8]) -> bool {
        if raw.len() < 12 {
            return false;
        }
        if u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]) != SAVE_MAGIC {
            return false;
        }
        self.speaker_on = raw[4] != 0;
        self.volume_pct = raw[5].clamp(20, 100);
        self.req_id = raw[6];
        let p_len = usize::from(u16::from_le_bytes([raw[8], raw[9]])).min(PROMPT_CAP);
        let r_len = usize::from(u16::from_le_bytes([raw[10], raw[11]])).min(REPLY_CAP);
        if raw.len() < 12 + p_len + r_len {
            return false;
        }
        self.prompt_buf[..p_len].copy_from_slice(&raw[12..12 + p_len]);
        self.prompt_len = p_len;
        self.reply_buf[..r_len].copy_from_slice(&raw[12 + p_len..12 + p_len + r_len]);
        self.reply_len = r_len;
        self.scroll_line = 0;
        true
    }

    /// Process an incoming `V1*` host packet. Returns `(text_finished, adpcm_payload)`.
    pub fn on_host_packet<'a>(&mut self, pkt: &'a [u8]) -> (bool, Option<&'a [u8]>) {
        if pkt.len() < 3 || &pkt[0..2] != b"V1" {
            return (false, None);
        }
        match pkt[2] {
            b'O' => {
                if pkt.len() >= 4 {
                    self.link = match pkt[3] {
                        1 => LinkMode::TailscalePc,
                        2 => LinkMode::PhoneLocal,
                        _ => LinkMode::Waiting,
                    };
                }
                (false, None)
            }
            b'Q' => {
                // Transcript of what user said
                let text = utf8_prefix(&pkt[3..]);
                self.set_prompt(text);
                self.set_reply("Thinking...");
                (false, None)
            }
            b'T' => {
                // V1T [chunk_idx: u8] [is_last: u8] [utf8...]
                if pkt.len() >= 5 {
                    let chunk_idx = pkt[3];
                    let is_last = pkt[4] != 0;
                    self.append_reply(&pkt[5..], chunk_idx == 0);
                    if is_last {
                        self.phase = Phase::Idle;
                        return (true, None);
                    }
                }
                (false, None)
            }
            b'W' => {
                // V1W [seq: u8] [adpcm_block...]
                if pkt.len() >= 4 + 4 && self.speaker_on {
                    return (false, Some(&pkt[4..]));
                }
                (false, None)
            }
            b'D' => {
                self.audio_playing = false;
                (false, None)
            }
            _ => (false, None),
        }
    }
}

pub fn utf8_prefix(b: &[u8]) -> &str {
    match core::str::from_utf8(b) {
        Ok(s) => s,
        Err(e) => unsafe { core::str::from_utf8_unchecked(&b[..e.valid_up_to()]) },
    }
}

fn clamp_utf8(b: &[u8], max_len: usize) -> usize {
    let s = utf8_prefix(&b[..b.len().min(max_len)]);
    s.len()
}

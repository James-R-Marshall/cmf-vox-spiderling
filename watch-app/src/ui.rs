//! Vox 466x466 Round AMOLED UI (`cmf_wp2_ui::Surface`).
//! Pure black `#000000` background for zero OLED power draw, CMF Orange + Cyan accents,
//! Crown-scrollable `Inter Medium 20px` response card, `SPK ON/OFF` tap pill, and live
//! voice-reactive Push-to-Talk orb.

use crate::state::{LinkMode, ORB_CX, ORB_CY, ORB_R, Phase, VoxState};
use cmf_wp2_ui::Surface;
use cmf_wp2_ui::color::Rgb;
use cmf_wp2_ui::draw::disc;
use cmf_wp2_ui::font;
use cmf_wp2_ui::motion::isqrt;

pub const SIZE: i32 = 466;
pub const C: i32 = 233;
const VISIBLE_LINES: usize = 6;
const MAX_WRAP_LINES: usize = 48;

struct FmtBuf<const N: usize> {
    b: [u8; N],
    len: usize,
}

impl<const N: usize> FmtBuf<N> {
    fn new() -> Self {
        Self { b: [0; N], len: 0 }
    }
    fn as_str(&self) -> &str {
        core::str::from_utf8(&self.b[..self.len]).unwrap_or("")
    }
}

impl<const N: usize> core::fmt::Write for FmtBuf<N> {
    fn write_str(&mut self, s: &str) -> core::fmt::Result {
        let take = s.len().min(N - self.len);
        self.b[self.len..self.len + take].copy_from_slice(&s.as_bytes()[..take]);
        self.len += take;
        Ok(())
    }
}

fn fast_pill(s: &mut impl Surface, x: i32, y: i32, w: i32, h: i32, r: i32, col: u16) {
    let r = r.min(w / 2).min(h / 2).max(0);
    if r == 0 {
        s.rect(x, y, w, h, col);
        return;
    }
    let r2 = r * r;
    for row in 0..h {
        let dy = if row < r {
            r - row
        } else if row >= h - r {
            row - (h - 1 - r)
        } else {
            0
        };
        if dy == 0 {
            s.rect(x, y + row, w, 1, col);
        } else {
            let dx = isqrt((r2 - dy * dy).max(0));
            let inset = r - dx;
            s.rect(x + inset, y + row, w - inset * 2, 1, col);
        }
    }
}

fn fast_circle(s: &mut impl Surface, cx: i32, cy: i32, r: i32, col: u16) {
    if r <= 0 {
        return;
    }
    let r2 = r * r;
    for dy in -r..=r {
        let dx = isqrt((r2 - dy * dy).max(0));
        s.rect(cx - dx, cy + dy, dx * 2 + 1, 1, col);
    }
}

pub fn render(s: &mut impl Surface, st: &mut VoxState, elapsed_rec_ms: u32, full: bool) {
    use core::fmt::Write;

    let black = Rgb(0, 0, 0);

    if full {
        s.rect(0, 0, SIZE, 330, 0x0000);

        // 1. Top Status Bar (`y = 36..64`, safely below loader clock at `y = 4..26`)
        let (link_txt, link_bg, link_dot) = match st.link {
            LinkMode::TailscalePc => ("PC LINK", Rgb(0x11, 0x2E, 0x24), Rgb(0x34, 0xD3, 0x99)),
            LinkMode::PhoneLocal => ("PHONE AI", Rgb(0x12, 0x29, 0x3A), Rgb(0x22, 0xD3, 0xEE)),
            LinkMode::Waiting => ("BLE READY", Rgb(0x26, 0x26, 0x2C), Rgb(0xFB, 0xBF, 0x24)),
        };
        fast_pill(s, 96, 36, 134, 28, 14, link_bg.rgb565());
        fast_circle(s, 112, 50, 5, link_dot.rgb565());
        let _ = font::draw(s, 124, 40, link_txt, 0xFFFF);

        // Speaker Toggle Pill (`x = 240..370, y = 36..64`)
        let (spk_txt, spk_bg, spk_fg) = if st.speaker_on {
            ("SPK ON", Rgb(0x3B, 0x1D, 0x14).rgb565(), Rgb(0xFF, 0x78, 0x47).rgb565())
        } else {
            ("SPK OFF", Rgb(0x1E, 0x20, 0x28).rgb565(), 0x8410)
        };
        fast_pill(s, 240, 36, 130, 28, 14, spk_bg);
        font::centre(s, 305, 40, spk_txt, spk_fg);

        // 2. Conversation Card (`y = 74..326`, chord at `y = 326` is `x = 25..441`)
        let card_bg = Rgb(0x12, 0x15, 0x1E).rgb565();
        fast_pill(s, 44, 74, 378, 250, 22, card_bg);

        // Prompt line (`You: ...`)
        let mut p_line = FmtBuf::<180>::new();
        let _ = write!(p_line, "> {}", st.prompt_str());
        let _ = font::fitted(s, 64, 86, p_line.as_str(), 338, Rgb(0x38, 0xBD, 0xF8).rgb565());

        // Thin divider
        s.rect(64, 114, 338, 1, Rgb(0x26, 0x2B, 0x3D).rgb565());

        // Wrapped AI response lines (`y = 124..304`, 6 lines * 30 px)
        let scroll = {
            let mut lines = [""; MAX_WRAP_LINES];
            let count = font::wrap(st.reply_str(), 330, &mut lines);
            let sc = st.scroll_line.min(count.saturating_sub(VISIBLE_LINES));
            let end = (sc + VISIBLE_LINES).min(count);
            for (row_idx, line) in lines[sc..end].iter().enumerate() {
                let ly = 124 + (row_idx as i32) * 30;
                let _ = font::fitted(s, 64, ly, line, 332, 0xFFFF);
            }
            (count, sc)
        };
        st.total_lines = scroll.0;
        st.scroll_line = scroll.1;
        let count = scroll.0;

        // Scroll bar track if > VISIBLE_LINES
        if count > VISIBLE_LINES {
            let track_y = 124;
            let track_h = 176;
            s.rect(406, track_y, 4, track_h, Rgb(0x26, 0x2B, 0x3D).rgb565());
            let thumb_h = ((VISIBLE_LINES * track_h as usize) / count).max(20) as i32;
            let max_off = count - VISIBLE_LINES;
            let thumb_y = track_y + ((st.scroll_line as i32) * (track_h - thumb_h)) / (max_off as i32);
            s.rect(406, thumb_y, 4, thumb_h, Rgb(0xFF, 0x5A, 0x1F).rgb565());
        }
    }

    // 3. Bottom Push-to-Talk Orb Zone (`y = 330..466`) — animated smoothly!
    s.rect(0, 330, SIZE, SIZE - 330, 0x0000);

    match st.phase {
        Phase::Idle => {
            let orb_col = if st.audio_playing {
                Rgb(0x22, 0xD3, 0xEE)
            } else {
                Rgb(0xFF, 0x5A, 0x1F)
            };
            let pulse = ((st.tick / 4) % 4) as i32;
            fast_circle(s, ORB_CX, ORB_CY, ORB_R + 5 + pulse, orb_col.scale(280).rgb565());
            disc(s, ORB_CX, ORB_CY, ORB_R, orb_col, black);
            draw_mic_glyph(s, ORB_CX, ORB_CY - 2, 0xFFFF);
            font::centre(
                s,
                C,
                332,
                if st.audio_playing { "SPEAKING..." } else { "TAP TO TALK" },
                0xAD55,
            );
        }
        Phase::Listening => {
            // Live voice-reactive halo + equalizer bars!
            let vu_boost = (i32::from(st.mic_level) * 14) / 100;
            fast_circle(
                s,
                ORB_CX,
                ORB_CY,
                ORB_R + 8 + vu_boost,
                Rgb(0x5A, 0x12, 0x1E).rgb565(),
            );
            disc(s, ORB_CX, ORB_CY, ORB_R, Rgb(0xEF, 0x44, 0x44), black);
            // Stop square inside orb
            s.rect(ORB_CX - 11, ORB_CY - 11, 22, 22, 0xFFFF);

            // Equalizer bars flanking the orb
            for side in [-1i32, 1i32] {
                for b in 0..3 {
                    let bx = ORB_CX + side * (ORB_R + 24 + b * 12);
                    let wave = ((st.tick as i32 + b * 3) % 7 - 3).abs();
                    let bh = (8 + (i32::from(st.mic_level) * (4 - b)) / 10 + wave * 3).clamp(6, 44);
                    s.rect(bx - 3, ORB_CY - bh / 2, 6, bh, Rgb(0xFF, 0x78, 0x47).rgb565());
                }
            }

            let secs = elapsed_rec_ms / 1000;
            let tenths = (elapsed_rec_ms % 1000) / 100;
            let mut rec_lbl = FmtBuf::<40>::new();
            let _ = write!(rec_lbl, "REC {}.{}s ({} blk) • SEND", secs, tenths, st.sent_blocks);
            font::centre(s, C, 332, rec_lbl.as_str(), Rgb(0xFF, 0x8A, 0x8A).rgb565());
        }
        Phase::Thinking => {
            let pulse = if (st.tick / 3) % 2 == 0 { 6 } else { 2 };
            fast_circle(s, ORB_CX, ORB_CY, ORB_R + pulse + 4, Rgb(0x2E, 0x1B, 0x5B).rgb565());
            disc(s, ORB_CX, ORB_CY, ORB_R, Rgb(0x8B, 0x5C, 0xF6), black);
            // Three animated thinking dots inside orb
            let active_dot = ((st.tick / 3) % 3) as i32;
            for i in 0..3 {
                let c = if i == active_dot { 0xFFFF } else { 0x8410 };
                fast_circle(s, ORB_CX - 16 + i * 16, ORB_CY, 4, c);
            }
            font::centre(s, C, 332, "THINKING... (TAP CANCEL)", Rgb(0xC4, 0xB5, 0xFD).rgb565());
        }
    }
}

fn draw_mic_glyph(s: &mut impl Surface, cx: i32, cy: i32, col: u16) {
    // Crisp capsule microphone icon
    fast_pill(s, cx - 7, cy - 16, 14, 22, 7, col);
    // U-stand
    s.rect(cx - 12, cy - 3, 3, 10, col);
    s.rect(cx + 9, cy - 3, 3, 10, col);
    s.rect(cx - 10, cy + 7, 20, 3, col);
    // Stem + base
    s.rect(cx - 1, cy + 10, 3, 7, col);
    s.rect(cx - 7, cy + 16, 15, 3, col);
}

use serde::{Deserialize, Serialize};
use unicode_segmentation::UnicodeSegmentation;

use crate::edl::AlignedTimeline;
use crate::error::RecapCoreError;

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum SubtitleFormat {
    Srt,
    Vtt,
    Ass,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
pub enum AspectRatio {
    #[serde(rename = "16:9")]
    Landscape16x9,
    #[serde(rename = "9:16")]
    Portrait9x16,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SubtitleConfig {
    pub format: SubtitleFormat,
    pub aspect_ratio: AspectRatio,
    pub font_name: String,
    pub font_size: u16,
    pub max_graphemes_per_line: usize,
}

impl Default for SubtitleConfig {
    fn default() -> Self {
        Self {
            format: SubtitleFormat::Ass,
            aspect_ratio: AspectRatio::Landscape16x9,
            font_name: "Noto Sans Myanmar".to_string(),
            font_size: 56,
            max_graphemes_per_line: 36,
        }
    }
}

/// Wraps text into lines without ever splitting a Unicode extended grapheme cluster
/// (critical for Myanmar stacked consonants, medials, and vowel signs).
pub fn wrap_unicode_text(text: &str, max_graphemes: usize) -> Vec<String> {
    let normalized = text.split_whitespace().collect::<Vec<_>>().join(" ");
    let graphemes: Vec<&str> = normalized.graphemes(true).collect();
    if graphemes.is_empty() {
        return Vec::new();
    }
    if graphemes.len() <= max_graphemes {
        return vec![normalized];
    }

    let mut lines = Vec::new();
    let mut start = 0;

    while start < graphemes.len() {
        let remaining = graphemes.len() - start;
        if remaining <= max_graphemes {
            let line: String = graphemes[start..].concat();
            let trimmed = line.trim().to_string();
            if !trimmed.is_empty() {
                lines.push(trimmed);
            }
            break;
        }

        let hard_end = start + max_graphemes;
        // Prefer breaking at whitespace or Myanmar punctuation ('၊', '။') within the second half of the line.
        let min_soft_break = start + (max_graphemes / 2);
        let mut break_at = hard_end;
        for idx in (min_soft_break..=hard_end).rev() {
            if idx < graphemes.len() {
                let g = graphemes[idx];
                if g == " " {
                    break_at = idx;
                    break;
                }
                if g == "၊" || g == "။" || g == "," || g == "." {
                    break_at = idx + 1;
                    break;
                }
            }
        }

        let line: String = graphemes[start..break_at].concat();
        let trimmed = line.trim().to_string();
        if !trimmed.is_empty() {
            lines.push(trimmed);
        }

        start = break_at;
        while start < graphemes.len() && graphemes[start] == " " {
            start += 1;
        }
    }

    lines
}

/// Formats milliseconds as SRT timestamp (`HH:MM:SS,mmm`).
pub fn format_srt_time(ms: u64) -> String {
    let hours = ms / 3_600_000;
    let minutes = (ms % 3_600_000) / 60_000;
    let seconds = (ms % 60_000) / 1_000;
    let millis = ms % 1_000;
    format!("{hours:02}:{minutes:02}:{seconds:02},{millis:03}")
}

/// Formats milliseconds as WebVTT timestamp (`HH:MM:SS.mmm`).
pub fn format_vtt_time(ms: u64) -> String {
    let hours = ms / 3_600_000;
    let minutes = (ms % 3_600_000) / 60_000;
    let seconds = (ms % 60_000) / 1_000;
    let millis = ms % 1_000;
    format!("{hours:02}:{minutes:02}:{seconds:02}.{millis:03}")
}

/// Formats milliseconds as ASS timestamp (`H:MM:SS.cc`).
pub fn format_ass_time(ms: u64) -> String {
    let hours = ms / 3_600_000;
    let minutes = (ms % 3_600_000) / 60_000;
    let seconds = (ms % 60_000) / 1_000;
    let centis = (ms % 1_000) / 10;
    format!("{hours}:{minutes:02}:{seconds:02}.{centis:02}")
}

/// Sanitizes subtitle dialogue text against ASS override-tag injection (`{...}` and `\`).
fn escape_ass_text(text: &str) -> String {
    text.replace('\\', "\\\\")
        .replace('{', "(")
        .replace('}', ")")
        .replace(['\r', '\n'], " ")
}

/// Generates SRT, WebVTT, or ASS subtitles from an aligned recap timeline.
pub fn build_subtitles(
    timeline: &AlignedTimeline,
    config: &SubtitleConfig,
) -> Result<String, RecapCoreError> {
    if !(8..=80).contains(&config.max_graphemes_per_line) {
        return Err(RecapCoreError::InvalidSubtitleWrapWidth(
            config.max_graphemes_per_line,
        ));
    }

    match config.format {
        SubtitleFormat::Srt => Ok(build_srt(timeline, config.max_graphemes_per_line)),
        SubtitleFormat::Vtt => Ok(build_vtt(timeline, config.max_graphemes_per_line)),
        SubtitleFormat::Ass => Ok(build_ass(timeline, config)),
    }
}

fn build_srt(timeline: &AlignedTimeline, max_graphemes: usize) -> String {
    let mut out = String::new();
    for (idx, seg) in timeline.segments.iter().enumerate() {
        let lines = wrap_unicode_text(&seg.narration_text, max_graphemes);
        let body = lines.join("\n");
        let cue_num = idx + 1;
        out.push_str(&format!(
            "{cue_num}\n{} --> {}\n{body}\n\n",
            format_srt_time(seg.output_start_ms),
            format_srt_time(seg.output_end_ms),
        ));
    }
    out
}

fn build_vtt(timeline: &AlignedTimeline, max_graphemes: usize) -> String {
    let mut out = String::from("WEBVTT\n\n");
    for seg in &timeline.segments {
        let lines = wrap_unicode_text(&seg.narration_text, max_graphemes);
        let body = lines.join("\n");
        out.push_str(&format!(
            "{} --> {}\n{body}\n\n",
            format_vtt_time(seg.output_start_ms),
            format_vtt_time(seg.output_end_ms),
        ));
    }
    out
}

fn build_ass(timeline: &AlignedTimeline, config: &SubtitleConfig) -> String {
    let (play_res_x, play_res_y, margin_v) = match config.aspect_ratio {
        AspectRatio::Landscape16x9 => (1920, 1080, 64),
        AspectRatio::Portrait9x16 => (1080, 1920, 260),
    };

    let safe_font = escape_ass_text(&config.font_name);
    let safe_title = escape_ass_text(&timeline.title);

    let mut out = format!(
        "[Script Info]\n\
         Title: {safe_title}\n\
         ScriptType: v4.00+\n\
         WrapStyle: 2\n\
         ScaledBorderAndShadow: yes\n\
         PlayResX: {play_res_x}\n\
         PlayResY: {play_res_y}\n\n\
         [V4+ Styles]\n\
         Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n\
         Style: Default,{safe_font},{font_size},&H00F3F4F6,&H00481DE1,&H00100D0B,&H960B0D10,0,0,0,0,100,100,0,0,1,3,1,2,48,48,{margin_v},1\n\n\
         [Events]\n\
         Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n",
        font_size = config.font_size,
    );

    for seg in &timeline.segments {
        let wrapped = wrap_unicode_text(&seg.narration_text, config.max_graphemes_per_line);
        let escaped_lines: Vec<String> = wrapped.iter().map(|l| escape_ass_text(l)).collect();
        let dialogue = escaped_lines.join("\\N");
        out.push_str(&format!(
            "Dialogue: 0,{},{},Default,,0,0,0,,{dialogue}\n",
            format_ass_time(seg.output_start_ms),
            format_ass_time(seg.output_end_ms),
        ));
    }

    out
}

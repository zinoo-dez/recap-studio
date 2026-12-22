use serde::{Deserialize, Serialize};

use crate::edl::AlignedTimeline;
use crate::error::RecapCoreError;

pub const MIN_COPYRIGHT_CLIP_MS: u64 = 1_500;
pub const MAX_COPYRIGHT_CLIP_MS: u64 = 10_000;
pub const DEFAULT_COPYRIGHT_CLIP_MS: u64 = 4_000;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct CopyrightSafeConfig {
    /// Maximum continuous duration (in ms) for any single source clip before forcing a micro-cut.
    pub max_clip_ms: u64,
    /// Alternate horizontal flip on odd-indexed sub-cuts to disrupt visual fingerprinting.
    pub alternate_horizontal_flip: bool,
    /// Subtle zoom factor (e.g., 1.04 = 4% crop-zoom).
    pub zoom_factor: f64,
    /// Subtle brightness shift (-0.10..=0.10).
    pub brightness_shift: f64,
    /// Original movie audio attenuation in dB (e.g., -100.0 = muted, -26.0 = ducked).
    pub source_audio_gain_db: f64,
}

impl Default for CopyrightSafeConfig {
    fn default() -> Self {
        Self {
            max_clip_ms: DEFAULT_COPYRIGHT_CLIP_MS,
            alternate_horizontal_flip: true,
            zoom_factor: 1.04,
            brightness_shift: 0.02,
            source_audio_gain_db: -100.0,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct RenderClip {
    pub clip_id: String,
    pub segment_sequence_index: u32,
    pub sub_cut_index: u32,
    pub source_start_ms: u64,
    pub source_end_ms: u64,
    pub output_start_ms: u64,
    pub output_end_ms: u64,
    pub playback_speed: f64,
    pub horizontal_flip: bool,
    pub zoom_factor: f64,
    pub brightness_shift: f64,
    pub source_audio_gain_db: f64,
}

/// Splits an aligned timeline into deterministic copyright-safe micro-cuts (`<= max_clip_ms`)
/// while preserving exact cumulative output duration (zero audio/video sync drift).
pub fn plan_copyright_safe_cuts(
    timeline: &AlignedTimeline,
    config: &CopyrightSafeConfig,
) -> Result<Vec<RenderClip>, RecapCoreError> {
    if !(MIN_COPYRIGHT_CLIP_MS..=MAX_COPYRIGHT_CLIP_MS).contains(&config.max_clip_ms) {
        return Err(RecapCoreError::InvalidMaxClipMs(config.max_clip_ms));
    }
    if !(1.00..=1.25).contains(&config.zoom_factor) || !config.zoom_factor.is_finite() {
        return Err(RecapCoreError::InvalidZoomFactor(format!(
            "{:.3}",
            config.zoom_factor
        )));
    }

    let mut clips = Vec::new();
    let mut global_cut_counter: u32 = 0;

    for seg in &timeline.segments {
        let out_span = seg.output_end_ms - seg.output_start_ms;
        let src_span = seg.source_end_ms - seg.source_start_ms;
        let cut_count = out_span.div_ceil(config.max_clip_ms).max(1);

        let mut seg_out_cursor = seg.output_start_ms;
        let mut seg_src_cursor = seg.source_start_ms;

        for idx in 0..cut_count {
            let is_last = idx + 1 == cut_count;

            let sub_out_end = if is_last {
                seg.output_end_ms
            } else {
                let remaining_out = seg.output_end_ms - seg_out_cursor;
                let remaining_cuts = cut_count - idx;
                // Distribute evenly so we never leave a tiny 50ms tail sliver.
                let chunk = remaining_out / remaining_cuts;
                seg_out_cursor
                    .checked_add(chunk.max(1))
                    .ok_or(RecapCoreError::ArithmeticOverflow)?
                    .min(seg.output_end_ms)
            };

            let sub_src_end = if is_last {
                seg.source_end_ms
            } else {
                let ratio = ((sub_out_end - seg.output_start_ms) as f64) / (out_span as f64);
                let target_src = seg.source_start_ms + ((src_span as f64) * ratio).round() as u64;
                target_src
                    .max(seg_src_cursor.saturating_add(1))
                    .min(seg.source_end_ms)
            };

            let horizontal_flip = config.alternate_horizontal_flip && (global_cut_counter % 2 == 1);
            let sub_idx_u32 = u32::try_from(idx).unwrap_or(u32::MAX);

            clips.push(RenderClip {
                clip_id: format!("seg{:04}_cut{:02}", seg.sequence_index, sub_idx_u32),
                segment_sequence_index: seg.sequence_index,
                sub_cut_index: sub_idx_u32,
                source_start_ms: seg_src_cursor,
                source_end_ms: sub_src_end.max(seg_src_cursor + 1),
                output_start_ms: seg_out_cursor,
                output_end_ms: sub_out_end,
                playback_speed: seg.playback_speed,
                horizontal_flip,
                zoom_factor: config.zoom_factor,
                brightness_shift: config.brightness_shift,
                source_audio_gain_db: config.source_audio_gain_db,
            });

            seg_out_cursor = sub_out_end;
            seg_src_cursor = sub_src_end;
            global_cut_counter = global_cut_counter.saturating_add(1);
        }
    }

    Ok(clips)
}

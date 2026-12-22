use std::collections::HashMap;

use serde::{Deserialize, Serialize};

use crate::error::RecapCoreError;

pub const SUPPORTED_SCHEMA_VERSION: &str = "1.0";
const MIN_PLAYBACK_SPEED: f64 = 0.85;
const MAX_PLAYBACK_SPEED: f64 = 1.35;

/// Gemini Structured JSON Output contract (`recap_edl_v1`).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GeminiEdlDocument {
    pub schema_version: String,
    pub language: String,
    pub title: String,
    pub total_source_duration_ms: u64,
    pub segments: Vec<GeminiEdlSegment>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GeminiEdlSegment {
    pub sequence_index: u32,
    pub source_start_ms: u64,
    pub source_end_ms: u64,
    pub narration_text: String,
    #[serde(default = "default_emotion_tone")]
    pub emotion_tone: String,
    #[serde(default)]
    pub scene_summary: String,
}

fn default_emotion_tone() -> String {
    "neutral".to_string()
}

/// Exact synthesized TTS duration per segment returned by the cloud TTS worker.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TtsSegmentTiming {
    pub sequence_index: u32,
    pub tts_duration_ms: u64,
    pub audio_ref: String,
}

/// Behavior when a segment's `source_end_ms` slightly exceeds `total_source_duration_ms`.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum BoundsPolicy {
    /// Deterministically clamp `source_end_ms` to `total_source_duration_ms` if `source_start_ms` is in bounds.
    ClampEnd,
    /// Reject any segment whose `source_end_ms > total_source_duration_ms`.
    Strict,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct AlignedTimeline {
    pub title: String,
    pub language: String,
    pub total_source_duration_ms: u64,
    pub total_output_duration_ms: u64,
    pub segments: Vec<AlignedSegment>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct AlignedSegment {
    pub sequence_index: u32,
    pub source_start_ms: u64,
    pub source_end_ms: u64,
    pub output_start_ms: u64,
    pub output_end_ms: u64,
    pub tts_duration_ms: u64,
    pub playback_speed: f64,
    pub audio_ref: String,
    pub narration_text: String,
    pub emotion_tone: String,
}

/// Validates a Gemini EDL document and normalizes segment ordering by `sequence_index`.
pub fn validate_edl(
    doc: &GeminiEdlDocument,
    bounds_policy: BoundsPolicy,
) -> Result<GeminiEdlDocument, RecapCoreError> {
    if doc.schema_version != SUPPORTED_SCHEMA_VERSION {
        return Err(RecapCoreError::UnsupportedSchemaVersion(
            doc.schema_version.clone(),
        ));
    }
    if doc.total_source_duration_ms == 0 {
        return Err(RecapCoreError::InvalidSourceDuration);
    }
    if doc.segments.is_empty() {
        return Err(RecapCoreError::EmptySegments);
    }

    let mut normalized = doc.segments.clone();
    normalized.sort_by_key(|s| s.sequence_index);

    for seg in &mut normalized {
        if seg.narration_text.trim().is_empty() {
            return Err(RecapCoreError::EmptyNarration {
                sequence_index: seg.sequence_index,
            });
        }
        if seg.source_start_ms >= doc.total_source_duration_ms {
            return Err(RecapCoreError::SegmentOutOfBounds {
                sequence_index: seg.sequence_index,
                start_ms: seg.source_start_ms,
                source_duration_ms: doc.total_source_duration_ms,
            });
        }
        if seg.source_end_ms > doc.total_source_duration_ms {
            match bounds_policy {
                BoundsPolicy::ClampEnd => {
                    seg.source_end_ms = doc.total_source_duration_ms;
                }
                BoundsPolicy::Strict => {
                    return Err(RecapCoreError::SegmentOutOfBounds {
                        sequence_index: seg.sequence_index,
                        start_ms: seg.source_start_ms,
                        source_duration_ms: doc.total_source_duration_ms,
                    });
                }
            }
        }
        if seg.source_end_ms <= seg.source_start_ms {
            return Err(RecapCoreError::InvalidSegmentBounds {
                sequence_index: seg.sequence_index,
                start_ms: seg.source_start_ms,
                end_ms: seg.source_end_ms,
            });
        }
    }

    Ok(GeminiEdlDocument {
        schema_version: doc.schema_version.clone(),
        language: doc.language.clone(),
        title: doc.title.clone(),
        total_source_duration_ms: doc.total_source_duration_ms,
        segments: normalized,
    })
}

/// Aligns validated EDL segments to exact synthesized TTS durations on a continuous output timeline.
pub fn align_edl_with_tts(
    doc: &GeminiEdlDocument,
    timings: &[TtsSegmentTiming],
    bounds_policy: BoundsPolicy,
) -> Result<AlignedTimeline, RecapCoreError> {
    let validated = validate_edl(doc, bounds_policy)?;
    let timing_map: HashMap<u32, &TtsSegmentTiming> =
        timings.iter().map(|t| (t.sequence_index, t)).collect();

    let mut output_cursor_ms: u64 = 0;
    let mut aligned_segments = Vec::with_capacity(validated.segments.len());

    for seg in validated.segments {
        let timing = timing_map
            .get(&seg.sequence_index)
            .ok_or(RecapCoreError::MissingTtsTiming {
                sequence_index: seg.sequence_index,
            })?;

        if timing.tts_duration_ms == 0 {
            return Err(RecapCoreError::InvalidTtsDuration {
                sequence_index: seg.sequence_index,
            });
        }

        let source_span_ms = seg.source_end_ms - seg.source_start_ms;
        let raw_speed = (source_span_ms as f64) / (timing.tts_duration_ms as f64);
        let playback_speed = raw_speed.clamp(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED);

        // Adjust effective source window if raw speed exceeded natural playback bounds.
        let desired_source_ms = ((timing.tts_duration_ms as f64) * playback_speed).round() as u64;
        let desired_source_ms = desired_source_ms.max(1);
        let adjusted_end_ms = seg
            .source_start_ms
            .saturating_add(desired_source_ms)
            .min(validated.total_source_duration_ms);

        let output_start_ms = output_cursor_ms;
        let output_end_ms = output_cursor_ms
            .checked_add(timing.tts_duration_ms)
            .ok_or(RecapCoreError::ArithmeticOverflow)?;
        output_cursor_ms = output_end_ms;

        aligned_segments.push(AlignedSegment {
            sequence_index: seg.sequence_index,
            source_start_ms: seg.source_start_ms,
            source_end_ms: adjusted_end_ms.max(seg.source_start_ms + 1),
            output_start_ms,
            output_end_ms,
            tts_duration_ms: timing.tts_duration_ms,
            playback_speed,
            audio_ref: timing.audio_ref.clone(),
            narration_text: seg.narration_text,
            emotion_tone: seg.emotion_tone,
        });
    }

    Ok(AlignedTimeline {
        title: validated.title,
        language: validated.language,
        total_source_duration_ms: validated.total_source_duration_ms,
        total_output_duration_ms: output_cursor_ms,
        segments: aligned_segments,
    })
}

use thiserror::Error;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum RecapCoreError {
    #[error("unsupported schema version: {0}")]
    UnsupportedSchemaVersion(String),

    #[error("source video duration must be greater than zero")]
    InvalidSourceDuration,

    #[error("edl must contain at least one segment")]
    EmptySegments,

    #[error("segment {sequence_index} has invalid source bounds: start={start_ms}ms, end={end_ms}ms")]
    InvalidSegmentBounds {
        sequence_index: u32,
        start_ms: u64,
        end_ms: u64,
    },

    #[error("segment {sequence_index} exceeds source duration ({source_duration_ms}ms): start={start_ms}ms")]
    SegmentOutOfBounds {
        sequence_index: u32,
        start_ms: u64,
        source_duration_ms: u64,
    },

    #[error("segment {sequence_index} has empty narration text")]
    EmptyNarration { sequence_index: u32 },

    #[error("missing TTS timing for segment {sequence_index}")]
    MissingTtsTiming { sequence_index: u32 },

    #[error("invalid TTS duration for segment {sequence_index}: must be > 0ms")]
    InvalidTtsDuration { sequence_index: u32 },

    #[error("invalid copyright max_clip_ms ({0}): must be between 1500 and 10000")]
    InvalidMaxClipMs(u64),

    #[error("invalid zoom factor ({0}): must be between 1.00 and 1.25")]
    InvalidZoomFactor(String),

    #[error("invalid subtitle max_graphemes_per_line ({0}): must be between 8 and 80")]
    InvalidSubtitleWrapWidth(usize),

    #[error("timeline arithmetic overflow")]
    ArithmeticOverflow,

    #[error("json serialization/deserialization error: {0}")]
    JsonError(String),
}

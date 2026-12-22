use serde::{Deserialize, Serialize};

use crate::copyright::{CopyrightSafeConfig, RenderClip, plan_copyright_safe_cuts};
use crate::edl::{
    AlignedTimeline, BoundsPolicy, GeminiEdlDocument, TtsSegmentTiming, align_edl_with_tts,
};
use crate::error::RecapCoreError;
use crate::subtitle::{SubtitleConfig, build_subtitles};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BuildRenderPlanRequest {
    pub edl: GeminiEdlDocument,
    pub tts_timings: Vec<TtsSegmentTiming>,
    #[serde(default = "default_bounds_policy")]
    pub bounds_policy: BoundsPolicy,
    #[serde(default)]
    pub copyright_config: CopyrightSafeConfig,
    #[serde(default)]
    pub subtitle_config: SubtitleConfig,
}

fn default_bounds_policy() -> BoundsPolicy {
    BoundsPolicy::ClampEnd
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RenderPlan {
    pub timeline: AlignedTimeline,
    pub render_clips: Vec<RenderClip>,
    pub subtitle_content: String,
}

/// Builds a complete deterministic local render plan (aligned timeline + copyright-safe cuts + subtitles).
pub fn build_render_plan(req: &BuildRenderPlanRequest) -> Result<RenderPlan, RecapCoreError> {
    let timeline = align_edl_with_tts(&req.edl, &req.tts_timings, req.bounds_policy)?;
    let render_clips = plan_copyright_safe_cuts(&timeline, &req.copyright_config)?;
    let subtitle_content = build_subtitles(&timeline, &req.subtitle_config)?;

    Ok(RenderPlan {
        timeline,
        render_clips,
        subtitle_content,
    })
}

/// UniFFI / Tauri JSON boundary entrypoint for Android (Kotlin), iOS (Swift), and Desktop (Tauri v2).
pub fn build_render_plan_json(request_json: &str) -> Result<String, RecapCoreError> {
    let req: BuildRenderPlanRequest = serde_json::from_str(request_json)
        .map_err(|e| RecapCoreError::JsonError(e.to_string()))?;
    let plan = build_render_plan(&req)?;
    serde_json::to_string(&plan).map_err(|e| RecapCoreError::JsonError(e.to_string()))
}

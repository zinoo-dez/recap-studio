use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};

use recap_core::copyright::RenderClip;
use recap_core::subtitle::AspectRatio;
use serde::{Deserialize, Serialize};
use thiserror::Error;

static ACTIVE_FFMPEG_PID: AtomicU32 = AtomicU32::new(0);
static EXPORT_CANCELLED: AtomicBool = AtomicBool::new(false);

pub fn reset_export_cancel() {
    EXPORT_CANCELLED.store(false, Ordering::SeqCst);
}

pub fn is_export_cancelled() -> bool {
    EXPORT_CANCELLED.load(Ordering::SeqCst)
}

pub fn register_active_child_pid(pid: u32) {
    ACTIVE_FFMPEG_PID.store(pid, Ordering::SeqCst);
}

pub fn clear_active_child_pid() {
    ACTIVE_FFMPEG_PID.store(0, Ordering::SeqCst);
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum DesktopMediaError {
    #[error("invalid media path (empty, contains null byte, or starts with '-'): {0}")]
    InvalidPath(String),

    #[error("clip has invalid source bounds: start={start_ms}ms, end={end_ms}ms")]
    InvalidClipBounds { start_ms: u64, end_ms: u64 },

    #[error("virtual export requires at least one render clip")]
    EmptyClipList,

    #[error("media probe failed: {0}")]
    ProbeFailed(String),

    #[error("ffmpeg execution failed: {0}")]
    ExecutionFailed(String),
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct LocalVideoMetadata {
    pub path: String,
    pub file_name: String,
    pub file_size_bytes: u64,
    pub duration_ms: u64,
    pub width: u32,
    pub height: u32,
    pub video_codec: String,
}

#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize, PartialEq, Eq)]
pub enum ExportResolution {
    #[default]
    #[serde(rename = "720p")]
    P720,
    #[serde(rename = "1080p")]
    P1080,
}

impl ExportResolution {
    pub fn dimensions(self, aspect_ratio: AspectRatio) -> (u32, u32) {
        match (self, aspect_ratio) {
            (Self::P720, AspectRatio::Landscape16x9) => (1280, 720),
            (Self::P720, AspectRatio::Portrait9x16) => (720, 1280),
            (Self::P1080, AspectRatio::Landscape16x9) => (1920, 1080),
            (Self::P1080, AspectRatio::Portrait9x16) => (1080, 1920),
        }
    }

    pub fn quality_args(self, encoder: HardwareEncoder) -> Vec<String> {
        match (encoder, self) {
            (HardwareEncoder::Libx264, Self::P720) => {
                vec!["-crf".into(), "20".into(), "-preset".into(), "veryfast".into()]
            }
            (HardwareEncoder::Libx264, Self::P1080) => {
                vec!["-crf".into(), "19".into(), "-preset".into(), "veryfast".into()]
            }
            (_, Self::P720) => vec![
                "-b:v".into(),
                "4500k".into(),
                "-maxrate".into(),
                "6000k".into(),
                "-bufsize".into(),
                "9000k".into(),
            ],
            (_, Self::P1080) => vec![
                "-b:v".into(),
                "8000k".into(),
                "-maxrate".into(),
                "10000k".into(),
                "-bufsize".into(),
                "16000k".into(),
            ],
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum HardwareEncoder {
    H264Videotoolbox,
    H264Nvenc,
    H264Qsv,
    H264Vaapi,
    Libx264,
}

impl HardwareEncoder {
    pub fn ffmpeg_codec(self) -> &'static str {
        match self {
            Self::H264Videotoolbox => "h264_videotoolbox",
            Self::H264Nvenc => "h264_nvenc",
            Self::H264Qsv => "h264_qsv",
            Self::H264Vaapi => "h264_vaapi",
            Self::Libx264 => "libx264",
        }
    }

    pub fn display_label(self) -> &'static str {
        match self {
            Self::H264Videotoolbox => "Apple VideoToolbox (GPU)",
            Self::H264Nvenc => "NVIDIA NVENC (GPU)",
            Self::H264Qsv => "Intel QuickSync (GPU)",
            Self::H264Vaapi => "Linux VAAPI (GPU)",
            Self::Libx264 => "x264 Software Fallback (CPU)",
        }
    }
}

/// Resolves a bundled Tauri sidecar binary adjacent to the executable or inside `.app/Contents/Resources/binaries`.
pub(crate) fn resolve_sidecar_candidate(exe_dir: &std::path::Path, name: &str) -> Option<String> {
    let bin_name = if cfg!(target_os = "windows") {
        format!("{name}.exe")
    } else {
        name.to_string()
    };
    let candidates = [
        exe_dir.join(&bin_name),
        exe_dir.join("binaries").join(&bin_name),
        exe_dir.join("../Resources/binaries").join(&bin_name),
    ];
    for c in candidates {
        if c.is_file() {
            return Some(c.to_string_lossy().to_string());
        }
    }
    None
}

pub(crate) fn resolve_media_bin(name: &str) -> String {
    if let Ok(exe) = std::env::current_exe()
        && let Some(dir) = exe.parent()
        && let Some(sidecar) = resolve_sidecar_candidate(dir, name)
    {
        return sidecar;
    }
    let candidates = [
        format!("/opt/homebrew/bin/{name}"),
        format!("/usr/local/bin/{name}"),
    ];
    for path in candidates {
        if std::path::Path::new(&path).is_file() {
            return path;
        }
    }
    name.to_string()
}

/// Probes the local FFmpeg binary safely (zero shell) to select the fastest hardware H.264 encoder.
pub fn detect_hardware_encoder() -> HardwareEncoder {
    let output = Command::new(resolve_media_bin("ffmpeg"))
        .args(["-hide_banner", "-encoders"])
        .output();

    let Ok(out) = output else {
        return HardwareEncoder::Libx264;
    };
    if !out.status.success() {
        return HardwareEncoder::Libx264;
    }

    let stdout = String::from_utf8_lossy(&out.stdout);
    let candidate = select_best_encoder_from_list(&stdout, cfg!(target_os = "macos"));
    if candidate == HardwareEncoder::Libx264 {
        return candidate;
    }
    // Verify the GPU encoder actually initializes on this host (e.g., Ubuntu FFmpeg lists
    // `h264_nvenc` even without an NVIDIA GPU / libcuda.so.1!). Fall back cleanly to libx264.
    let probe_ok = Command::new(resolve_media_bin("ffmpeg"))
        .args([
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=c=black:s=64x64:d=0.04",
            "-frames:v",
            "1",
            "-c:v",
            candidate.ffmpeg_codec(),
            "-f",
            "null",
            "-",
        ])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false);
    if probe_ok {
        candidate
    } else {
        HardwareEncoder::Libx264
    }
}

/// Detects whether the local FFmpeg build includes `libass` (`ass=` filter) for Windows/Linux
/// cross-platform Myanmar subtitle + Part Badge burn-in fallback.
pub fn detect_ffmpeg_has_libass() -> bool {
    let Ok(out) = Command::new(resolve_media_bin("ffmpeg"))
        .args(["-hide_banner", "-filters"])
        .output()
    else {
        return false;
    };
    if !out.status.success() {
        return false;
    }
    let stdout = String::from_utf8_lossy(&out.stdout);
    stdout.lines().any(|line| {
        let cols: Vec<&str> = line.split_whitespace().collect();
        cols.get(1).copied() == Some("ass")
    })
}

pub fn select_best_encoder_from_list(encoder_list: &str, is_macos: bool) -> HardwareEncoder {
    if is_macos && encoder_list.contains("h264_videotoolbox") {
        return HardwareEncoder::H264Videotoolbox;
    }
    if encoder_list.contains("h264_nvenc") {
        return HardwareEncoder::H264Nvenc;
    }
    if encoder_list.contains("h264_qsv") {
        return HardwareEncoder::H264Qsv;
    }
    if encoder_list.contains("h264_vaapi") {
        return HardwareEncoder::H264Vaapi;
    }
    if encoder_list.contains("h264_videotoolbox") {
        return HardwareEncoder::H264Videotoolbox;
    }
    HardwareEncoder::Libx264
}

fn validate_safe_path(path: &str) -> Result<(), DesktopMediaError> {
    let trimmed = path.trim();
    if trimmed.is_empty() || trimmed.starts_with('-') || trimmed.contains('\0') {
        return Err(DesktopMediaError::InvalidPath(path.to_string()));
    }
    Ok(())
}

/// Builds a strict argv array (zero shell injection) to extract a tiny cloud-upload proxy
/// (~20-80MB) from a 2-5h 4K (7-12GB) local source video.
pub fn build_proxy_args(
    input_path: &str,
    output_path: &str,
    include_visual_proxy: bool,
    encoder: HardwareEncoder,
) -> Result<Vec<String>, DesktopMediaError> {
    validate_safe_path(input_path)?;
    validate_safe_path(output_path)?;

    let mut args = vec![
        "-y".to_string(),
        "-hide_banner".to_string(),
        "-loglevel".to_string(),
        "error".to_string(),
        "-threads".to_string(),
        "2".to_string(),
        "-i".to_string(),
        input_path.to_string(),
    ];

    if include_visual_proxy {
        args.extend([
            "-vf".to_string(),
            "scale=-2:360,fps=0.5".to_string(),
            "-c:v".to_string(),
            encoder.ffmpeg_codec().to_string(),
            "-b:v".to_string(),
            "250k".to_string(),
        ]);
    } else {
        args.push("-vn".to_string());
    }

    args.extend([
        "-ac".to_string(),
        "1".to_string(),
        "-ar".to_string(),
        "16000".to_string(),
        "-c:a".to_string(),
        "aac".to_string(),
        "-b:a".to_string(),
        "48k".to_string(),
        output_path.to_string(),
    ]);

    Ok(args)
}

/// Builds a strict argv array to cut, copyright-transform, and hardware-encode a single RenderClip
/// directly from the local 4K original movie file.
pub fn build_clip_export_args(
    input_path: &str,
    output_path: &str,
    clip: &RenderClip,
    aspect_ratio: AspectRatio,
    encoder: HardwareEncoder,
    subtitle_ass_path: Option<&str>,
) -> Result<Vec<String>, DesktopMediaError> {
    validate_safe_path(input_path)?;
    validate_safe_path(output_path)?;
    if let Some(sub) = subtitle_ass_path {
        validate_safe_path(sub)?;
    }
    if clip.source_end_ms <= clip.source_start_ms {
        return Err(DesktopMediaError::InvalidClipBounds {
            start_ms: clip.source_start_ms,
            end_ms: clip.source_end_ms,
        });
    }

    let start_sec = (clip.source_start_ms as f64) / 1000.0;
    let duration_sec = ((clip.source_end_ms - clip.source_start_ms) as f64) / 1000.0;

    let (target_w, target_h) = match aspect_ratio {
        AspectRatio::Landscape16x9 => (1920, 1080),
        AspectRatio::Portrait9x16 => (1080, 1920),
    };

    let mut vf_chain = Vec::new();
    if clip.horizontal_flip {
        vf_chain.push("hflip".to_string());
    }
    // Scale with subtle copyright-safe zoom and center-crop to target aspect ratio
    vf_chain.push(format!(
        "scale=w='trunc(max({target_w},iw*{zoom})/2)*2':h='trunc(max({target_h},ih*{zoom})/2)*2':force_original_aspect_ratio=increase,crop={target_w}:{target_h}",
        zoom = format!("{:.3}", clip.zoom_factor)
    ));
    if clip.brightness_shift.abs() > 0.0001 {
        vf_chain.push(format!("eq=brightness={:.3}", clip.brightness_shift));
    }
    if (clip.playback_speed - 1.0).abs() > 0.005 {
        let pts_factor = 1.0 / clip.playback_speed;
        vf_chain.push(format!("setpts={pts_factor:.4}*PTS"));
    }
    if let Some(sub) = subtitle_ass_path {
        let escaped = sub.replace('\\', "\\\\").replace(':', "\\:").replace('\'', "\\'");
        vf_chain.push(format!("ass='{escaped}'"));
    }

    let mut args = vec![
        "-y".to_string(),
        "-hide_banner".to_string(),
        "-loglevel".to_string(),
        "error".to_string(),
        "-threads".to_string(),
        "2".to_string(),
        "-ss".to_string(),
        format!("{start_sec:.3}"),
        "-t".to_string(),
        format!("{duration_sec:.3}"),
        "-i".to_string(),
        input_path.to_string(),
        "-vf".to_string(),
        vf_chain.join(","),
        "-c:v".to_string(),
        encoder.ffmpeg_codec().to_string(),
        "-b:v".to_string(),
        "6000k".to_string(),
        "-pix_fmt".to_string(),
        "yuv420p".to_string(),
    ];

    if clip.source_audio_gain_db <= -90.0 {
        args.push("-an".to_string());
    } else {
        args.extend([
            "-af".to_string(),
            format!("volume={:.1}dB", clip.source_audio_gain_db),
            "-c:a".to_string(),
            "aac".to_string(),
        ]);
    }

    args.push(output_path.to_string());
    Ok(args)
}

fn append_clip_framing_filter(
    filter_parts: &mut Vec<String>,
    idx: usize,
    clip: &RenderClip,
    aspect_ratio: AspectRatio,
    target_w: u32,
    target_h: u32,
) {
    let pts_factor = 1.0 / clip.playback_speed.clamp(0.5, 2.0);
    let mut fg_chain = vec![format!(
        "scale={target_w}:{target_h}:force_original_aspect_ratio=decrease:flags=lanczos"
    )];
    if clip.horizontal_flip {
        fg_chain.push("hflip".to_string());
    }
    if clip.brightness_shift.abs() > 0.0001 {
        fg_chain.push(format!("eq=brightness={:.3}", clip.brightness_shift));
    }

    match aspect_ratio {
        AspectRatio::Portrait9x16 => {
            // Viral 9:16 Recap Framing: ambient blurred full-screen background + crisp full-width center movie
            filter_parts.push(format!(
                "[{idx}:v]setpts=(PTS-STARTPTS)*{pts_factor:.4},split=2[bg_in{idx}][fg_in{idx}]"
            ));
            filter_parts.push(format!(
                "[bg_in{idx}]scale={target_w}:{target_h}:force_original_aspect_ratio=increase:flags=fast_bilinear,crop={target_w}:{target_h},boxblur=24:4[bg{idx}]"
            ));
            filter_parts.push(format!("[fg_in{idx}]{}[fg{idx}]", fg_chain.join(",")));
            filter_parts.push(format!("[bg{idx}][fg{idx}]overlay=(W-w)/2:(H-h)/2[v{idx}]"));
        }
        AspectRatio::Landscape16x9 => {
            // Full 16:9 widescreen with clean letterbox pad if source is ultrawide (zero side cropping)
            fg_chain.push(format!("pad={target_w}:{target_h}:(ow-iw)/2:(oh-ih)/2:black"));
            filter_parts.push(format!(
                "[{idx}:v]setpts=(PTS-STARTPTS)*{pts_factor:.4},{}[v{idx}]",
                fg_chain.join(",")
            ));
        }
    }
}

/// Builds a single-pass Virtual Splitting FFmpeg `filter_complex` argv array using
/// O(1) Fast Keyframe Input Seeking (`-ss <start> -t <dur> -i <input>`) per clip so FFmpeg
/// NEVER decodes hours of skipped 4K frames into RAM, with strict host-safe thread caps (`-threads 2`).
pub fn build_virtual_export_args(
    input_path: &str,
    tts_audio_path: Option<&str>,
    output_path: &str,
    clips: &[RenderClip],
    aspect_ratio: AspectRatio,
    encoder: HardwareEncoder,
    subtitle_ass_path: Option<&str>,
) -> Result<Vec<String>, DesktopMediaError> {
    validate_safe_path(input_path)?;
    validate_safe_path(output_path)?;
    if let Some(tts) = tts_audio_path {
        validate_safe_path(tts)?;
    }
    if let Some(sub) = subtitle_ass_path {
        validate_safe_path(sub)?;
    }
    if clips.is_empty() {
        return Err(DesktopMediaError::EmptyClipList);
    }

    let (target_w, target_h) = ExportResolution::P1080.dimensions(aspect_ratio);

    let mut args = vec![
        "-y".to_string(),
        "-hide_banner".to_string(),
        "-loglevel".to_string(),
        "error".to_string(),
        "-threads".to_string(),
        "2".to_string(),
        "-filter_threads".to_string(),
        "2".to_string(),
        "-filter_complex_threads".to_string(),
        "2".to_string(),
    ];

    let mut filter_parts = Vec::with_capacity(clips.len() * 4 + 2);
    let mut concat_inputs = String::new();

    for (idx, clip) in clips.iter().enumerate() {
        if clip.source_end_ms <= clip.source_start_ms {
            return Err(DesktopMediaError::InvalidClipBounds {
                start_ms: clip.source_start_ms,
                end_ms: clip.source_end_ms,
            });
        }
        let start_sec = (clip.source_start_ms as f64) / 1000.0;
        let duration_sec = ((clip.source_end_ms - clip.source_start_ms) as f64) / 1000.0;

        args.extend([
            "-ss".to_string(),
            format!("{start_sec:.3}"),
            "-t".to_string(),
            format!("{duration_sec:.3}"),
            "-i".to_string(),
            input_path.to_string(),
        ]);

        append_clip_framing_filter(
            &mut filter_parts,
            idx,
            clip,
            aspect_ratio,
            target_w,
            target_h,
        );
        concat_inputs.push_str(&format!("[v{idx}]"));
    }

    let tts_input_idx = clips.len();
    if let Some(tts) = tts_audio_path {
        args.extend(["-i".to_string(), tts.to_string()]);
    }

    filter_parts.push(format!(
        "{concat_inputs}concat=n={}:v=1:a=0[vconcat]",
        clips.len()
    ));

    let final_video_pad = if let Some(sub) = subtitle_ass_path {
        let escaped = sub
            .replace('\\', "\\\\")
            .replace(':', "\\:")
            .replace('\'', "\\'");
        filter_parts.push(format!("[vconcat]ass='{escaped}'[vout]"));
        "[vout]"
    } else {
        "[vconcat]"
    };

    args.extend([
        "-filter_complex".to_string(),
        filter_parts.join(";"),
        "-map".to_string(),
        final_video_pad.to_string(),
        "-c:v".to_string(),
        encoder.ffmpeg_codec().to_string(),
        "-b:v".to_string(),
        "6000k".to_string(),
        "-pix_fmt".to_string(),
        "yuv420p".to_string(),
        "-movflags".to_string(),
        "+faststart".to_string(),
    ]);

    if tts_audio_path.is_some() {
        args.extend([
            "-map".to_string(),
            format!("{tts_input_idx}:a:0"),
            "-c:a".to_string(),
            "aac".to_string(),
            "-b:a".to_string(),
            "192k".to_string(),
            "-shortest".to_string(),
        ]);
    } else {
        args.push("-an".to_string());
    }

    args.push(output_path.to_string());
    Ok(args)
}

#[derive(Debug, Deserialize)]
struct FfprobeOutput {
    streams: Option<Vec<FfprobeStream>>,
    format: Option<FfprobeFormat>,
}

#[derive(Debug, Deserialize)]
struct FfprobeStream {
    codec_type: Option<String>,
    codec_name: Option<String>,
    width: Option<u32>,
    height: Option<u32>,
}

#[derive(Debug, Deserialize)]
struct FfprobeFormat {
    duration: Option<String>,
    size: Option<String>,
}

/// Probes any local video file (including 2-5h 4K 7-12GB files) via `ffprobe` without loading it into RAM.
pub fn probe_local_video(input_path: &str) -> Result<LocalVideoMetadata, DesktopMediaError> {
    validate_safe_path(input_path)?;

    let output = Command::new(resolve_media_bin("ffprobe"))
        .args([
            "-v",
            "error",
            "-print_format",
            "json",
            "-show_format",
            "-show_streams",
            input_path,
        ])
        .output()
        .map_err(|e| DesktopMediaError::ProbeFailed(e.to_string()))?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(DesktopMediaError::ProbeFailed(stderr));
    }

    let parsed: FfprobeOutput = serde_json::from_slice(&output.stdout)
        .map_err(|e| DesktopMediaError::ProbeFailed(e.to_string()))?;

    let video_stream = parsed
        .streams
        .unwrap_or_default()
        .into_iter()
        .find(|s| s.codec_type.as_deref() == Some("video"))
        .ok_or_else(|| DesktopMediaError::ProbeFailed("no video stream found".to_string()))?;

    let format = parsed.format.unwrap_or(FfprobeFormat {
        duration: None,
        size: None,
    });

    let duration_sec: f64 = format
        .duration
        .as_deref()
        .and_then(|d| d.parse::<f64>().ok())
        .unwrap_or(0.0);
    let duration_ms = (duration_sec * 1000.0).round().max(0.0) as u64;

    let file_size_bytes: u64 = format
        .size
        .as_deref()
        .and_then(|s| s.parse::<u64>().ok())
        .or_else(|| std::fs::metadata(input_path).ok().map(|m| m.len()))
        .unwrap_or(0);

    let file_name = std::path::Path::new(input_path)
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("video.mp4")
        .to_string();

    Ok(LocalVideoMetadata {
        path: input_path.to_string(),
        file_name,
        file_size_bytes,
        duration_ms,
        width: video_stream.width.unwrap_or(1920),
        height: video_stream.height.unwrap_or(1080),
        video_codec: video_stream
            .codec_name
            .unwrap_or_else(|| "h264".to_string()),
    })
}

/// Executes a pre-validated FFmpeg argv array safely (zero shell invocation) and tracks
/// the active child PID so the user can cancel mid-export cleanly.
pub fn execute_ffmpeg_args(args: &[String]) -> Result<(), DesktopMediaError> {
    let child = Command::new(resolve_media_bin("ffmpeg"))
        .args(args)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| DesktopMediaError::ExecutionFailed(e.to_string()))?;

    ACTIVE_FFMPEG_PID.store(child.id(), Ordering::SeqCst);
    let output_res = child.wait_with_output();
    ACTIVE_FFMPEG_PID.store(0, Ordering::SeqCst);

    let output = output_res.map_err(|e| DesktopMediaError::ExecutionFailed(e.to_string()))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        if stderr.is_empty() {
            return Err(DesktopMediaError::ExecutionFailed(
                "export canceled".to_string(),
            ));
        }
        return Err(DesktopMediaError::ExecutionFailed(stderr));
    }
    Ok(())
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SubtitleOverlay {
    pub png_path: String,
    pub start_ms: u64,
    pub end_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TimedAudioClip {
    pub audio_path: String,
    pub start_ms: u64,
    pub duration_ms: u64,
}

/// Probes whether a local video file contains at least one audio stream (prevents FFmpeg `[0:a]` crash on silent videos).
pub fn probe_has_audio_stream(input_path: &str) -> bool {
    if validate_safe_path(input_path).is_err() {
        return false;
    }
    let Ok(output) = Command::new(resolve_media_bin("ffprobe"))
        .args([
            "-v",
            "error",
            "-select_streams",
            "a:0",
            "-show_entries",
            "stream=index",
            "-of",
            "csv=p=0",
            input_path,
        ])
        .output()
    else {
        return false;
    };
    output.status.success() && !String::from_utf8_lossy(&output.stdout).trim().is_empty()
}

/// Builds a Single-Pass Fast-Seek FFmpeg argv array that preserves the EXACT full part duration
/// (`part_start_ms .. part_end_ms` — e.g. 15:47 stays 15:47!), mixes ONE pre-aligned Burmese
/// narration track via `amix=inputs=2` (zero `adelay` RAM explosion, safe on audio-less videos),
/// and burns in Myanmar PNG subtitle cards at exact timestamps across the entire part.
#[allow(clippy::too_many_arguments)]
pub fn build_full_part_export_args(
    input_path: &str,
    output_path: &str,
    part_start_ms: u64,
    part_end_ms: u64,
    aspect_ratio: AspectRatio,
    resolution: ExportResolution,
    encoder: HardwareEncoder,
    horizontal_flip: bool,
    mute_original_audio: bool,
    source_has_audio: bool,
    narration_audio_path: Option<&str>,
    part_badge_png: Option<&str>,
    subtitle_ass_path: Option<&str>,
    overlays: &[SubtitleOverlay],
) -> Result<Vec<String>, DesktopMediaError> {
    validate_safe_path(input_path)?;
    validate_safe_path(output_path)?;
    if part_end_ms <= part_start_ms {
        return Err(DesktopMediaError::InvalidClipBounds {
            start_ms: part_start_ms,
            end_ms: part_end_ms,
        });
    }
    if let Some(narr) = narration_audio_path {
        validate_safe_path(narr)?;
    }
    if let Some(badge) = part_badge_png {
        validate_safe_path(badge)?;
    }
    if let Some(ass) = subtitle_ass_path {
        validate_safe_path(ass)?;
    }
    for ov in overlays {
        validate_safe_path(&ov.png_path)?;
    }

    let (target_w, target_h) = resolution.dimensions(aspect_ratio);
    let start_sec = (part_start_ms as f64) / 1000.0;
    let duration_sec = ((part_end_ms - part_start_ms) as f64) / 1000.0;

    let mut args = vec![
        "-y".to_string(),
        "-hide_banner".to_string(),
        "-loglevel".to_string(),
        "error".to_string(),
        "-threads".to_string(),
        "2".to_string(),
        "-filter_threads".to_string(),
        "2".to_string(),
        "-filter_complex_threads".to_string(),
        "2".to_string(),
        "-ss".to_string(),
        format!("{start_sec:.3}"),
        "-t".to_string(),
        format!("{duration_sec:.3}"),
        "-i".to_string(),
        input_path.to_string(),
    ];

    let mut filter_parts = Vec::new();
    let mut fg_chain = vec![format!(
        "scale={target_w}:{target_h}:force_original_aspect_ratio=decrease:flags=lanczos"
    )];
    if horizontal_flip {
        fg_chain.push("hflip".to_string());
    }

    match aspect_ratio {
        AspectRatio::Portrait9x16 => {
            filter_parts.push("[0:v]split=2[bg_in][fg_in]".to_string());
            filter_parts.push(format!(
                "[bg_in]scale={target_w}:{target_h}:force_original_aspect_ratio=increase:flags=fast_bilinear,crop={target_w}:{target_h},boxblur=24:4[bg]"
            ));
            filter_parts.push(format!("[fg_in]{}[fg]", fg_chain.join(",")));
            filter_parts.push("[bg][fg]overlay=(W-w)/2:(H-h)/2[vbase]".to_string());
        }
        AspectRatio::Landscape16x9 => {
            fg_chain.push(format!("pad={target_w}:{target_h}:(ow-iw)/2:(oh-ih)/2:black"));
            filter_parts.push(format!("[0:v]{}[vbase]", fg_chain.join(",")));
        }
    }

    let mut next_input_idx = 1usize;
    let mut current_video_pad = "[vbase]".to_string();

    // Burn in top-corner Burmese Part Badge PNG across the entire part when enabled
    if let Some(badge_path) = part_badge_png {
        args.extend(["-i".to_string(), badge_path.to_string()]);
        let badge_idx = next_input_idx;
        next_input_idx += 1;
        filter_parts.push(format!(
            "{current_video_pad}[{badge_idx}:v]overlay=0:0[vbadge]"
        ));
        current_video_pad = "[vbadge]".to_string();
    }

    // Burn in Myanmar Unicode subtitle PNGs across the full part timeline
    for (o_idx, ov) in overlays.iter().enumerate() {
        args.extend(["-i".to_string(), ov.png_path.clone()]);
        let png_idx = next_input_idx;
        next_input_idx += 1;
        let s_sec = (ov.start_ms as f64) / 1000.0;
        let e_sec = (ov.end_ms as f64) / 1000.0;
        let next_pad = format!("[vov{o_idx}]");
        filter_parts.push(format!(
            "{current_video_pad}[{png_idx}:v]overlay=0:0:enable='between(t,{s_sec:.3},{e_sec:.3})'{next_pad}"
        ));
        current_video_pad = next_pad;
    }

    // Cross-platform Windows/Linux libass fallback when PNG overlays are absent
    if overlays.is_empty()
        && let Some(ass_path) = subtitle_ass_path
    {
        let escaped = ass_path
            .replace('\\', "\\\\")
            .replace(':', "\\:")
            .replace('\'', "\\'");
        filter_parts.push(format!("{current_video_pad}ass='{escaped}'[vass]"));
        current_video_pad = "[vass]".to_string();
    }

    // Constant-memory audio mixing: at most 2 streams (`[0:a]` ducked bg + `[narr]` single track)
    let final_audio_map: Option<String> = if let Some(narr_path) = narration_audio_path {
        args.extend(["-i".to_string(), narr_path.to_string()]);
        let narr_idx = next_input_idx;
        if source_has_audio {
            let bg_gain = if mute_original_audio { "-24dB" } else { "-16dB" };
            filter_parts.push(format!(
                "[0:a]aformat=sample_rates=44100:channel_layouts=stereo,volume={bg_gain}[abg]"
            ));
            filter_parts.push(format!(
                "[{narr_idx}:a]aformat=sample_rates=44100:channel_layouts=stereo,volume=+3dB[anarr]"
            ));
            filter_parts.push(
                "[abg][anarr]amix=inputs=2:duration=first:normalize=0[aout]".to_string(),
            );
            Some("[aout]".to_string())
        } else {
            // Audio-less source video: map single pre-aligned narration track directly (never crashes!)
            Some(format!("{narr_idx}:a:0"))
        }
    } else if mute_original_audio || !source_has_audio {
        None
    } else {
        Some("0:a:0".to_string())
    };

    args.extend([
        "-filter_complex".to_string(),
        filter_parts.join(";"),
        "-map".to_string(),
        current_video_pad,
        "-c:v".to_string(),
        encoder.ffmpeg_codec().to_string(),
    ]);
    args.extend(resolution.quality_args(encoder));
    args.extend([
        "-pix_fmt".to_string(),
        "yuv420p".to_string(),
        "-movflags".to_string(),
        "+faststart".to_string(),
    ]);

    if let Some(a_map) = final_audio_map {
        args.extend([
            "-map".to_string(),
            a_map,
            "-c:a".to_string(),
            "aac".to_string(),
            "-b:a".to_string(),
            "192k".to_string(),
        ]);
    } else {
        args.push("-an".to_string());
    }

    args.extend(["-t".to_string(), format!("{duration_sec:.3}"), output_path.to_string()]);
    Ok(args)
}

/// Probes an audio file's exact duration in milliseconds via `ffprobe`.
pub fn probe_audio_duration_ms(audio_path: &str) -> Result<u64, DesktopMediaError> {
    validate_safe_path(audio_path)?;
    let output = Command::new(resolve_media_bin("ffprobe"))
        .args([
            "-v",
            "error",
            "-show_entries",
            "format=duration",
            "-of",
            "default=noprint_wrappers=1:nokey=1",
            audio_path,
        ])
        .output()
        .map_err(|e| DesktopMediaError::ProbeFailed(e.to_string()))?;

    if !output.status.success() {
        return Err(DesktopMediaError::ProbeFailed(
            String::from_utf8_lossy(&output.stderr).trim().to_string(),
        ));
    }
    let secs = String::from_utf8_lossy(&output.stdout)
        .trim()
        .parse::<f64>()
        .unwrap_or(0.0);
    Ok((secs * 1000.0).round().max(0.0) as u64)
}

/// Builds a Single-Pass Fast-Seek Virtual Splitting FFmpeg argv array that also burns in
/// transparent PNG Myanmar subtitle overlays (`overlay=0:0:enable='between(t,start,end)'`)
/// and muxes synthesized Burmese TTS narration audio.
#[allow(clippy::too_many_arguments)]
pub fn build_virtual_export_with_overlays_args(
    input_path: &str,
    tts_audio_path: Option<&str>,
    output_path: &str,
    clips: &[RenderClip],
    aspect_ratio: AspectRatio,
    resolution: ExportResolution,
    encoder: HardwareEncoder,
    part_badge_png: Option<&str>,
    subtitle_ass_path: Option<&str>,
    overlays: &[SubtitleOverlay],
) -> Result<Vec<String>, DesktopMediaError> {
    validate_safe_path(input_path)?;
    validate_safe_path(output_path)?;
    if let Some(tts) = tts_audio_path {
        validate_safe_path(tts)?;
    }
    if let Some(badge) = part_badge_png {
        validate_safe_path(badge)?;
    }
    if let Some(ass) = subtitle_ass_path {
        validate_safe_path(ass)?;
    }
    for ov in overlays {
        validate_safe_path(&ov.png_path)?;
    }
    if clips.is_empty() {
        return Err(DesktopMediaError::EmptyClipList);
    }

    let (target_w, target_h) = resolution.dimensions(aspect_ratio);

    let mut args = vec![
        "-y".to_string(),
        "-hide_banner".to_string(),
        "-loglevel".to_string(),
        "error".to_string(),
        "-threads".to_string(),
        "2".to_string(),
        "-filter_threads".to_string(),
        "2".to_string(),
        "-filter_complex_threads".to_string(),
        "2".to_string(),
    ];

    let mut filter_parts = Vec::with_capacity(clips.len() * 4 + overlays.len() + 2);
    let mut concat_inputs = String::new();

    for (idx, clip) in clips.iter().enumerate() {
        if clip.source_end_ms <= clip.source_start_ms {
            return Err(DesktopMediaError::InvalidClipBounds {
                start_ms: clip.source_start_ms,
                end_ms: clip.source_end_ms,
            });
        }
        let start_sec = (clip.source_start_ms as f64) / 1000.0;
        let duration_sec = ((clip.source_end_ms - clip.source_start_ms) as f64) / 1000.0;

        args.extend([
            "-ss".to_string(),
            format!("{start_sec:.3}"),
            "-t".to_string(),
            format!("{duration_sec:.3}"),
            "-i".to_string(),
            input_path.to_string(),
        ]);

        append_clip_framing_filter(
            &mut filter_parts,
            idx,
            clip,
            aspect_ratio,
            target_w,
            target_h,
        );
        concat_inputs.push_str(&format!("[v{idx}]"));
    }

    let mut next_input_idx = clips.len();
    let tts_input_idx = if let Some(tts) = tts_audio_path {
        args.extend(["-i".to_string(), tts.to_string()]);
        let idx = next_input_idx;
        next_input_idx += 1;
        Some(idx)
    } else {
        None
    };

    filter_parts.push(format!(
        "{concat_inputs}concat=n={}:v=1:a=0[vconcat]",
        clips.len()
    ));

    let mut current_video_pad = "[vconcat]".to_string();
    if let Some(badge_path) = part_badge_png {
        args.extend(["-i".to_string(), badge_path.to_string()]);
        let badge_idx = next_input_idx;
        next_input_idx += 1;
        filter_parts.push(format!(
            "{current_video_pad}[{badge_idx}:v]overlay=0:0[vbadge]"
        ));
        current_video_pad = "[vbadge]".to_string();
    }
    for (o_idx, ov) in overlays.iter().enumerate() {
        args.extend(["-i".to_string(), ov.png_path.clone()]);
        let png_input_idx = next_input_idx;
        next_input_idx += 1;

        let s_sec = (ov.start_ms as f64) / 1000.0;
        let e_sec = (ov.end_ms as f64) / 1000.0;
        let next_pad = format!("[vov{o_idx}]");
        filter_parts.push(format!(
            "{current_video_pad}[{png_input_idx}:v]overlay=0:0:enable='between(t,{s_sec:.3},{e_sec:.3})'{next_pad}"
        ));
        current_video_pad = next_pad;
    }
    if overlays.is_empty()
        && let Some(ass_path) = subtitle_ass_path
    {
        let escaped = ass_path
            .replace('\\', "\\\\")
            .replace(':', "\\:")
            .replace('\'', "\\'");
        filter_parts.push(format!("{current_video_pad}ass='{escaped}'[vass]"));
        current_video_pad = "[vass]".to_string();
    }

    args.extend([
        "-filter_complex".to_string(),
        filter_parts.join(";"),
        "-map".to_string(),
        current_video_pad,
        "-c:v".to_string(),
        encoder.ffmpeg_codec().to_string(),
    ]);
    args.extend(resolution.quality_args(encoder));
    args.extend([
        "-pix_fmt".to_string(),
        "yuv420p".to_string(),
        "-movflags".to_string(),
        "+faststart".to_string(),
    ]);

    if let Some(a_idx) = tts_input_idx {
        args.extend([
            "-map".to_string(),
            format!("{a_idx}:a:0"),
            "-c:a".to_string(),
            "aac".to_string(),
            "-b:a".to_string(),
            "192k".to_string(),
            "-shortest".to_string(),
        ]);
    } else {
        args.push("-an".to_string());
    }

    args.push(output_path.to_string());
    Ok(args)
}

/// Immediately flags cancellation across ALL AI/TTS/FFmpeg stages and terminates any running FFmpeg process.
pub fn cancel_active_ffmpeg() -> bool {
    EXPORT_CANCELLED.store(true, Ordering::SeqCst);
    let pid = ACTIVE_FFMPEG_PID.swap(0, Ordering::SeqCst);
    if pid == 0 {
        return true;
    }
    #[cfg(unix)]
    {
        let _ = Command::new("kill")
            .args(["-TERM", &pid.to_string()])
            .status();
    }
    #[cfg(windows)]
    {
        let _ = Command::new("taskkill")
            .args(["/PID", &pid.to_string(), "/F"])
            .status();
    }
    true
}

/// Opens a local directory in the OS file manager (Finder on macOS, Explorer on Windows).
pub fn open_folder_in_os(folder_path: &str) -> Result<(), DesktopMediaError> {
    validate_safe_path(folder_path)?;
    #[cfg(target_os = "macos")]
    let status = Command::new("open").arg(folder_path).status();
    #[cfg(target_os = "windows")]
    let status = Command::new("explorer").arg(folder_path).status();
    #[cfg(all(unix, not(target_os = "macos")))]
    let status = Command::new("xdg-open").arg(folder_path).status();

    status
        .map_err(|e| DesktopMediaError::ExecutionFailed(e.to_string()))
        .and_then(|s| {
            if s.success() {
                Ok(())
            } else {
                Err(DesktopMediaError::ExecutionFailed(
                    "failed to open folder".to_string(),
                ))
            }
        })
}

/// Extracts embedded subtitles (`-map 0:s:0`) for a part window when present in MKV/MP4 containers.
/// Returns `None` cleanly if the source video has no subtitle stream.
pub fn extract_embedded_subtitles(
    input_path: &str,
    start_ms: u64,
    end_ms: u64,
    out_srt: &std::path::Path,
) -> Option<String> {
    if validate_safe_path(input_path).is_err() || end_ms <= start_ms {
        return None;
    }
    let probe = Command::new(resolve_media_bin("ffprobe"))
        .args([
            "-v",
            "error",
            "-select_streams",
            "s:0",
            "-show_entries",
            "stream=codec_type",
            "-of",
            "default=noprint_wrappers=1:nokey=1",
            input_path,
        ])
        .output()
        .ok()?;
    if !probe.status.success() || String::from_utf8_lossy(&probe.stdout).trim().is_empty() {
        return None;
    }

    let start_sec = (start_ms as f64) / 1000.0;
    let dur_sec = ((end_ms - start_ms) as f64) / 1000.0;
    let out_str = out_srt.to_string_lossy().to_string();
    let status = Command::new(resolve_media_bin("ffmpeg"))
        .args([
            "-y",
            "-hide_banner",
            "-loglevel",
            "error",
            "-ss",
            &format!("{start_sec:.3}"),
            "-t",
            &format!("{dur_sec:.3}"),
            "-i",
            input_path,
            "-map",
            "0:s:0",
            "-f",
            "srt",
            &out_str,
        ])
        .status()
        .ok()?;
    if !status.success() {
        return None;
    }
    let text = std::fs::read_to_string(out_srt).ok()?;
    let trimmed = text.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.chars().take(6_000).collect())
    }
}

/// Samples up to `max_frames` lightweight 480px JPEG keyframes across `[start_ms..end_ms]`
/// using O(1) fast-seek `-ss` before `-i` for Gemini multimodal visual grounding (anti-hallucination).
pub fn extract_chunk_keyframes(
    input_path: &str,
    start_ms: u64,
    end_ms: u64,
    max_frames: usize,
    workdir: &std::path::Path,
) -> Vec<Vec<u8>> {
    if validate_safe_path(input_path).is_err() || end_ms <= start_ms || max_frames == 0 {
        return Vec::new();
    }
    let count = max_frames.clamp(1, 6);
    let span = end_ms - start_ms;
    let step = span / (count as u64 + 1);
    let mut frames = Vec::with_capacity(count);

    for idx in 1..=count {
        if is_export_cancelled() {
            break;
        }
        let ts_ms = start_ms + step.saturating_mul(idx as u64);
        let ts_sec = (ts_ms as f64) / 1000.0;
        let out_jpg = workdir.join(format!("kf_{start_ms}_{idx}.jpg"));
        let out_str = out_jpg.to_string_lossy().to_string();

        let ok = Command::new(resolve_media_bin("ffmpeg"))
            .args([
                "-y",
                "-hide_banner",
                "-loglevel",
                "error",
                "-threads",
                "1",
                "-ss",
                &format!("{ts_sec:.3}"),
                "-i",
                input_path,
                "-frames:v",
                "1",
                "-vf",
                "scale=480:-2",
                "-q:v",
                "6",
                &out_str,
            ])
            .status()
            .map(|s| s.success())
            .unwrap_or(false);

        if ok && let Ok(bytes) = std::fs::read(&out_jpg) && !bytes.is_empty() {
            frames.push(bytes);
        }
        let _ = std::fs::remove_file(&out_jpg);
    }
    frames
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ExportVerification {
    pub verified: bool,
    pub file_size_bytes: u64,
    pub has_video: bool,
    pub has_audio: bool,
    pub duration_ms: u64,
    pub message: String,
}

/// Stage 7: Programmatically verifies a rendered MP4 via `ffprobe` (non-empty file, video/audio
/// streams, and duration sync within tolerance).
pub fn verify_rendered_part(
    output_path: &str,
    expected_duration_ms: u64,
    expect_audio: bool,
) -> ExportVerification {
    let Ok(meta_fs) = std::fs::metadata(output_path) else {
        return ExportVerification {
            verified: false,
            file_size_bytes: 0,
            has_video: false,
            has_audio: false,
            duration_ms: 0,
            message: "output file missing".to_string(),
        };
    };
    let size = meta_fs.len();
    if size < 4_096 {
        return ExportVerification {
            verified: false,
            file_size_bytes: size,
            has_video: false,
            has_audio: false,
            duration_ms: 0,
            message: format!("output file too small ({size} bytes)"),
        };
    }

    let Ok(vid) = probe_local_video(output_path) else {
        return ExportVerification {
            verified: false,
            file_size_bytes: size,
            has_video: false,
            has_audio: false,
            duration_ms: 0,
            message: "ffprobe failed to inspect rendered MP4".to_string(),
        };
    };
    let has_video = vid.width > 0 && vid.height > 0;
    let has_audio = probe_has_audio_stream(output_path);
    let drift = vid.duration_ms.abs_diff(expected_duration_ms);
    let duration_ok = expected_duration_ms == 0 || drift <= 2_000;
    let verified = has_video && (!expect_audio || has_audio) && duration_ok;

    let message = if verified {
        format!(
            "Verified {}x{} ({:.1}s, {} audio)",
            vid.width,
            vid.height,
            (vid.duration_ms as f64) / 1000.0,
            if has_audio { "with" } else { "no" }
        )
    } else {
        format!(
            "Verification warning: video={has_video}, audio={has_audio}, drift={drift}ms"
        )
    };

    ExportVerification {
        verified,
        file_size_bytes: size,
        has_video,
        has_audio,
        duration_ms: vid.duration_ms,
        message,
    }
}

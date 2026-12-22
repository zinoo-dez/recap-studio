use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Arc;

use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::ffmpeg::{
    LocalVideoMetadata, clear_active_child_pid, is_export_cancelled, probe_local_video,
    register_active_child_pid, reset_export_cancel, resolve_media_bin, resolve_sidecar_candidate,
};

#[derive(Debug, Error)]
pub enum YoutubeIngestError {
    #[error("invalid YouTube URL (only https://youtube.com and https://youtu.be links are allowed): {0}")]
    InvalidUrl(String),

    #[error("yt-dlp is not installed (run `brew install yt-dlp` or `pip3 install --user yt-dlp`)")]
    MissingYtDlp,

    #[error("download canceled by user")]
    Canceled,

    #[error("YouTube download failed: {0}")]
    DownloadFailed(String),

    #[error("filesystem error: {0}")]
    Io(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct YoutubeDownloadProgress {
    pub stage: String,
    pub percent: u8,
    pub detail: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct YoutubeDownloadResult {
    pub metadata: LocalVideoMetadata,
    pub video_id: String,
    pub subtitle_path: Option<String>,
}

pub type YoutubeProgressCallback = Arc<dyn Fn(YoutubeDownloadProgress) + Send + Sync>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ValidatedYoutubeUrl {
    pub canonical_url: String,
    pub video_id: String,
}

fn is_valid_video_id(id: &str) -> bool {
    id.len() == 11
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
}

/// Strictly validates a YouTube URL against an exact host allowlist (`youtube.com`, `www.youtube.com`,
/// `m.youtube.com`, `youtu.be`) and extracts the 11-char `video_id`.
/// Blocks SSRF (`localhost`, `127.0.0.1`, `169.254.169.254`, `file://`), option injection, and shell characters.
pub fn validate_youtube_url(raw: &str) -> Result<ValidatedYoutubeUrl, YoutubeIngestError> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.starts_with('-')
        || trimmed.len() > 512
        || trimmed.chars().any(|c| c.is_whitespace() || c.is_control())
    {
        return Err(YoutubeIngestError::InvalidUrl(trimmed.to_string()));
    }

    let rest = trimmed
        .strip_prefix("https://")
        .ok_or_else(|| YoutubeIngestError::InvalidUrl(trimmed.to_string()))?;

    let (host_raw, path_and_query) = match rest.find('/') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, ""),
    };
    let host = host_raw.to_ascii_lowercase();

    let video_id = match host.as_str() {
        "youtu.be" => {
            let seg = path_and_query
                .trim_start_matches('/')
                .split(['?', '#', '/'])
                .next()
                .unwrap_or("");
            seg.to_string()
        }
        "youtube.com" | "www.youtube.com" | "m.youtube.com" => {
            if let Some(after) = path_and_query.strip_prefix("/shorts/") {
                after.split(['?', '#', '/']).next().unwrap_or("").to_string()
            } else if let Some(after) = path_and_query.strip_prefix("/live/") {
                after.split(['?', '#', '/']).next().unwrap_or("").to_string()
            } else if let Some(q_idx) = path_and_query.find('?') {
                let query = &path_and_query[q_idx + 1..];
                let query = query.split('#').next().unwrap_or("");
                query
                    .split('&')
                    .find_map(|pair| pair.strip_prefix("v="))
                    .unwrap_or("")
                    .to_string()
            } else {
                String::new()
            }
        }
        _ => return Err(YoutubeIngestError::InvalidUrl(trimmed.to_string())),
    };

    if !is_valid_video_id(&video_id) {
        return Err(YoutubeIngestError::InvalidUrl(trimmed.to_string()));
    }

    Ok(ValidatedYoutubeUrl {
        canonical_url: format!("https://www.youtube.com/watch?v={video_id}"),
        video_id,
    })
}

/// Resolves `yt-dlp` checking bundled Tauri sidecars first, then Homebrew / `~/.local/bin` / `$PATH`.
pub fn resolve_yt_dlp_bin() -> Option<String> {
    if let Ok(exe) = std::env::current_exe()
        && let Some(dir) = exe.parent()
        && let Some(sidecar) = resolve_sidecar_candidate(dir, "yt-dlp")
    {
        return Some(sidecar);
    }
    if let Ok(home) = std::env::var("HOME") {
        for rel in [
            ".local/bin/yt-dlp",
            "Library/Python/3.13/bin/yt-dlp",
            "Library/Python/3.12/bin/yt-dlp",
            "Library/Python/3.11/bin/yt-dlp",
            "Library/Python/3.9/bin/yt-dlp",
        ] {
            let p = format!("{home}/{rel}");
            if Path::new(&p).is_file() {
                return Some(p);
            }
        }
    }
    for path in ["/opt/homebrew/bin/yt-dlp", "/usr/local/bin/yt-dlp"] {
        if Path::new(path).is_file() {
            return Some(path.to_string());
        }
    }
    if Command::new("yt-dlp")
        .arg("--version")
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
    {
        return Some("yt-dlp".to_string());
    }
    None
}

/// Parses a `yt-dlp --newline` progress line (e.g. `[download]  42.5% of 120MiB at 4.2MiB/s`).
pub fn parse_yt_dlp_progress_line(line: &str) -> Option<u8> {
    let trimmed = line.trim();
    if !trimmed.starts_with("[download]") {
        return None;
    }
    let pct_pos = trimmed.find('%')?;
    let before = trimmed[..pct_pos].trim();
    let num_str = before.split_whitespace().last()?;
    let val = num_str.parse::<f64>().ok()?;
    if val.is_finite() {
        Some(val.round().clamp(0.0, 100.0) as u8)
    } else {
        None
    }
}

fn default_download_dir() -> PathBuf {
    if let Ok(home) = std::env::var("HOME") {
        return PathBuf::from(home).join("Movies").join("RecapStudio");
    }
    std::env::temp_dir().join("RecapStudio")
}

/// Finds a downloaded YouTube `.srt` sidecar next to an MP4 file (e.g., `yt_abc12345678.en.srt` or `.my.srt`).
pub fn find_youtube_sidecar_srt(mp4_path: &str) -> Option<String> {
    let p = Path::new(mp4_path);
    let stem = p.file_stem()?.to_str()?;
    let parent = p.parent()?;
    for suffix in [".my.srt", ".en.srt", ".srt"] {
        let candidate = parent.join(format!("{stem}{suffix}"));
        if candidate.is_file() {
            return Some(candidate.to_string_lossy().to_string());
        }
    }
    None
}

/// Safely downloads a YouTube video (<= `max_height` MP4) + EN/MY captions via `yt-dlp`
/// with real-time progress callbacks and instant cancellation support.
pub fn download_youtube_video(
    raw_url: &str,
    output_dir: Option<&str>,
    max_height: u32,
    on_progress: Option<YoutubeProgressCallback>,
) -> Result<YoutubeDownloadResult, YoutubeIngestError> {
    let validated = validate_youtube_url(raw_url)?;
    let yt_dlp = resolve_yt_dlp_bin().ok_or(YoutubeIngestError::MissingYtDlp)?;
    reset_export_cancel();

    let emit = |stage: &str, percent: u8, detail: &str| {
        if let Some(ref cb) = on_progress {
            cb(YoutubeDownloadProgress {
                stage: stage.to_string(),
                percent: percent.min(100),
                detail: detail.to_string(),
            });
        }
    };

    let dir = output_dir
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(default_download_dir);
    std::fs::create_dir_all(&dir).map_err(|e| YoutubeIngestError::Io(e.to_string()))?;

    let cap_h = max_height.clamp(360, 1080);
    let out_template = dir
        .join(format!("yt_{}.%(ext)s", validated.video_id))
        .to_string_lossy()
        .to_string();
    let expected_mp4 = dir
        .join(format!("yt_{}.mp4", validated.video_id))
        .to_string_lossy()
        .to_string();

    let format_selector = format!(
        "bv*[height<={cap_h}][ext=mp4]+ba[ext=m4a]/b[height<={cap_h}][ext=mp4]/bv*[height<={cap_h}]+ba/b[height<={cap_h}]"
    );
    let ffmpeg_bin = resolve_media_bin("ffmpeg");

    emit("Fetching Info", 5, &format!("Connecting to YouTube ({})...", validated.video_id));

    let mut child = Command::new(&yt_dlp)
        .args([
            "--no-playlist",
            "--no-exec",
            "--newline",
            "--socket-timeout",
            "30",
            "--max-filesize",
            "4G",
            "--ffmpeg-location",
            &ffmpeg_bin,
            "-f",
            &format_selector,
            "--merge-output-format",
            "mp4",
            "--write-subs",
            "--write-auto-subs",
            "--sub-lang",
            "my,en",
            "--convert-subs",
            "srt",
            "-o",
            &out_template,
            "--",
            &validated.canonical_url,
        ])
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| YoutubeIngestError::DownloadFailed(e.to_string()))?;

    // Register yt-dlp PID immediately so Stop kills stalled downloads in <5ms
    register_active_child_pid(child.id());

    if let Some(stdout) = child.stdout.take() {
        let reader = BufReader::new(stdout);
        for line in reader.lines().map_while(Result::ok) {
            if is_export_cancelled() {
                let _ = child.kill();
                let _ = child.wait();
                clear_active_child_pid();
                return Err(YoutubeIngestError::Canceled);
            }
            if let Some(pct) = parse_yt_dlp_progress_line(&line) {
                let scaled = (10 + ((u16::from(pct) * 80) / 100)) as u8;
                emit("Downloading", scaled, &format!("Downloading YouTube video ({pct}%)..."));
            } else if line.contains("[Merger]") || line.contains("[ExtractAudio]") {
                emit("Merging", 92, "Merging video & audio into MP4...");
            }
        }
    }

    let output = child
        .wait_with_output()
        .map_err(|e| {
            clear_active_child_pid();
            YoutubeIngestError::DownloadFailed(e.to_string())
        })?;
    clear_active_child_pid();

    if is_export_cancelled() {
        return Err(YoutubeIngestError::Canceled);
    }
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(YoutubeIngestError::DownloadFailed(if stderr.is_empty() {
            "yt-dlp exited with error".to_string()
        } else {
            stderr.chars().take(400).collect()
        }));
    }

    if !Path::new(&expected_mp4).is_file() {
        return Err(YoutubeIngestError::DownloadFailed(
            "downloaded MP4 file was not found".to_string(),
        ));
    }

    emit("Inspecting", 97, "Probing downloaded MP4 via ffprobe...");
    let metadata = probe_local_video(&expected_mp4)
        .map_err(|e| YoutubeIngestError::DownloadFailed(e.to_string()))?;
    let subtitle_path = find_youtube_sidecar_srt(&expected_mp4);

    emit("Ready", 100, "YouTube video ready!");

    Ok(YoutubeDownloadResult {
        metadata,
        video_id: validated.video_id,
        subtitle_path,
    })
}

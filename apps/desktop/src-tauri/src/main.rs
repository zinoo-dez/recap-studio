#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::sync::Arc;

use recap_core::ffi::{BuildRenderPlanRequest, build_render_plan};
use recap_core::subtitle::AspectRatio;
use recap_desktop::ai_assistant::{
    AssistantRequest, AssistantResponse, route_assistant_query_async,
};
use recap_desktop::ai_pipeline::{AiRecapPartRequest, run_full_ai_recap_part};
use recap_desktop::checkpoint::{
    ExportCheckpoint, clear_checkpoint, load_checkpoint, save_checkpoint,
};
use recap_desktop::ffmpeg::{
    ExportResolution, LocalVideoMetadata, build_full_part_export_args, detect_hardware_encoder,
    execute_ffmpeg_args, probe_has_audio_stream, reset_export_cancel,
};
use recap_desktop::secrets::{clear_secret_api_key, load_secret_api_key, save_secret_api_key};
use recap_desktop::youtube::{YoutubeDownloadResult, download_youtube_video};
use recap_desktop::{ExportExecutionResult, HardwareStatus};
use tauri::Emitter;

#[tauri::command]
async fn desktop_detect_encoder() -> Result<HardwareStatus, String> {
    tauri::async_runtime::spawn_blocking(recap_desktop::desktop_detect_encoder)
        .await
        .map_err(|e| format!("encoder probe task failed: {e}"))
}

#[tauri::command]
async fn desktop_probe_local_video(input_path: String) -> Result<LocalVideoMetadata, String> {
    tauri::async_runtime::spawn_blocking(move || {
        recap_desktop::desktop_probe_local_video(&input_path).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| format!("probe task join failed: {e}"))?
}

#[tauri::command]
async fn desktop_run_proxy_extraction(
    input_path: String,
    output_path: String,
    include_visual_proxy: bool,
) -> Result<ExportExecutionResult, String> {
    tauri::async_runtime::spawn_blocking(move || {
        recap_desktop::desktop_run_proxy_extraction(
            &input_path,
            &output_path,
            include_visual_proxy,
        )
        .map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| format!("proxy task join failed: {e}"))?
}

/// Runs the full Rust `recap-core` pipeline + Single-Pass Fast-Seek Virtual Splitting FFmpeg export
/// on a dedicated background worker thread (NEVER blocks the macOS/Windows UI main thread).
#[tauri::command]
async fn desktop_run_virtual_export(
    input_path: String,
    output_path: String,
    aspect_ratio: AspectRatio,
    request_json: String,
) -> Result<ExportExecutionResult, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let req: BuildRenderPlanRequest = serde_json::from_str(&request_json)
            .map_err(|e| format!("invalid recap-core request json: {e}"))?;

        let plan =
            build_render_plan(&req).map_err(|e| format!("recap-core plan failed: {e}"))?;

        let subtitle_path = format!("{output_path}.ass");
        let _ = std::fs::write(&subtitle_path, &plan.subtitle_content);

        recap_desktop::desktop_run_virtual_export(
            &input_path,
            None,
            &output_path,
            &plan,
            aspect_ratio,
            None,
        )
        .map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| format!("export task join failed: {e}"))?
}

#[tauri::command]
async fn desktop_run_full_part_export(
    input_path: String,
    output_path: String,
    part_start_ms: u64,
    part_end_ms: u64,
    aspect_ratio: AspectRatio,
    resolution: ExportResolution,
    horizontal_flip: bool,
) -> Result<ExportExecutionResult, String> {
    tauri::async_runtime::spawn_blocking(move || {
        reset_export_cancel();
        let start = std::time::Instant::now();
        let encoder = detect_hardware_encoder();
        let has_audio = probe_has_audio_stream(&input_path);
        let args = build_full_part_export_args(
            &input_path,
            &output_path,
            part_start_ms,
            part_end_ms,
            aspect_ratio,
            resolution,
            encoder,
            horizontal_flip,
            false,
            has_audio,
            None,
            None,
            None,
            &[],
        )
        .map_err(|e| e.to_string())?;
        execute_ffmpeg_args(&args).map_err(|e| e.to_string())?;
        let verification = recap_desktop::ffmpeg::verify_rendered_part(
            &output_path,
            part_end_ms.saturating_sub(part_start_ms),
            has_audio,
        );
        Ok(ExportExecutionResult {
            output_path,
            encoder_used: encoder.display_label().to_string(),
            clips_rendered: 1,
            elapsed_ms: u64::try_from(start.elapsed().as_millis()).unwrap_or(u64::MAX),
            story_summary: String::new(),
            part_script_markdown: String::new(),
            verified: verification.verified,
            verification_message: verification.message,
        })
    })
    .await
    .map_err(|e| format!("part export task join failed: {e}"))?
}

#[tauri::command]
async fn desktop_run_ai_burmese_recap(
    app: tauri::AppHandle,
    request: AiRecapPartRequest,
) -> Result<ExportExecutionResult, String> {
    let cb = Arc::new(move |ev: recap_desktop::ai_pipeline::ExportStageEvent| {
        let _ = app.emit("recap-export-progress", ev);
    });
    run_full_ai_recap_part(request, Some(cb))
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn desktop_assistant_query(request: AssistantRequest) -> AssistantResponse {
    let key = load_secret_api_key().ok().flatten();
    route_assistant_query_async(&request, key.as_deref()).await
}

#[tauri::command]
fn desktop_cancel_export() -> bool {
    recap_desktop::ffmpeg::cancel_active_ffmpeg()
}

#[tauri::command]
fn desktop_open_folder(folder_path: String) -> Result<(), String> {
    recap_desktop::ffmpeg::open_folder_in_os(&folder_path).map_err(|e| e.to_string())
}

#[tauri::command]
fn desktop_write_master_script(output_path: String, content: String) -> Result<(), String> {
    recap_desktop::checkpoint::validate_master_script_path(&output_path)?;
    std::fs::write(&output_path, content).map_err(|e| format!("failed to write script: {e}"))
}

#[tauri::command]
fn desktop_save_checkpoint(path: String, checkpoint: ExportCheckpoint) -> Result<(), String> {
    save_checkpoint(&path, &checkpoint)
}

#[tauri::command]
fn desktop_load_checkpoint(path: String) -> Result<Option<ExportCheckpoint>, String> {
    load_checkpoint(&path)
}

#[tauri::command]
fn desktop_clear_checkpoint(path: String) -> Result<(), String> {
    clear_checkpoint(&path)
}

#[tauri::command]
fn desktop_save_api_key(api_key: String) -> Result<(), String> {
    save_secret_api_key(&api_key)
}

#[tauri::command]
fn desktop_load_api_key() -> Result<Option<String>, String> {
    load_secret_api_key()
}

#[tauri::command]
fn desktop_clear_api_key() -> Result<(), String> {
    clear_secret_api_key()
}

#[tauri::command]
async fn desktop_download_youtube(
    app: tauri::AppHandle,
    url: String,
    output_dir: Option<String>,
    max_height: Option<u32>,
) -> Result<YoutubeDownloadResult, String> {
    let cb = Arc::new(move |ev: recap_desktop::youtube::YoutubeDownloadProgress| {
        let _ = app.emit("recap-youtube-progress", ev);
    });
    tauri::async_runtime::spawn_blocking(move || {
        download_youtube_video(&url, output_dir.as_deref(), max_height.unwrap_or(1080), Some(cb))
            .map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| format!("youtube download task join failed: {e}"))?
}

fn main() {
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .invoke_handler(tauri::generate_handler![
            desktop_detect_encoder,
            desktop_probe_local_video,
            desktop_run_proxy_extraction,
            desktop_run_virtual_export,
            desktop_run_full_part_export,
            desktop_run_ai_burmese_recap,
            desktop_assistant_query,
            desktop_cancel_export,
            desktop_open_folder,
            desktop_write_master_script,
            desktop_save_checkpoint,
            desktop_load_checkpoint,
            desktop_clear_checkpoint,
            desktop_save_api_key,
            desktop_load_api_key,
            desktop_clear_api_key,
            desktop_download_youtube,
        ])
        .run(tauri::generate_context!());

    if let Err(err) = app {
        eprintln!("RecapStudio Tauri runtime error: {err}");
        std::process::exit(1);
    }
}

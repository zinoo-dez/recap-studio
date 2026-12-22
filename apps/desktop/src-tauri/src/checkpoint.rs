use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ExportCheckpoint {
    pub movie_title: String,
    pub part_count: u32,
    pub aspect_ratio: String,
    pub resolution: String,
    pub completed_part_indices: Vec<u32>,
    #[serde(default)]
    pub rolling_story_summary: String,
    #[serde(default)]
    pub script_sections: Vec<String>,
    #[serde(default)]
    pub updated_at_unix: u64,
}

fn validate_checkpoint_path(path: &str) -> Result<(), String> {
    let trimmed = path.trim();
    if trimmed.is_empty() || trimmed.contains('\0') || trimmed.starts_with('-') {
        return Err("invalid checkpoint path".to_string());
    }
    Ok(())
}

/// Atomically persists an export checkpoint via temp file + rename so crashes never corrupt state.
pub fn save_checkpoint(path: &str, checkpoint: &ExportCheckpoint) -> Result<(), String> {
    validate_checkpoint_path(path)?;
    let mut to_save = checkpoint.clone();
    if to_save.updated_at_unix == 0 {
        to_save.updated_at_unix = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
    }
    let json = serde_json::to_string_pretty(&to_save)
        .map_err(|e| format!("failed to serialize checkpoint: {e}"))?;

    let target = Path::new(path);
    if let Some(parent) = target.parent()
        && !parent.as_os_str().is_empty()
    {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("failed to create checkpoint directory: {e}"))?;
    }

    let tmp_path = format!("{path}.tmp");
    std::fs::write(&tmp_path, json).map_err(|e| format!("failed to write temp checkpoint: {e}"))?;
    std::fs::rename(&tmp_path, target).map_err(|e| {
        let _ = std::fs::remove_file(&tmp_path);
        format!("failed to commit atomic checkpoint: {e}")
    })
}

/// Loads an existing export checkpoint, returning `Ok(None)` if no checkpoint file exists.
pub fn load_checkpoint(path: &str) -> Result<Option<ExportCheckpoint>, String> {
    validate_checkpoint_path(path)?;
    let target = Path::new(path);
    if !target.is_file() {
        return Ok(None);
    }
    let raw =
        std::fs::read_to_string(target).map_err(|e| format!("failed to read checkpoint: {e}"))?;
    let parsed: ExportCheckpoint =
        serde_json::from_str(&raw).map_err(|e| format!("corrupt checkpoint json: {e}"))?;
    Ok(Some(parsed))
}

/// Deletes a checkpoint file once all parts complete or when the user resets.
pub fn clear_checkpoint(path: &str) -> Result<(), String> {
    validate_checkpoint_path(path)?;
    let target = Path::new(path);
    if target.is_file() {
        std::fs::remove_file(target).map_err(|e| format!("failed to remove checkpoint: {e}"))?;
    }
    Ok(())
}

/// Validates a master script output path: must end in `.md`, contain no `..` traversal,
/// no null bytes, and no leading `-`.
pub fn validate_master_script_path(path: &str) -> Result<(), String> {
    let trimmed = path.trim();
    if trimmed.is_empty() || trimmed.contains('\0') || trimmed.starts_with('-') {
        return Err("invalid master script output path".to_string());
    }
    let p = Path::new(trimmed);
    if p.components()
        .any(|c| matches!(c, std::path::Component::ParentDir))
    {
        return Err("path traversal ('..') is forbidden".to_string());
    }
    let is_md = p
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("md"));
    if !is_md {
        return Err("master script path must end with .md".to_string());
    }
    Ok(())
}

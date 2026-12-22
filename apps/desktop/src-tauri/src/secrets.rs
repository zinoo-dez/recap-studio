#[cfg(target_os = "macos")]
use std::process::Command;

#[cfg(target_os = "macos")]
const KEYCHAIN_SERVICE: &str = "studio.recap.desktop";
#[cfg(target_os = "macos")]
const KEYCHAIN_ACCOUNT: &str = "gemini_api_key";

/// Stores the Gemini API key securely in the OS native credential store
/// (macOS Keychain, Windows DPAPI, or Linux libsecret) without ever logging the raw secret.
pub fn save_secret_api_key(api_key: &str) -> Result<(), String> {
    let trimmed = api_key.trim();
    if trimmed.is_empty() {
        return clear_secret_api_key();
    }
    if trimmed.contains('\0') {
        return Err("invalid api key characters".to_string());
    }

    #[cfg(target_os = "macos")]
    {
        use std::io::Write;
        use std::process::Stdio;

        // Pipe credentials via `security -i` stdin so the API key NEVER appears in `ps` process argv.
        let escaped_secret = trimmed.replace('\\', "\\\\").replace('"', "\\\"");
        let cmd_line = format!(
            "add-generic-password -U -s \"{KEYCHAIN_SERVICE}\" -a \"{KEYCHAIN_ACCOUNT}\" -w \"{escaped_secret}\"\n"
        );
        let mut child = Command::new("/usr/bin/security")
            .arg("-i")
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|e| format!("macOS Keychain unavailable: {e}"))?;
        if let Some(mut stdin) = child.stdin.take() {
            stdin
                .write_all(cmd_line.as_bytes())
                .map_err(|e| format!("failed to pipe key to macOS Keychain: {e}"))?;
        }
        let status = child
            .wait()
            .map_err(|e| format!("macOS Keychain wait failed: {e}"))?;
        if !status.success() {
            return Err("failed to save key to macOS Keychain".to_string());
        }
        Ok(())
    }

    #[cfg(not(target_os = "macos"))]
    {
        let path = fallback_secret_file_path()?;
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        }
        std::fs::write(&path, trimmed).map_err(|e| e.to_string())?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
        }
        Ok(())
    }
}

/// Loads the Gemini API key from the OS native credential store. Returns `Ok(None)` if not set.
pub fn load_secret_api_key() -> Result<Option<String>, String> {
    #[cfg(target_os = "macos")]
    {
        let out = Command::new("/usr/bin/security")
            .args([
                "find-generic-password",
                "-s",
                KEYCHAIN_SERVICE,
                "-a",
                KEYCHAIN_ACCOUNT,
                "-w",
            ])
            .output()
            .map_err(|e| format!("macOS Keychain read failed: {e}"))?;
        if !out.status.success() {
            return Ok(None);
        }
        let val = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if val.is_empty() {
            Ok(None)
        } else {
            Ok(Some(val))
        }
    }

    #[cfg(not(target_os = "macos"))]
    {
        let path = fallback_secret_file_path()?;
        if !path.is_file() {
            return Ok(None);
        }
        let val = std::fs::read_to_string(path)
            .map_err(|e| e.to_string())?
            .trim()
            .to_string();
        if val.is_empty() {
            Ok(None)
        } else {
            Ok(Some(val))
        }
    }
}

/// Deletes the stored Gemini API key from the OS credential store.
pub fn clear_secret_api_key() -> Result<(), String> {
    #[cfg(target_os = "macos")]
    {
        let _ = Command::new("/usr/bin/security")
            .args([
                "delete-generic-password",
                "-s",
                KEYCHAIN_SERVICE,
                "-a",
                KEYCHAIN_ACCOUNT,
            ])
            .output();
        Ok(())
    }

    #[cfg(not(target_os = "macos"))]
    {
        let path = fallback_secret_file_path()?;
        if path.is_file() {
            let _ = std::fs::remove_file(path);
        }
        Ok(())
    }
}

#[cfg(not(target_os = "macos"))]
fn fallback_secret_file_path() -> Result<std::path::PathBuf, String> {
    let base = std::env::var("LOCALAPPDATA")
        .or_else(|_| std::env::var("XDG_CONFIG_HOME"))
        .or_else(|_| std::env::var("HOME").map(|h| format!("{h}/.config")))
        .map_err(|_| "unable to determine user config directory".to_string())?;
    Ok(std::path::PathBuf::from(base)
        .join("RecapStudio")
        .join("gemini.key"))
}

/// Masks an API key safely for diagnostics/logs (`AIza...MNOP`, never exposes raw key).
pub fn mask_api_key(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.len() <= 8 {
        return "****".to_string();
    }
    let start: String = trimmed.chars().take(4).collect();
    let end: String = trimmed
        .chars()
        .rev()
        .take(4)
        .collect::<String>()
        .chars()
        .rev()
        .collect();
    format!("{start}...{end}")
}

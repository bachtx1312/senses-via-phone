use anyhow::{bail, Context, Result};
use std::process::Command;

/// Run `adb forward tcp:{port} tcp:{port}`.
///
/// Returns Ok(()) if the device is connected and forwarding succeeded.
/// Returns an error if `adb` is not in PATH or no device is attached.
pub fn forward(port: u16) -> Result<()> {
    let arg = format!("tcp:{port}");
    let output = Command::new("adb")
        .args(["forward", &arg, &arg])
        .output()
        .context("Failed to run `adb` — is Android Platform Tools installed and in PATH?")?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        bail!("adb forward failed: {stderr}");
    }

    log::info!("adb forward tcp:{port} tcp:{port} OK");
    Ok(())
}

/// Remove the forwarding rule on shutdown so the port is not left open.
pub fn remove_forward(port: u16) {
    let arg = format!("tcp:{port}");
    let _ = Command::new("adb")
        .args(["forward", "--remove", &arg])
        .output();
}

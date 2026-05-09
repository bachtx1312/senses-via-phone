use std::process::Command;

/// Find the phone's IP on the active USB tethering interface.
///
/// Strategy:
///   1. Parse `ip route` for "default via <gateway> dev <iface>" entries.
///   2. Skip Wi-Fi (`wlan*`, `wlp*`) and loopback.
///   3. Confirm the interface is a USB device via sysfs (`/sys/class/net/<iface>/device`
///      symlink path contains "usb"), or by name patterns (`rndis*`, `ncm*`, `en*u*`).
///   4. Return the gateway of the first USB interface found.
pub fn detect_phone_ip() -> Option<String> {
    let out = Command::new("ip").args(["route"]).output().ok()?;
    let text = String::from_utf8_lossy(&out.stdout);

    for line in text.lines() {
        // Only look at default gateway lines: "default via X.X.X.X dev IFACE ..."
        if !line.starts_with("default") {
            continue;
        }
        let parts: Vec<&str> = line.split_whitespace().collect();

        let gateway = token_after(&parts, "via")?;
        let iface   = token_after(&parts, "dev")?;

        if is_wifi_or_lo(iface) {
            continue;
        }
        if is_usb_interface(iface) {
            log::debug!("Tether interface: {iface}  gateway: {gateway}");
            return Some(gateway.to_string());
        }
    }
    None
}

fn token_after<'a>(parts: &[&'a str], keyword: &str) -> Option<&'a str> {
    parts.iter()
        .position(|&s| s == keyword)
        .and_then(|i| parts.get(i + 1).copied())
}

fn is_wifi_or_lo(iface: &str) -> bool {
    iface.starts_with("wlan")
        || iface.starts_with("wlp")
        || iface.starts_with("wlo")
        || iface == "lo"
}

fn is_usb_interface(iface: &str) -> bool {
    // Confirm via sysfs: the symlink at /sys/class/net/<iface>/device resolves
    // through the USB bus path.
    let sysfs = format!("/sys/class/net/{iface}/device");
    if let Ok(target) = std::fs::read_link(&sysfs) {
        if target.to_string_lossy().contains("usb") {
            return true;
        }
    }

    // Fallback name heuristics (predictable naming: USB ports contain 'u<digit>'):
    iface.starts_with("usb")
        || iface.starts_with("rndis")
        || iface.starts_with("ncm")
        || iface.starts_with("ecm")
        // enp5s0f4u2u3-style: starts with "en" and has 'u' followed by a digit
        || (iface.starts_with("en")
            && iface.chars().zip(iface.chars().skip(1)).any(|(a, b)| a == 'u' && b.is_ascii_digit()))
}

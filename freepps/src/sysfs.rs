// Derived from Seyud/FreePPS v1.7.0 (GPL-3.0-or-later) for XApps.

use std::fs;
use std::io;
use std::io::Write;
use std::path::{Path, PathBuf};

use crate::constants::{
    ADAPTER_SVID_FALLBACKS, APDO_MAX_FALLBACKS, BATTERY_STATUS_PATH, PD_ADAPTER_VERIFIED_FALLBACKS,
    PD_VERIFIED_FALLBACKS, REAL_TYPE_FALLBACKS, USB_VOLTAGE_NOW_PATH, XIAOMI_ADAPTER_SVID,
};

fn first_existing(candidates: &[&str]) -> PathBuf {
    for path in candidates {
        let p = Path::new(path);
        if p.exists() {
            return p.to_path_buf();
        }
    }
    PathBuf::from(candidates[0])
}

#[derive(Debug, Clone)]
pub struct SysfsPaths {
    pub pd_verified: PathBuf,
    pub pd_adapter_verified: PathBuf,
    pub battery_status: PathBuf,
    pub real_type: PathBuf,
    pub apdo_max: PathBuf,
    pub adapter_svid: PathBuf,
    pub usb_voltage_now: PathBuf,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RestoreOutcome {
    Restored { qcom: bool, mtk: bool },
    SkippedNotDischarging(String),
}

impl Default for SysfsPaths {
    fn default() -> Self {
        Self {
            pd_verified: first_existing(PD_VERIFIED_FALLBACKS),
            pd_adapter_verified: first_existing(PD_ADAPTER_VERIFIED_FALLBACKS),
            battery_status: PathBuf::from(BATTERY_STATUS_PATH),
            real_type: first_existing(REAL_TYPE_FALLBACKS),
            apdo_max: first_existing(APDO_MAX_FALLBACKS),
            adapter_svid: first_existing(ADAPTER_SVID_FALLBACKS),
            usb_voltage_now: PathBuf::from(USB_VOLTAGE_NOW_PATH),
        }
    }
}

impl SysfsPaths {
    pub fn has_qcom_node(&self) -> bool {
        self.pd_verified.exists()
    }

    pub fn has_mtk_node(&self) -> bool {
        self.pd_adapter_verified.exists()
    }

    pub fn has_any_supported_node(&self) -> bool {
        self.has_qcom_node() || self.has_mtk_node()
    }

    pub fn read_trimmed(path: &Path) -> io::Result<String> {
        if !path.exists() {
            return Ok(String::new());
        }
        Ok(fs::read_to_string(path)?.trim().to_string())
    }

    pub fn write_value(path: &Path, value: &str) -> io::Result<()> {
        let mut opts = fs::OpenOptions::new();
        opts.write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.custom_flags(libc::O_CLOEXEC);
        }
        let mut file = opts.open(path)?;
        file.write_all(value.as_bytes())?;
        Ok(())
    }

    pub fn read_battery_status(&self) -> String {
        Self::read_trimmed(&self.battery_status).unwrap_or_default()
    }

    pub fn read_adapter_svid(&self) -> String {
        Self::read_trimmed(&self.adapter_svid).unwrap_or_default()
    }

    pub fn normalize_svid(raw: &str) -> &str {
        let trimmed = raw.trim();
        trimmed
            .strip_prefix("0x")
            .or_else(|| trimmed.strip_prefix("0X"))
            .unwrap_or(trimmed)
    }

    pub fn is_xiaomi_svid(raw: &str) -> bool {
        Self::normalize_svid(raw).eq_ignore_ascii_case(XIAOMI_ADAPTER_SVID)
    }

    pub fn is_zero_svid(raw: &str) -> bool {
        let norm = Self::normalize_svid(raw);
        !norm.is_empty() && norm.bytes().all(|b| b == b'0')
    }

    pub fn is_xiaomi_mipps_adapter(&self) -> bool {
        Self::is_xiaomi_svid(&self.read_adapter_svid())
    }

    pub fn read_qcom_verified(&self) -> io::Result<String> {
        Self::read_trimmed(&self.pd_verified)
    }

    pub fn read_mtk_verified(&self) -> io::Result<String> {
        Self::read_trimmed(&self.pd_adapter_verified)
    }

    pub fn set_qcom_verified(&self, enable: bool) -> io::Result<bool> {
        if !self.has_qcom_node() {
            return Ok(false);
        }
        let val = if enable { "1" } else { "0" };
        Self::write_value(&self.pd_verified, val)?;
        crate::log_info!("wrote qcom node {} = {}", self.pd_verified.display(), val);
        Ok(true)
    }

    pub fn set_mtk_verified(&self, enable: bool) -> io::Result<bool> {
        if !self.has_mtk_node() {
            return Ok(false);
        }
        let val = if enable { "1" } else { "0" };
        Self::write_value(&self.pd_adapter_verified, val)?;
        crate::log_info!(
            "wrote mtk node {} = {}",
            self.pd_adapter_verified.display(),
            val
        );
        Ok(true)
    }

    /// Initializes present PD verification nodes safely at startup:
    /// - On Qualcomm: writes "1" ONLY when battery/status == "Discharging" OR adapter_svid != "2717"
    ///   so an active original Xiaomi MIPPS handshake is never disrupted.
    /// - On MediaTek: initializes usbpd_verifed = "1".
    pub fn enable_safe_at_startup(&self) {
        if self.has_qcom_node() {
            let bat = self.read_battery_status();
            let allow_qcom = bat == "Discharging" || !self.is_xiaomi_mipps_adapter();
            if allow_qcom {
                if let Err(e) = self.set_qcom_verified(true) {
                    crate::log_error!(
                        "failed to initialize qcom node {}: {e}",
                        self.pd_verified.display()
                    );
                }
            } else {
                crate::log_info!(
                    "battery status is {:?} with Xiaomi adapter (svid=2717); skipping initial pd_verifed write",
                    bat
                );
            }
        }
        if self.has_mtk_node()
            && let Err(e) = self.set_mtk_verified(true)
        {
            crate::log_error!(
                "failed to initialize mtk node {}: {e}",
                self.pd_adapter_verified.display()
            );
        }
    }

    /// Restores PD verification nodes to "0" ONLY when the device is unplugged ("Discharging").
    /// While plugged in (Charging / Full / Not charging), leaves nodes untouched so ongoing
    /// MIPPS or PD negotiation is never disrupted.
    pub fn restore_pd_when_idle(&self) -> RestoreOutcome {
        let status = self.read_battery_status();
        if status != "Discharging" {
            crate::log_info!(
                "battery status is {:?}, skipping pd restore to avoid disrupting negotiation",
                status
            );
            return RestoreOutcome::SkippedNotDischarging(status);
        }

        let mut qcom = false;
        let mut mtk = false;

        if self.has_qcom_node() {
            match self.set_qcom_verified(false) {
                Ok(wrote) => qcom = wrote,
                Err(e) => crate::log_warn!("failed to restore qcom node to 0: {e}"),
            }
        }
        if self.has_mtk_node() {
            match self.set_mtk_verified(false) {
                Ok(wrote) => mtk = wrote,
                Err(e) => crate::log_warn!("failed to restore mtk node to 0: {e}"),
            }
        }

        RestoreOutcome::Restored { qcom, mtk }
    }
}

/// Extracts `POWER_SUPPLY_STATUS=` strictly from the main `battery` power_supply uevent.
/// Rejects secondary power_supply devices (Bluetooth/stylus HID batteries, charge pumps, `main`, `usb`, `bms`).
pub fn parse_power_supply_status(uevent_data: &str) -> Option<&str> {
    let mut is_power_supply = false;
    let mut supply_name: Option<&str> = None;
    let mut devpath_is_battery = false;
    let mut status: Option<&str> = None;

    for field in uevent_data.split(['\0', '\n']) {
        let field = field.trim();
        if field.is_empty() {
            continue;
        }
        if field == "SUBSYSTEM=power_supply" {
            is_power_supply = true;
        } else if let Some(name) = field.strip_prefix("POWER_SUPPLY_NAME=") {
            supply_name = Some(name.trim());
        } else if let Some(devpath) = field.strip_prefix("DEVPATH=") {
            let dp = devpath.trim().trim_end_matches('/');
            if dp.ends_with("/power_supply/battery") || dp == "/power_supply/battery" {
                devpath_is_battery = true;
            }
        } else if let Some(st) = field.strip_prefix("POWER_SUPPLY_STATUS=") {
            let st = st.trim();
            if !st.is_empty() {
                status = Some(st);
            }
        }
    }

    if !is_power_supply {
        return None;
    }

    let is_main_battery = match supply_name {
        Some(name) => name == "battery",
        None => devpath_is_battery,
    };

    if !is_main_battery {
        return None;
    }

    status
}

/// Returns true for Type-C / USB PD / Xiaomi power / USB supply uevents where PD renegotiation
/// or hard-reset may have cleared `pd_verifed` back to `"0"`.
pub fn is_pd_or_usb_uevent(uevent_data: &str) -> bool {
    let mut is_power_supply = false;
    let mut is_usb_supply = false;

    for field in uevent_data.split(['\0', '\n']) {
        let field = field.trim();
        if field.is_empty() {
            continue;
        }
        match field {
            "SUBSYSTEM=typec"
            | "SUBSYSTEM=usb_pd"
            | "SUBSYSTEM=qcom-battery"
            | "SUBSYSTEM=xm_power"
            | "SUBSYSTEM=Charging_Adapter" => return true,
            "SUBSYSTEM=power_supply" => is_power_supply = true,
            "POWER_SUPPLY_NAME=usb" => is_usb_supply = true,
            _ => {
                if let Some(devpath) = field.strip_prefix("DEVPATH=") {
                    let dp = devpath.trim().trim_end_matches('/');
                    if dp.ends_with("/power_supply/usb") || dp == "/power_supply/usb" {
                        is_usb_supply = true;
                    }
                }
            }
        }
    }

    is_power_supply && is_usb_supply
}

pub fn is_power_supply_uevent(uevent_data: &str) -> bool {
    for field in uevent_data.split(['\0', '\n']) {
        let field = field.trim();
        if matches!(
            field,
            "SUBSYSTEM=power_supply"
                | "SUBSYSTEM=typec"
                | "SUBSYSTEM=usb_pd"
                | "SUBSYSTEM=Charging_Adapter"
        ) || field.starts_with("POWER_SUPPLY_")
        {
            return true;
        }
    }
    false
}

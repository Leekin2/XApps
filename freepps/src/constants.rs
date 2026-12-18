// Derived from Seyud/FreePPS v1.7.0 (GPL-3.0-or-later) for XApps.
// Copyright (c) 2026 Seyud
// Copyright (c) 2026 Leekin

pub const VERSION: &str = env!("CARGO_PKG_VERSION");

// Default runtime state files (outside /data/adb/modules/xapps so updates preserve them).
pub const DEFAULT_PID_FILE: &str = "/data/adb/xapps_freepps.pid";
pub const DEFAULT_LOCK_FILE: &str = "/data/adb/xapps_freepps.lock";

// Xiaomi kernel PD verification sysfs nodes (upstream kernel spelling: "verifed").
pub const PD_VERIFIED_PATH: &str = "/sys/class/qcom-battery/pd_verifed";
pub const PD_VERIFIED_FALLBACKS: &[&str] = &[
    PD_VERIFIED_PATH,
    "/sys/class/qcom-battery/pd_verified",
    "/sys/class/power_supply/usb/pd_verifed",
    "/sys/class/power_supply/usb/pd_verified",
    "/sys/class/xiaomi-battery/pd_verifed",
];
pub const PD_ADAPTER_VERIFIED_PATH: &str = "/sys/class/Charging_Adapter/pd_adapter/usbpd_verifed";
pub const PD_ADAPTER_VERIFIED_FALLBACKS: &[&str] = &[
    PD_ADAPTER_VERIFIED_PATH,
    "/sys/class/Charging_Adapter/pd_adapter/usbpd_verified",
];
pub const BATTERY_STATUS_PATH: &str = "/sys/class/power_supply/battery/status";

// Qualcomm gold-badge & Super Island broadcast gate sysfs nodes.
pub const REAL_TYPE_PATH: &str = "/sys/class/xm_power/charger/charger_common/real_type";
pub const REAL_TYPE_FALLBACKS: &[&str] = &[
    REAL_TYPE_PATH,
    "/sys/class/power_supply/usb/real_type",
    "/sys/class/qcom-battery/real_type",
];
pub const APDO_MAX_PATH: &str = "/sys/class/xm_power/typec/apdo_max";
pub const APDO_MAX_FALLBACKS: &[&str] = &[
    APDO_MAX_PATH,
    "/sys/class/qcom-battery/apdo_max",
];
pub const ADAPTER_SVID_PATH: &str = "/sys/class/xm_power/typec/strategy_pd_auth/adapter_svid";
pub const ADAPTER_SVID_FALLBACKS: &[&str] = &[
    ADAPTER_SVID_PATH,
    "/sys/class/qcom-battery/adapter_svid",
];
pub const USB_VOLTAGE_NOW_PATH: &str = "/sys/class/power_supply/usb/voltage_now";

// Xiaomi USB-PD SVID (0x2717) identifying original Xiaomi MIPPS chargers.
pub const XIAOMI_ADAPTER_SVID: &str = "2717";

// Broadcast target and intent names (SystemUI only, excluding PowerCenter).
#[cfg(unix)]
pub const AM_BIN: &str = "/system/bin/am";
pub const BROADCAST_TARGET_PKG: &str = "com.android.systemui";
pub const ACTION_QUICK_CHARGE_TYPE: &str = "miui.intent.action.ACTION_QUICK_CHARGE_TYPE";
pub const EXTRA_QUICK_CHARGE_TYPE: &str = "miui.intent.extra.quick_charge_type";
pub const EXTRA_POWER_MAX: &str = "miui.intent.extra.POWER_MAX";
pub const EXTRA_CAR_CHARGE: &str = "miui.intent.extra.CAR_CHARGE";
pub const ACTION_SOC_DECIMAL: &str = "miui.intent.action.ACTION_SOC_DECIMAL";
pub const EXTRA_SOC_DECIMAL: &str = "miui.intent.extra.soc_decimal";
pub const EXTRA_SOC_DECIMAL_RATE: &str = "miui.intent.extra.soc_decimal_rate";

pub const SOC_DECIMAL: u32 = 0;
pub const SOC_DECIMAL_RATE: u32 = 0;
pub const FULL_POWER_APDO_MAX: u32 = 90;
pub const FULL_POWER_DISPLAY_W: u32 = 100;
pub const MIN_HIGH_POWER_VOLTAGE_UV: u64 = 12_000_000;

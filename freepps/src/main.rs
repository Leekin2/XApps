// XApps FreePPS daemon - derived from Seyud/FreePPS v1.7.0 (GPL-3.0-or-later).
// Copyright (c) 2026 Seyud
// Copyright (c) 2026 Leekin

mod broadcast_forger;
mod cli;
mod constants;
mod lock;
mod log;
mod monitor;
mod signal;
mod sysfs;

use std::process::ExitCode;

use crate::cli::{CliAction, parse_args, usage};
use crate::constants::VERSION;

fn main() -> ExitCode {
    let config = match parse_args(std::env::args()) {
        Ok(CliAction::PrintHelp) => {
            println!("{}", usage());
            return ExitCode::SUCCESS;
        }
        Ok(CliAction::PrintVersion) => {
            println!("xapps-freepps {VERSION}");
            return ExitCode::SUCCESS;
        }
        Ok(CliAction::Run(cfg)) => cfg,
        Err(msg) => {
            eprintln!("xapps-freepps: {msg}");
            eprintln!("{}", usage());
            return ExitCode::from(2);
        }
    };

    log::init(config.debug);

    #[cfg(unix)]
    {
        run_unix(config)
    }

    #[cfg(not(unix))]
    {
        let _ = config;
        eprintln!("xapps-freepps: Linux/Android target required");
        ExitCode::from(1)
    }
}

#[cfg(unix)]
fn run_unix(config: cli::Config) -> ExitCode {
    use std::sync::Arc;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::thread;

    use crate::broadcast_forger::{
        AmBroadcastSender, BroadcastHub, BurstTimings, spawn_broadcast_forger_worker,
    };
    use crate::lock::{InstanceGuard, LockError};
    use crate::monitor::{UeventEpoll, spawn_mtk_monitor, spawn_qcom_monitor};
    use crate::signal::ShutdownSignal;
    use crate::sysfs::SysfsPaths;

    let sysfs = Arc::new(SysfsPaths::default());
    if !sysfs.has_any_supported_node() {
        log_error!("no supported Xiaomi PPS sysfs node found");
        return ExitCode::from(2);
    }

    // Detach into our own session so caller shell/su teardown never sends SIGHUP to our group.
    let _ = unsafe { libc::setsid() };

    // Install signal handlers BEFORE acquiring the PID/lock file so early SIGTERM never skips
    // InstanceGuard::drop and Drop order releases PID/lock before closing eventfd.
    let signal = match ShutdownSignal::install() {
        Ok(s) => Arc::new(s),
        Err(e) => {
            log_error!("failed to install signal handlers: {e}");
            return ExitCode::from(1);
        }
    };

    let _guard = match InstanceGuard::acquire(&config.lock_file, &config.pid_file) {
        Ok(g) => g,
        Err(LockError::AlreadyRunning) => {
            log_error!("another xapps-freepps instance is already running");
            return ExitCode::from(75);
        }
        Err(e) => {
            log_error!("failed to acquire instance lock: {e}");
            return ExitCode::from(1);
        }
    };

    if signal.is_shutdown() {
        log_info!("shutdown requested before worker startup; exiting cleanly");
        return ExitCode::SUCCESS;
    }

    log_info!("starting xapps-freepps {VERSION}");

    let worker_failed = Arc::new(AtomicBool::new(false));
    let mut handles: Vec<thread::JoinHandle<()>> = Vec::new();
    let mut forger_hub: Option<Arc<BroadcastHub>> = None;

    // Initialize netlink/epoll sockets on the main thread BEFORE mutating sysfs or spawning
    // workers so a netlink/SELinux failure exits non-zero instead of leaving a phantom daemon.
    let qcom_epoll = if sysfs.has_qcom_node() {
        match UeventEpoll::new(signal.efd()) {
            Ok(m) => Some(m),
            Err(e) => {
                log_error!("[qcom] failed to init uevent/epoll: {e}");
                return ExitCode::from(1);
            }
        }
    } else {
        None
    };

    let mtk_epoll = if sysfs.has_mtk_node() {
        match UeventEpoll::new(signal.efd()) {
            Ok(m) => Some(m),
            Err(e) => {
                log_error!("[mtk] failed to init uevent/epoll: {e}");
                return ExitCode::from(1);
            }
        }
    } else {
        None
    };

    // MIPPS-safe initial priming: writes pd_verifed=1 only when Discharging or adapter_svid != 2717.
    sysfs.enable_safe_at_startup();

    let mut startup_err = false;

    if let Some(epoll) = qcom_epoll {
        let hub = BroadcastHub::new();
        let sender = Arc::new(AmBroadcastSender::new(Arc::clone(&hub)));
        match spawn_broadcast_forger_worker(
            Arc::clone(&hub),
            Arc::clone(&sysfs),
            sender,
            BurstTimings::default(),
        ) {
            Ok(h) => handles.push(h),
            Err(e) => {
                log_error!("failed to spawn broadcast-forger thread: {e}");
                startup_err = true;
            }
        }
        if !startup_err {
            match spawn_qcom_monitor(
                epoll,
                Arc::clone(&signal),
                Arc::clone(&sysfs),
                Arc::clone(&hub),
                Arc::clone(&worker_failed),
            ) {
                Ok(h) => handles.push(h),
                Err(e) => {
                    log_error!("failed to spawn qcom monitor thread: {e}");
                    startup_err = true;
                }
            }
        }
        forger_hub = Some(hub);
    }

    if !startup_err
        && let Some(epoll) = mtk_epoll
    {
        match spawn_mtk_monitor(
            epoll,
            Arc::clone(&signal),
            Arc::clone(&sysfs),
            Arc::clone(&worker_failed),
        ) {
            Ok(h) => handles.push(h),
            Err(e) => {
                log_error!("failed to spawn mtk monitor thread: {e}");
                startup_err = true;
            }
        }
    }

    if startup_err {
        signal.trigger();
        if let Some(hub) = &forger_hub {
            hub.shutdown();
        }
        for handle in handles {
            let _ = handle.join();
        }
        return ExitCode::from(1);
    }

    // Zero-wakeup wait in poll(-1) on shutdown eventfd.
    signal.wait_for_shutdown();
    log_info!("shutdown signal received; stopping workers");

    signal.trigger();
    if let Some(hub) = &forger_hub {
        hub.shutdown();
    }

    for handle in handles {
        let _ = handle.join();
    }

    // Charging-safe restore: writes 0 ONLY if battery/status == "Discharging".
    let _ = sysfs.restore_pd_when_idle();

    if worker_failed.load(Ordering::Acquire) {
        log_error!("xapps-freepps exited due to monitor failure");
        return ExitCode::from(1);
    }

    log_info!("xapps-freepps exited cleanly");
    ExitCode::SUCCESS
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::PathBuf;
    use std::sync::{Arc, Mutex};
    use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

    use crate::broadcast_forger::{
        BroadcastHub, BroadcastSender, BurstTimings, build_quick_charge_full_args,
        build_soc_decimal_args, compute_power_max, should_forge, spawn_broadcast_forger_worker,
    };
    use crate::cli::{CliAction, Config, parse_args};
    use crate::monitor::{DISCHARGE_RECHECK_DELAYS, MtkStateMachine, QcomStateMachine};
    use crate::sysfs::{
        RestoreOutcome, SysfsPaths, is_pd_or_usb_uevent, is_power_supply_uevent,
        parse_power_supply_status,
    };

    fn make_temp_sysfs(label: &str) -> (PathBuf, SysfsPaths) {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "xapps_freepps_test_{label}_{}_{nanos}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        let paths = SysfsPaths {
            pd_verified: dir.join("pd_verifed"),
            pd_adapter_verified: dir.join("usbpd_verifed"),
            battery_status: dir.join("status"),
            real_type: dir.join("real_type"),
            apdo_max: dir.join("apdo_max"),
            adapter_svid: dir.join("adapter_svid"),
            usb_voltage_now: dir.join("voltage_now"),
        };
        (dir, paths)
    }

    #[derive(Debug, Clone, PartialEq, Eq)]
    enum SentEvent {
        QuickCharge { kind: String, power_max: u32 },
        SocDecimal { decimal: u32, rate: u32 },
    }

    #[derive(Default)]
    struct FakeSender {
        events: Mutex<Vec<SentEvent>>,
    }

    impl BroadcastSender for FakeSender {
        fn send_quick_charge(&self, quick_charge_type: &str, power_max: u32) {
            self.events.lock().unwrap().push(SentEvent::QuickCharge {
                kind: quick_charge_type.to_string(),
                power_max,
            });
        }

        fn send_soc_decimal(&self, soc_decimal: u32, soc_decimal_rate: u32) {
            self.events.lock().unwrap().push(SentEvent::SocDecimal {
                decimal: soc_decimal,
                rate: soc_decimal_rate,
            });
        }
    }

    #[test]
    fn cli_parses_defaults_and_custom_paths() {
        assert_eq!(
            parse_args(["xapps-freepps"]).unwrap(),
            CliAction::Run(Config {
                pid_file: PathBuf::from(constants::DEFAULT_PID_FILE),
                lock_file: PathBuf::from(constants::DEFAULT_LOCK_FILE),
                debug: false,
            })
        );
        assert_eq!(
            parse_args([
                "xapps-freepps",
                "--pid-file",
                "/tmp/a.pid",
                "--lock-file=/tmp/a.lock",
                "--debug",
            ])
            .unwrap(),
            CliAction::Run(Config {
                pid_file: PathBuf::from("/tmp/a.pid"),
                lock_file: PathBuf::from("/tmp/a.lock"),
                debug: true,
            })
        );
        assert_eq!(
            parse_args(["xapps-freepps", "--version"]).unwrap(),
            CliAction::PrintVersion
        );
        assert_eq!(
            parse_args(["xapps-freepps", "-h"]).unwrap(),
            CliAction::PrintHelp
        );
        assert!(parse_args(["xapps-freepps", "--pid-file", ""]).is_err());
        assert!(parse_args(["xapps-freepps", "--unknown"]).is_err());
    }

    #[test]
    fn uevent_parser_strictly_filters_main_battery_and_rejects_secondary_supplies() {
        // Valid main battery via POWER_SUPPLY_NAME=battery
        let valid_name = "change@/devices/battery\0SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Charging\0";
        assert!(is_power_supply_uevent(valid_name));
        assert_eq!(parse_power_supply_status(valid_name), Some("Charging"));

        // Valid main battery via DEVPATH ending in /power_supply/battery (newline delimited)
        let valid_devpath = "SUBSYSTEM=power_supply\nDEVPATH=/devices/platform/soc/power_supply/battery\nPOWER_SUPPLY_STATUS=Discharging\n";
        assert!(is_power_supply_uevent(valid_devpath));
        assert_eq!(parse_power_supply_status(valid_devpath), Some("Discharging"));

        // Reject Bluetooth / stylus HID battery Discharging uevents
        let bt_stylus = "SUBSYSTEM=power_supply\0DEVPATH=/devices/virtual/power_supply/hid-dc:2c:26-battery\0POWER_SUPPLY_NAME=hid-dc:2c:26-battery\0POWER_SUPPLY_STATUS=Discharging\0";
        assert_eq!(parse_power_supply_status(bt_stylus), None);

        // Reject charge-pump / buck `main` supply Discharging uevent
        let main_buck = "SUBSYSTEM=power_supply\0DEVPATH=/devices/platform/power_supply/main\0POWER_SUPPLY_NAME=main\0POWER_SUPPLY_STATUS=Discharging\0";
        assert_eq!(parse_power_supply_status(main_buck), None);

        // Reject `usb` power_supply Discharging uevent (but recognize it as a PD/USB uevent)
        let usb_supply = "SUBSYSTEM=power_supply\0DEVPATH=/devices/platform/power_supply/usb\0POWER_SUPPLY_NAME=usb\0POWER_SUPPLY_STATUS=Discharging\0";
        assert_eq!(parse_power_supply_status(usb_supply), None);
        assert!(is_pd_or_usb_uevent(usb_supply));

        // Reject missing SUBSYSTEM=power_supply even when POWER_SUPPLY_NAME=battery is present
        let wrong_sub = "SUBSYSTEM=usb\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Discharging\0";
        assert_eq!(parse_power_supply_status(wrong_sub), None);
        assert!(!is_power_supply_uevent("ACTION=change\0SUBSYSTEM=usb\0"));

        // Recognize typec / usb_pd / qcom-battery / xm_power / Charging_Adapter uevents
        assert!(is_pd_or_usb_uevent("ACTION=change\0SUBSYSTEM=typec\0"));
        assert!(is_pd_or_usb_uevent("ACTION=change\0SUBSYSTEM=usb_pd\0"));
        assert!(is_power_supply_uevent("ACTION=change\0SUBSYSTEM=Charging_Adapter\0"));
    }

    #[test]
    fn restore_pd_when_idle_only_writes_zero_while_discharging() {
        let (dir, sysfs) = make_temp_sysfs("restore_idle");
        fs::write(&sysfs.pd_verified, "1").unwrap();
        fs::write(&sysfs.pd_adapter_verified, "1").unwrap();

        // Charging -> must NOT write 0
        fs::write(&sysfs.battery_status, "Charging\n").unwrap();
        assert_eq!(
            sysfs.restore_pd_when_idle(),
            RestoreOutcome::SkippedNotDischarging("Charging".to_string())
        );
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");
        assert_eq!(sysfs.read_mtk_verified().unwrap(), "1");

        // Full -> must NOT write 0
        fs::write(&sysfs.battery_status, "Full\n").unwrap();
        assert_eq!(
            sysfs.restore_pd_when_idle(),
            RestoreOutcome::SkippedNotDischarging("Full".to_string())
        );
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        // Missing battery status -> fail-safe, must NOT write 0
        fs::remove_file(&sysfs.battery_status).unwrap();
        assert_eq!(
            sysfs.restore_pd_when_idle(),
            RestoreOutcome::SkippedNotDischarging(String::new())
        );
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        // Discharging -> restores both present nodes to 0
        fs::write(&sysfs.battery_status, "Discharging\n").unwrap();
        assert_eq!(
            sysfs.restore_pd_when_idle(),
            RestoreOutcome::Restored {
                qcom: true,
                mtk: true
            }
        );
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "0");
        assert_eq!(sysfs.read_mtk_verified().unwrap(), "0");

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn startup_enable_protects_xiaomi_mipps_and_enables_discharging_or_third_party() {
        let (dir, sysfs) = make_temp_sysfs("startup_mipps");
        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.pd_adapter_verified, "0").unwrap();

        // Charging with Xiaomi MIPPS adapter (svid=2717 / 0x2717): MUST NOT touch pd_verifed
        fs::write(&sysfs.battery_status, "Charging\n").unwrap();
        fs::write(&sysfs.adapter_svid, "2717\n").unwrap();
        sysfs.enable_safe_at_startup();
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "0");
        assert_eq!(sysfs.read_mtk_verified().unwrap(), "1");

        fs::write(&sysfs.adapter_svid, "0x2717\n").unwrap();
        sysfs.enable_safe_at_startup();
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "0");

        // Charging with 3rd-party PPS charger (svid=0000): writes pd_verifed=1
        fs::write(&sysfs.adapter_svid, "0000\n").unwrap();
        sysfs.enable_safe_at_startup();
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        // Discharging even if stale svid=2717: always primes pd_verifed=1
        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Discharging\n").unwrap();
        fs::write(&sysfs.adapter_svid, "2717\n").unwrap();
        sysfs.enable_safe_at_startup();
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn qcom_state_machine_preserves_mipps_handles_pd_reset_and_ignores_bt_discharge() {
        let (dir, sysfs) = make_temp_sysfs("qcom_sm");
        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Charging").unwrap();
        fs::write(&sysfs.adapter_svid, "2717").unwrap();

        let hub = BroadcastHub::new();
        let mut sm = QcomStateMachine::new();
        let bat_charging =
            "SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Charging\0";
        let bat_discharging =
            "SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Discharging\0";
        let bt_discharging =
            "SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=hid-11:22-battery\0POWER_SUPPLY_STATUS=Discharging\0";

        // Plug in original Xiaomi MIPPS charger (svid=2717): MUST NOT touch pd_verifed
        sm.handle_uevent(bat_charging, &sysfs, &hub);
        assert!(sm.is_charging_session_active());
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "0");

        // Secondary Bluetooth/stylus Discharging uevent must NOT break active charging session
        sm.handle_uevent(bt_discharging, &sysfs, &hub);
        assert!(sm.is_charging_session_active());
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "0");

        // Switch to 3rd-party PPS charger (svid=0000): PD hard reset on typec/usb_pd/Charging re-primes pd_verifed=1
        fs::write(&sysfs.adapter_svid, "0000").unwrap();
        sm.handle_uevent("ACTION=change\0SUBSYSTEM=typec\0", &sysfs, &hub);
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        fs::write(&sysfs.pd_verified, "0").unwrap();
        sm.handle_uevent("ACTION=change\0SUBSYSTEM=usb_pd\0", &sysfs, &hub);
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        fs::write(&sysfs.pd_verified, "0").unwrap();
        sm.handle_uevent(bat_charging, &sysfs, &hub);
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        // Unplug -> Discharging: primes pd_verifed=1 immediately if 0
        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Discharging").unwrap();
        sm.handle_uevent(bat_discharging, &sysfs, &hub);
        assert!(!sm.is_charging_session_active());
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn qcom_state_machine_tracks_full_and_not_charging_and_delayed_discharge_reset() {
        let (dir, sysfs) = make_temp_sysfs("qcom_full_delayed");
        fs::write(&sysfs.pd_verified, "1").unwrap();
        fs::write(&sysfs.adapter_svid, "0000").unwrap();

        let hub = BroadcastHub::new();
        let bat_discharging =
            "SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Discharging\0";
        let bat_not_charging =
            "SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Not charging\0";

        // 1) Startup while Full (100%): counted as plugged session; unplug primes delayed pmic_glink reset
        fs::write(&sysfs.battery_status, "Full\n").unwrap();
        let mut sm = QcomStateMachine::new();
        sm.sync_initial_charging(&sysfs, &hub);
        assert!(sm.is_charging_session_active());

        let t0 = Instant::now();
        // Kernel sends battery Discharging BEFORE pmic_glink resets pd_verifed to 0 (50-500ms later)
        fs::write(&sysfs.battery_status, "Discharging\n").unwrap();
        sm.handle_uevent_at(t0, bat_discharging, &sysfs, &hub);
        assert!(!sm.is_charging_session_active());
        assert!(sm.next_timeout(t0).is_some());

        // 100ms later pmic_glink resets pd_verifed to 0 -> 150ms recheck catches it and restores 1
        fs::write(&sysfs.pd_verified, "0").unwrap();
        sm.on_tick(t0 + DISCHARGE_RECHECK_DELAYS[0], &sysfs);
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        // 400ms later another delayed reset -> 600ms recheck catches it and restores 1
        fs::write(&sysfs.pd_verified, "0").unwrap();
        sm.on_tick(t0 + DISCHARGE_RECHECK_DELAYS[1], &sysfs);
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");
        assert!(sm.next_timeout(t0 + DISCHARGE_RECHECK_DELAYS[1]).is_none());

        // 2) Startup / transition with Not charging (80% charge limit) also tracks session
        fs::write(&sysfs.battery_status, "Not charging\n").unwrap();
        let mut sm2 = QcomStateMachine::new();
        sm2.sync_initial_charging(&sysfs, &hub);
        assert!(sm2.is_charging_session_active());
        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Discharging\n").unwrap();
        sm2.handle_uevent_at(t0, bat_discharging, &sysfs, &hub);
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        // Transitioning back to Not charging cancels pending discharge rechecks
        sm2.handle_uevent_at(t0, bat_not_charging, &sysfs, &hub);
        assert!(sm2.is_charging_session_active());
        assert!(sm2.next_timeout(t0).is_none());

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn mtk_state_machine_sets_node_on_power_supply_and_unplug() {
        let (dir, sysfs) = make_temp_sysfs("mtk_sm");
        fs::write(&sysfs.pd_adapter_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Full").unwrap();

        let mut sm = MtkStateMachine::new();
        sm.sync_initial_charging(&sysfs);
        let t0 = Instant::now();
        sm.handle_uevent_at(
            t0,
            "SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Charging\0",
            &sysfs,
        );
        assert_eq!(sysfs.read_mtk_verified().unwrap(), "1");

        fs::write(&sysfs.pd_adapter_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Discharging").unwrap();
        sm.handle_uevent_at(
            t0,
            "SUBSYSTEM=power_supply\0POWER_SUPPLY_NAME=battery\0POWER_SUPPLY_STATUS=Discharging\0",
            &sysfs,
        );
        assert_eq!(sysfs.read_mtk_verified().unwrap(), "1");
        assert!(sm.next_timeout(t0).is_some());

        // Delayed reset recheck restores MTK node as well
        fs::write(&sysfs.pd_adapter_verified, "0").unwrap();
        sm.on_tick(t0 + DISCHARGE_RECHECK_DELAYS[0], &sysfs);
        assert_eq!(sysfs.read_mtk_verified().unwrap(), "1");
        sm.on_tick(t0 + DISCHARGE_RECHECK_DELAYS[1], &sysfs);
        assert!(sm.next_timeout(t0 + DISCHARGE_RECHECK_DELAYS[1]).is_none());

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn broadcast_forger_gates_scales_handles_missing_apdo_and_sends_exact_v170_burst() {
        let (dir, sysfs) = make_temp_sysfs("forger_burst");
        assert_eq!(BurstTimings::default().gate_timeout, Duration::from_secs(5));

        fs::write(&sysfs.real_type, "PD_PPS\n").unwrap();
        fs::write(&sysfs.pd_verified, "1\n").unwrap();
        fs::write(&sysfs.adapter_svid, "0000\n").unwrap();
        fs::write(&sysfs.usb_voltage_now, "15000000\n").unwrap();

        // Missing or zero or invalid apdo_max MUST return None (never fabricate 100W!)
        assert_eq!(compute_power_max(&sysfs), None);
        fs::write(&sysfs.apdo_max, "0\n").unwrap();
        assert_eq!(compute_power_max(&sysfs), None);
        fs::write(&sysfs.apdo_max, "invalid\n").unwrap();
        assert_eq!(compute_power_max(&sysfs), None);

        // Valid >= 90W scales to 100W; < 90W uses real value
        fs::write(&sysfs.apdo_max, "90\n").unwrap();
        assert!(should_forge(&sysfs));
        assert_eq!(compute_power_max(&sysfs), Some(100));

        // Flexible zero SVID forms ("0", "0x0000") also pass gate
        fs::write(&sysfs.adapter_svid, "0\n").unwrap();
        assert!(should_forge(&sysfs));
        fs::write(&sysfs.adapter_svid, "0x0000\n").unwrap();
        assert!(should_forge(&sysfs));
        fs::write(&sysfs.adapter_svid, "0000\n").unwrap();

        // < 90W charger shows real apdo_max
        fs::write(&sysfs.apdo_max, "65\n").unwrap();
        assert_eq!(compute_power_max(&sysfs), Some(65));

        // Original Xiaomi MIPPS charger (adapter_svid != 0000) is gated out
        fs::write(&sysfs.adapter_svid, "2717\n").unwrap();
        assert!(!should_forge(&sysfs));

        // Low voltage (<12V) charger is gated out
        fs::write(&sysfs.adapter_svid, "0000\n").unwrap();
        fs::write(&sysfs.usb_voltage_now, "9000000\n").unwrap();
        assert!(!should_forge(&sysfs));

        // Restore valid public PPS state and test full Condvar worker burst + fast shutdown
        fs::write(&sysfs.usb_voltage_now, "15000000\n").unwrap();
        fs::write(&sysfs.apdo_max, "95\n").unwrap();

        let hub = BroadcastHub::new();
        let sender = Arc::new(FakeSender::default());
        let timings = BurstTimings {
            gate_timeout: Duration::from_millis(200),
            gate_poll: Duration::from_millis(5),
            after_quick1: Duration::from_millis(5),
            after_soc_decimal: Duration::from_millis(5),
            retry1_delay: Duration::from_millis(5),
            retry2_delay: Duration::from_millis(5),
        };
        let handle = spawn_broadcast_forger_worker(
            Arc::clone(&hub),
            Arc::new(sysfs),
            sender.clone(),
            timings,
        )
        .unwrap();

        hub.start_session();
        let deadline = Instant::now() + Duration::from_secs(2);
        while sender.events.lock().unwrap().len() < 5 && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(5));
        }

        let shutdown_start = Instant::now();
        hub.shutdown();
        handle.join().unwrap();
        assert!(
            shutdown_start.elapsed() < Duration::from_millis(50),
            "broadcast-forger shutdown took too long: {:?}",
            shutdown_start.elapsed()
        );

        let recorded = sender.events.lock().unwrap().clone();
        assert_eq!(
            recorded,
            vec![
                SentEvent::QuickCharge {
                    kind: "1".to_string(),
                    power_max: 100
                },
                SentEvent::SocDecimal {
                    decimal: 0,
                    rate: 0
                },
                SentEvent::QuickCharge {
                    kind: "4".to_string(),
                    power_max: 100
                },
                SentEvent::QuickCharge {
                    kind: "4".to_string(),
                    power_max: 100
                },
                SentEvent::QuickCharge {
                    kind: "4".to_string(),
                    power_max: 100
                },
            ]
        );

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn broadcast_forger_skips_burst_when_apdo_max_unreadable() {
        let (dir, sysfs) = make_temp_sysfs("forger_no_apdo");
        fs::write(&sysfs.real_type, "PD_PPS").unwrap();
        fs::write(&sysfs.pd_verified, "1").unwrap();
        fs::write(&sysfs.adapter_svid, "0000").unwrap();
        fs::write(&sysfs.usb_voltage_now, "15000000").unwrap();
        // apdo_max intentionally missing!

        let hub = BroadcastHub::new();
        let sender = Arc::new(FakeSender::default());
        let timings = BurstTimings {
            gate_timeout: Duration::from_millis(40),
            gate_poll: Duration::from_millis(10),
            after_quick1: Duration::from_millis(5),
            after_soc_decimal: Duration::from_millis(5),
            retry1_delay: Duration::from_millis(5),
            retry2_delay: Duration::from_millis(5),
        };
        let handle = spawn_broadcast_forger_worker(
            Arc::clone(&hub),
            Arc::new(sysfs),
            sender.clone(),
            timings,
        )
        .unwrap();

        hub.start_session();
        std::thread::sleep(Duration::from_millis(80));
        hub.shutdown();
        handle.join().unwrap();

        assert!(
            sender.events.lock().unwrap().is_empty(),
            "must never fabricate 100W when apdo_max is unreadable"
        );

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn broadcast_forger_cancels_mid_burst_immediately_on_shutdown() {
        let (dir, sysfs) = make_temp_sysfs("forger_cancel");
        // Gate never opens (voltage too low), so worker waits inside gate_timeout (10s)
        fs::write(&sysfs.real_type, "PD_PPS").unwrap();
        fs::write(&sysfs.pd_verified, "1").unwrap();
        fs::write(&sysfs.adapter_svid, "0000").unwrap();
        fs::write(&sysfs.usb_voltage_now, "5000000").unwrap();
        fs::write(&sysfs.apdo_max, "90").unwrap();

        let hub = BroadcastHub::new();
        let sender = Arc::new(FakeSender::default());
        let timings = BurstTimings {
            gate_timeout: Duration::from_secs(10),
            gate_poll: Duration::from_secs(5),
            ..BurstTimings::default()
        };
        let handle = spawn_broadcast_forger_worker(
            Arc::clone(&hub),
            Arc::new(sysfs),
            sender.clone(),
            timings,
        )
        .unwrap();

        hub.start_session();
        std::thread::sleep(Duration::from_millis(15));

        let t0 = Instant::now();
        hub.shutdown();
        handle.join().unwrap();
        assert!(
            t0.elapsed() < Duration::from_millis(50),
            "mid-burst cancel took too long: {:?}",
            t0.elapsed()
        );
        assert!(sender.events.lock().unwrap().is_empty());

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn sysfs_node_detection_enable_safe_and_initial_charging_sync() {
        let (dir, sysfs) = make_temp_sysfs("init_sync");
        assert!(!sysfs.has_any_supported_node());

        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.pd_adapter_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Charging\n").unwrap();
        fs::write(&sysfs.adapter_svid, "0000\n").unwrap();
        assert!(sysfs.has_any_supported_node());

        sysfs.enable_safe_at_startup();
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");
        assert_eq!(sysfs.read_mtk_verified().unwrap(), "1");

        let hub = BroadcastHub::new();
        let mut sm = QcomStateMachine::new();
        sm.sync_initial_charging(&sysfs, &hub);
        assert!(sm.is_charging_session_active());

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn qcom_state_machine_resync_handles_enobufs_recovery() {
        let (dir, sysfs) = make_temp_sysfs("qcom_resync");
        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.adapter_svid, "0000").unwrap();
        fs::write(&sysfs.battery_status, "Charging").unwrap();

        let hub = BroadcastHub::new();
        let mut sm = QcomStateMachine::new();
        let t0 = Instant::now();

        // Resync while Charging with 3rd-party PPS -> starts session and restores pd_verifed=1
        sm.on_resync(t0, &sysfs, &hub);
        assert!(sm.is_charging_session_active());
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");

        // Resync after missed unplug while Discharging -> stops session, restores pd_verifed=1, schedules rechecks
        fs::write(&sysfs.pd_verified, "0").unwrap();
        fs::write(&sysfs.battery_status, "Discharging").unwrap();
        sm.on_resync(t0, &sysfs, &hub);
        assert!(!sm.is_charging_session_active());
        assert_eq!(sysfs.read_qcom_verified().unwrap(), "1");
        assert!(sm.next_timeout(t0).is_some());

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn broadcast_forger_aborts_mid_burst_when_adapter_switches_to_xiaomi_mipps() {
        let (dir, sysfs) = make_temp_sysfs("forger_mipps_abort");
        fs::write(&sysfs.real_type, "PD_PPS").unwrap();
        fs::write(&sysfs.pd_verified, "1").unwrap();
        fs::write(&sysfs.adapter_svid, "0000").unwrap();
        fs::write(&sysfs.usb_voltage_now, "15000000").unwrap();
        fs::write(&sysfs.apdo_max, "90").unwrap();

        // Custom sender that flips adapter_svid to 2717 (Xiaomi MIPPS) right after QUICK=1
        struct FlipToMippsSender {
            svid_path: PathBuf,
            events: Mutex<Vec<SentEvent>>,
        }
        impl BroadcastSender for FlipToMippsSender {
            fn send_quick_charge(&self, kind: &str, power_max: u32) {
                self.events.lock().unwrap().push(SentEvent::QuickCharge {
                    kind: kind.to_string(),
                    power_max,
                });
                let _ = fs::write(&self.svid_path, "2717");
            }
            fn send_soc_decimal(&self, decimal: u32, rate: u32) {
                self.events.lock().unwrap().push(SentEvent::SocDecimal { decimal, rate });
            }
        }

        let hub = BroadcastHub::new();
        let sender = Arc::new(FlipToMippsSender {
            svid_path: sysfs.adapter_svid.clone(),
            events: Mutex::new(Vec::new()),
        });
        let timings = BurstTimings {
            gate_timeout: Duration::from_millis(200),
            gate_poll: Duration::from_millis(5),
            after_quick1: Duration::from_millis(10),
            after_soc_decimal: Duration::from_millis(10),
            retry1_delay: Duration::from_millis(10),
            retry2_delay: Duration::from_millis(10),
        };
        let handle = spawn_broadcast_forger_worker(
            Arc::clone(&hub),
            Arc::new(sysfs),
            sender.clone(),
            timings,
        )
        .unwrap();

        hub.start_session();
        std::thread::sleep(Duration::from_millis(60));
        hub.shutdown();
        handle.join().unwrap();

        let recorded = sender.events.lock().unwrap().clone();
        assert_eq!(
            recorded,
            vec![SentEvent::QuickCharge {
                kind: "1".to_string(),
                power_max: 100
            }]
        );

        let _ = fs::remove_dir_all(dir);
    }

    #[cfg(unix)]
    #[test]
    fn instance_guard_flock_conflict_symlink_rejection_and_pid_cleanup() {
        use std::os::unix::fs::symlink;
        use crate::lock::{InstanceGuard, LockError};

        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "xapps_freepps_lock_{}_{nanos}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        let lock_path = dir.join("freepps.lock");
        let pid_path = dir.join("freepps.pid");

        // Acquire first guard; second acquire must return AlreadyRunning
        let guard = InstanceGuard::acquire(&lock_path, &pid_path).unwrap();
        assert_eq!(
            fs::read_to_string(&pid_path).unwrap().trim(),
            std::process::id().to_string()
        );
        assert!(matches!(
            InstanceGuard::acquire(&lock_path, &pid_path),
            Err(LockError::AlreadyRunning)
        ));

        // Dropping guard removes our PID file
        drop(guard);
        assert!(!pid_path.exists());

        // Symlink at lock path or pid path must be rejected
        let target = dir.join("target");
        fs::write(&target, "x").unwrap();
        let sym_lock = dir.join("sym.lock");
        symlink(&target, &sym_lock).unwrap();
        assert!(matches!(
            InstanceGuard::acquire(&sym_lock, &pid_path),
            Err(LockError::SymlinkRejected(_))
        ));

        let sym_pid = dir.join("sym.pid");
        symlink(&target, &sym_pid).unwrap();
        assert!(matches!(
            InstanceGuard::acquire(&lock_path, &sym_pid),
            Err(LockError::SymlinkRejected(_))
        ));

        // Foreign PID in pid_path is preserved on Drop (not deleted)
        let guard2 = InstanceGuard::acquire(&lock_path, &pid_path).unwrap();
        fs::write(&pid_path, "999999\n").unwrap();
        drop(guard2);
        assert_eq!(fs::read_to_string(&pid_path).unwrap().trim(), "999999");

        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn broadcast_args_target_only_systemui_and_preserve_upstream_extras() {
        let qc = build_quick_charge_full_args("4", 100);
        assert_eq!(
            qc,
            vec![
                "broadcast",
                "-p",
                "com.android.systemui",
                "-a",
                "miui.intent.action.ACTION_QUICK_CHARGE_TYPE",
                "--ei",
                "miui.intent.extra.quick_charge_type",
                "4",
                "--ei",
                "miui.intent.extra.POWER_MAX",
                "100",
                "--ei",
                "miui.intent.extra.CAR_CHARGE",
                "0",
            ]
        );
        let soc = build_soc_decimal_args(0, 0);
        assert_eq!(
            soc,
            vec![
                "broadcast",
                "-p",
                "com.android.systemui",
                "-a",
                "miui.intent.action.ACTION_SOC_DECIMAL",
                "--ei",
                "miui.intent.extra.soc_decimal",
                "0",
                "--ei",
                "miui.intent.extra.soc_decimal_rate",
                "0",
            ]
        );
    }
}

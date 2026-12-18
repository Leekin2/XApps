// Derived from Seyud/FreePPS v1.7.0 (GPL-3.0-or-later) for XApps.
// Improved over upstream: replaces the 100ms busy-sleep loop with Condvar wait (0 idle wakeups)
// and wakes immediately on unplug or SIGTERM mid-burst.

use std::io;
#[cfg(unix)]
use std::process::{Command, Stdio};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crate::constants::{
    ACTION_QUICK_CHARGE_TYPE, ACTION_SOC_DECIMAL, BROADCAST_TARGET_PKG, EXTRA_CAR_CHARGE,
    EXTRA_POWER_MAX, EXTRA_QUICK_CHARGE_TYPE, EXTRA_SOC_DECIMAL, EXTRA_SOC_DECIMAL_RATE,
    FULL_POWER_APDO_MAX, FULL_POWER_DISPLAY_W, MIN_HIGH_POWER_VOLTAGE_UV, SOC_DECIMAL,
    SOC_DECIMAL_RATE,
};
#[cfg(unix)]
use crate::constants::AM_BIN;
use crate::sysfs::SysfsPaths;

#[cfg(unix)]
const AM_COMMAND_TIMEOUT: Duration = Duration::from_secs(2);
#[cfg(unix)]
const AM_POLL_STEP: Duration = Duration::from_millis(25);

#[derive(Debug, Clone, Copy)]
pub struct BurstTimings {
    pub gate_timeout: Duration,
    pub gate_poll: Duration,
    pub after_quick1: Duration,
    pub after_soc_decimal: Duration,
    pub retry1_delay: Duration,
    pub retry2_delay: Duration,
}

impl Default for BurstTimings {
    fn default() -> Self {
        Self {
            gate_timeout: Duration::from_secs(5),
            gate_poll: Duration::from_millis(50),
            after_quick1: Duration::from_millis(100),
            after_soc_decimal: Duration::from_millis(100),
            retry1_delay: Duration::from_millis(250),
            retry2_delay: Duration::from_millis(400),
        }
    }
}

pub trait BroadcastSender: Send + Sync + 'static {
    fn send_quick_charge(&self, quick_charge_type: &str, power_max: u32);
    fn send_soc_decimal(&self, soc_decimal: u32, soc_decimal_rate: u32);
}

pub fn build_quick_charge_args(quick_charge_type: &str, power_max: u32) -> [String; 12] {
    [
        "broadcast".to_string(),
        "-p".to_string(),
        BROADCAST_TARGET_PKG.to_string(),
        "-a".to_string(),
        ACTION_QUICK_CHARGE_TYPE.to_string(),
        "--ei".to_string(),
        EXTRA_QUICK_CHARGE_TYPE.to_string(),
        quick_charge_type.to_string(),
        "--ei".to_string(),
        EXTRA_POWER_MAX.to_string(),
        power_max.to_string(),
        "--ei".to_string(),
    ]
}

pub fn build_quick_charge_full_args(quick_charge_type: &str, power_max: u32) -> Vec<String> {
    let mut args = build_quick_charge_args(quick_charge_type, power_max).to_vec();
    args.push(EXTRA_CAR_CHARGE.to_string());
    args.push("0".to_string());
    args
}

pub fn build_soc_decimal_args(soc_decimal: u32, soc_decimal_rate: u32) -> Vec<String> {
    vec![
        "broadcast".to_string(),
        "-p".to_string(),
        BROADCAST_TARGET_PKG.to_string(),
        "-a".to_string(),
        ACTION_SOC_DECIMAL.to_string(),
        "--ei".to_string(),
        EXTRA_SOC_DECIMAL.to_string(),
        soc_decimal.to_string(),
        "--ei".to_string(),
        EXTRA_SOC_DECIMAL_RATE.to_string(),
        soc_decimal_rate.to_string(),
    ]
}

/// Production sender: delivers broadcasts strictly to com.android.systemui (`-p`)
/// so PowerCenter (com.miui.securitycenter) does not emit false fast-charge alerts.
/// Guards every `/system/bin/am` invocation with a shutdown-aware timeout so AMS stalls
/// never hang daemon shutdown or leave orphan root `am` processes.
#[cfg(unix)]
pub struct AmBroadcastSender {
    hub: Arc<BroadcastHub>,
    timeout: Duration,
}

#[cfg(unix)]
impl AmBroadcastSender {
    pub fn new(hub: Arc<BroadcastHub>) -> Self {
        Self {
            hub,
            timeout: AM_COMMAND_TIMEOUT,
        }
    }

    fn run_am(&self, args: &[String], label: &str) {
        if self.hub.is_shutdown() {
            return;
        }
        let mut child = match Command::new(AM_BIN)
            .args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
        {
            Ok(c) => c,
            Err(e) => {
                crate::log_warn!("broadcast-forger: failed executing am broadcast({label}): {e}");
                return;
            }
        };

        let deadline = Instant::now() + self.timeout;
        loop {
            match child.try_wait() {
                Ok(Some(st)) => {
                    if !st.success() {
                        crate::log_warn!(
                            "broadcast-forger: am broadcast({label}) exited with {st}"
                        );
                    }
                    return;
                }
                Ok(None) => {
                    let now = Instant::now();
                    if self.hub.is_shutdown() || now >= deadline {
                        let reason = if self.hub.is_shutdown() {
                            "shutdown"
                        } else {
                            "timeout"
                        };
                        let _ = child.kill();
                        let _ = child.wait();
                        crate::log_warn!(
                            "broadcast-forger: terminated am broadcast({label}) due to {reason}"
                        );
                        return;
                    }
                    let step = AM_POLL_STEP.min(deadline - now);
                    if self.hub.wait_shutdown(step) {
                        let _ = child.kill();
                        let _ = child.wait();
                        crate::log_warn!(
                            "broadcast-forger: terminated am broadcast({label}) due to shutdown"
                        );
                        return;
                    }
                }
                Err(e) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    crate::log_warn!("broadcast-forger: wait error on am broadcast({label}): {e}");
                    return;
                }
            }
        }
    }
}

#[cfg(unix)]
impl BroadcastSender for AmBroadcastSender {
    fn send_quick_charge(&self, quick_charge_type: &str, power_max: u32) {
        crate::log_info!(
            "broadcast-forger: quick_charge_type={} POWER_MAX={}W",
            quick_charge_type,
            power_max
        );
        let args = build_quick_charge_full_args(quick_charge_type, power_max);
        self.run_am(&args, &format!("quick_charge_type={quick_charge_type}"));
    }

    fn send_soc_decimal(&self, soc_decimal: u32, soc_decimal_rate: u32) {
        let args = build_soc_decimal_args(soc_decimal, soc_decimal_rate);
        self.run_am(&args, "ACTION_SOC_DECIMAL");
    }
}

#[derive(Debug, Default)]
struct ForgerState {
    generation: u32,
    active: bool,
    shutdown: bool,
}

#[derive(Debug, Default)]
pub struct BroadcastHub {
    state: Mutex<ForgerState>,
    cvar: Condvar,
}

impl BroadcastHub {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub fn start_session(&self) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if !st.active && !st.shutdown {
            st.active = true;
            st.generation = st.generation.wrapping_add(1);
            self.cvar.notify_all();
        }
    }

    pub fn stop_session(&self) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if st.active {
            st.active = false;
            self.cvar.notify_all();
        }
    }

    pub fn shutdown(&self) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.shutdown = true;
        st.active = false;
        self.cvar.notify_all();
    }

    #[cfg_attr(not(unix), allow(dead_code))]
    pub fn is_shutdown(&self) -> bool {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .shutdown
    }

    /// Waits up to `duration` for shutdown. Returns `true` if shutdown was triggered.
    #[cfg_attr(not(unix), allow(dead_code))]
    pub fn wait_shutdown(&self, duration: Duration) -> bool {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if st.shutdown {
            return true;
        }
        if duration.is_zero() {
            return false;
        }
        let deadline = Instant::now() + duration;
        loop {
            if st.shutdown {
                return true;
            }
            let now = Instant::now();
            if now >= deadline {
                return false;
            }
            let (next_st, timeout_res) = self
                .cvar
                .wait_timeout(st, deadline - now)
                .unwrap_or_else(|e| e.into_inner());
            st = next_st;
            if st.shutdown {
                return true;
            }
            if timeout_res.timed_out() {
                return false;
            }
        }
    }

    /// Sleeps up to `duration`, waking immediately if shutdown, session stop, or a newer session occurs.
    /// Returns `true` if the session is still active with `expected_gen`, `false` if cancelled.
    fn wait_cancellable(&self, expected_gen: u32, duration: Duration) -> bool {
        if duration.is_zero() {
            let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            return !st.shutdown && st.active && st.generation == expected_gen;
        }
        let deadline = Instant::now() + duration;
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if st.shutdown || !st.active || st.generation != expected_gen {
                return false;
            }
            let now = Instant::now();
            if now >= deadline {
                return true;
            }
            let remaining = deadline - now;
            let (next_st, timeout_res) = self
                .cvar
                .wait_timeout(st, remaining)
                .unwrap_or_else(|e| e.into_inner());
            st = next_st;
            if timeout_res.timed_out() {
                return !st.shutdown && st.active && st.generation == expected_gen;
            }
        }
    }
}

pub fn should_forge(sysfs: &SysfsPaths) -> bool {
    let real_type = SysfsPaths::read_trimmed(&sysfs.real_type).unwrap_or_default();
    let pd_verifed = SysfsPaths::read_trimmed(&sysfs.pd_verified).unwrap_or_default();
    let adapter_svid = SysfsPaths::read_trimmed(&sysfs.adapter_svid).unwrap_or_default();
    let voltage_uv: u64 = SysfsPaths::read_trimmed(&sysfs.usb_voltage_now)
        .unwrap_or_default()
        .parse()
        .unwrap_or(0);

    real_type == "PD_PPS"
        && pd_verifed == "1"
        && SysfsPaths::is_zero_svid(&adapter_svid)
        && voltage_uv >= MIN_HIGH_POWER_VOLTAGE_UV
}

/// Computes display wattage from `apdo_max`.
/// Returns `None` when `apdo_max` is unreadable, non-numeric, or `0` so the daemon never
/// fabricates a bogus `100W` or `0W` broadcast.
pub fn compute_power_max(sysfs: &SysfsPaths) -> Option<u32> {
    let apdo_max = SysfsPaths::read_trimmed(&sysfs.apdo_max).ok()?;
    let v = apdo_max.parse::<u32>().ok()?;
    if v == 0 {
        return None;
    }
    if v >= FULL_POWER_APDO_MAX {
        Some(FULL_POWER_DISPLAY_W)
    } else {
        Some(v)
    }
}

/// Runs the exact v1.7.0 burst sequence:
/// QUICK=1 -> SOC_DECIMAL -> QUICK=4 -> QUICK=4 (+250ms) -> QUICK=4 (+400ms).
pub fn run_burst(
    hub: &BroadcastHub,
    expected_gen: u32,
    sysfs: &SysfsPaths,
    sender: &dyn BroadcastSender,
    timings: BurstTimings,
) {
    let deadline = Instant::now() + timings.gate_timeout;
    let mut power_max: u32 = loop {
        if should_forge(sysfs)
            && let Some(w) = compute_power_max(sysfs)
        {
            break w;
        }
        let now = Instant::now();
        if now >= deadline {
            return;
        }
        let step = timings.gate_poll.min(deadline - now);
        if !hub.wait_cancellable(expected_gen, step) {
            return;
        }
    };

    if !hub.wait_cancellable(expected_gen, Duration::ZERO) || !should_forge(sysfs) {
        return;
    }

    // 1) Establish fast-charge state (chargeSpeed >= 1).
    sender.send_quick_charge("1", power_max);
    if !hub.wait_cancellable(expected_gen, timings.after_quick1) || !should_forge(sysfs) {
        return;
    }

    // 2) Unlock SystemUI receivedDecimal=true for Super Island wattage display.
    sender.send_soc_decimal(SOC_DECIMAL, SOC_DECIMAL_RATE);
    if !hub.wait_cancellable(expected_gen, timings.after_soc_decimal) || !should_forge(sysfs) {
        return;
    }

    if let Some(updated) = compute_power_max(sysfs) {
        power_max = updated;
    }

    // 3) Upgrade chargeSpeed=3 -> direct 100W MAX / apdo_max gold animation & Super Island.
    sender.send_quick_charge("4", power_max);

    // 4-5) Follow-up confirmations against kernel quick_charge_type=1 race during handshake.
    if !hub.wait_cancellable(expected_gen, timings.retry1_delay) || !should_forge(sysfs) {
        return;
    }
    if let Some(updated) = compute_power_max(sysfs) {
        power_max = updated;
    }
    sender.send_quick_charge("4", power_max);

    if !hub.wait_cancellable(expected_gen, timings.retry2_delay) || !should_forge(sysfs) {
        return;
    }
    if let Some(updated) = compute_power_max(sysfs) {
        power_max = updated;
    }
    sender.send_quick_charge("4", power_max);
}

pub fn spawn_broadcast_forger_worker(
    hub: Arc<BroadcastHub>,
    sysfs: Arc<SysfsPaths>,
    sender: Arc<dyn BroadcastSender>,
    timings: BurstTimings,
) -> io::Result<thread::JoinHandle<()>> {
    thread::Builder::new()
        .name("broadcast-forger".to_string())
        .spawn(move || {
            crate::log_info!("broadcast-forger thread started (condvar zero-wakeup)");
            let mut handled_gen: Option<u32> = None;

            loop {
                let target_gen = {
                    let mut st = hub.state.lock().unwrap_or_else(|e| e.into_inner());
                    loop {
                        if st.shutdown {
                            crate::log_info!("broadcast-forger thread exiting");
                            return;
                        }
                        if !st.active {
                            handled_gen = None;
                        } else if handled_gen != Some(st.generation) {
                            let g = st.generation;
                            handled_gen = Some(g);
                            break g;
                        }
                        st = hub.cvar.wait(st).unwrap_or_else(|e| e.into_inner());
                    }
                };

                run_burst(&hub, target_gen, &sysfs, sender.as_ref(), timings);
            }
        })
}

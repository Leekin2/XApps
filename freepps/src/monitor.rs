// Derived from Seyud/FreePPS v1.7.0 (GPL-3.0-or-later) for XApps.
// Pure uevent state machines (testable on all hosts) + Unix netlink/epoll worker threads.

use std::time::{Duration, Instant};

use crate::broadcast_forger::BroadcastHub;
use crate::sysfs::{
    SysfsPaths, is_pd_or_usb_uevent, is_power_supply_uevent, parse_power_supply_status,
};

pub const DISCHARGE_RECHECK_DELAYS: [Duration; 2] = [
    Duration::from_millis(150),
    Duration::from_millis(600),
];

fn is_connected_battery_status(status: &str) -> bool {
    matches!(status, "Charging" | "Full" | "Not charging")
}

/// Qualcomm MIPPS-safe PD verification state machine.
///
/// - Tracks connected sessions across `Charging`, `Full`, and `Not charging` so cable unplug
///   always re-primes `pd_verifed=1` even from 80% limit or 100% full state.
/// - Preserves original Xiaomi MIPPS (`adapter_svid == "2717"`) handshakes by never writing
///   `pd_verifed=1` during active MIPPS sessions.
/// - Re-primes `pd_verifed=1` on third-party PPS/GaN (`adapter_svid != "2717"`) `Charging` /
///   `typec` / `usb_pd` uevents if PD hard reset / renegotiation dropped it to `"0"`.
/// - Schedules delayed re-verification (150ms & 600ms) after `Discharging` to catch Qualcomm
///   `pmic_glink` asynchronous detach resets without idle polling.
#[derive(Debug, Default)]
pub struct QcomStateMachine {
    plugged_in: bool,
    forger_started: bool,
    pending_rechecks: [Option<Instant>; 2],
}

impl QcomStateMachine {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn sync_initial_charging(&mut self, sysfs: &SysfsPaths, hub: &BroadcastHub) {
        let status = sysfs.read_battery_status();
        if status == "Charging" {
            self.plugged_in = true;
            self.forger_started = true;
            hub.start_session();
            crate::log_info!("[qcom] already charging at startup; triggered broadcast-forger");
        } else if is_connected_battery_status(&status) {
            self.plugged_in = true;
            self.forger_started = false;
            crate::log_info!(
                "[qcom] connected at startup ({}); tracking unplug session",
                status
            );
        }
    }

    fn prime_if_zero(sysfs: &SysfsPaths, reason: &str) {
        match sysfs.read_qcom_verified() {
            Ok(cur) if cur == "0" => {
                if let Err(e) = sysfs.set_qcom_verified(true) {
                    crate::log_warn!("[qcom] failed setting pd_verifed=1 ({reason}): {e}");
                }
            }
            Ok(_) => {}
            Err(e) => crate::log_warn!("[qcom] failed reading pd_verifed ({reason}): {e}"),
        }
    }

    fn schedule_discharge_rechecks(&mut self, now: Instant) {
        self.pending_rechecks = [
            Some(now + DISCHARGE_RECHECK_DELAYS[0]),
            Some(now + DISCHARGE_RECHECK_DELAYS[1]),
        ];
    }

    fn clear_rechecks(&mut self) {
        self.pending_rechecks = [None, None];
    }

    fn has_pending_rechecks(&self) -> bool {
        self.pending_rechecks.iter().any(Option::is_some)
    }

    #[cfg_attr(not(test), allow(dead_code))]
    pub fn handle_uevent(&mut self, uevent_data: &str, sysfs: &SysfsPaths, hub: &BroadcastHub) {
        self.handle_uevent_at(Instant::now(), uevent_data, sysfs, hub);
    }

    pub fn handle_uevent_at(
        &mut self,
        now: Instant,
        uevent_data: &str,
        sysfs: &SysfsPaths,
        hub: &BroadcastHub,
    ) {
        if let Some(status) = parse_power_supply_status(uevent_data) {
            if status == "Discharging" {
                if self.plugged_in {
                    self.plugged_in = false;
                    self.forger_started = false;
                    hub.stop_session();
                    crate::log_info!(
                        "[qcom] connected -> Discharging; priming pd_verifed=1 and scheduling rechecks"
                    );
                    Self::prime_if_zero(sysfs, "unplug");
                    self.schedule_discharge_rechecks(now);
                } else if self.has_pending_rechecks() {
                    Self::prime_if_zero(sysfs, "discharge-followup");
                }
            } else if status == "Charging" {
                self.clear_rechecks();
                self.plugged_in = true;
                if !self.forger_started {
                    self.forger_started = true;
                    hub.start_session();
                    crate::log_info!("[qcom] charging session started");
                }
                if !sysfs.is_xiaomi_mipps_adapter() {
                    Self::prime_if_zero(sysfs, "charging-non-mipps");
                }
            } else if is_connected_battery_status(status) {
                self.clear_rechecks();
                self.plugged_in = true;
                crate::log_info!("[qcom] connected status ({status}) tracked");
            }
            return;
        }

        if is_pd_or_usb_uevent(uevent_data) {
            if !sysfs.is_xiaomi_mipps_adapter() {
                Self::prime_if_zero(sysfs, "pd-typec-uevent");
            }
            if self.plugged_in
                && !self.forger_started
                && sysfs.read_battery_status() == "Charging"
            {
                self.forger_started = true;
                hub.start_session();
            }
        }
    }

    pub fn on_tick(&mut self, now: Instant, sysfs: &SysfsPaths) {
        let mut fired = false;
        for slot in &mut self.pending_rechecks {
            if let Some(deadline) = *slot
                && now >= deadline
            {
                *slot = None;
                fired = true;
            }
        }
        if fired && !self.plugged_in && sysfs.read_battery_status() == "Discharging" {
            Self::prime_if_zero(sysfs, "discharge-delayed-recheck");
        }
    }

    #[cfg_attr(not(unix), allow(dead_code))]
    pub fn on_resync(&mut self, now: Instant, sysfs: &SysfsPaths, hub: &BroadcastHub) {
        let status = sysfs.read_battery_status();
        if status == "Discharging" {
            if self.plugged_in {
                self.plugged_in = false;
                self.forger_started = false;
                hub.stop_session();
                Self::prime_if_zero(sysfs, "resync-unplug");
                self.schedule_discharge_rechecks(now);
            } else {
                Self::prime_if_zero(sysfs, "resync-idle");
            }
        } else if status == "Charging" {
            self.clear_rechecks();
            self.plugged_in = true;
            if !self.forger_started {
                self.forger_started = true;
                hub.start_session();
            }
            if !sysfs.is_xiaomi_mipps_adapter() {
                Self::prime_if_zero(sysfs, "resync-charging");
            }
        } else if is_connected_battery_status(&status) {
            self.clear_rechecks();
            self.plugged_in = true;
        }
    }

    pub fn next_timeout(&self, now: Instant) -> Option<Duration> {
        self.pending_rechecks
            .iter()
            .filter_map(|slot| *slot)
            .map(|deadline| deadline.saturating_duration_since(now))
            .min()
    }

    #[cfg(test)]
    pub fn is_charging_session_active(&self) -> bool {
        self.plugged_in
    }
}

/// MediaTek PD adapter verification state machine (matches upstream v1.7.0 + delayed unplug recheck).
#[derive(Debug, Default)]
pub struct MtkStateMachine {
    plugged_in: bool,
    pending_rechecks: [Option<Instant>; 2],
}

impl MtkStateMachine {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn sync_initial_charging(&mut self, sysfs: &SysfsPaths) {
        let status = sysfs.read_battery_status();
        if is_connected_battery_status(&status) {
            self.plugged_in = true;
        }
    }

    fn prime_if_zero(sysfs: &SysfsPaths, reason: &str) {
        match sysfs.read_mtk_verified() {
            Ok(cur) if cur == "0" => {
                if let Err(e) = sysfs.set_mtk_verified(true) {
                    crate::log_warn!("[mtk] failed setting usbpd_verifed=1 ({reason}): {e}");
                }
            }
            Ok(_) => {}
            Err(e) => crate::log_warn!("[mtk] failed reading usbpd_verifed ({reason}): {e}"),
        }
    }

    #[allow(dead_code)]
    pub fn handle_uevent(&mut self, uevent_data: &str, sysfs: &SysfsPaths) {
        self.handle_uevent_at(Instant::now(), uevent_data, sysfs);
    }

    pub fn handle_uevent_at(&mut self, now: Instant, uevent_data: &str, sysfs: &SysfsPaths) {
        let mut should_set_node = is_power_supply_uevent(uevent_data);

        if let Some(status) = parse_power_supply_status(uevent_data) {
            if status == "Discharging" {
                if self.plugged_in {
                    self.plugged_in = false;
                    should_set_node = true;
                    self.pending_rechecks = [
                        Some(now + DISCHARGE_RECHECK_DELAYS[0]),
                        Some(now + DISCHARGE_RECHECK_DELAYS[1]),
                    ];
                    crate::log_info!("[mtk] connected -> Discharging");
                }
            } else if is_connected_battery_status(status) {
                self.pending_rechecks = [None, None];
                self.plugged_in = true;
            }
        }

        if should_set_node {
            Self::prime_if_zero(sysfs, "uevent");
        }
    }

    pub fn on_tick(&mut self, now: Instant, sysfs: &SysfsPaths) {
        let mut fired = false;
        for slot in &mut self.pending_rechecks {
            if let Some(deadline) = *slot
                && now >= deadline
            {
                *slot = None;
                fired = true;
            }
        }
        if fired && !self.plugged_in && sysfs.read_battery_status() == "Discharging" {
            Self::prime_if_zero(sysfs, "discharge-delayed-recheck");
        }
    }

    #[cfg_attr(not(unix), allow(dead_code))]
    pub fn on_resync(&mut self, now: Instant, sysfs: &SysfsPaths) {
        let status = sysfs.read_battery_status();
        if status == "Discharging" {
            if self.plugged_in {
                self.plugged_in = false;
                self.pending_rechecks = [
                    Some(now + DISCHARGE_RECHECK_DELAYS[0]),
                    Some(now + DISCHARGE_RECHECK_DELAYS[1]),
                ];
            }
            Self::prime_if_zero(sysfs, "resync-idle");
        } else if is_connected_battery_status(&status) {
            self.pending_rechecks = [None, None];
            self.plugged_in = true;
            Self::prime_if_zero(sysfs, "resync-connected");
        }
    }

    pub fn next_timeout(&self, now: Instant) -> Option<Duration> {
        self.pending_rechecks
            .iter()
            .filter_map(|slot| *slot)
            .map(|deadline| deadline.saturating_duration_since(now))
            .min()
    }
}

#[cfg(unix)]
mod unix_workers {
    use super::*;
    use std::io;
    use std::mem;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::thread;
    use std::time::{Duration, Instant};

    use crate::signal::ShutdownSignal;

    const TOKEN_UEVENT: u64 = 1;
    const TOKEN_SHUTDOWN: u64 = 2;
    const UEVENT_RCVBUF_BYTES: libc::c_int = 256 * 1024;
    const UEVENT_BUF_LEN: usize = 8192;

    pub struct UeventEpoll {
        epoll_fd: libc::c_int,
        uevent_sock: libc::c_int,
    }

    impl UeventEpoll {
        pub fn new(shutdown_efd: libc::c_int) -> io::Result<Self> {
            let epoll_fd = unsafe { libc::epoll_create1(libc::EPOLL_CLOEXEC) };
            if epoll_fd == -1 {
                return Err(io::Error::last_os_error());
            }

            let uevent_sock = unsafe {
                libc::socket(
                    libc::PF_NETLINK,
                    libc::SOCK_DGRAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
                    libc::NETLINK_KOBJECT_UEVENT,
                )
            };
            if uevent_sock == -1 {
                let err = io::Error::last_os_error();
                unsafe { libc::close(epoll_fd) };
                return Err(err);
            }

            // Enlarge netlink receive buffer to prevent ENOBUFS drops during boot/charging storms.
            let rcvbuf = UEVENT_RCVBUF_BYTES;
            let force_rc = unsafe {
                libc::setsockopt(
                    uevent_sock,
                    libc::SOL_SOCKET,
                    libc::SO_RCVBUFFORCE,
                    &rcvbuf as *const libc::c_int as *const libc::c_void,
                    mem::size_of::<libc::c_int>() as libc::socklen_t,
                )
            };
            if force_rc == -1 {
                let _ = unsafe {
                    libc::setsockopt(
                        uevent_sock,
                        libc::SOL_SOCKET,
                        libc::SO_RCVBUF,
                        &rcvbuf as *const libc::c_int as *const libc::c_void,
                        mem::size_of::<libc::c_int>() as libc::socklen_t,
                    )
                };
            }

            let mut sa: libc::sockaddr_nl = unsafe { mem::zeroed() };
            sa.nl_family = libc::AF_NETLINK as u16;
            sa.nl_groups = 0x1;
            sa.nl_pid = 0;

            let bind_rc = unsafe {
                libc::bind(
                    uevent_sock,
                    &sa as *const libc::sockaddr_nl as *const libc::sockaddr,
                    mem::size_of::<libc::sockaddr_nl>() as libc::socklen_t,
                )
            };
            if bind_rc == -1 {
                let err = io::Error::last_os_error();
                unsafe {
                    libc::close(uevent_sock);
                    libc::close(epoll_fd);
                }
                return Err(err);
            }

            let mut ev_uevent = libc::epoll_event {
                events: libc::EPOLLIN as u32,
                u64: TOKEN_UEVENT,
            };
            if unsafe {
                libc::epoll_ctl(epoll_fd, libc::EPOLL_CTL_ADD, uevent_sock, &mut ev_uevent)
            } == -1
            {
                let err = io::Error::last_os_error();
                unsafe {
                    libc::close(uevent_sock);
                    libc::close(epoll_fd);
                }
                return Err(err);
            }

            // Level-triggered EPOLLIN on shutdown_efd; workers never consume it so every thread
            // wakes simultaneously when SIGTERM/SIGINT arrives.
            let mut ev_shutdown = libc::epoll_event {
                events: libc::EPOLLIN as u32,
                u64: TOKEN_SHUTDOWN,
            };
            if unsafe {
                libc::epoll_ctl(
                    epoll_fd,
                    libc::EPOLL_CTL_ADD,
                    shutdown_efd,
                    &mut ev_shutdown,
                )
            } == -1
            {
                let err = io::Error::last_os_error();
                unsafe {
                    libc::close(uevent_sock);
                    libc::close(epoll_fd);
                }
                return Err(err);
            }

            Ok(Self {
                epoll_fd,
                uevent_sock,
            })
        }

        fn run_loop<H: UeventHandler>(
            &self,
            label: &str,
            signal: &ShutdownSignal,
            worker_failed: &AtomicBool,
            handler: &mut H,
        ) {
            let mut events = [libc::epoll_event { events: 0, u64: 0 }; 8];
            let mut buf = [0u8; UEVENT_BUF_LEN];
            let mut consecutive_errors: u32 = 0;

            while !signal.is_shutdown() {
                let now = Instant::now();
                let timeout_ms: libc::c_int = match handler.next_timeout(now) {
                    None => -1,
                    Some(dur) => {
                        let ms = dur.as_millis();
                        if ms == 0 {
                            1
                        } else {
                            ms.min(i32::MAX as u128) as libc::c_int
                        }
                    }
                };

                let nfds = unsafe {
                    libc::epoll_wait(
                        self.epoll_fd,
                        events.as_mut_ptr(),
                        events.len() as libc::c_int,
                        timeout_ms,
                    )
                };
                if nfds == -1 {
                    let err = io::Error::last_os_error();
                    match err.raw_os_error() {
                        Some(libc::EINTR | libc::EAGAIN) => {
                            handler.on_tick(Instant::now());
                            continue;
                        }
                        _ => {
                            consecutive_errors = consecutive_errors.saturating_add(1);
                            crate::log_error!(
                                "[{label}] epoll_wait failed ({consecutive_errors}): {err}"
                            );
                            if consecutive_errors >= 5 {
                                worker_failed.store(true, Ordering::Release);
                                signal.trigger();
                                return;
                            }
                            signal.wait_timeout(Duration::from_secs(1));
                            continue;
                        }
                    }
                }
                consecutive_errors = 0;

                let mut saw_uevent = false;
                for ev in events.iter().take(nfds as usize) {
                    if ev.u64 == TOKEN_SHUTDOWN {
                        return;
                    }
                    if ev.u64 == TOKEN_UEVENT {
                        if (ev.events & (libc::EPOLLERR | libc::EPOLLHUP) as u32) != 0 {
                            crate::log_error!(
                                "[{label}] netlink uevent socket error/hangup (events=0x{:x}); exiting",
                                ev.events
                            );
                            worker_failed.store(true, Ordering::Release);
                            signal.trigger();
                            return;
                        }
                        saw_uevent = true;
                    }
                }

                if saw_uevent {
                    loop {
                        if signal.is_shutdown() {
                            return;
                        }
                        let mut src_addr: libc::sockaddr_nl = unsafe { mem::zeroed() };
                        let mut addr_len = mem::size_of::<libc::sockaddr_nl>() as libc::socklen_t;
                        let n = unsafe {
                            libc::recvfrom(
                                self.uevent_sock,
                                buf.as_mut_ptr() as *mut libc::c_void,
                                buf.len(),
                                libc::MSG_DONTWAIT,
                                &mut src_addr as *mut libc::sockaddr_nl as *mut libc::sockaddr,
                                &mut addr_len,
                            )
                        };
                        if n < 0 {
                            let err = io::Error::last_os_error();
                            match err.raw_os_error() {
                                Some(e) if e == libc::EAGAIN || e == libc::EWOULDBLOCK => break,
                                Some(libc::EINTR) => continue,
                                Some(libc::ENOBUFS) => {
                                    crate::log_warn!(
                                        "[{label}] netlink ENOBUFS; resyncing battery state"
                                    );
                                    handler.on_resync(Instant::now());
                                    continue;
                                }
                                _ => {
                                    crate::log_warn!("[{label}] netlink recvfrom failed: {err}");
                                    break;
                                }
                            }
                        }
                        if n == 0 {
                            break;
                        }
                        // Accept ONLY genuine kernel-originated uevents (nl_pid == 0).
                        if (addr_len as usize) < mem::size_of::<libc::sockaddr_nl>()
                            || src_addr.nl_family != libc::AF_NETLINK as u16
                            || src_addr.nl_pid != 0
                        {
                            continue;
                        }
                        let text = String::from_utf8_lossy(&buf[..n as usize]);
                        handler.on_uevent(Instant::now(), &text);
                    }
                }

                handler.on_tick(Instant::now());
            }
        }
    }

    trait UeventHandler {
        fn on_uevent(&mut self, now: Instant, data: &str);
        fn on_tick(&mut self, now: Instant);
        fn on_resync(&mut self, now: Instant);
        fn next_timeout(&self, now: Instant) -> Option<Duration>;
    }

    struct QcomHandler<'a> {
        sm: QcomStateMachine,
        sysfs: &'a SysfsPaths,
        hub: &'a BroadcastHub,
    }

    impl UeventHandler for QcomHandler<'_> {
        fn on_uevent(&mut self, now: Instant, data: &str) {
            self.sm.handle_uevent_at(now, data, self.sysfs, self.hub);
        }
        fn on_tick(&mut self, now: Instant) {
            self.sm.on_tick(now, self.sysfs);
        }
        fn on_resync(&mut self, now: Instant) {
            self.sm.on_resync(now, self.sysfs, self.hub);
        }
        fn next_timeout(&self, now: Instant) -> Option<Duration> {
            self.sm.next_timeout(now)
        }
    }

    struct MtkHandler<'a> {
        sm: MtkStateMachine,
        sysfs: &'a SysfsPaths,
    }

    impl UeventHandler for MtkHandler<'_> {
        fn on_uevent(&mut self, now: Instant, data: &str) {
            self.sm.handle_uevent_at(now, data, self.sysfs);
        }
        fn on_tick(&mut self, now: Instant) {
            self.sm.on_tick(now, self.sysfs);
        }
        fn on_resync(&mut self, now: Instant) {
            self.sm.on_resync(now, self.sysfs);
        }
        fn next_timeout(&self, now: Instant) -> Option<Duration> {
            self.sm.next_timeout(now)
        }
    }

    impl Drop for UeventEpoll {
        fn drop(&mut self) {
            unsafe {
                libc::close(self.uevent_sock);
                libc::close(self.epoll_fd);
            }
        }
    }

    pub fn spawn_qcom_monitor(
        monitor: UeventEpoll,
        signal: Arc<ShutdownSignal>,
        sysfs: Arc<SysfsPaths>,
        hub: Arc<BroadcastHub>,
        worker_failed: Arc<AtomicBool>,
    ) -> io::Result<thread::JoinHandle<()>> {
        thread::Builder::new()
            .name("qcom".to_string())
            .spawn(move || {
                let mut sm = QcomStateMachine::new();
                sm.sync_initial_charging(&sysfs, &hub);
                let mut handler = QcomHandler {
                    sm,
                    sysfs: &sysfs,
                    hub: &hub,
                };
                crate::log_info!("[qcom] uevent monitor active");
                monitor.run_loop("qcom", &signal, &worker_failed, &mut handler);
                crate::log_info!("[qcom] uevent monitor exited");
            })
    }

    pub fn spawn_mtk_monitor(
        monitor: UeventEpoll,
        signal: Arc<ShutdownSignal>,
        sysfs: Arc<SysfsPaths>,
        worker_failed: Arc<AtomicBool>,
    ) -> io::Result<thread::JoinHandle<()>> {
        thread::Builder::new()
            .name("mtk".to_string())
            .spawn(move || {
                let mut sm = MtkStateMachine::new();
                sm.sync_initial_charging(&sysfs);
                let mut handler = MtkHandler { sm, sysfs: &sysfs };
                crate::log_info!("[mtk] uevent monitor active");
                monitor.run_loop("mtk", &signal, &worker_failed, &mut handler);
                crate::log_info!("[mtk] uevent monitor exited");
            })
    }
}

#[cfg(unix)]
pub use unix_workers::{UeventEpoll, spawn_mtk_monitor, spawn_qcom_monitor};

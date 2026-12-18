// eventfd-backed async-signal-safe SIGTERM/SIGINT handler.
// Wakes main + all epoll threads simultaneously in < 1 ms with 0 idle wakeups.

#[cfg(unix)]
mod unix_impl {
    use std::io;
    use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
    use std::time::Duration;

    static SHUTDOWN_FLAG: AtomicBool = AtomicBool::new(false);
    static SHUTDOWN_EFD: AtomicI32 = AtomicI32::new(-1);

    unsafe extern "C" fn handle_termination_signal(_sig: libc::c_int) {
        let saved_errno = unsafe { *libc::__errno_location() };
        SHUTDOWN_FLAG.store(true, Ordering::Release);
        let fd = SHUTDOWN_EFD.load(Ordering::Acquire);
        if fd >= 0 {
            let val: u64 = 1;
            let _ = unsafe {
                libc::write(
                    fd,
                    &val as *const u64 as *const libc::c_void,
                    std::mem::size_of::<u64>(),
                )
            };
        }
        unsafe {
            *libc::__errno_location() = saved_errno;
        }
    }

    fn restore_default_signal(sig: libc::c_int) {
        unsafe {
            let mut dfl: libc::sigaction = std::mem::zeroed();
            dfl.sa_sigaction = libc::SIG_DFL;
            libc::sigemptyset(&mut dfl.sa_mask);
            dfl.sa_flags = 0;
            let _ = libc::sigaction(sig, &dfl, std::ptr::null_mut());
        }
    }

    pub struct ShutdownSignal {
        efd: libc::c_int,
    }

    impl ShutdownSignal {
        pub fn install() -> io::Result<Self> {
            let efd = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
            if efd == -1 {
                return Err(io::Error::last_os_error());
            }

            SHUTDOWN_FLAG.store(false, Ordering::SeqCst);
            SHUTDOWN_EFD.store(efd, Ordering::SeqCst);

            unsafe {
                let mut action: libc::sigaction = std::mem::zeroed();
                action.sa_sigaction = handle_termination_signal as *const () as usize;
                libc::sigemptyset(&mut action.sa_mask);
                // Intentionally omit SA_RESTART so blocking syscalls observe signals promptly.
                action.sa_flags = 0;

                if libc::sigaction(libc::SIGTERM, &action, std::ptr::null_mut()) == -1 {
                    let err = io::Error::last_os_error();
                    SHUTDOWN_EFD.store(-1, Ordering::SeqCst);
                    libc::close(efd);
                    return Err(err);
                }
                if libc::sigaction(libc::SIGINT, &action, std::ptr::null_mut()) == -1 {
                    let err = io::Error::last_os_error();
                    restore_default_signal(libc::SIGTERM);
                    SHUTDOWN_EFD.store(-1, Ordering::SeqCst);
                    libc::close(efd);
                    return Err(err);
                }

                // Ignore SIGHUP so closing a shell / su session never terminates the daemon abruptly.
                let mut ignore_hup: libc::sigaction = std::mem::zeroed();
                ignore_hup.sa_sigaction = libc::SIG_IGN;
                libc::sigemptyset(&mut ignore_hup.sa_mask);
                ignore_hup.sa_flags = 0;
                let _ = libc::sigaction(libc::SIGHUP, &ignore_hup, std::ptr::null_mut());
            }

            Ok(Self { efd })
        }

        pub fn efd(&self) -> libc::c_int {
            self.efd
        }

        pub fn is_shutdown(&self) -> bool {
            SHUTDOWN_FLAG.load(Ordering::Acquire)
        }

        pub fn trigger(&self) {
            SHUTDOWN_FLAG.store(true, Ordering::Release);
            let val: u64 = 1;
            let _ = unsafe {
                libc::write(
                    self.efd,
                    &val as *const u64 as *const libc::c_void,
                    std::mem::size_of::<u64>(),
                )
            };
        }

        /// Blocks indefinitely (zero periodic wakeups) until SIGTERM/SIGINT or trigger().
        pub fn wait_for_shutdown(&self) {
            let mut pfd = libc::pollfd {
                fd: self.efd,
                events: libc::POLLIN,
                revents: 0,
            };
            while !self.is_shutdown() {
                let rc = unsafe { libc::poll(&mut pfd, 1, -1) };
                if rc > 0 {
                    break;
                }
                if rc == -1 {
                    let err = io::Error::last_os_error();
                    if err.raw_os_error() == Some(libc::EINTR) {
                        continue;
                    }
                    break;
                }
            }
        }

        /// Sleeps up to `duration`, waking immediately on shutdown.
        pub fn wait_timeout(&self, duration: Duration) {
            if self.is_shutdown() {
                return;
            }
            let timeout_ms = duration.as_millis().min(i32::MAX as u128) as libc::c_int;
            let mut pfd = libc::pollfd {
                fd: self.efd,
                events: libc::POLLIN,
                revents: 0,
            };
            let _ = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
        }
    }

    impl Drop for ShutdownSignal {
        fn drop(&mut self) {
            // Disarm signal handlers BEFORE closing eventfd so no handler ever writes to a reused FD.
            restore_default_signal(libc::SIGTERM);
            restore_default_signal(libc::SIGINT);
            SHUTDOWN_EFD.store(-1, Ordering::SeqCst);
            if self.efd >= 0 {
                unsafe {
                    libc::close(self.efd);
                }
            }
        }
    }
}

#[cfg(unix)]
pub use unix_impl::ShutdownSignal;

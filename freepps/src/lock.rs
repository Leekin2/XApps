// Single-instance flock + symlink-safe atomic PID file management.

#[cfg(unix)]
use std::fmt;
#[cfg(unix)]
use std::io;
#[cfg(unix)]
use std::path::{Path, PathBuf};

#[cfg(unix)]
#[derive(Debug)]
pub enum LockError {
    AlreadyRunning,
    SymlinkRejected(PathBuf),
    Io(io::Error),
}

#[cfg(unix)]
impl fmt::Display for LockError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::AlreadyRunning => write!(f, "another xapps-freepps instance is already running"),
            Self::SymlinkRejected(p) => write!(f, "refusing symlink path: {}", p.display()),
            Self::Io(e) => write!(f, "{e}"),
        }
    }
}

#[cfg(unix)]
impl From<io::Error> for LockError {
    fn from(value: io::Error) -> Self {
        Self::Io(value)
    }
}

#[cfg(unix)]
pub struct InstanceGuard {
    lock_fd: libc::c_int,
    pid_path: PathBuf,
    pid: u32,
}

#[cfg(unix)]
impl InstanceGuard {
    pub fn acquire(lock_path: &Path, pid_path: &Path) -> Result<Self, LockError> {
        use std::ffi::CString;
        use std::fs;
        use std::io::Write;
        use std::os::unix::ffi::OsStrExt;
        use std::os::unix::fs::OpenOptionsExt;

        if let Some(parent) = lock_path.parent()
            && !parent.as_os_str().is_empty()
        {
            fs::create_dir_all(parent)?;
        }
        if let Some(parent) = pid_path.parent()
            && !parent.as_os_str().is_empty()
        {
            fs::create_dir_all(parent)?;
        }

        let lock_cstr = CString::new(lock_path.as_os_str().as_bytes())
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "lock path contains NUL"))?;

        let lock_fd = unsafe {
            libc::open(
                lock_cstr.as_ptr(),
                libc::O_CREAT | libc::O_RDWR | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                0o600,
            )
        };
        if lock_fd == -1 {
            let err = io::Error::last_os_error();
            if err.raw_os_error() == Some(libc::ELOOP) {
                return Err(LockError::SymlinkRejected(lock_path.to_path_buf()));
            }
            return Err(LockError::Io(err));
        }

        let flock_res = unsafe { libc::flock(lock_fd, libc::LOCK_EX | libc::LOCK_NB) };
        if flock_res == -1 {
            let err = io::Error::last_os_error();
            unsafe {
                libc::close(lock_fd);
            }
            if err.raw_os_error() == Some(libc::EWOULDBLOCK)
                || err.raw_os_error() == Some(libc::EAGAIN)
            {
                return Err(LockError::AlreadyRunning);
            }
            return Err(LockError::Io(err));
        }

        // Reject symlink at the target PID file path before atomically replacing it.
        if let Ok(meta) = fs::symlink_metadata(pid_path)
            && meta.file_type().is_symlink()
        {
            unsafe {
                libc::close(lock_fd);
            }
            return Err(LockError::SymlinkRejected(pid_path.to_path_buf()));
        }

        let pid = std::process::id();
        let tmp_pid = PathBuf::from(format!("{}.{}.tmp", pid_path.display(), pid));
        let write_result = (|| -> io::Result<()> {
            let _ = fs::remove_file(&tmp_pid);
            let mut f = fs::OpenOptions::new()
                .create_new(true)
                .write(true)
                .mode(0o600)
                .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
                .open(&tmp_pid)?;
            writeln!(f, "{pid}")?;
            f.sync_all().ok();
            drop(f);
            fs::rename(&tmp_pid, pid_path)?;
            Ok(())
        })();

        if let Err(e) = write_result {
            let _ = fs::remove_file(&tmp_pid);
            unsafe {
                libc::close(lock_fd);
            }
            return Err(LockError::Io(e));
        }

        Ok(Self {
            lock_fd,
            pid_path: pid_path.to_path_buf(),
            pid,
        })
    }
}

#[cfg(unix)]
impl Drop for InstanceGuard {
    fn drop(&mut self) {
        use std::io::Read;
        use std::os::unix::fs::OpenOptionsExt;

        let is_own_pid = std::fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&self.pid_path)
            .and_then(|f| {
                let mut content = String::new();
                f.take(64).read_to_string(&mut content)?;
                Ok(content)
            })
            .map(|content| content.trim() == self.pid.to_string())
            .unwrap_or(false);

        if is_own_pid {
            let _ = std::fs::remove_file(&self.pid_path);
        }
        if self.lock_fd >= 0 {
            unsafe {
                libc::close(self.lock_fd);
            }
        }
    }
}

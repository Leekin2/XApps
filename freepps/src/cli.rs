// Derived from Seyud/FreePPS v1.7.0 (GPL-3.0-or-later) for XApps.

use std::path::PathBuf;

use crate::constants::{DEFAULT_LOCK_FILE, DEFAULT_PID_FILE};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Config {
    pub pid_file: PathBuf,
    pub lock_file: PathBuf,
    pub debug: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CliAction {
    Run(Config),
    PrintHelp,
    PrintVersion,
}

pub fn parse_args<I, S>(args: I) -> Result<CliAction, String>
where
    I: IntoIterator<Item = S>,
    S: Into<String>,
{
    let mut iter = args.into_iter().map(Into::into);
    let _program = iter.next();

    let mut pid_file = PathBuf::from(DEFAULT_PID_FILE);
    let mut lock_file = PathBuf::from(DEFAULT_LOCK_FILE);
    let mut debug = false;

    while let Some(arg) = iter.next() {
        match arg.as_str() {
            "-h" | "--help" => return Ok(CliAction::PrintHelp),
            "-V" | "--version" => return Ok(CliAction::PrintVersion),
            "--debug" => debug = true,
            "--pid-file" => {
                let value = iter
                    .next()
                    .ok_or_else(|| "--pid-file requires a path argument".to_string())?;
                if value.is_empty() {
                    return Err("--pid-file path cannot be empty".to_string());
                }
                pid_file = PathBuf::from(value);
            }
            "--lock-file" => {
                let value = iter
                    .next()
                    .ok_or_else(|| "--lock-file requires a path argument".to_string())?;
                if value.is_empty() {
                    return Err("--lock-file path cannot be empty".to_string());
                }
                lock_file = PathBuf::from(value);
            }
            other => {
                if let Some(val) = other.strip_prefix("--pid-file=") {
                    if val.is_empty() {
                        return Err("--pid-file path cannot be empty".to_string());
                    }
                    pid_file = PathBuf::from(val);
                } else if let Some(val) = other.strip_prefix("--lock-file=") {
                    if val.is_empty() {
                        return Err("--lock-file path cannot be empty".to_string());
                    }
                    lock_file = PathBuf::from(val);
                } else {
                    return Err(format!("unknown argument: {other}"));
                }
            }
        }
    }

    Ok(CliAction::Run(Config {
        pid_file,
        lock_file,
        debug,
    }))
}

pub fn usage() -> &'static str {
    "Usage: xapps-freepps [--pid-file PATH] [--lock-file PATH] [--debug] [--version] [--help]"
}

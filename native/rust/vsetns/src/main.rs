// Copyright 2026 VoltSet Contributors
// SPDX-License-Identifier: Apache-2.0
//
// Re-executes the target command inside a private mount namespace with `/`
// set to MS_REC | MS_PRIVATE and `debugfs` mounted at `/sys/kernel/debug`,
// leaving the host `/proc/mounts` untouched once the command exits.

use std::ffi::{c_char, c_int, c_ulong, c_void, OsString};
use std::io::{self, Write};
use std::os::unix::process::CommandExt;
use std::process::{Command, ExitCode};
use std::ptr;

const CLONE_NEWNS: c_int = 0x0002_0000;
const MS_NOSUID: c_ulong = 2;
const MS_NODEV: c_ulong = 4;
const MS_NOEXEC: c_ulong = 8;
const MS_REC: c_ulong = 16_384;
const MS_PRIVATE: c_ulong = 1 << 18;
const EBUSY: i32 = 16;

extern "C" {
    fn unshare(flags: c_int) -> c_int;
    fn mount(
        source: *const c_char,
        target: *const c_char,
        filesystemtype: *const c_char,
        mountflags: c_ulong,
        data: *const c_void,
    ) -> c_int;
}

trait NamespaceOps {
    fn unshare_mount_ns(&mut self) -> io::Result<()>;
    fn make_root_private(&mut self) -> io::Result<()>;
    fn mount_debugfs(&mut self, flags: c_ulong) -> io::Result<()>;
    fn exec_cmd(&mut self, cmd: &OsString, args: &[OsString]) -> io::Error;
}

struct LinuxNamespaceOps;

impl NamespaceOps for LinuxNamespaceOps {
    fn unshare_mount_ns(&mut self) -> io::Result<()> {
        if unsafe { unshare(CLONE_NEWNS) } != 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(())
        }
    }

    fn make_root_private(&mut self) -> io::Result<()> {
        let rc = unsafe {
            mount(
                ptr::null(),
                b"/\0".as_ptr() as *const c_char,
                ptr::null(),
                MS_REC | MS_PRIVATE,
                ptr::null(),
            )
        };
        if rc != 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(())
        }
    }

    fn mount_debugfs(&mut self, flags: c_ulong) -> io::Result<()> {
        let rc = unsafe {
            mount(
                b"debugfs\0".as_ptr() as *const c_char,
                b"/sys/kernel/debug\0".as_ptr() as *const c_char,
                b"debugfs\0".as_ptr() as *const c_char,
                flags,
                ptr::null(),
            )
        };
        if rc != 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(())
        }
    }

    fn exec_cmd(&mut self, cmd: &OsString, args: &[OsString]) -> io::Error {
        Command::new(cmd).args(args).exec()
    }
}

fn run<O: NamespaceOps, W: Write>(args: &[OsString], ops: &mut O, stderr: &mut W) -> u8 {
    if args.len() < 2 {
        let _ = writeln!(stderr, "usage: vsetns CMD [ARG...]");
        return 2;
    }
    if let Err(err) = ops.unshare_mount_ns() {
        let _ = writeln!(stderr, "vsetns: unshare: {err}");
        return 3;
    }
    if let Err(err) = ops.make_root_private() {
        let _ = writeln!(stderr, "vsetns: make-private: {err}");
        return 4;
    }
    if let Err(err) = ops.mount_debugfs(MS_NOSUID | MS_NODEV | MS_NOEXEC) {
        if err.raw_os_error() != Some(EBUSY) {
            let _ = ops.mount_debugfs(0);
        }
    }
    let err = ops.exec_cmd(&args[1], &args[2..]);
    let _ = writeln!(stderr, "vsetns: exec: {err}");
    5
}

fn main() -> ExitCode {
    let args: Vec<OsString> = std::env::args_os().collect();
    let mut ops = LinuxNamespaceOps;
    let mut stderr = io::stderr().lock();
    ExitCode::from(run(&args, &mut ops, &mut stderr))
}

#[cfg(test)]
mod tests {
    use super::*;

    struct MockOps {
        unshare_err: Option<io::Error>,
        private_err: Option<io::Error>,
        debugfs_errs: Vec<Option<io::Error>>,
        debugfs_flags_seen: Vec<c_ulong>,
        exec_called_with: Option<(OsString, Vec<OsString>)>,
        exec_err: Option<io::Error>,
    }

    impl MockOps {
        fn new() -> Self {
            Self {
                unshare_err: None,
                private_err: None,
                debugfs_errs: Vec::new(),
                debugfs_flags_seen: Vec::new(),
                exec_called_with: None,
                exec_err: None,
            }
        }
    }

    impl NamespaceOps for MockOps {
        fn unshare_mount_ns(&mut self) -> io::Result<()> {
            match self.unshare_err.take() {
                Some(e) => Err(e),
                None => Ok(()),
            }
        }

        fn make_root_private(&mut self) -> io::Result<()> {
            match self.private_err.take() {
                Some(e) => Err(e),
                None => Ok(()),
            }
        }

        fn mount_debugfs(&mut self, flags: c_ulong) -> io::Result<()> {
            self.debugfs_flags_seen.push(flags);
            if self.debugfs_errs.is_empty() {
                Ok(())
            } else {
                match self.debugfs_errs.remove(0) {
                    Some(e) => Err(e),
                    None => Ok(()),
                }
            }
        }

        fn exec_cmd(&mut self, cmd: &OsString, args: &[OsString]) -> io::Error {
            self.exec_called_with = Some((cmd.clone(), args.to_vec()));
            self.exec_err
                .take()
                .unwrap_or_else(|| io::Error::from_raw_os_error(2))
        }
    }

    fn os_args(items: &[&str]) -> Vec<OsString> {
        items.iter().map(OsString::from).collect()
    }

    #[test]
    fn missing_command_returns_usage_and_code_2() {
        let mut ops = MockOps::new();
        let mut err = Vec::new();
        let code = run(&os_args(&["vsetns"]), &mut ops, &mut err);
        assert_eq!(code, 2);
        assert_eq!(String::from_utf8_lossy(&err), "usage: vsetns CMD [ARG...]\n");
        assert!(ops.exec_called_with.is_none());
    }

    #[test]
    fn unshare_failure_returns_code_3() {
        let mut ops = MockOps::new();
        ops.unshare_err = Some(io::Error::from_raw_os_error(1));
        let mut err = Vec::new();
        let code = run(&os_args(&["vsetns", "/system/bin/sh"]), &mut ops, &mut err);
        assert_eq!(code, 3);
        assert!(String::from_utf8_lossy(&err).starts_with("vsetns: unshare:"));
    }

    #[test]
    fn make_private_failure_returns_code_4() {
        let mut ops = MockOps::new();
        ops.private_err = Some(io::Error::from_raw_os_error(22));
        let mut err = Vec::new();
        let code = run(&os_args(&["vsetns", "/system/bin/sh"]), &mut ops, &mut err);
        assert_eq!(code, 4);
        assert!(String::from_utf8_lossy(&err).starts_with("vsetns: make-private:"));
    }

    #[test]
    fn debugfs_ebusy_does_not_retry_and_execs_target() {
        let mut ops = MockOps::new();
        ops.debugfs_errs = vec![Some(io::Error::from_raw_os_error(EBUSY))];
        let mut err = Vec::new();
        let code = run(
            &os_args(&["vsetns", "/system/bin/sh", "-c", "true"]),
            &mut ops,
            &mut err,
        );
        assert_eq!(code, 5);
        assert_eq!(ops.debugfs_flags_seen, vec![MS_NOSUID | MS_NODEV | MS_NOEXEC]);
        assert_eq!(
            ops.exec_called_with,
            Some((OsString::from("/system/bin/sh"), os_args(&["-c", "true"])))
        );
        assert!(String::from_utf8_lossy(&err).starts_with("vsetns: exec:"));
    }

    #[test]
    fn debugfs_non_ebusy_error_retries_with_zero_flags() {
        let mut ops = MockOps::new();
        ops.debugfs_errs = vec![Some(io::Error::from_raw_os_error(22)), None];
        let mut err = Vec::new();
        let code = run(&os_args(&["vsetns", "sh"]), &mut ops, &mut err);
        assert_eq!(code, 5);
        assert_eq!(
            ops.debugfs_flags_seen,
            vec![MS_NOSUID | MS_NODEV | MS_NOEXEC, 0]
        );
    }
}

//! Runs one checker as a child process inside the verifier's own sandbox: a fresh working directory, an empty
//! environment apart from what the kernel passes, its own process group (so a JVM's threads and anything it starts
//! die together), resource limits set before `exec`, a wall-clock timeout and a cap on the output kept.
//!
//! The pod around it adds the rest (read-only root, no service account token, no egress, seccomp RuntimeDefault);
//! this layer is what keeps one hostile certificate from starving the next job on the same node.

use std::path::Path;
use std::process::Stdio;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt};

#[derive(Clone, Debug)]
pub struct Limits {
    pub wall: Duration,
    /// RLIMIT_CPU, seconds of CPU across the process (SIGXCPU, then SIGKILL).
    pub cpu_s: u64,
    /// RLIMIT_AS in bytes; `None` for the JVM, which reserves address space far beyond what it uses and is held
    /// by `-Xmx` and the container's memory limit instead.
    pub address_space: Option<u64>,
    /// RLIMIT_FSIZE: the largest file the checker may write (TLC's state queue, Apalache's SMT logs).
    pub file_size: u64,
    /// Bytes of stdout and of stderr kept; the rest is read and dropped so the child never blocks on a full pipe.
    pub output: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Limits { wall: Duration::from_secs(120), cpu_s: 120, address_space: Some(2 << 30), file_size: 256 << 20, output: 256 << 10 }
    }
}

#[derive(Debug)]
pub struct Run {
    /// The exit code; `None` when the process was killed by a signal or by the timeout.
    pub code: Option<i32>,
    pub timed_out: bool,
    pub stdout: String,
    pub stderr: String,
}

impl Run {
    /// stdout and stderr together, for kernels whose checker reports on either.
    pub fn output(&self) -> String {
        format!("{}\n{}", self.stdout, self.stderr)
    }
}

/// Runs `program args…` in `dir` with only `env` set.
pub async fn run(program: &Path, args: &[String], dir: &Path, env: &[(&str, String)], limits: &Limits) -> std::io::Result<Run> {
    let mut cmd = tokio::process::Command::new(program);
    cmd.args(args)
        .current_dir(dir)
        .env_clear()
        .envs(env.iter().map(|(k, v)| (*k, v.as_str())))
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .process_group(0);
    let rl = limits.clone();
    // SAFETY: the closure runs in the forked child before exec and only calls setrlimit, which is async-signal-safe.
    unsafe {
        cmd.pre_exec(move || {
            set(libc::RLIMIT_CPU, rl.cpu_s)?;
            set(libc::RLIMIT_FSIZE, rl.file_size)?;
            set(libc::RLIMIT_CORE, 0)?;
            if let Some(a) = rl.address_space {
                set(libc::RLIMIT_AS, a)?;
            }
            Ok(())
        });
    }
    let mut child = cmd.spawn()?;
    let pid = child.id();
    let out = tokio::spawn(capped(child.stdout.take().expect("piped"), limits.output));
    let err = tokio::spawn(capped(child.stderr.take().expect("piped"), limits.output));
    let (code, timed_out) = match tokio::time::timeout(limits.wall, child.wait()).await {
        Ok(status) => (status?.code(), false),
        Err(_) => {
            kill_group(pid);
            let _ = child.wait().await;
            (None, true)
        }
    };
    // A descendant that outlived the checker would keep the pipes open; the group is gone either way.
    kill_group(pid);
    let stdout = out.await.unwrap_or_default();
    let stderr = err.await.unwrap_or_default();
    Ok(Run { code, timed_out, stdout, stderr })
}

#[cfg(target_env = "gnu")]
type Resource = libc::__rlimit_resource_t;
#[cfg(not(target_env = "gnu"))]
type Resource = libc::c_int;

fn set(resource: Resource, value: u64) -> std::io::Result<()> {
    let lim = libc::rlimit { rlim_cur: value as libc::rlim_t, rlim_max: value as libc::rlim_t };
    // SAFETY: a plain syscall on a valid struct.
    if unsafe { libc::setrlimit(resource, &lim) } == 0 { Ok(()) } else { Err(std::io::Error::last_os_error()) }
}

fn kill_group(pid: Option<u32>) {
    if let Some(pid) = pid.and_then(|p| i32::try_from(p).ok()) {
        // SAFETY: signals the child's own process group (made by process_group(0)); ESRCH once it is gone is fine.
        unsafe { libc::kill(-pid, libc::SIGKILL) };
    }
}

async fn capped(mut r: impl AsyncRead + Unpin, cap: usize) -> String {
    let mut kept = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        match r.read(&mut buf).await {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                let room = cap.saturating_sub(kept.len());
                kept.extend_from_slice(&buf[..n.min(room)]);
            }
        }
    }
    String::from_utf8_lossy(&kept).into_owned()
}

//! What the bank's app does while it is closed (ADR-016): Android runs a job (android/bank/SyncJob.kt) when the phone has a
//! network; it delivers the payments made offline, hears what became of earlier ones, and picks up the notices that wait.
//!
//! Only one core may have the wallet's files open. The job runs in the app's own process, so this keeps them apart: with
//! the app open the job uses the app's core; otherwise it opens one, and an app that starts meanwhile stops it first. A sync
//! that is stopped is as one cut off by the network: what was not confirmed is sent again, under the same id.

use crate::{Core, push};
use difme_edge_core::{EdgeConfig, EdgeCore};
use serde::Serialize;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::Duration;
use tauri::Manager;
use tokio::sync::Notify;

/// Android gives a job ten minutes; a hub that does not answer needs no more than this.
const LONGEST: Duration = Duration::from_secs(60);

/// The running app; none before it has opened its core.
static APP: Mutex<Option<tauri::AppHandle>> = Mutex::new(None);
/// Held by whoever opens a core.
static OPENING: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
static STOP: Notify = Notify::const_new();

/// The app opens its core: a job that has one open lets go of it first.
pub fn open(app: &tauri::AppHandle, cfg: EdgeConfig) -> Result<(), String> {
    tauri::async_runtime::block_on(async {
        let _mine = loop {
            STOP.notify_waiters();
            if let Ok(held) = tokio::time::timeout(Duration::from_millis(50), OPENING.lock()).await {
                break held;
            }
        };
        app.manage(Core(tokio::sync::Mutex::new(EdgeCore::open(cfg).map_err(|e| e.to_string())?)));
        *APP.lock().map_err(|e| e.to_string())? = Some(app.clone());
        Ok(())
    })
}

/// What the job found, for its Android side.
#[derive(Debug, Default, PartialEq, Serialize)]
pub struct Found {
    /// Payments still waiting for the bank: worth another try.
    pub pending: usize,
    /// To show. Empty while the app is open: it shows them itself.
    pub notices: Vec<push::Notice>,
}

/// One round. An error is for the phone's log only: the next round tries again.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub async fn round(cfg: EdgeConfig, from: Option<reqwest::Url>) -> Result<Found, String> {
    let app = APP.lock().map_err(|e| e.to_string())?.clone();
    if let Some(app) = app {
        let core = app.state::<Core>();
        let mut core = core.0.lock().await;
        return Ok(Found { pending: sync(&mut core).await?, notices: Vec::new() });
    }
    let dir: PathBuf = cfg.data_dir.clone().ok_or("no folder")?;
    let Ok(_mine) = OPENING.try_lock() else { return Ok(Found::default()) }; // the app is starting: it syncs by itself
    let work = async {
        let notices = match &from {
            Some(from) => push::waiting(from, &dir).await.unwrap_or_default(),
            None => Vec::new(),
        };
        let mut core = EdgeCore::open(cfg).map_err(|e| e.to_string())?;
        Ok(Found { pending: sync(&mut core).await?, notices })
    };
    tokio::select! {
        biased;
        () = STOP.notified() => Ok(Found::default()),
        found = tokio::time::timeout(LONGEST, work) => found.unwrap_or_else(|_| Err("no answer in time".into())),
    }
}

/// How many payments wait for the bank afterwards. A phone that is not linked, or has no hub, has none to send.
async fn sync(core: &mut EdgeCore) -> Result<usize, String> {
    let s = core.status();
    if !s.hub_configured || !s.linked {
        return Ok(0);
    }
    core.sync().await.map_err(|e| e.to_string())?;
    Ok(core.status().pending_count)
}

/// `SyncJob.sync` (the class has a package of its own, so its name here is the same in every build of the app).
#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_difme_background_SyncJob_sync<'l>(mut env: jni::JNIEnv<'l>, _: jni::objects::JObject<'l>, dir: jni::objects::JString<'l>) -> jni::sys::jstring {
    let found = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<Found, String> {
        let dir: String = env.get_string(&dir).map_err(|e| e.to_string())?.into();
        let (cfg, from) = (crate::core_config(dir.into())?, crate::push_server()?);
        tauri::async_runtime::block_on(round(cfg, from))
    }));
    let text = match found.unwrap_or_else(|_| Err("panicked".into())) {
        Ok(found) => serde_json::to_string(&found).unwrap_or_default(),
        Err(why) => serde_json::json!({ "error": why }).to_string(),
    };
    env.new_string(text).map_or(std::ptr::null_mut(), |s| s.into_raw())
}

/// Android takes the job back: the network went, or the phone needs its strength.
#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_difme_background_SyncJob_stop(_: jni::JNIEnv, _: jni::objects::JObject) {
    STOP.notify_waiters();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};

    fn cfg(dir: &std::path::Path) -> EdgeConfig {
        EdgeConfig { data_dir: Some(dir.into()), ..EdgeConfig::default() }
    }

    /// The notices that wait are taken once, and an app that starts while the job hangs gets the wallet's files at once.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_closed_app_hears_once_and_makes_way() {
        let dir = std::env::temp_dir().join(format!("difme-job-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let server = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = reqwest::Url::parse(&format!("http://{}/", server.local_addr().unwrap())).unwrap();
        let asked = std::thread::spawn(move || {
            let mut asked = Vec::new();
            for answer in ["{\"id\":\"a1\",\"time\":7,\"event\":\"message\",\"title\":\"T\",\"message\":\"M\"}\n", "", "hang"] {
                let (mut c, _) = server.accept().unwrap();
                let mut head = [0u8; 2048];
                let n = c.read(&mut head).unwrap();
                asked.push(String::from_utf8_lossy(&head[..n]).lines().next().unwrap().to_string());
                if answer == "hang" {
                    std::thread::sleep(Duration::from_secs(3));
                } else {
                    write!(c, "HTTP/1.1 200 OK\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{answer}", answer.len()).unwrap();
                }
            }
            asked
        });
        let found = round(cfg(&dir), Some(url.clone())).await.unwrap();
        assert_eq!((found.pending, serde_json::to_value(&found.notices).unwrap()), (0, serde_json::json!([{ "title": "T", "message": "M" }])));
        assert_eq!(round(cfg(&dir), Some(url.clone())).await.unwrap(), Found::default());

        let job = tokio::spawn(round(cfg(&dir), Some(url)));
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert!(OPENING.try_lock().is_err(), "the job has the files");
        assert_eq!(round(cfg(&dir), None).await.unwrap(), Found::default(), "a second one leaves them alone");
        STOP.notify_waiters();
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), job).await.expect("lets go").unwrap().unwrap(), Found::default());
        assert!(OPENING.try_lock().is_ok());
        let asked = asked.join().unwrap();
        assert!(asked[0].contains("/json?poll=1&since=12h") && asked[1].contains("since=7"), "{asked:?}");
        std::fs::remove_dir_all(dir).unwrap();
    }
}

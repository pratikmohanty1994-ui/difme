//! Push from the bank's own server (ntfy; ADR-016): the phone listens to one topic, a random name only it and the bank know.
//! A notice is a nudge to look: it carries no account, amount or name, and nothing is decided from what it says. What waits
//! for an answer is read from the bank, signed in.

use difme_edge_core::Error;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::time::Duration;
use tauri::{Emitter, Manager};
use tauri_plugin_notification::NotificationExt;

const TOPIC_FILE: &str = "push.topic";
const LAST_FILE: &str = "push.last";
/// ntfy sends a sign of life every 45 seconds.
const SILENCE: Duration = Duration::from_secs(100);
const LONGEST_LINE: usize = 16 * 1024;

/// The push server, when one is set.
pub struct Push(pub Option<reqwest::Url>);

#[derive(Debug, Deserialize)]
struct Line {
    #[serde(default)]
    id: String,
    event: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    message: String,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Notice {
    #[serde(skip)]
    id: String,
    title: String,
    message: String,
}

fn topic_ok(t: &str) -> bool {
    t.strip_prefix("difme-").is_some_and(|h| h.len() == 32 && h.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)))
}

/// This installation's topic, made once.
pub fn topic(dir: &Path) -> Result<String, Error> {
    if let Ok(t) = std::fs::read_to_string(dir.join(TOPIC_FILE))
        && topic_ok(&t)
    {
        return Ok(t);
    }
    let mut r = [0u8; 16];
    getrandom::fill(&mut r).map_err(|e| Error::Wallet(e.to_string()))?;
    let t = format!("difme-{}", difme_edge_core::integrity::hex(&r));
    std::fs::create_dir_all(dir)?;
    std::fs::write(dir.join(TOPIC_FILE), &t)?;
    Ok(t)
}

/// The notices in what has arrived so far; an unfinished line stays for the next piece.
fn notices(buffer: &mut Vec<u8>, piece: &[u8]) -> Vec<Notice> {
    buffer.extend_from_slice(piece);
    let Some(end) = buffer.iter().rposition(|b| *b == b'\n') else {
        if buffer.len() > LONGEST_LINE {
            buffer.clear();
        }
        return Vec::new();
    };
    let done: Vec<u8> = buffer.drain(..=end).collect();
    done.split(|b| *b == b'\n')
        .filter_map(|l| serde_json::from_slice::<Line>(l).ok())
        .filter(|l| l.event == "message" && !l.id.is_empty() && l.id.bytes().all(|b| b.is_ascii_alphanumeric()))
        .map(|l| Notice { id: l.id, title: l.title.chars().take(100).collect(), message: l.message.chars().take(500).collect() })
        .collect()
}

/// Listens for as long as the app runs, and shows each notice once.
pub fn listen(app: &tauri::AppHandle, dir: PathBuf) {
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        let mut wait = Duration::from_secs(2);
        loop {
            let heard = match hear(&app, &dir).await {
                Ok(heard) => heard,
                Err(_) => false, // the URL in the error has the topic in it
            };
            wait = if heard { Duration::from_secs(2) } else { (wait * 2).min(Duration::from_secs(300)) };
            tokio::time::sleep(wait).await;
        }
    });
}

async fn hear(app: &tauri::AppHandle, dir: &Path) -> Result<bool, String> {
    let Some(base) = app.state::<Push>().0.clone() else { return Ok(false) };
    let since = std::fs::read_to_string(dir.join(LAST_FILE)).unwrap_or_default();
    let mut url = base.join(&format!("{}/json", topic(dir).map_err(|e| e.to_string())?)).map_err(|e| e.to_string())?;
    url.query_pairs_mut().append_pair("since", if since.is_empty() { "12h" } else { &since });
    let client = reqwest::Client::builder().connect_timeout(Duration::from_secs(10)).read_timeout(SILENCE).build().map_err(|e| e.to_string())?;
    let mut r = client.get(url).send().await.map_err(|_| "no push server")?.error_for_status().map_err(|_| "refused")?;
    let mut buffer = Vec::new();
    while let Ok(Some(piece)) = r.chunk().await {
        for n in notices(&mut buffer, &piece) {
            let _ = app.notification().builder().title(&n.title).body(&n.message).show();
            let _ = app.emit_to("main", "push", &n);
            let _ = std::fs::write(dir.join(LAST_FILE), &n.id);
        }
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_phone_keeps_its_topic() {
        let dir = std::env::temp_dir().join(format!("difme-push-{}", std::process::id()));
        let t = topic(&dir).unwrap();
        assert!(topic_ok(&t), "{t}");
        assert_eq!(topic(&dir).unwrap(), t);
        std::fs::write(dir.join(TOPIC_FILE), "../other").unwrap();
        assert!(topic_ok(&topic(&dir).unwrap()));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn notices_come_whole_however_they_are_cut() {
        let text = b"{\"id\":\"a1\",\"event\":\"open\"}\nnot json\n{\"id\":\"b2\",\"event\":\"message\",\"title\":\"T\",\"message\":\"M\"}\n{\"id\":\"../x\",\"event\":\"message\"}\n{\"id\":\"c3\"";
        for cut in 0..text.len() {
            let mut b = Vec::new();
            let mut got = notices(&mut b, &text[..cut]);
            got.extend(notices(&mut b, &text[cut..]));
            assert_eq!(got, [Notice { id: "b2".into(), title: "T".into(), message: "M".into() }], "cut at {cut}");
            assert_eq!(b, b"{\"id\":\"c3\"");
        }
        let mut b = Vec::new();
        assert!(notices(&mut b, &vec![b'x'; LONGEST_LINE + 1]).is_empty() && b.is_empty());
    }
}

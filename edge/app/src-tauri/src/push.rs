//! Push from the bank's own server (ntfy; ADR-016): the phone listens to its own topic and to those of the customer's cards
//! (ADR-024), random names only the phone and the bank know.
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
/// The topics of the signed-in customer's cards, one a line.
const CARDS_FILE: &str = "push.cards";
const MOST_CARDS: usize = 20;
/// ntfy sends a sign of life every 45 seconds.
const SILENCE: Duration = Duration::from_secs(100);
/// The latest ones; more at once would bury each other.
const MOST_WAITING: usize = 10;
const LONGEST_LINE: usize = 16 * 1024;

/// The push server, when one is set; and a sign that there is something else to listen to.
pub struct Push(pub Option<reqwest::Url>, pub tokio::sync::Notify);

#[derive(Debug, Deserialize)]
struct Line {
    #[serde(default)]
    id: String,
    event: String,
    #[serde(default)]
    time: u64,
    #[serde(default)]
    title: String,
    #[serde(default)]
    message: String,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Notice {
    #[serde(skip)]
    id: String,
    #[serde(skip)]
    time: u64,
    title: String,
    message: String,
}

fn topic_ok(t: &str) -> bool {
    t.strip_prefix("difme-").is_some_and(|h| h.len() == 32 && h.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)))
}

fn card_topic_ok(t: &str) -> bool {
    t.strip_prefix("difme-card-").is_some_and(|h| (26..=64).contains(&h.len()) && h.bytes().all(|b| b.is_ascii_uppercase() || b.is_ascii_digit()))
}

fn cards(dir: &Path) -> Vec<String> {
    std::fs::read_to_string(dir.join(CARDS_FILE)).unwrap_or_default().lines().filter(|t| card_topic_ok(t)).map(String::from).collect()
}

/// The customer's cards are these now; none after they signed out.
pub fn hear_cards(push: &Push, dir: &Path, mut topics: Vec<String>) -> Result<(), Error> {
    topics.sort();
    topics.dedup();
    if topics.len() > MOST_CARDS || !topics.iter().all(|t| card_topic_ok(t)) {
        return Err(Error::Wallet("not card topics".into()));
    }
    if topics == cards(dir) {
        return Ok(());
    }
    std::fs::create_dir_all(dir)?;
    std::fs::write(dir.join(CARDS_FILE), topics.join("\n"))?;
    push.1.notify_one();
    Ok(())
}

/// The time and id of the last notice shown. Topics are read together, and an id means something in its own topic only: what
/// came since is asked for by time.
fn last(dir: &Path) -> Option<(u64, String)> {
    let l = std::fs::read_to_string(dir.join(LAST_FILE)).ok()?;
    let (time, id) = l.split_once(' ')?;
    Some((time.parse().ok()?, id.into()))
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
        .map(|l| Notice { id: l.id, time: l.time, title: l.title.chars().take(100).collect(), message: l.message.chars().take(500).collect() })
        .collect()
}

/// Asks once whether the app may show notices (Android 13 and later), when there is something to hear of.
pub fn ask_to_show(app: &tauri::AppHandle) {
    use tauri_plugin_notification::PermissionState;
    if app.try_state::<Push>().is_none_or(|p| p.0.is_none()) {
        return;
    }
    let app = app.clone();
    std::thread::spawn(move || {
        if matches!(app.notification().permission_state(), Ok(PermissionState::Prompt | PermissionState::PromptWithRationale)) {
            let _ = app.notification().request_permission();
        }
    });
}

/// Listens for as long as the app runs, and shows each notice once.
pub fn listen(app: &tauri::AppHandle, dir: PathBuf) {
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        let push = app.state::<Push>();
        let mut wait = Duration::from_secs(2);
        loop {
            let heard = tokio::select! {
                heard = hear(&app, &dir) => heard.unwrap_or(false),
                () = push.1.notified() => continue,  // other cards
            };
            wait = if heard { Duration::from_secs(2) } else { (wait * 2).min(Duration::from_secs(300)) };
            tokio::select! {
                () = tokio::time::sleep(wait) => {}
                () = push.1.notified() => {}
            }
        }
    });
}

/// Asks for every notice since the last one shown; `poll`: what is there already, then the end.
async fn ask(base: &reqwest::Url, dir: &Path, shown: Option<&(u64, String)>, poll: bool) -> Result<reqwest::Response, String> {
    let mut topics = vec![topic(dir).map_err(|e| e.to_string())?];
    topics.extend(cards(dir));
    let mut url = base.join(&format!("{}/json", topics.join(","))).map_err(|e| e.to_string())?;
    if poll {
        url.query_pairs_mut().append_pair("poll", "1");
    }
    url.query_pairs_mut().append_pair("since", &shown.map_or("12h".into(), |(time, _)| time.to_string()));
    let client = crate::bank_client()?.connect_timeout(Duration::from_secs(10)).read_timeout(if poll { Duration::from_secs(10) } else { SILENCE }).build().map_err(|e| e.to_string())?;
    // the URL in an error of the client has the topics in it
    client.get(url).send().await.map_err(|_| "no push server")?.error_for_status().map_err(|_| "refused".into())
}

fn showed(dir: &Path, n: &Notice) {
    let _ = std::fs::write(dir.join(LAST_FILE), format!("{} {}", n.time, n.id));
}

/// The notices that came while the app was closed, each once, for the job that shows them.
pub async fn waiting(base: &reqwest::Url, dir: &Path) -> Result<Vec<Notice>, String> {
    let shown = last(dir);
    let mut r = ask(base, dir, shown.as_ref(), true).await?;
    let (mut buffer, mut found) = (Vec::new(), Vec::new());
    while let Some(piece) = r.chunk().await.map_err(|_| "cut off")? {
        found.extend(notices(&mut buffer, &piece).into_iter().filter(|n| shown.as_ref().is_none_or(|(_, id)| *id != n.id)));
        if found.len() > MOST_WAITING {
            found.drain(..found.len() - MOST_WAITING);
        }
    }
    if let Some(n) = found.last() {
        showed(dir, n);
    }
    Ok(found)
}

async fn hear(app: &tauri::AppHandle, dir: &Path) -> Result<bool, String> {
    let Some(base) = app.state::<Push>().0.clone() else { return Ok(false) };
    let shown = last(dir);
    let mut r = ask(&base, dir, shown.as_ref(), false).await?;
    let mut buffer = Vec::new();
    while let Ok(Some(piece)) = r.chunk().await {
        for n in notices(&mut buffer, &piece) {
            if shown.as_ref().is_some_and(|(_, id)| *id == n.id) {
                continue; // from the same second as the last one
            }
            let _ = app.notification().builder().title(&n.title).body(&n.message).show();
            let _ = app.emit_to("main", "push", &n);
            showed(dir, &n);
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
    fn the_cards_it_listens_for() {
        let dir = std::env::temp_dir().join(format!("difme-push-cards-{}", std::process::id()));
        let (a, b) = (format!("difme-card-{}", "A".repeat(26)), format!("difme-card-{}", "B7".repeat(13)));
        let push = Push(None, Default::default());
        hear_cards(&push, &dir, vec![b.clone(), a.clone(), b.clone()]).unwrap();
        assert_eq!(cards(&dir), [a.clone(), b]);
        for bad in ["difme-card-x", "difme-0123456789abcdef0123456789abcdef", &format!("{a},other"), &format!("{a}/json?x")] {
            assert!(hear_cards(&push, &dir, vec![bad.to_string()]).is_err(), "{bad}");
        }
        hear_cards(&push, &dir, vec![]).unwrap();
        assert!(cards(&dir).is_empty() && last(&dir).is_none());
        std::fs::write(dir.join(LAST_FILE), "abc").unwrap(); // from before: only an id
        assert!(last(&dir).is_none());
        std::fs::write(dir.join(LAST_FILE), "1798200000 abc").unwrap();
        assert_eq!(last(&dir).unwrap(), (1_798_200_000, "abc".into()));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn notices_come_whole_however_they_are_cut() {
        let text = b"{\"id\":\"a1\",\"event\":\"open\"}\nnot json\n{\"id\":\"b2\",\"time\":7,\"event\":\"message\",\"title\":\"T\",\"message\":\"M\"}\n{\"id\":\"../x\",\"event\":\"message\"}\n{\"id\":\"c3\"";
        for cut in 0..text.len() {
            let mut b = Vec::new();
            let mut got = notices(&mut b, &text[..cut]);
            got.extend(notices(&mut b, &text[cut..]));
            assert_eq!(got, [Notice { id: "b2".into(), time: 7, title: "T".into(), message: "M".into() }], "cut at {cut}");
            assert_eq!(b, b"{\"id\":\"c3\"");
        }
        let mut b = Vec::new();
        assert!(notices(&mut b, &vec![b'x'; LONGEST_LINE + 1]).is_empty() && b.is_empty());
    }
}

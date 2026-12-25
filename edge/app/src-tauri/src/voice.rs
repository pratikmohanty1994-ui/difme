//! Voice (ADR-048): what the person says is turned into words on this phone, by whisper.cpp, and goes nowhere else. The
//! sound is never written to storage; the model is downloaded once, when the person turns voice on, from a fixed
//! revision, and used only if its digest is the one named here. This module hears; it decides and does nothing.
//! The engine is only in builds with the feature `voice` (OfferMate's); in others every command says so.

use serde::Serialize;
use sha2::{Digest, Sha256};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use tauri::{Emitter, Manager, Window};

const FROM: &str = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/";
const RATE: usize = 16_000;
/// The longest thing said at once, and the shortest worth hearing.
const MOST: usize = 20 * RATE;
const LEAST: usize = RATE / 3;
/// Quieter than this all through, nobody spoke: a model asked to read silence makes words up.
const QUIET: f32 = 0.004;

/// What the person speaks. Hindi (and Hindi mixed with English) is written down in English, which the app reads.
#[derive(Clone, Copy, PartialEq, Debug)]
enum Lang {
    English,
    Hindi,
}

struct Model {
    file: &'static str,
    sha256: &'static str,
    bytes: u64,
}

impl Lang {
    fn of(s: &str) -> Result<Lang, String> {
        match s {
            "en" => Ok(Lang::English),
            "hi" => Ok(Lang::Hindi),
            _ => Err("unknown language".into()),
        }
    }

    fn model(self) -> Model {
        match self {
            Lang::English => Model { file: "ggml-base-q5_1.bin", sha256: "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898", bytes: 59_707_625 },
            Lang::Hindi => Model { file: "ggml-small-q5_1.bin", sha256: "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", bytes: 190_085_487 },
        }
    }
}

#[derive(Default)]
pub struct Voice {
    fetching: AtomicBool,
    stop: AtomicBool,
    #[cfg(feature = "voice")]
    engine: std::sync::Mutex<Option<(&'static str, whisper_rs::WhisperContext)>>,
}

#[derive(Serialize)]
pub struct Status {
    /// Whether this build can hear at all.
    can: bool,
    english: bool,
    hindi: bool,
    fetching: bool,
}

#[derive(Clone, Serialize)]
struct Progress {
    done: u64,
    of: u64,
}

fn folder(w: &Window) -> Result<PathBuf, String> {
    Ok(w.app_handle().path().app_data_dir().map_err(|e| e.to_string())?.join("voice"))
}

/// The model file is there in full; its digest was checked before it got this name.
fn there(dir: &Path, l: Lang) -> bool {
    let m = l.model();
    std::fs::metadata(dir.join(m.file)).is_ok_and(|f| f.is_file() && f.len() == m.bytes)
}

#[cfg_attr(not(feature = "voice"), allow(dead_code))]
fn digest(path: &Path) -> std::io::Result<String> {
    let (mut f, mut h, mut buf) = (std::fs::File::open(path)?, Sha256::new(), vec![0u8; 1 << 16]);
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            return Ok(h.finalize().iter().map(|b| format!("{b:02x}")).collect());
        }
        h.update(&buf[..n]);
    }
}

#[tauri::command]
pub fn voice_status(window: Window, voice: tauri::State<'_, Voice>) -> Result<Status, String> {
    let dir = folder(&window)?;
    Ok(Status { can: cfg!(feature = "voice"), english: there(&dir, Lang::English), hindi: there(&dir, Lang::Hindi), fetching: voice.fetching.load(Ordering::Acquire) })
}

/// Downloads the model for a language, telling the window how far it is (`voice-progress`).
#[tauri::command]
pub async fn voice_fetch(window: Window, voice: tauri::State<'_, Voice>, language: String) -> Result<(), String> {
    if !cfg!(feature = "voice") {
        return Err("Voice isn't in this version of the app.".into());
    }
    let (lang, dir) = (Lang::of(&language)?, folder(&window)?);
    if there(&dir, lang) {
        return Ok(());
    }
    if voice.fetching.swap(true, Ordering::AcqRel) {
        return Err("It's already downloading.".into());
    }
    voice.stop.store(false, Ordering::Release);
    let got = fetch(&window, &voice.stop, &dir, &lang.model()).await;
    voice.fetching.store(false, Ordering::Release);
    got
}

async fn fetch(window: &Window, stop: &AtomicBool, dir: &Path, m: &Model) -> Result<(), String> {
    use tokio::io::AsyncWriteExt;
    let part = dir.join(format!("{}.part", m.file));
    let got = async {
        std::fs::create_dir_all(dir).map_err(|_| "There's no room on this phone.")?;
        let client = reqwest::Client::builder().https_only(true).connect_timeout(std::time::Duration::from_secs(15)).read_timeout(std::time::Duration::from_secs(30)).build().map_err(|_| "no client")?;
        const AWAY: &str = "The download stopped. Check your connection and try again.";
        let mut r = client.get(format!("{FROM}{}", m.file)).send().await.and_then(reqwest::Response::error_for_status).map_err(|_| AWAY)?;
        let mut f = tokio::fs::File::create(&part).await.map_err(|_| "There's no room on this phone.")?;
        let (mut done, mut told, mut h) = (0u64, 0u64, Sha256::new());
        while let Some(c) = r.chunk().await.map_err(|_| AWAY)? {
            if stop.load(Ordering::Acquire) {
                return Err("Stopped.");
            }
            done += c.len() as u64;
            if done > m.bytes {
                return Err("The download isn't the file it should be. Nothing was kept.");
            }
            h.update(&c);
            f.write_all(&c).await.map_err(|_| "There's no room on this phone.")?;
            if done - told > m.bytes / 100 || done == m.bytes {
                told = done;
                let _ = window.emit_to(window.label(), "voice-progress", Progress { done, of: m.bytes });
            }
        }
        f.sync_all().await.map_err(|_| "There's no room on this phone.")?;
        let sum: String = h.finalize().iter().map(|b| format!("{b:02x}")).collect();
        if done != m.bytes || sum != m.sha256 {
            return Err("The download isn't the file it should be. Nothing was kept.");
        }
        std::fs::rename(&part, dir.join(m.file)).map_err(|_| "There's no room on this phone.")
    }
    .await;
    if got.is_err() {
        let _ = std::fs::remove_file(&part);
    }
    got.map_err(str::to_string)
}

/// Stops a download, or takes the models off the phone when none runs.
#[tauri::command]
pub fn voice_forget(window: Window, voice: tauri::State<'_, Voice>) -> Result<(), String> {
    if voice.fetching.load(Ordering::Acquire) {
        voice.stop.store(true, Ordering::Release);
        return Ok(());
    }
    #[cfg(feature = "voice")]
    if let Ok(mut e) = voice.engine.lock() {
        *e = None;
    }
    match std::fs::remove_dir_all(folder(&window)?) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err("The files couldn't be removed.".into()),
        _ => Ok(()),
    }
}

/// 16 kHz mono samples, 16 bits each, low byte first, as the window recorded them.
fn samples(b64: &str) -> Result<Vec<f32>, String> {
    use base64::Engine;
    if b64.len() > MOST * 2 * 4 / 3 + 8 {
        return Err("That was too long. Say it in a few words.".into());
    }
    let b = base64::engine::general_purpose::STANDARD.decode(b64).map_err(|_| "not a recording")?;
    Ok(b.chunks_exact(2).map(|c| f32::from(i16::from_le_bytes([c[0], c[1]])) / 32768.0).collect())
}

/// Somebody spoke: some tenth of a second is louder than a quiet room.
fn spoken(pcm: &[f32]) -> bool {
    pcm.len() >= LEAST && pcm.chunks(RATE / 10).any(|c| (c.iter().map(|x| x * x).sum::<f32>() / c.len() as f32).sqrt() > QUIET)
}

/// The words, without what the model writes about sounds ("[BLANK_AUDIO]", "(music)").
#[cfg_attr(not(feature = "voice"), allow(dead_code))]
fn words(heard: &str) -> String {
    let (mut out, mut depth) = (String::new(), 0u32);
    for c in heard.chars() {
        match c {
            '[' | '(' => depth += 1,
            ']' | ')' => depth = depth.saturating_sub(1),
            _ if depth == 0 && !c.is_control() => out.push(c),
            _ => {}
        }
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Gets the engine ready while the person starts to speak. An error here is told by `voice_hear`.
#[tauri::command]
pub async fn voice_ready(window: Window, language: String) -> Result<(), String> {
    let (lang, dir) = (Lang::of(&language)?, folder(&window)?);
    blocking(move || with_engine(&window, &dir, lang, |_| Ok(()))).await
}

/// What was said, in English; empty when nothing was. `names` are words of this app the model should expect.
#[tauri::command]
pub async fn voice_hear(window: Window, pcm: String, language: String, names: String) -> Result<String, String> {
    let (lang, dir, pcm) = (Lang::of(&language)?, folder(&window)?, samples(&pcm)?);
    if !spoken(&pcm) {
        return Ok(String::new());
    }
    let names: String = names.chars().filter(|c| !c.is_control()).take(800).collect();
    blocking(move || with_engine(&window, &dir, lang, |e| transcribe(e, lang, &pcm, &names))).await
}

async fn blocking<T: Send + 'static>(f: impl FnOnce() -> Result<T, String> + Send + 'static) -> Result<T, String> {
    tauri::async_runtime::spawn_blocking(f).await.map_err(|_| "Listening failed. Try again.".to_string())?
}

#[cfg(feature = "voice")]
type Engine = whisper_rs::WhisperContext;
#[cfg(not(feature = "voice"))]
struct Engine;

#[cfg(feature = "voice")]
fn with_engine<T>(window: &Window, dir: &Path, lang: Lang, f: impl FnOnce(&Engine) -> Result<T, String>) -> Result<T, String> {
    let m = lang.model();
    if !there(dir, lang) {
        return Err("Voice isn't downloaded yet.".into());
    }
    let voice = window.state::<Voice>();
    let mut e = voice.engine.lock().map_err(|_| "Listening failed. Start the app again.")?;
    if e.as_ref().is_none_or(|(file, _)| *file != m.file) {
        *e = None; // one model in memory at a time
        let path = dir.join(m.file);
        if digest(&path).map_err(|_| "Voice isn't downloaded yet.")? != m.sha256 {
            let _ = std::fs::remove_file(&path);
            return Err("The voice file on this phone was changed, so it was removed. Download it again.".into());
        }
        whisper_rs::install_logging_hooks();
        let ctx = whisper_rs::WhisperContext::new_with_params(&path, whisper_rs::WhisperContextParameters::default()).map_err(|_| "This phone doesn't have enough memory to listen.")?;
        *e = Some((m.file, ctx));
    }
    f(&e.as_ref().ok_or("Listening failed. Try again.")?.1)
}
#[cfg(not(feature = "voice"))]
fn with_engine<T>(_: &Window, _: &Path, _: Lang, _: impl FnOnce(&Engine) -> Result<T, String>) -> Result<T, String> {
    Err("Voice isn't in this version of the app.".into())
}

#[cfg(feature = "voice")]
fn transcribe(ctx: &Engine, lang: Lang, pcm: &[f32], names: &str) -> Result<String, String> {
    use whisper_rs::{FullParams, SamplingStrategy};
    const FAILED: &str = "Listening failed. Try again.";
    let mut p = FullParams::new(SamplingStrategy::Greedy { best_of: 1 });
    p.set_language(Some(if lang == Lang::Hindi { "hi" } else { "en" }));
    p.set_translate(lang == Lang::Hindi);
    p.set_initial_prompt(names);
    p.set_no_context(true);
    p.set_no_timestamps(true);
    p.set_suppress_blank(true);
    p.set_temperature_inc(0.0); // one reading: a second, looser one is where words are made up
    // The model looks at 30 seconds whatever was said. Looking at what there is, 15 at least, hears the same words in a
    // fraction of the time; less than that and it starts to repeat itself. (One step is 320 samples.)
    p.set_audio_ctx((pcm.len() / 320 + 256).clamp(768, 1500) as i32);
    p.set_max_tokens(96);
    p.set_n_threads(std::thread::available_parallelism().map_or(2, |n| n.get().clamp(1, 4)) as i32);
    p.set_print_progress(false);
    p.set_print_realtime(false);
    p.set_print_special(false);
    p.set_print_timestamps(false);
    let mut state = ctx.create_state().map_err(|_| FAILED)?;
    state.full(p, pcm).map_err(|_| FAILED)?;
    Ok(words(&state.as_iter().map(|s| s.to_string()).collect::<String>()))
}
#[cfg(not(feature = "voice"))]
fn transcribe(_: &Engine, _: Lang, _: &[f32], _: &str) -> Result<String, String> {
    Err("Voice isn't in this version of the app.".into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_recording_is_read_as_samples_and_never_too_long() {
        use base64::Engine;
        let b64 = base64::engine::general_purpose::STANDARD.encode([0u8, 0x40, 0, 0xC0]);
        assert_eq!(samples(&b64).unwrap(), vec![0.5, -0.5]);
        assert!(samples("not base64!").is_err());
        assert!(samples(&"A".repeat(MOST * 3)).is_err());
    }

    #[test]
    fn silence_is_not_speech() {
        assert!(!spoken(&vec![0.001; RATE]));
        assert!(!spoken(&vec![0.5; LEAST - 1]));
        let mut one = vec![0.0; RATE];
        one[4_000..6_000].fill(0.1);
        assert!(spoken(&one));
    }

    #[test]
    fn sounds_are_not_words() {
        assert_eq!(words(" [BLANK_AUDIO]"), "");
        assert_eq!(words(" Book a flight (music)  to Goa.\n"), "Book a flight to Goa.");
    }

    #[test]
    fn a_changed_model_file_has_another_digest() {
        let f = std::env::temp_dir().join(format!("difme-voice-{}", std::process::id()));
        std::fs::write(&f, b"abc").unwrap();
        assert_eq!(digest(&f).unwrap(), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        std::fs::remove_file(&f).unwrap();
        assert!(Lang::of("fr").is_err());
        for l in [Lang::English, Lang::Hindi] {
            assert_eq!(l.model().sha256.len(), 64);
        }
    }

    /// The real engine on a recorded request; VOICE_MODELS is the folder with the model and `book.wav`-style raw samples.
    #[cfg(feature = "voice")]
    #[test]
    #[ignore = "needs the model: VOICE_MODELS=<dir> VOICE_PCM=<16 kHz s16le file>"]
    fn hears_a_request() {
        let dir = PathBuf::from(std::env::var("VOICE_MODELS").unwrap());
        let pcm: Vec<f32> = std::fs::read(std::env::var("VOICE_PCM").unwrap()).unwrap().chunks_exact(2).map(|c| f32::from(i16::from_le_bytes([c[0], c[1]])) / 32768.0).collect();
        let ctx = whisper_rs::WhisperContext::new_with_params(dir.join(Lang::English.model().file), whisper_rs::WhisperContextParameters::default()).unwrap();
        println!("{}", transcribe(&ctx, Lang::English, &pcm, "OfferMate, Goa").unwrap());
    }
}

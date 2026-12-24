//! Reads one store page for the shopper, on their own device, when they ask (ADR-045). It is not a crawler: one page per
//! tap, no cookies or sign-in, a truthful User-Agent, only the stores named in DIFME_OFFERMATE_STORES (empty: none), and
//! only what the store's robots.txt allows (RFC 9309). The page goes to the UI as text, which reads its product data.
use reqwest::{Client, Url, header, redirect};
use std::time::Duration;

const AGENT: &str = "OfferMate";
const USER_AGENT: &str = concat!("OfferMate/", env!("CARGO_PKG_VERSION"), " (opened by a shopper; one page)");
const MAX_PAGE: usize = 4 << 20;
const MAX_ROBOTS: usize = 512 << 10; // RFC 9309 §2.5: at least 500 KiB
const MAX_HOPS: usize = 5;
const DEFAULT_STORES: &str = "amazon.in,amzn.in,flipkart.com,fkrt.it,myntra.com,meesho.com,nykaa.com,croma.com,jiomart.com,blinkit.com,zepto.com,zeptonow.com,swiggy.com,bigbasket.com";
/// The banks whose public offer pages the app reads (src/offermate/offers.ts), at most once a day or when asked.
const DEFAULT_BANKS: &str = "sbicard.com,axis.bank.in,kotak.bank.in,rbl.bank.in,hsbc.bank.in";
const NOT_ALLOWED: &str = "This store doesn't let apps read this page.";
const FAILED: &str = "The store's page couldn't be read.";

/// An https URL without credentials or a port, on one of the stores' hosts (or a subdomain).
fn store_url(url: &str, stores: &str) -> Result<Url, String> {
    let u = Url::parse(url).map_err(|_| "Not a link.".to_string())?;
    let host = u.host_str().unwrap_or_default();
    let known = stores.split(',').map(str::trim).filter(|s| !s.is_empty()).any(|s| host == s || host.ends_with(&format!(".{s}")));
    if u.scheme() == "https" && u.username().is_empty() && u.password().is_none() && u.port().is_none() && known {
        Ok(u)
    } else {
        Err("Not a store this app may read.".into())
    }
}

/// Whether `robots` lets `AGENT` fetch `path`: its own groups if any, else the `*` ones; the longest rule wins, allow on a tie.
fn robots_allow(robots: &str, path: &str) -> bool {
    let (mut own, mut any): (Vec<(bool, &str)>, Vec<(bool, &str)>) = (vec![], vec![]);
    let (mut has_own, mut in_own, mut in_any, mut in_agents) = (false, false, false, false);
    for line in robots.lines() {
        let line = line.split('#').next().unwrap_or("").trim();
        let Some((key, value)) = line.split_once(':') else { continue };
        let value = value.trim();
        match key.trim().to_ascii_lowercase().as_str() {
            "user-agent" => {
                if !in_agents {
                    (in_own, in_any) = (false, false);
                }
                in_agents = true;
                in_own |= value.eq_ignore_ascii_case(AGENT);
                in_any |= value == "*";
                has_own |= in_own;
            }
            k @ ("allow" | "disallow") => {
                in_agents = false;
                if !value.is_empty() {
                    if in_own {
                        own.push((k == "allow", value));
                    }
                    if in_any {
                        any.push((k == "allow", value));
                    }
                }
            }
            _ => {}
        }
    }
    let rules = if has_own { own } else { any };
    rules.iter().filter(|(_, p)| matches(p, path)).max_by_key(|(allow, p)| (p.len(), *allow)).is_none_or(|(allow, _)| *allow)
}

/// A robots.txt path pattern: a prefix, where `*` is anything and a final `$` is the end.
fn matches(pattern: &str, path: &str) -> bool {
    let (pattern, to_end) = pattern.strip_suffix('$').map_or((pattern, false), |p| (p, true));
    let mut parts = pattern.split('*');
    let Some(mut rest) = path.strip_prefix(parts.next().unwrap_or("")) else { return false };
    let parts: Vec<&str> = parts.collect();
    for (i, part) in parts.iter().enumerate() {
        if to_end && i == parts.len() - 1 {
            return rest.ends_with(part);
        }
        let Some(at) = rest.find(part) else { return false };
        rest = &rest[at + part.len()..];
    }
    !to_end || rest.is_empty()
}

async fn body(mut r: reqwest::Response, max: usize) -> Result<String, String> {
    let mut out = Vec::new();
    while let Some(chunk) = r.chunk().await.map_err(|_| FAILED.to_string())? {
        if out.len() + chunk.len() > max {
            return Err(FAILED.into());
        }
        out.extend_from_slice(&chunk);
    }
    Ok(String::from_utf8_lossy(&out).into_owned())
}

async fn allowed(client: &Client, u: &Url) -> Result<bool, String> {
    let r = client.get(u.join("/robots.txt").map_err(|_| FAILED.to_string())?).send().await.map_err(|_| FAILED.to_string())?;
    let status = r.status();
    if status.is_client_error() {
        return Ok(true); // RFC 9309 §2.3.1.3: no robots.txt, no restriction
    }
    if !status.is_success() {
        return Ok(false); // unreachable or moved elsewhere: treated as "no"
    }
    let path = u.query().map_or_else(|| u.path().to_string(), |q| format!("{}?{q}", u.path()));
    Ok(robots_allow(&body(r, MAX_ROBOTS).await?, &path))
}

/// Android's own certificate store: the platform verifier needs a Java side this app does not have.
fn client() -> Result<Client, String> {
    let b = Client::builder().user_agent(USER_AGENT).timeout(Duration::from_secs(12)).redirect(redirect::Policy::none());
    let b = if cfg!(target_os = "android") {
        let dir = ["/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"].into_iter().find_map(|d| std::fs::read_dir(d).ok()).ok_or(FAILED)?;
        b.tls_certs_only(dir.flatten().filter_map(|f| std::fs::read(f.path()).ok()).filter_map(|pem| reqwest::Certificate::from_pem(&pem).ok()))
    } else {
        b
    };
    b.build().map_err(|_| FAILED.to_string())
}

/// Opens a store's page, or the tracked link that leads to it, in the shopper's own browser (ADR-046): never in a web view
/// of this app, whose cookies the store doesn't share and where the shopper would type a password into our app.
/// DIFME_OFFERMATE_LINK_HOSTS names the affiliate networks' link hosts, besides the stores.
#[tauri::command]
pub async fn open_store(app: tauri::AppHandle, url: String) -> Result<(), String> {
    let stores = crate::setting("DIFME_OFFERMATE_STORES", option_env!("DIFME_OFFERMATE_STORES"), DEFAULT_STORES);
    let links = crate::setting("DIFME_OFFERMATE_LINK_HOSTS", option_env!("DIFME_OFFERMATE_LINK_HOSTS"), "");
    crate::open_browser(&app, store_url(&url, &format!("{stores},{links}"))?.as_str())
}

#[tauri::command]
pub async fn read_page(url: String) -> Result<String, String> {
    read(&url, &crate::setting("DIFME_OFFERMATE_STORES", option_env!("DIFME_OFFERMATE_STORES"), DEFAULT_STORES)).await
}

/// Reads one public offer page of a bank named in DIFME_OFFERMATE_BANKS (empty: none), under the same rules.
#[tauri::command]
pub async fn read_offers(url: String) -> Result<String, String> {
    read(&url, &crate::setting("DIFME_OFFERMATE_BANKS", option_env!("DIFME_OFFERMATE_BANKS"), DEFAULT_BANKS)).await
}

async fn read(url: &str, hosts: &str) -> Result<String, String> {
    let client = client()?;
    let mut u = store_url(url, hosts)?;
    for _ in 0..MAX_HOPS {
        if !allowed(&client, &u).await? {
            return Err(NOT_ALLOWED.into());
        }
        let r = client.get(u.clone()).header(header::ACCEPT, "text/html").send().await.map_err(|_| FAILED.to_string())?;
        if r.status().is_redirection() {
            let to = r.headers().get(header::LOCATION).and_then(|v| v.to_str().ok()).ok_or(FAILED)?;
            u = store_url(u.join(to).map_err(|_| FAILED.to_string())?.as_str(), hosts)?;
            continue;
        }
        let html = r.headers().get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()).is_some_and(|t| t.starts_with("text/html"));
        return if r.status().is_success() && html { body(r, MAX_PAGE).await } else { Err(FAILED.into()) };
    }
    Err(FAILED.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_stores_pages() {
        for ok in ["https://www.flipkart.com/x/p/itm1?pid=2", "https://amazon.in/dp/B0"] {
            assert!(store_url(ok, DEFAULT_STORES).is_ok(), "{ok}");
        }
        for bad in ["http://amazon.in/", "https://amazon.in.evil.example/", "https://evilamazon.in/", "https://u:p@amazon.in/", "https://amazon.in:8443/", "https://127.0.0.1/", "file:///etc/passwd", "x"] {
            assert!(store_url(bad, DEFAULT_STORES).is_err(), "{bad}");
        }
        assert!(store_url("https://amazon.in/", "").is_err());
        assert!(store_url("https://www.axis.bank.in/offers", DEFAULT_BANKS).is_ok() && store_url("https://www.axis.bank.in/offers", DEFAULT_STORES).is_err());
        assert!(store_url("https://evil.bank.in/", DEFAULT_BANKS).is_err());
        assert!(store_url("https://go.network.example/d?u=x", &format!("{DEFAULT_STORES},network.example")).is_ok());
        assert!(store_url("https://go.network.example/d?u=x", &format!("{DEFAULT_STORES},")).is_err());
    }

    #[test]
    fn robots_rules_are_kept() {
        let r = "User-agent: *\nDisallow: /cart\nDisallow: /*?ref=\nAllow: /cart/help$\n\nUser-agent: other\nUser-agent: offermate\nDisallow: /p/ # no\nAllow: /p/ok\n";
        assert!(!robots_allow(r, "/p/1") && robots_allow(r, "/p/ok/1") && robots_allow(r, "/cart"), "its own group replaces *");
        let any = "User-agent: *\nDisallow: /cart\nDisallow: /*?ref=\nAllow: /cart/help$\n";
        assert!(!robots_allow(any, "/cart/1") && robots_allow(any, "/cart/help") && !robots_allow(any, "/cart/help/2"));
        assert!(!robots_allow(any, "/x?ref=1") && robots_allow(any, "/x?a=1"));
        assert!(!robots_allow("User-agent: *\nDisallow: /", "/x") && robots_allow("User-agent: *\nDisallow:", "/x") && robots_allow("", "/x"));
        assert!(matches("/a*b$", "/axbxb") && !matches("/a*b$", "/axbx") && matches("/a$", "/a") && !matches("/a$", "/ab"));
    }
}

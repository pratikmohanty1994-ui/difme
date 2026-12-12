//! JSON Canonicalization Scheme (RFC 8785) for the documents the verifier digests: the TaskSpec it is handed, the
//! receipt it signs and its evidence. Numbers are limited to integers that an IEEE 754 double holds exactly (no
//! DIFME contract carries fractions), so the ECMAScript number formatting of RFC 8785 §3.2.2.3 reduces to plain
//! decimal digits; anything else is refused rather than formatted differently from other implementations.

use serde_json::Value;
use std::fmt::Write as _;

/// Largest integer an IEEE 754 double represents exactly (2^53 - 1), the bound of RFC 8785's interoperable range.
const MAX_SAFE: u64 = 9_007_199_254_740_991;

#[derive(Debug, PartialEq, Eq)]
pub struct NotCanonicalizable(pub String);

impl std::fmt::Display for NotCanonicalizable {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

/// The canonical form of `v`.
pub fn canonical(v: &Value) -> Result<String, NotCanonicalizable> {
    let mut out = String::new();
    write(v, &mut out)?;
    Ok(out)
}

fn write(v: &Value, out: &mut String) -> Result<(), NotCanonicalizable> {
    match v {
        Value::Null => out.push_str("null"),
        Value::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Value::Number(n) => {
            if let Some(u) = n.as_u64().filter(|u| *u <= MAX_SAFE) {
                write!(out, "{u}").unwrap();
            } else if let Some(i) = n.as_i64().filter(|i| i.unsigned_abs() <= MAX_SAFE) {
                write!(out, "{i}").unwrap();
            } else {
                return Err(NotCanonicalizable(format!("number {n}: only integers within ±(2^53-1)")));
            }
        }
        Value::String(s) => string(s, out),
        Value::Array(a) => {
            out.push('[');
            for (i, x) in a.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                write(x, out)?;
            }
            out.push(']');
        }
        Value::Object(m) => {
            // RFC 8785 §3.2.3: members sorted by their names as UTF-16 code units
            let mut keys: Vec<&String> = m.keys().collect();
            keys.sort_by(|a, b| a.encode_utf16().cmp(b.encode_utf16()));
            out.push('{');
            for (i, k) in keys.into_iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                string(k, out);
                out.push(':');
                write(&m[k], out)?;
            }
            out.push('}');
        }
    }
    Ok(())
}

/// RFC 8785 §3.2.2.2: the short escapes, other controls as lowercase \u00xx, everything else as is.
fn string(s: &str, out: &mut String) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\u{8}' => out.push_str("\\b"),
            '\t' => out.push_str("\\t"),
            '\n' => out.push_str("\\n"),
            '\u{c}' => out.push_str("\\f"),
            '\r' => out.push_str("\\r"),
            c if (c as u32) < 0x20 => write!(out, "\\u{:04x}", c as u32).unwrap(),
            c => out.push(c),
        }
    }
    out.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn members_are_sorted_by_utf16_code_units() {
        // RFC 8785 §3.2.3's example: U+1F600 is the surrogate pair d83d de00, so it sorts before U+FB33 (one unit,
        // 0xfb33) although its code point is higher
        let v = json!({"\u{fb33}": 5, "\u{20ac}": 1, "\u{1f600}": 2, "a": 3, "\r": 4});
        assert_eq!(canonical(&v).unwrap(), "{\"\\r\":4,\"a\":3,\"\u{20ac}\":1,\"\u{1f600}\":2,\"\u{fb33}\":5}");
    }

    #[test]
    fn strings_use_the_short_escapes_and_lowercase_hex() {
        assert_eq!(canonical(&json!("a\"\\\u{8}\t\n\u{c}\r\u{1f}é")).unwrap(), "\"a\\\"\\\\\\b\\t\\n\\f\\r\\u001fé\"");
    }

    #[test]
    fn only_safe_integers_are_numbers() {
        assert_eq!(canonical(&json!([0, -5, 9_007_199_254_740_991u64])).unwrap(), "[0,-5,9007199254740991]");
        assert!(canonical(&json!(1.5)).is_err());
        assert!(canonical(&json!(9_007_199_254_740_992u64)).is_err());
    }

    #[test]
    fn nested_documents_have_no_whitespace() {
        let v: Value = serde_json::from_str("{ \"b\" : [ true , null ], \"a\" : { \"d\" : 1 , \"c\" : \"x\" } }").unwrap();
        assert_eq!(canonical(&v).unwrap(), "{\"a\":{\"c\":\"x\",\"d\":1},\"b\":[true,null]}");
    }
}

//! A strict S-expression reader for the SMT-LIB 2.6 text the verifier hands to its checkers (the buyer's
//! `formal_constraints`, a provider's model values and the commands of a CPC proof). It exists so that nothing a
//! checker would treat as a command — `(include …)`, `(set-option …)`, `(exit)`, an oracle — reaches it unseen:
//! the kernels read the text here first, allow a short list of command heads, and print what they pass on from the
//! parsed tree, never by splicing strings.
//!
//! Lexical rules follow SMT-LIB 2.6 §3.1: `;` comments to end of line, string literals with `""` as the only
//! escape, `|quoted symbols|` that cannot contain `|` or `\`, numerals, decimals, `#x`/`#b` literals, simple
//! symbols and `:keywords`; CPC proofs add `n/d` rationals.

use std::fmt;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Sexp {
    /// A simple or quoted symbol, stored as written (a quoted one keeps its bars).
    Symbol(String),
    /// `:name`
    Keyword(String),
    Numeral(String),
    Decimal(String),
    /// `n/d`, the CPC (Ethos) rational literal
    Rational(String),
    /// `#x…` or `#b…`, as written
    Bits(String),
    /// The literal as written, quotes included.
    Str(String),
    List(Vec<Sexp>),
}

#[derive(Debug, PartialEq, Eq)]
pub struct ParseError {
    pub offset: usize,
    pub message: String,
}

impl fmt::Display for ParseError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} at byte {}", self.message, self.offset)
    }
}

/// Nesting limit: deep enough for any real proof term, shallow enough that recursion cannot exhaust the stack.
const MAX_DEPTH: usize = 512;

/// Reads every top-level expression in `text`.
pub fn parse_all(text: &str) -> Result<Vec<Sexp>, ParseError> {
    let mut r = Reader { s: text.as_bytes(), i: 0 };
    let mut out = Vec::new();
    loop {
        r.skip_blank();
        if r.i == r.s.len() {
            return Ok(out);
        }
        out.push(r.expr(0)?);
    }
}

struct Reader<'a> {
    s: &'a [u8],
    i: usize,
}

impl Reader<'_> {
    fn err<T>(&self, message: impl Into<String>) -> Result<T, ParseError> {
        Err(ParseError { offset: self.i, message: message.into() })
    }

    fn skip_blank(&mut self) {
        while self.i < self.s.len() {
            match self.s[self.i] {
                b' ' | b'\t' | b'\r' | b'\n' => self.i += 1,
                b';' => {
                    while self.i < self.s.len() && self.s[self.i] != b'\n' {
                        self.i += 1;
                    }
                }
                _ => return,
            }
        }
    }

    fn expr(&mut self, depth: usize) -> Result<Sexp, ParseError> {
        if depth > MAX_DEPTH {
            return self.err("nesting too deep");
        }
        match self.s[self.i] {
            b'(' => {
                self.i += 1;
                let mut items = Vec::new();
                loop {
                    self.skip_blank();
                    if self.i == self.s.len() {
                        return self.err("unclosed '('");
                    }
                    if self.s[self.i] == b')' {
                        self.i += 1;
                        return Ok(Sexp::List(items));
                    }
                    items.push(self.expr(depth + 1)?);
                }
            }
            b')' => self.err("unexpected ')'"),
            b'"' => self.string(),
            b'|' => self.quoted_symbol(),
            _ => self.atom(),
        }
    }

    fn string(&mut self) -> Result<Sexp, ParseError> {
        let start = self.i;
        self.i += 1;
        loop {
            match self.s.get(self.i) {
                None => return self.err("unterminated string literal"),
                Some(b'"') if self.s.get(self.i + 1) == Some(&b'"') => self.i += 2,
                Some(b'"') => {
                    self.i += 1;
                    return Ok(Sexp::Str(self.text(start)));
                }
                Some(_) => self.i += 1,
            }
        }
    }

    fn quoted_symbol(&mut self) -> Result<Sexp, ParseError> {
        let start = self.i;
        self.i += 1;
        loop {
            match self.s.get(self.i) {
                None => return self.err("unterminated quoted symbol"),
                Some(b'\\') => return self.err("'\\' inside a quoted symbol"),
                Some(b'|') => {
                    self.i += 1;
                    return Ok(Sexp::Symbol(self.text(start)));
                }
                Some(_) => self.i += 1,
            }
        }
    }

    fn atom(&mut self) -> Result<Sexp, ParseError> {
        let start = self.i;
        while self.i < self.s.len() && !matches!(self.s[self.i], b' ' | b'\t' | b'\r' | b'\n' | b'(' | b')' | b'"' | b'|' | b';') {
            self.i += 1;
        }
        let t = self.text(start);
        let b = t.as_bytes();
        let digits = |x: &[u8]| !x.is_empty() && x.iter().all(u8::is_ascii_digit);
        let numeral = |x: &[u8]| digits(x) && (x.len() == 1 || x[0] != b'0');
        if numeral(b) {
            return Ok(Sexp::Numeral(t));
        }
        if let Some(dot) = t.find('.')
            && numeral(&b[..dot]) && digits(&b[dot + 1..]) {
                return Ok(Sexp::Decimal(t));
            }
        // Ethos (the CPC checker) writes rational constants as `n/d`; SMT-LIB itself never produces one here.
        if let Some(slash) = t.find('/')
            && numeral(&b[..slash]) && digits(&b[slash + 1..]) {
                return Ok(Sexp::Rational(t));
            }
        if let Some(h) = t.strip_prefix("#x")
            && !h.is_empty() && h.bytes().all(|c| c.is_ascii_hexdigit()) {
                return Ok(Sexp::Bits(t));
            }
        if let Some(h) = t.strip_prefix("#b")
            && !h.is_empty() && h.bytes().all(|c| c == b'0' || c == b'1') {
                return Ok(Sexp::Bits(t));
            }
        if let Some(k) = t.strip_prefix(':')
            && !k.is_empty() && k.bytes().all(simple_char) {
                return Ok(Sexp::Keyword(t));
            }
        if !b.is_empty() && !b[0].is_ascii_digit() && b.iter().copied().all(simple_char) {
            return Ok(Sexp::Symbol(t));
        }
        self.i = start;
        self.err(format!("not an SMT-LIB token: {t:?}"))
    }

    fn text(&self, start: usize) -> String {
        // Token boundaries are ASCII bytes, so the slice is valid UTF-8 whenever the input is.
        String::from_utf8_lossy(&self.s[start..self.i]).into_owned()
    }
}

/// SMT-LIB 2.6 §3.1: letters, digits and `~ ! @ $ % ^ & * _ - + = < > . ? /`.
fn simple_char(c: u8) -> bool {
    c.is_ascii_alphanumeric() || b"~!@$%^&*_-+=<>.?/".contains(&c)
}

impl Sexp {
    /// The head symbol of a list, as in `(assert …)`.
    pub fn head(&self) -> Option<&str> {
        match self {
            Sexp::List(items) => match items.first() {
                Some(Sexp::Symbol(s)) => Some(s),
                _ => None,
            },
            _ => None,
        }
    }

    pub fn items(&self) -> &[Sexp] {
        match self {
            Sexp::List(items) => items,
            _ => &[],
        }
    }

    pub fn symbol(&self) -> Option<&str> {
        match self {
            Sexp::Symbol(s) => Some(s),
            _ => None,
        }
    }
}

impl fmt::Display for Sexp {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Sexp::Symbol(s) | Sexp::Keyword(s) | Sexp::Numeral(s) | Sexp::Decimal(s) | Sexp::Rational(s) | Sexp::Bits(s) | Sexp::Str(s) => f.write_str(s),
            Sexp::List(items) => {
                f.write_str("(")?;
                for (i, x) in items.iter().enumerate() {
                    if i > 0 {
                        f.write_str(" ")?;
                    }
                    write!(f, "{x}")?;
                }
                f.write_str(")")
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_and_prints_the_smtlib_lexicon() {
        let text = "; a comment\n(declare-const |x y| Int) (assert (> x 1.50 #x0f #b01 \"a\"\"b\" :named))";
        let all = parse_all(text).unwrap();
        assert_eq!(all.len(), 2);
        assert_eq!(all[0].head(), Some("declare-const"));
        assert_eq!(all[1].to_string(), "(assert (> x 1.50 #x0f #b01 \"a\"\"b\" :named))");
        assert_eq!(all[0].items()[1], Sexp::Symbol("|x y|".into()));
    }

    #[test]
    fn refuses_what_smtlib_does_not_define() {
        for bad in ["(assert x", "x)", "\"open", "|a\\b|", "(0x12)", "(01)", "(#xg)", "(a{b)"] {
            assert!(parse_all(bad).is_err(), "{bad} should be refused");
        }
    }

    #[test]
    fn nesting_is_bounded() {
        let deep = "(".repeat(MAX_DEPTH + 2) + &")".repeat(MAX_DEPTH + 2);
        assert_eq!(parse_all(&deep).unwrap_err().message, "nesting too deep");
        let fine = "(".repeat(MAX_DEPTH) + &")".repeat(MAX_DEPTH);
        assert!(parse_all(&fine).is_ok());
    }
}

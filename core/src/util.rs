//! Small shared helpers. They are plain `pub` in a private module that is not re-exported, so
//! siblings can use them, they stay crate-internal, and `redundant_pub_crate` stays quiet.

use std::time::{SystemTime, UNIX_EPOCH};

#[cfg(test)]
thread_local! {
    static TEST_CLOCK_MS: std::cell::Cell<Option<i64>> = const { std::cell::Cell::new(None) };
}

/// Fixes the time this thread's test sees; `None` goes back to the system clock.
#[cfg(test)]
pub fn set_test_clock(ms: Option<i64>) {
    TEST_CLOCK_MS.set(ms);
}

/// Whole seconds since the Unix epoch. Returns 0 for a clock set before it instead of panicking.
pub fn unix_secs() -> i64 {
    (unix_millis() / 1000) as i64
}

/// Milliseconds since the Unix epoch, used to build unique answer ids.
pub fn unix_millis() -> u128 {
    #[cfg(test)]
    if let Some(ms) = TEST_CLOCK_MS.get() {
        return ms as u128;
    }
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis())
}

/// The value of a tag's `attr` attribute, quoted or not, or `None` when absent. [inner] is the
/// tag's inside (`<` to `>`); the search runs lowercased, the value is read from the original.
pub fn attr_value<'a>(inner: &'a str, attr: &str) -> Option<&'a str> {
    let lower = inner.to_ascii_lowercase();
    let mut search = 0;
    while let Some(found) = lower[search..].find(attr) {
        let at = search + found;
        search = at + attr.len();
        let preceded = at > 0 && lower.as_bytes()[at - 1].is_ascii_whitespace();
        let after = lower[at + attr.len()..].trim_start();
        if !preceded || !after.starts_with('=') {
            continue;
        }
        let value_start = inner.len() - after.len() + 1;
        let value = inner[value_start..].trim_start();
        return match value.chars().next()? {
            q @ ('"' | '\'') => value[1..].split(q).next(),
            _ => value.split(|c: char| c.is_whitespace() || c == '/').next(),
        };
    }
    None
}

/// Remove every `open`..`close` span (inclusive) from `s`, including its contents.
pub fn strip_delimited(s: &str, open: &str, close: &str) -> String {
    let mut out = String::new();
    let mut rest = s;
    while let Some(start) = rest.find(open) {
        out.push_str(&rest[..start]);
        if let Some(end) = rest[start + open.len()..].find(close) {
            rest = &rest[start + open.len() + end + close.len()..];
        } else {
            rest = "";
            break;
        }
    }
    out.push_str(rest);
    out
}

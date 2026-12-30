//! Card HTML sanitizing for on-device rendering and TTS. The watch has no WebView, so these turn
//! AnkiDroid's compiled card HTML into plain text for TTS or a HtmlCompat-safe subset for display.

use std::fmt::Write as _;

use crate::css::{FontSize, VOID_ELEMENTS, parse_font_size};
use crate::util::{attr_value, strip_delimited};

/// Consume a tag from `chars`, which sits just past `<`, up to and including `>`. Returns the raw
/// tag inside, whether it is a closing tag, and its ASCII-lowercased name. An unterminated tag
/// consumes the rest of the input.
fn scan_tag(chars: &mut std::iter::Peekable<std::str::Chars<'_>>) -> (String, bool, String) {
    let mut tag = String::new();
    while let Some(&nc) = chars.peek() {
        chars.next();
        if nc == '>' {
            break;
        }
        tag.push(nc);
    }
    let closing = tag.starts_with('/');
    let name = tag
        .trim_start_matches('/')
        .split(|ch: char| ch.is_whitespace() || ch == '/')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    (tag, closing, name)
}

/// The HTML without what a card never shows: `<script>` blocks, which some note types embed for
/// click behaviour, `<style>` blocks, `[sound:...]` references, the text of `{{tts}}` fields and comments,
/// in which Anki templates hide fields such as `{{Pitch Accent}}`. MathJax becomes readable text.
fn visible_html(raw_html: &str) -> String {
    let html = strip_tag_blocks(raw_html, "script");
    let html = strip_tag_blocks(&html, "style");
    let html = strip_delimited(&html, "<!--", "-->");
    let html = strip_delimited(&html, "[anki:tts", "[/anki:tts]");
    plain_math(&strip_delimited(&html, "[sound:", "]"))
}

#[uniffi::export]
pub fn clean_html(raw_html: String) -> String {
    let visible = visible_html(&raw_html);

    // 1. Strip tags, keeping text. Render furigana <ruby>base<rt>reading</rt></ruby> as
    //    "base(reading)" and discard <rp> fallback parentheses.
    let mut clean = String::new();
    let mut chars = visible.chars().peekable();
    let mut in_rp = false;
    while let Some(c) = chars.next() {
        if c == '<' {
            let (_, closing, name) = scan_tag(&mut chars);
            match name.as_str() {
                "rt" => clean.push(if closing { ')' } else { '(' }),
                "rp" => in_rp = !closing,
                // Table cells get a space so a two-column vocab row reads "語 reading", not
                // "語reading". The row itself breaks on </tr> below.
                "td" | "th" if closing => clean.push(' '),
                "br" => clean.push('\n'),
                // Anki wraps most content in <div>s. Break the line when block elements close so
                // text and TTS do not run together.
                "p" | "div" | "li" | "tr" | "blockquote" | "h1" | "h2" | "h3" | "h4" | "h5"
                | "h6"
                    if closing =>
                {
                    clean.push('\n');
                }
                _ => {}
            }
        } else if !in_rp {
            clean.push(c);
        }
    }

    // 2. Decode HTML entities, named and numeric, once all tags are gone. TTS then does not read
    //    "&#39;" aloud, and apostrophes and dashes come through.
    let decoded = decode_entities(&clean);

    collapse_blank_lines(&decoded).trim().to_string()
}

/// Decode HTML character references in `s`: named and numeric.
///
/// Single pass, so an already-escaped `&amp;lt;` decodes to `&lt;`, not `<`. Unknown or unterminated
/// references are left verbatim.
pub fn decode_entities(s: &str) -> String {
    let mut out = String::new();
    let mut chars = s.chars().peekable();
    while let Some(c) = chars.next() {
        if c != '&' {
            out.push(c);
            continue;
        }
        // Collect the reference body up to ';'. The bound stops a lone '&' scanning the whole string.
        let mut ent = String::new();
        let mut terminated = false;
        for _ in 0..12 {
            match chars.peek() {
                Some(&';') => {
                    chars.next();
                    terminated = true;
                    break;
                }
                Some(&nc) if nc != '&' && !nc.is_whitespace() => {
                    ent.push(nc);
                    chars.next();
                }
                _ => break,
            }
        }
        if let Some(decoded) = decode_entity(&ent).filter(|_| terminated) {
            out.push_str(&decoded);
        } else {
            // Not a reference we recognize: emit it untouched, with the ';' if present.
            out.push('&');
            out.push_str(&ent);
            if terminated {
                out.push(';');
            }
        }
    }
    out
}

/// Resolve a single entity body (the text between `&` and `;`) to its string, or `None` if unknown.
fn decode_entity(ent: &str) -> Option<String> {
    if let Some(rest) = ent.strip_prefix('#') {
        let code = rest
            .strip_prefix(['x', 'X'])
            .map_or_else(|| rest.parse::<u32>().ok(), |hex| u32::from_str_radix(hex, 16).ok())?;
        return char::from_u32(code).map(|c| c.to_string());
    }
    let mapped = match ent {
        "nbsp" => " ",
        "amp" => "&",
        "lt" => "<",
        "gt" => ">",
        "quot" => "\"",
        "apos" => "'",
        "mdash" => "\u{2014}",
        "ndash" => "\u{2013}",
        "hellip" => "\u{2026}",
        "middot" => "\u{00b7}",
        _ => return None,
    };
    Some(mapped.to_string())
}

/// Sanitize card HTML for on-device rendering (e.g. HtmlCompat).
///
/// Keeps formatting tags like <b>, <div> and <font> but removes what a watch cannot render: HTML
/// comments (which hide fields like {{Pitch Accent}}), [sound:...] refs, and <img>, since media is
/// not shipped to the watch. Furigana <ruby>base<rt>reading</rt></ruby> becomes base(reading).
#[uniffi::export]
pub fn html_for_display(raw_html: String) -> String {
    annotate_font_sizes(&normalize_ruby(&visible_html(&raw_html))).trim().to_string()
}

/// The question without the elements that its own markup hides, such as the text behind a
/// `{{hint:}}`. The whole question if nothing else is in it, because a script may show those.
#[uniffi::export]
pub fn question_html(front: String) -> String {
    let shown = without_hidden(&front);
    let has_content = ["<img", "[sound:", "[anki:tts"].iter().any(|media| shown.contains(media))
        || !clean_html(shown.clone()).is_empty();
    if has_content { shown } else { front }
}

/// Drop each element with an inline `display: none`, up to its closing tag.
fn without_hidden(html: &str) -> String {
    let mut out = String::with_capacity(html.len());
    let mut rest = html;
    while let Some(lt) = rest.find('<') {
        let Some(len) = rest[lt..].find('>') else { break };
        let after = lt + len + 1;
        let inner = &rest[lt + 1..after - 1];
        let end = if is_hidden(inner) { closing_end(&rest[after..], inner) } else { None };
        out.push_str(&rest[..end.map_or(after, |_| lt)]);
        rest = &rest[after + end.unwrap_or(0)..];
    }
    out.push_str(rest);
    out
}

fn is_hidden(tag: &str) -> bool {
    !tag.starts_with('/')
        && attr_value(tag, "style").is_some_and(|style| {
            style.split(';').filter_map(|d| d.split_once(':')).any(|(property, value)| {
                property.trim().eq_ignore_ascii_case("display")
                    && value.trim().to_ascii_lowercase().starts_with("none")
            })
        })
}

/// The inside of each tag, with where the tag starts.
pub fn tags(html: &str) -> impl Iterator<Item = (usize, &str)> {
    html.match_indices('<').filter_map(|(at, _)| {
        let inner = &html[at + 1..];
        Some((at, &inner[..inner.find('>')?]))
    })
}

/// Where the element ends that `html` continues after its opening `tag`, past its closing one.
/// `None` when it isn't closed.
pub fn closing_end(html: &str, tag: &str) -> Option<usize> {
    let name = tag.split([' ', '\n', '\t', '/']).next().unwrap_or("").to_ascii_lowercase();
    if VOID_ELEMENTS.contains(&name.as_str()) {
        return Some(0);
    }
    let lower = html.to_ascii_lowercase();
    let (open, close) = (format!("<{name}"), format!("</{name}"));
    let mut depth = 1;
    let mut at = 0;
    while let Some(lt) = lower[at..].find('<') {
        let start = at + lt;
        at = start + 1;
        let is_tag = |prefix: &str| {
            lower[start..]
                .strip_prefix(prefix)
                .is_some_and(|left| left.starts_with(|c: char| !c.is_ascii_alphanumeric()))
        };
        if is_tag(&open) {
            depth += 1;
        } else if is_tag(&close) {
            depth -= 1;
            if depth == 0 {
                return lower[start..].find('>').map(|len| start + len + 1);
            }
        }
    }
    None
}

/// Extract just the answer portion of a card's back.
///
/// Anki emits the question, then `<hr id=answer>`, then the answer. This returns everything after
/// that marker, or the whole string if it is absent. The watch feeds the result through
/// [`html_for_display`] or [`clean_html`].
///
/// The marker is usually unquoted (`id=answer`) but some templates quote it (`id="answer"` or
/// `id='answer'`). All three are accepted, so a quoted marker does not leave the question and the
/// answer both showing on the watch. It splits at the earliest marker found.
#[uniffi::export]
pub fn answer_html(back: String) -> String {
    let marker =
        ["id=answer", "id=\"answer\"", "id='answer'"].iter().filter_map(|m| back.find(m)).min();
    if let Some(marker) = marker
        && let Some(rel_end) = back[marker..].find('>')
    {
        return back[marker + rel_end + 1..].to_string();
    }
    back
}

/// [`answer_html`] for a page of its own: with the style sheets before it, and inside the elements
/// that the whole back is in.
#[uniffi::export]
pub fn answer_page(back: String) -> String {
    let answer = answer_html(back.clone());
    let before = strip_tag_blocks(&back[..back.len() - answer.len()], "script");
    let mut page = String::new();
    for (at, tag) in tags(&before) {
        let after = at + tag.len() + 2;
        let end = closing_end(&before[after..], tag);
        let is_style = tag.get(..5).is_some_and(|name| name.eq_ignore_ascii_case("style"));
        if is_style || (end.is_none() && tag.starts_with(|c: char| c.is_ascii_alphabetic())) {
            page.push_str(&before[at..after + end.unwrap_or(0)]);
        }
    }
    page + &answer
}

/// Wrap card text runs in `<annotation fs=...>` tags carrying each element's effective font-size
/// scale, for the watch's native renderer: Android's HTML import drops font-size styles, but
/// Compose turns `<annotation key=value>` into string annotations, which the watch converts to
/// font-size spans. The converter ends every open annotation at the first closing tag it sees, so
/// each run of text between two tags gets its own. Scales are relative to the 18px the bitmap page's
/// body uses, so the two render paths size the same card alike.
fn annotate_font_sizes(html: &str) -> String {
    let lower = html.to_ascii_lowercase();
    if !lower.contains("font-size") && !lower.contains("<font") {
        return html.to_string();
    }
    let mut out = String::with_capacity(html.len() + 64);
    // The open elements with their effective scale.
    let mut stack: Vec<(String, f32)> = Vec::new();
    let scale = |stack: &[(String, f32)]| stack.last().map_or(1.0, |(_, scale)| *scale);
    let mut rest = html;
    while let Some(lt) = rest.find('<') {
        push_scaled(&mut out, &rest[..lt], scale(&stack));
        let Some(len) = rest[lt..].find('>') else {
            out.push_str(&rest[lt..]);
            return out;
        };
        let tag = &rest[lt..=lt + len];
        rest = &rest[lt + len + 1..];
        out.push_str(tag);
        let inner = &tag[1..tag.len() - 1];
        let name = inner
            .trim_start_matches('/')
            .split(|c: char| c.is_whitespace())
            .next()
            .unwrap_or("")
            .to_ascii_lowercase();
        if inner.starts_with('!') || name.is_empty() {
            continue;
        }
        if inner.starts_with('/') {
            if let Some(open) = stack.iter().rposition(|(open_name, _)| *open_name == name) {
                stack.truncate(open);
            }
        } else if !inner.ends_with('/') && !VOID_ELEMENTS.contains(&name.as_str()) {
            let parent = scale(&stack);
            let size = tag_font_size(inner, &name);
            stack.push((name, size.map_or(parent, |s| s.scale_in(parent))));
        }
    }
    push_scaled(&mut out, rest, scale(&stack));
    out
}

// Text without a size keeps the exact 1.0 it started from.
#[expect(clippy::float_cmp, reason = "the unscaled text's scale is exactly 1.0")]
fn push_scaled(out: &mut String, text: &str, scale: f32) {
    if scale == 1.0 || text.trim().is_empty() {
        out.push_str(text);
    } else {
        let _ = write!(out, "<annotation fs=\"{}\">{text}</annotation>", format_scale(scale));
    }
}

/// A scale factor without trailing zeros: 2.0 gives "2" and 2.2222 gives "2.222".
fn format_scale(v: f32) -> String {
    format!("{v:.3}").trim_end_matches('0').trim_end_matches('.').to_string()
}

/// The font size an opening tag sets: the `style` attribute's font-size, or the legacy
/// `<font size=N>` ladder. `None` when the tag carries no size.
fn tag_font_size(inner: &str, name: &str) -> Option<FontSize> {
    if let Some(style) = attr_value(inner, "style")
        && let Some((_, value)) = style.split(';').find_map(|d| {
            d.split_once(':').filter(|(p, _)| p.trim().eq_ignore_ascii_case("font-size"))
        })
    {
        return parse_font_size(value);
    }
    if name == "font"
        && let Some(size) = attr_value(inner, "size")
        && let Some(n) = size.trim().parse::<u32>().ok()
        && let Some(px) = [10.0, 13.0, 16.0, 18.0, 24.0, 32.0, 48.0].get(n.checked_sub(1)? as usize)
    {
        return Some(FontSize::Px(*px));
    }
    None
}

/// Turn Anki's MathJax spans (`\(...\)`, `\[...\]`) into readable text. The bitmap path typesets
/// real math; this only keeps the native fallback and TTS from showing raw TeX.
fn plain_math(s: &str) -> String {
    if !s.contains("\\(") && !s.contains("\\[") {
        return s.to_string();
    }
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    loop {
        let open = [rest.find("\\("), rest.find("\\[")].into_iter().flatten().min();
        let Some(start) = open else {
            out.push_str(rest);
            return out;
        };
        let (close, open_len) =
            if rest[start..].starts_with("\\(") { ("\\)", 2) } else { ("\\]", 2) };
        out.push_str(&rest[..start]);
        let body_start = start + open_len;
        let Some(body_end) = rest[body_start..].find(close) else {
            out.push_str(&rest[start..]);
            return out;
        };
        out.push_str(&tex_to_text(&rest[body_start..body_start + body_end]));
        rest = &rest[body_start + body_end + 2..];
    }
}

/// TeX source as readable text: fractions and roots restructured, the common symbols as
/// characters, and the remaining backslash commands as their bare names.
fn tex_to_text(tex: &str) -> String {
    let mut out = String::with_capacity(tex.len());
    let chars: Vec<char> = tex.chars().collect();
    let brace_group = |at: &mut usize| -> String {
        // *at is on the '{'; returns the group's content, with the groups inside it still in
        // braces, and leaves *at past the closing '}'.
        if chars.get(*at) != Some(&'{') {
            return String::new();
        }
        let mut depth = 0;
        let mut group = String::new();
        while let Some(&c) = chars.get(*at) {
            *at += 1;
            match c {
                '{' => depth += 1,
                '}' => {
                    depth -= 1;
                    if depth == 0 {
                        break;
                    }
                }
                _ => {}
            }
            // The brace that opens the group itself is the only one left out.
            if depth > 1 || c != '{' {
                group.push(c);
            }
        }
        group
    };
    let mut i = 0;
    while let Some(&c) = chars.get(i) {
        match c {
            '\\' => {
                i += 1;
                match chars.get(i) {
                    None => {}
                    Some(&next) if next.is_alphabetic() => {
                        let start = i;
                        while chars.get(i).is_some_and(|&c| c.is_alphabetic()) {
                            i += 1;
                        }
                        let word: String = chars[start..i].iter().collect();
                        match word.as_str() {
                            "frac" => {
                                let num = tex_to_text(&brace_group(&mut i));
                                let den = tex_to_text(&brace_group(&mut i));
                                let wrap = |g: &str| {
                                    if g.chars()
                                        .any(|c| ['+', '-', '=', '/', '<', '>'].contains(&c))
                                    {
                                        format!("({g})")
                                    } else {
                                        g.to_string()
                                    }
                                };
                                let _ = write!(out, "{}/{}", wrap(&num), wrap(&den));
                            }
                            "sqrt" => {
                                let group = tex_to_text(&brace_group(&mut i));
                                let _ = write!(out, "√({group})");
                            }
                            "begin" | "end" => {
                                brace_group(&mut i);
                            }
                            "left" | "right" => {}
                            _ => out.push_str(
                                MATH_SYMBOLS
                                    .iter()
                                    .find(|(name, _)| *name == word)
                                    .map_or(word.as_str(), |(_, ch)| ch),
                            ),
                        }
                    }
                    Some('\\') => {
                        out.push(' ');
                        i += 1;
                    }
                    Some(&next) if [',', ';', '!', ' ', ':'].contains(&next) => {
                        out.push(' ');
                        i += 1;
                    }
                    Some(&next) => {
                        out.push(next);
                        i += 1;
                    }
                }
            }
            '{' | '}' => i += 1,
            _ => {
                out.push(c);
                i += 1;
            }
        }
    }
    out
}

/// The TeX commands that map to a single character; everything else renders as its bare name.
const MATH_SYMBOLS: &[(&str, &str)] = &[
    ("alpha", "α"),
    ("beta", "β"),
    ("gamma", "γ"),
    ("delta", "δ"),
    ("Delta", "Δ"),
    ("epsilon", "ε"),
    ("zeta", "ζ"),
    ("eta", "η"),
    ("theta", "θ"),
    ("Theta", "Θ"),
    ("iota", "ι"),
    ("kappa", "κ"),
    ("lambda", "λ"),
    ("Lambda", "Λ"),
    ("mu", "μ"),
    ("nu", "ν"),
    ("xi", "ξ"),
    ("pi", "π"),
    ("Pi", "Π"),
    ("rho", "ρ"),
    ("sigma", "σ"),
    ("Sigma", "Σ"),
    ("tau", "τ"),
    ("phi", "φ"),
    ("Phi", "Φ"),
    ("chi", "χ"),
    ("psi", "ψ"),
    ("omega", "ω"),
    ("Omega", "Ω"),
    ("times", "×"),
    ("cdot", "·"),
    ("div", "÷"),
    ("pm", "±"),
    ("mp", "∓"),
    ("le", "≤"),
    ("ge", "≥"),
    ("ne", "≠"),
    ("approx", "≈"),
    ("equiv", "≡"),
    ("infty", "∞"),
    ("sum", "Σ"),
    ("prod", "Π"),
    ("int", "∫"),
    ("partial", "∂"),
    ("in", "∈"),
    ("notin", "∉"),
    ("rightarrow", "→"),
    ("to", "→"),
    ("leftarrow", "←"),
    ("Rightarrow", "⇒"),
    ("ldots", "…"),
    ("cdots", "⋯"),
    ("circ", "∘"),
    ("emptyset", "∅"),
    ("cup", "∪"),
    ("cap", "∩"),
    ("subset", "⊂"),
    ("supset", "⊃"),
    ("neg", "¬"),
];

/// Drop ruby wrapper tags and <img>, render <rt> as parenthesized readings, and discard <rp>
/// fallbacks, while passing every other tag through unchanged.
fn normalize_ruby(s: &str) -> String {
    let mut out = String::new();
    let mut chars = s.chars().peekable();
    let mut in_rp = false;
    while let Some(c) = chars.next() {
        if c == '<' {
            let (tag, closing, name) = scan_tag(&mut chars);
            match name.as_str() {
                "rt" => out.push_str(if closing { ")" } else { "(" }),
                "rp" => in_rp = !closing,
                "ruby" | "rb" | "img" => {}
                _ => {
                    if !in_rp {
                        out.push('<');
                        out.push_str(&tag);
                        out.push('>');
                    }
                }
            }
        } else if !in_rp {
            out.push(c);
        }
    }
    out
}

/// Remove `<tag ...>...</tag>` blocks, inclusive and case-insensitive, such as `<script>` and
/// `<style>`, whose source must never render as card text. ASCII-lowercasing keeps byte offsets
/// because only ASCII bytes change, so indices into `lower` map straight onto `s`.
fn strip_tag_blocks(s: &str, tag: &str) -> String {
    let lower = s.to_ascii_lowercase();
    let open_lc = format!("<{}", tag.to_ascii_lowercase());
    let close_lc = format!("</{}>", tag.to_ascii_lowercase());
    let mut out = String::new();
    let mut i = 0;
    while let Some(rel) = lower[i..].find(&open_lc) {
        let start = i + rel;
        out.push_str(&s[i..start]);
        if let Some(erel) = lower[start..].find(&close_lc) {
            i = start + erel + close_lc.len();
        } else {
            i = s.len(); // unterminated block: drop the rest
            break;
        }
    }
    out.push_str(&s[i..]);
    out
}

/// Collapse runs of blank lines (left behind by stripped comments/media) into a single blank.
fn collapse_blank_lines(s: &str) -> String {
    let mut result = String::new();
    let mut blanks = 0;
    for line in s.lines() {
        if line.trim().is_empty() {
            blanks += 1;
            if blanks == 1 {
                result.push('\n');
            }
        } else {
            blanks = 0;
            result.push_str(line.trim_end());
            result.push('\n');
        }
    }
    result
}

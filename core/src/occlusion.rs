//! The masks over the picture of an image occlusion card. Anki draws them with a script, from hidden
//! elements that describe each one. Everything is measured in parts of the picture's width or
//! height.

use crate::css::normalize_color;
use crate::html::{closing_end, decode_entities, tags};
use crate::util::attr_value;
use std::ops::Range;

/// The element with the picture under the masks.
const PICTURE: &str = "image-occlusion-container";
/// The same of the add-on Image Occlusion Enhanced. Its masks are a picture of their own, in a
/// format that the watch can't draw.
const ADD_ON_PICTURE: &str = "io-wrapper";
/// What does nothing on the watch: the buttons for the masks, and the masks of the add-on.
const LEFT_OUT: [&str; 3] = ["toggle", "io-revl-btn", "io-overlay"];
const NOTE: &str = "<div>[covered picture, look at this card in Anki]</div>";
/// Angles are stored as this many steps to a full turn.
const ANGLE_STEPS: f32 = 10_000.0;
/// Of a text without one, for a picture of the usual size.
const FONT_SIZE: f32 = 0.05;

/// A stretch of a card's side, whose pictures all have the same masks.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct SidePart {
    pub html: String,
    /// The elements that describe them, for [`occlusion_masks`]. Empty when there are none.
    pub masks: String,
}

#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum MaskKind {
    /// Covers what the question asks for.
    Asked,
    /// Covers what another card of the note asks for.
    Other,
    /// Goes around what the question asked for.
    Answer,
}

#[derive(uniffi::Record, Clone, Copy, Debug, PartialEq)]
pub struct MaskPoint {
    pub x: f32,
    pub y: f32,
}

#[derive(uniffi::Enum, Clone, Debug, PartialEq)]
pub enum MaskShape {
    Rect {
        width: f32,
        height: f32,
    },
    Ellipse {
        radius_x: f32,
        radius_y: f32,
    },
    /// Its points are in the picture already, and the mask's own position is their top left.
    Polygon {
        points: Vec<MaskPoint>,
    },
    /// Not a mask but a label, on both sides.
    Text {
        text: String,
        font_size: f32,
    },
}

/// One shape, turned by [`angle`] degrees around its top left corner.
#[derive(uniffi::Record, Clone, Debug, PartialEq)]
pub struct OcclusionMask {
    pub kind: MaskKind,
    pub shape: MaskShape,
    pub left: f32,
    pub top: f32,
    pub angle: f32,
    /// Its own colour as `#rrggbb`.
    pub color: Option<String>,
}

/// Splits [`side`] around the pictures under masks.
#[uniffi::export]
pub fn side_parts(side: String) -> Vec<SidePart> {
    let part = |html: Range<usize>, masks| SidePart { html: side[html].to_string(), masks };
    let mut parts = Vec::new();
    let mut from = 0;
    for (picture, described) in covered_pictures(&side) {
        let masks = shape_tags(described).flat_map(|tag| ["<", tag, ">"]).collect();
        parts.push(part(from..picture.start, String::new()));
        from = picture.end;
        parts.push(part(picture, masks));
    }
    parts.push(part(from..side.len(), String::new()));
    parts
}

/// What the elements in [`masks`] describe, in the order they are drawn.
#[uniffi::export]
pub fn occlusion_masks(masks: String) -> Vec<OcclusionMask> {
    let mut masks: Vec<_> = shape_tags(&masks).filter_map(mask).collect();
    masks.sort_by_key(|mask| mask.kind as u8);
    masks
}

/// [`question`] with a note in place of each picture that would show the answer, because its masks
/// aren't drawn.
pub fn without_uncovered(question: &str, draws_masks: bool) -> String {
    let covered: Vec<_> = covered_pictures(question)
        .into_iter()
        .filter(|(_, described)| draws_masks && is_covered(described))
        .map(|(picture, _)| picture)
        .collect();
    let mut pictures = elements(question, &[PICTURE, ADD_ON_PICTURE]);
    pictures.retain(|picture| !covered.contains(picture));
    replaced(question, &pictures, NOTE)
}

/// [`answer`] of an image occlusion card without [`LEFT_OUT`].
pub fn without_mask_controls(answer: &str) -> String {
    if elements(answer, &[PICTURE, ADD_ON_PICTURE]).is_empty() {
        return answer.to_string();
    }
    replaced(answer, &elements(answer, &LEFT_OUT), "")
}

/// Whether everything that [`described`] asks for has a mask that can be drawn.
fn is_covered(described: &str) -> bool {
    let mut asked = shape_tags(described)
        .filter(|tag| {
            kind(tag) == Some(MaskKind::Asked) && attr_value(tag, "data-shape") != Some("text")
        })
        .peekable();
    asked.peek().is_some() && asked.all(|tag| mask(tag).is_some())
}

/// The elements with a picture under masks, each with the HTML that describes them. That comes
/// before the picture. A back can have a second one, when it repeats the question.
fn covered_pictures(html: &str) -> Vec<(Range<usize>, &str)> {
    let pictures = elements(html, &[PICTURE]);
    let count = pictures.len();
    let mut from = 0;
    let with_masks = |(index, picture): (usize, Range<usize>)| {
        let to = if index + 1 == count { html.len() } else { picture.end };
        let described = &html[from..to];
        from = to;
        (picture, described)
    };
    pictures.into_iter().enumerate().map(with_masks).collect()
}

/// The elements with one of [`ids`], but none that is inside another.
fn elements(html: &str, ids: &[&str]) -> Vec<Range<usize>> {
    let mut found: Vec<Range<usize>> = Vec::new();
    for (at, tag) in tags(html) {
        let is_inside = found.last().is_some_and(|last| at < last.end);
        if !is_inside && attr_value(tag, "id").is_some_and(|id| ids.contains(&id)) {
            let after = at + tag.len() + 2;
            let end = closing_end(&html[after..], tag).map_or(html.len(), |len| after + len);
            found.push(at..end);
        }
    }
    found
}

fn replaced(html: &str, ranges: &[Range<usize>], with: &str) -> String {
    let mut out = html.to_string();
    for range in ranges.iter().rev() {
        out.replace_range(range.clone(), with);
    }
    out
}

/// The insides of the tags with a shape.
fn shape_tags(html: &str) -> impl Iterator<Item = &str> {
    tags(html).map(|(_, tag)| tag).filter(|tag| attr_value(tag, "data-shape").is_some())
}

fn kind(tag: &str) -> Option<MaskKind> {
    attr_value(tag, "class")?.split_whitespace().find_map(|class| match class {
        "cloze" => Some(MaskKind::Asked),
        "cloze-inactive" if attr_value(tag, "data-occludeinactive") == Some("1") => {
            Some(MaskKind::Other)
        }
        "cloze-highlight" => Some(MaskKind::Answer),
        _ => None,
    })
}

fn mask(tag: &str) -> Option<OcclusionMask> {
    let number = |name| attr_value(tag, name).and_then(finite);
    let size = |name| number(name).filter(|value| *value > 0.0);
    let kind = kind(tag)?;
    let left = number("data-left").unwrap_or_default();
    let top = number("data-top").unwrap_or_default();
    let mut angle = number("data-angle").unwrap_or_default() / ANGLE_STEPS * 360.0;
    let shape = match attr_value(tag, "data-shape")? {
        "rect" => MaskShape::Rect { width: size("data-width")?, height: size("data-height")? },
        "ellipse" => MaskShape::Ellipse { radius_x: size("data-rx")?, radius_y: size("data-ry")? },
        "polygon" => {
            // Anki doesn't turn these.
            angle = 0.0;
            MaskShape::Polygon { points: polygon(attr_value(tag, "data-points")?, left, top)? }
        }
        "text" => MaskShape::Text {
            text: decode_entities(attr_value(tag, "data-text")?),
            font_size: size("data-font-size").unwrap_or(FONT_SIZE)
                * size("data-scale").unwrap_or(1.0),
        },
        _ => return None,
    };
    let has_own_color = kind == MaskKind::Other || matches!(shape, MaskShape::Text { .. });
    let color = attr_value(tag, "data-fill").filter(|_| has_own_color).and_then(normalize_color);
    Some(OcclusionMask { kind, shape, left, top, angle, color })
}

/// The points of `x,y x,y ...`, moved so that their top left is at [`left`] and [`top`].
fn polygon(points: &str, left: f32, top: f32) -> Option<Vec<MaskPoint>> {
    let points: Vec<_> = points
        .split_whitespace()
        .map(|point| {
            let (x, y) = point.split_once(',')?;
            Some(MaskPoint { x: finite(x)?, y: finite(y)? })
        })
        .collect::<Option<_>>()?;
    if points.len() < 3 {
        return None;
    }
    let min_x = points.iter().map(|point| point.x).fold(f32::INFINITY, f32::min);
    let min_y = points.iter().map(|point| point.y).fold(f32::INFINITY, f32::min);
    let moved =
        |point: &MaskPoint| MaskPoint { x: point.x - min_x + left, y: point.y - min_y + top };
    Some(points.iter().map(moved).collect())
}

fn finite(value: &str) -> Option<f32> {
    value.trim().parse::<f32>().ok().filter(|value| value.is_finite())
}

//! Image occlusion cards as Anki 26.05 renders them.

use crate::*;

const RECT: &str = r#"<div class="cloze" data-ordinal="1" data-shape="rect" data-left=".1" data-top=".2" data-width=".3" data-height=".1" data-occludeInactive="1" ></div>"#;
const ELLIPSE: &str = r##"<div class="cloze-inactive" data-ordinal="2" data-shape="ellipse" data-left=".5" data-top=".5" data-angle="2500" data-fill="#00ff00" data-rx=".1" data-ry=".2" data-occludeInactive="1" ></div>"##;

fn card(shapes: &str) -> String {
    format!(
        "<div>The heart</div>\n<div style=\"display: none\">{shapes}</div>\n<div id=\"err\"></div>\n\
         <div id=\"image-occlusion-container\">\n    <img src=\"heart.png\">\n    \
         <canvas id=\"image-occlusion-canvas\"></canvas>\n</div>\n\
         <script>anki.imageOcclusion.setup();</script>\n"
    )
}

fn back(shapes: &str) -> String {
    let extra = "<div><button id=\"toggle\">Toggle Masks</button></div>\n<div>Four chambers</div>";
    card(shapes) + extra
}

fn sides(front: &str, draws_masks: bool) -> CardSides {
    reviewer_sides(front.into(), back(RECT), None, 0, vec![], draws_masks)
}

#[test]
fn the_picture_of_a_question_stays_only_with_all_its_masks() {
    let front = card(&(RECT.to_string() + ELLIPSE));
    assert!(sides(&front, true).front.contains("heart.png"));
    assert!(!sides(&front, false).front.contains("heart.png"));
    assert!(sides(&front, false).front.contains("covered picture"));
    assert!(sides(&front, false).back.contains("heart.png"));

    let unknown = RECT.replace("rect", "star");
    let without_size = RECT.replace("data-width=\".3\"", "");
    let label = RECT.replace("rect", "text").replace("data-left", "data-text=\"A\" data-left");
    for shapes in ["", ELLIPSE, &label, &unknown, &without_size, &(RECT.to_string() + &unknown)] {
        assert!(!sides(&card(shapes), true).front.contains("heart.png"), "{shapes}");
    }
}

/// What each picture of [`side`] is called, and how many masks it has.
fn pictures(side: String) -> Vec<(String, usize)> {
    let mut found = Vec::new();
    for part in side_parts(side) {
        let masks = occlusion_masks(part.masks).len();
        let names = part.html.split("src=\"").skip(1).map(|tag| tag.split('"').next().unwrap());
        found.extend(names.map(|name| (name.to_string(), masks)));
    }
    found
}

#[test]
fn only_the_covered_pictures_have_masks() {
    let image = "<img src=\"heart.png\">";
    let front = format!("<img src=\"header.png\">{}<img src=\"extra.png\">", card(RECT))
        .replace(image, &format!("{image}<IMG src=\"copy.png\">"));
    let expected = [("header.png", 0), ("heart.png", 1), ("copy.png", 1), ("extra.png", 0)];

    for container in ["id=\"image-occlusion-container\"", "id='image-occlusion-container'"] {
        let front = front.replace("id=\"image-occlusion-container\"", container);
        let shown = sides(&front, true).front;
        assert_eq!(pictures(shown), expected.map(|(name, masks)| (name.to_string(), masks)));

        let bare = sides(&front.replace("data-width=\".3\"", ""), true).front;
        let left = pictures(bare).into_iter().map(|(name, _)| name).collect::<Vec<_>>();
        assert_eq!(left, ["header.png", "extra.png"]);
    }
    let parts = side_parts(front.clone());
    assert_eq!(parts.into_iter().map(|part| part.html).collect::<String>(), front);
}

#[test]
fn a_back_that_repeats_the_question_has_its_own_masks_after_it() {
    let answer = RECT.replace("\"cloze\"", "\"cloze-highlight\"") + ELLIPSE;
    let back = format!("{}<hr id=answer>{}", card(RECT), back(&answer));

    assert_eq!(pictures(back), [("heart.png".into(), 1), ("heart.png".into(), 2)]);
}

#[test]
fn the_picture_of_the_older_add_on_is_not_shown_without_its_masks() {
    let card = "<div id=\"io-header\">The heart</div>\n<div id=\"io-wrapper\">\n  \
        <div id=\"io-overlay\"><img src=\"mask.svg\"></div>\n  \
        <div id=\"io-original\"><img src=\"heart.png\"></div>\n</div>\n\
        <div id=\"io-footer\"></div>";
    let button = "<button id=\"io-revl-btn\" onclick=\"toggle();\">Toggle Masks</button>";
    let sides = reviewer_sides(card.into(), card.to_string() + button, None, 0, vec![], true);

    assert_eq!(
        clean_html(sides.front),
        "The heart\n\n[covered picture, look at this card in Anki]"
    );
    assert_eq!(clean_html(sides.back.clone()), "The heart");
    assert_eq!(pictures(sides.back), [("heart.png".into(), 0)]);
}

#[test]
fn masks_are_drawn_in_ankis_order() {
    let label = r##"<div class="cloze" data-ordinal="0" data-shape="text" data-left=".6" data-top=".7" data-text="a &lt; b" data-scale="2" data-font-size=".05" data-fill="#123456" ></div>"##;
    let answer = RECT.replace("\"cloze\"", "\"cloze-highlight\"");
    let masks = occlusion_masks(format!("{answer}{ELLIPSE}{label}"));

    let [text, other, answer] = masks.as_slice() else { panic!("{masks:?}") };
    assert_eq!(text.kind, MaskKind::Asked);
    assert_eq!(text.shape, MaskShape::Text { text: "a < b".into(), font_size: 0.1 });
    assert_eq!(text.color.as_deref(), Some("#123456"));
    assert_eq!(other.kind, MaskKind::Other);
    assert_eq!(other.shape, MaskShape::Ellipse { radius_x: 0.1, radius_y: 0.2 });
    assert_eq!((other.left, other.top, other.angle), (0.5, 0.5, 90.0));
    assert_eq!(other.color.as_deref(), Some("#00ff00"));
    assert_eq!(answer.kind, MaskKind::Answer);
    assert_eq!(answer.shape, MaskShape::Rect { width: 0.3, height: 0.1 });
    assert_eq!(answer.color, None);
}

#[test]
fn the_masks_of_other_cards_show_only_when_the_note_hides_all() {
    let tags = ELLIPSE.replace("data-occludeInactive=\"1\"", "");
    assert_eq!(occlusion_masks(tags), []);
}

#[test]
fn a_polygon_is_moved_to_where_its_mask_is() {
    let polygon = r#"<div class="cloze" data-ordinal="1" data-shape="polygon" data-left=".25" data-top=".5" data-angle="5000" data-points=".5,0 .75,.25 .5,.25" ></div>"#;
    let points = [(0.25, 0.5), (0.5, 0.75), (0.25, 0.75)].map(|(x, y)| MaskPoint { x, y });

    let masks = occlusion_masks(polygon.into());

    assert_eq!(masks[0].shape, MaskShape::Polygon { points: points.to_vec() });
    assert_eq!(masks[0].angle, 0.0);
    for broken in [".5,0 .75,.25", ".5,0 .75 .5,.25", ".5,0 nan,1 .5,.25"] {
        let points = polygon.replace(".5,0 .75,.25 .5,.25", broken);
        assert_eq!(occlusion_masks(points), [], "{broken}");
    }
}

#[test]
fn the_button_for_the_masks_is_left_out() {
    let back = sides(&card(RECT), true).back;
    assert_eq!(clean_html(back), "The heart\n\nFour chambers");
}

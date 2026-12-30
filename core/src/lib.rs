//! wearos-core: the shared Rust core behind the phone and watch apps. All logic (models, the
//! answer buffer, sync serialization, the review state machine, card-HTML sanitizing, and deck
//! hierarchy) lives in the submodules below and is exported to Kotlin via UniFFI.

uniffi::setup_scaffolding!();

mod balance;
mod css;
mod day;
mod db;
mod decks;
mod html;
mod models;
mod occlusion;
mod pool;
mod proto;
mod queue;
mod sched;
mod session;
mod sync;
mod tile;
mod typeanswer;
mod util;

// Re-exports put the whole Rust surface at the crate root. UniFFI records each export at its
// definition site, so the module layout does not change the generated Kotlin API.
// db is re-exported by name so DB_CONN and get_db_connection stay reachable only as `crate::db::...`.
// That keeps them plain `pub` in a private module without tripping `redundant_pub_crate`.
pub use balance::labels_show_load_balancer;
pub use css::*;
pub use day::*;
pub use db::{
    BufferStats, average_answer_time_ms, buffered_answer_stats, get_buffered_answers,
    init_database, record_unplaced_answers, remove_buffered_answers, reviews_since, save_answer,
};
pub use decks::*;
pub use html::*;
pub use models::*;
pub use occlusion::{
    MaskKind, MaskPoint, MaskShape, OcclusionMask, SidePart, occlusion_masks, side_parts,
};
pub use pool::*;
pub use sched::*;
pub use session::*;
pub use sync::*;
pub use tile::*;
pub use typeanswer::*;

#[cfg(test)]
mod tests;

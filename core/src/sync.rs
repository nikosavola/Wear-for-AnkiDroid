//! Serialization for the phone and watch Data Layer transfers.
//!
//! The due batch goes over the wire as protobuf, then zstd. Card HTML is verbose, so a dense deck
//! can pass the Data Layer's ~100 KB DataItem limit and is slow over Bluetooth. Protobuf is far
//! more compact than JSON and zstd compresses this text well. Both live here, so the Kotlin sides
//! only ship bytes.
//!
//! Answers and the deck list are protobuf without zstd, because both lists are tiny and
//! compression would only add framing. Nothing on the wire is JSON.

use crate::models::{CoreError, DeckInfo, WearosAnswer, WearosDueBatch};
use crate::proto;
use std::io::Read;

/// zstd level for the due batch. Payloads are small and infrequent, so a high level is cheap and
/// helps stay under the DataItem cap on dense decks.
const ZSTD_LEVEL: i32 = 19;

/// Cap on the decompressed due-batch size. Real batches are a few hundred KB at most, about 20
/// cards of stripped HTML. zstd trusts the size the frame declares, so a corrupt or hostile payload
/// could otherwise grow to gigabytes and run the watch out of memory.
const MAX_DECOMPRESSED_BYTES: u64 = 32 * 1024 * 1024;

#[uniffi::export]
pub fn serialize_due_batch(batch: WearosDueBatch) -> Result<Vec<u8>, CoreError> {
    Ok(zstd::encode_all(proto::encode_due_batch(batch).as_slice(), ZSTD_LEVEL)?)
}

#[uniffi::export]
pub fn deserialize_due_batch(bytes: Vec<u8>) -> Result<WearosDueBatch, CoreError> {
    // Streaming with a hard ceiling enforces the cap while decompressing, before the allocation.
    let mut proto_bytes = Vec::new();
    let read = zstd::Decoder::new(bytes.as_slice())?
        .take(MAX_DECOMPRESSED_BYTES + 1)
        .read_to_end(&mut proto_bytes)?;
    if read as u64 > MAX_DECOMPRESSED_BYTES {
        return Err(CoreError::SerializationError {
            error_message: format!(
                "due batch decompresses past the {MAX_DECOMPRESSED_BYTES}-byte cap; refusing"
            ),
        });
    }
    proto::decode_due_batch(&proto_bytes)
}

#[uniffi::export]
pub fn serialize_answers(answers: Vec<WearosAnswer>) -> Result<Vec<u8>, CoreError> {
    Ok(proto::encode_answers(answers))
}

#[uniffi::export]
pub fn deserialize_answers(bytes: Vec<u8>) -> Result<Vec<WearosAnswer>, CoreError> {
    proto::decode_answers(&bytes)
}

#[uniffi::export]
pub fn serialize_decks(decks: Vec<DeckInfo>) -> Result<Vec<u8>, CoreError> {
    Ok(proto::encode_decks(decks))
}

#[uniffi::export]
pub fn deserialize_decks(bytes: Vec<u8>) -> Result<Vec<DeckInfo>, CoreError> {
    proto::decode_decks(&bytes)
}

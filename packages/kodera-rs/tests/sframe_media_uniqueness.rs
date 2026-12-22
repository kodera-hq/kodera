//! Sampled RFC 9605 `SFrame` v1 key and nonce uniqueness property tests.
//! Placed under `tests/` so checked-in WASM native source provenance (`src/**`) stays untouched.

#![cfg(feature = "sframe-media")]

use std::collections::BTreeSet;

use kodera_rs::sframe_media::{
    derive_sframe_epoch_root_key, derive_sframe_sender_key, SFrameTrackKind,
};

#[test]
fn per_kid_sender_generation_and_track_keys_and_nonces_are_unique() {
    let secret = [0x42u8; 32];
    let mut derived_keys: BTreeSet<[u8; 32]> = BTreeSet::new();
    let mut derived_salts: BTreeSet<[u8; 12]> = BTreeSet::new();
    let mut counter_nonces: BTreeSet<([u8; 32], [u8; 12])> = BTreeSet::new();

    for epoch in [0u64, 1u64] {
        let root_key = derive_sframe_epoch_root_key(&secret, "!room:kodera.io", epoch).unwrap();
        for ratchet_step in [0u16, 1u16] {
            for device in ["dev-alpha", "dev-beta"] {
                for generation in [1u64, 2u64] {
                    for track in [SFrameTrackKind::Audio, SFrameTrackKind::Video] {
                        let sender_key = derive_sframe_sender_key(
                            &root_key,
                            "!room:kodera.io",
                            epoch,
                            device,
                            generation,
                            track,
                            ratchet_step,
                        )
                        .unwrap();
                        assert!(
                            derived_keys.insert(*sender_key.aead_key()),
                            "collision in aead_key for epoch={epoch} ratchet={ratchet_step} device={device} gen={generation} track={track:?}"
                        );
                        assert!(
                            derived_salts.insert(*sender_key.base_salt()),
                            "collision in base_salt for epoch={epoch} ratchet={ratchet_step} device={device} gen={generation} track={track:?}"
                        );
                        for counter in 0u64..4 {
                            let nonce_pair = (
                                *sender_key.aead_key(),
                                sender_key.nonce_for_counter(counter),
                            );
                            assert!(
                                counter_nonces.insert(nonce_pair),
                                "collision in (aead_key, nonce) for counter={counter}"
                            );
                        }
                    }
                }
            }
        }
    }
    assert_eq!(derived_keys.len(), 32);
    assert_eq!(derived_salts.len(), 32);
    assert_eq!(counter_nonces.len(), 128);
}

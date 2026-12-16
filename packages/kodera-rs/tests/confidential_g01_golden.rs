#![cfg(feature = "native-crypto")]
//! WebCrypto fixtures plus adversarial native driver regressions. All identities are synthetic.
use aes_gcm::{aead::AeadInOut, Aes256Gcm, KeyInit, Nonce, Tag};
use kodera_rs::{confidential_records::*, confidential_room::*, mobile_vault_envelope::*, *};
use serde_json::Value;
use std::{
    cell::{Cell, RefCell},
    collections::BTreeMap,
    future::Future,
    rc::Rc,
    sync::Arc,
    task::{Context, Poll, Wake, Waker},
};
use zeroize::Zeroizing;

fn id(suffix: &str) -> String {
    format!("01950000-0000-7000-8000-{suffix:0>12}")
}
fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}
fn unhex(text: &str) -> Vec<u8> {
    decode_hex(text).unwrap()
}
fn fixture() -> Value {
    serde_json::from_str(include_str!("../vectors/confidential-g01.json")).unwrap()
}
fn vector(name: &str) -> Vec<u8> {
    unhex(fixture()[name].as_str().unwrap())
}
fn vector_fixed<const N: usize>(name: &str) -> [u8; N] {
    vector(name).try_into().unwrap()
}
fn envelope_scope() -> MobileVaultEnvelopeScope {
    MobileVaultEnvelopeScope {
        vault_id: id("a0"),
        account_id: id("a1"),
        org_id: id("a2"),
        membership_id: id("a3"),
        device_key: "24".repeat(32),
    }
}
fn record_scope() -> RoomRecordScope {
    RoomRecordScope {
        owner_id: id("a1"),
        org_id: id("a2"),
        membership_id: id("a3"),
        device_public_key: "24".repeat(32),
        device_id: id("a4"),
        room_id: id("a5"),
    }
}
fn payload(text: &str) -> Vec<u8> {
    format!(
        "{{\"v\":1,\"text\":{},\"attachments\":[]}}",
        serde_json::to_string(text).unwrap()
    )
    .into_bytes()
}
struct TestWake;
impl Wake for TestWake {
    fn wake(self: Arc<Self>) {}
}
fn finish<T>(f: impl Future<Output = T>) -> T {
    let mut f = std::pin::pin!(f);
    let waker = Waker::from(Arc::new(TestWake));
    match f.as_mut().poll(&mut Context::from_waker(&waker)) {
        Poll::Ready(value) => value,
        Poll::Pending => panic!("test store suspended"),
    }
}

#[test]
fn kmve1_webcrypto_key_header_ciphertext_and_rotation_vectors() {
    let scope = envelope_scope();
    let key = derive_mobile_vault_envelope_key(
        &scope,
        7,
        &[0x11; 32],
        &vector_fixed::<32>("sampleSalt32Hex"),
    )
    .unwrap();
    assert_eq!(
        hex(&*key),
        fixture()["envelopeDerivedHex"].as_str().unwrap()
    );
    let record = seal_kmve1_with_entropy(
        &scope,
        7,
        &[0x11; 32],
        &[0x22; 32],
        vector_fixed::<32>("sampleSalt32Hex"),
        vector_fixed::<12>("sampleNonce12Hex"),
    )
    .unwrap();
    assert_eq!(record, vector("kmve1Hex"));
    let opened = open_kmve1(&record, &scope, &[0x11; 32]).unwrap();
    assert_eq!(opened.key_version, 7);
    assert_eq!(*opened.seed32, [0x22; 32]);
    assert_eq!(
        format!("{opened:?}"),
        "OpenedMobileVaultEnvelope([redacted])"
    );
    for _ in 0..2 {
        let (version, rotated) = rotate_kmve1(&record, &scope, &[0x11; 32], &[0x99; 32]).unwrap();
        assert_eq!(version, 8);
        assert_ne!(rotated[10..54], record[10..54]);
        assert_eq!(
            *open_kmve1(&rotated, &scope, &[0x99; 32]).unwrap().seed32,
            [0x22; 32]
        );
        assert!(open_kmve1(&rotated, &scope, &[0x11; 32]).is_err());
    }
    for field in 0..5 {
        let mut wrong = scope.clone();
        match field {
            0 => wrong.vault_id = id("ff"),
            1 => wrong.account_id = id("ff"),
            2 => wrong.org_id = id("ff"),
            3 => wrong.membership_id = id("ff"),
            _ => wrong.device_key = "ff".repeat(32),
        }
        assert_eq!(
            open_kmve1(&record, &wrong, &[0x11; 32]).unwrap_err(),
            MobileVaultEnvelopeError::ScopeMismatch
        );
    }
    assert_eq!(
        open_kmve1(&record, &scope, &[0; 32]).unwrap_err(),
        MobileVaultEnvelopeError::AuthenticationFailed
    );
    for index in 0..record.len() {
        let mut bad = record.clone();
        bad[index] ^= 1;
        assert!(
            open_kmve1(&bad, &scope, &[0x11; 32]).is_err(),
            "byte {index}"
        );
    }
    assert_eq!(
        open_kmve1(&vec![0; MAX_KMVE1_BYTES + 1], &scope, &[0; 32]).unwrap_err(),
        MobileVaultEnvelopeError::Capacity
    );
    let max = seal_kmve1_with_entropy(
        &scope,
        u32::MAX,
        &[0x11; 32],
        &[0x22; 32],
        vector_fixed::<32>("sampleSalt32Hex"),
        vector_fixed::<12>("sampleNonce12Hex"),
    )
    .unwrap();
    assert_eq!(
        rotate_kmve1(&max, &scope, &[0x11; 32], &[0x99; 32]),
        Err(MobileVaultEnvelopeError::Capacity)
    );
    assert_eq!(
        seal_kmve1(&scope, 0, &[0; 32], &[0; 32]),
        Err(MobileVaultEnvelopeError::InvalidInput)
    );
    for bad in ["", "UPPER", "é", "bad\0scope"] {
        let mut wrong = scope.clone();
        wrong.vault_id = bad.to_owned();
        assert!(wrong.validate().is_err());
    }
}

#[test]
fn kvkb1_authentication_provenance_inspection_epoch_and_kwe1_web_vector() {
    let scope = envelope_scope();
    let capsule = vector("kvkb1Hex");
    let header = inspect_kvkb1_capsule_header(
        &capsule,
        &scope.org_id,
        &scope.account_id,
        u64::from(u32::MAX),
    )
    .unwrap();
    assert_eq!(header.salt, vector_fixed::<16>("sampleSalt16Hex"));
    assert_eq!(header.iv, vector_fixed::<12>("sampleNonce12Hex"));
    let archive = open_kvkb1_capsule_with_secret(
        &capsule,
        &scope.org_id,
        &scope.account_id,
        u64::from(u32::MAX),
        &[0x11; 32],
    )
    .unwrap();
    assert_eq!(*archive, vector("kwe1Hex"));
    assert_eq!(&archive[..4], b"KWE1");
    assert_eq!(&archive[20..52], &[0x22; 32]);
    assert_eq!(&archive[56..60], b"KDV1");
    assert_eq!(
        open_kvkb1_capsule_with_secret(
            &capsule,
            &scope.org_id,
            &scope.account_id,
            u64::from(u32::MAX),
            &[0; 32]
        ),
        Err(KeyBackupError::AuthenticationFailed)
    );
    assert_eq!(
        KeyBackupError::AuthenticationFailed.to_string(),
        "key backup authentication failed"
    );
    for kdf in [KeyBackupKdfKind::RecoveryKey, KeyBackupKdfKind::Passphrase] {
        let iterations = if kdf == KeyBackupKdfKind::Passphrase {
            600_000
        } else {
            0
        };
        let good = seal_mobile_kvkb1_capsule_with_secret(
            &scope.org_id,
            &scope.account_id,
            u64::from(u32::MAX),
            kdf,
            iterations,
            &[0x11; 32],
            Some(vector_fixed::<16>("sampleSalt16Hex")),
            &archive,
        )
        .unwrap();
        assert_eq!(
            *open_kvkb1_capsule_with_secret(
                &good,
                &scope.org_id,
                &scope.account_id,
                u64::from(u32::MAX),
                &[0x11; 32]
            )
            .unwrap(),
            *archive
        );
        assert_eq!(
            seal_mobile_kvkb1_capsule_with_secret(
                &scope.org_id,
                &scope.account_id,
                u64::from(u32::MAX) + 1,
                kdf,
                iterations,
                &[0; 32],
                Some(vector_fixed::<16>("zeroSalt16Hex")),
                b"x"
            ),
            Err(KeyBackupError::InvalidEpoch)
        );
    }
    for size in [0, 41, 262_145] {
        assert_eq!(
            inspect_kvkb1_capsule_header(&vec![0; size], &scope.org_id, &scope.account_id, 1),
            Err(KeyBackupError::CapsuleBounds)
        );
    }
    assert_eq!(
        inspect_kvkb1_capsule_header(&capsule, &id("ff"), &scope.account_id, u64::from(u32::MAX)),
        Err(KeyBackupError::OrganisationMismatch)
    );
    assert_eq!(
        inspect_kvkb1_capsule_header(&capsule, &scope.org_id, &id("ff"), u64::from(u32::MAX)),
        Err(KeyBackupError::AccountMismatch)
    );
    assert_eq!(
        inspect_kvkb1_capsule_header(&capsule, &scope.org_id, &scope.account_id, 1),
        Err(KeyBackupError::EpochMismatch)
    );
    assert_eq!(
        inspect_kvkb1_capsule_header(&capsule, &scope.org_id, &scope.account_id, u64::MAX),
        Err(KeyBackupError::InvalidEpoch)
    );
    for iterations in [0, 599_999, 2_000_001, u64::MAX] {
        let header = format!("[\"kodera-zk-key-backup\",1,\"{}\",\"{}\",1,\"passphrase\",{iterations},\"MzMzMzMzMzMzMzMzMzMzMw==\",\"RERERERERERERERE\"]", scope.org_id, scope.account_id);
        let mut bad = b"KVKB1".to_vec();
        bad.extend_from_slice(&(header.len() as u32).to_be_bytes());
        bad.extend_from_slice(header.as_bytes());
        bad.extend_from_slice(&[0; 17]);
        assert_eq!(
            inspect_kvkb1_capsule_header(&bad, &scope.org_id, &scope.account_id, 1),
            Err(KeyBackupError::InvalidKdfParameters)
        );
    }
    let doc: Value = serde_json::from_str(include_str!("../vectors/kvkb1-v1.json")).unwrap();
    for bad in doc["invalid"].as_array().unwrap() {
        use base64::{engine::general_purpose::STANDARD, Engine as _};
        let bytes = STANDARD
            .decode(bad["capsuleBase64"].as_str().unwrap())
            .unwrap();
        assert!(inspect_kvkb1_capsule_header(
            &bytes,
            bad["organisationId"].as_str().unwrap(),
            bad["accountId"].as_str().unwrap(),
            bad["backupEpoch"].as_u64().unwrap()
        )
        .is_err());
    }
    // Host PBKDF2 qualification inputs: exact UTF-8 bytes, including a surrogate pair.
    let vectors = fixture();
    for item in vectors["pbkdf2"].as_array().unwrap() {
        let password = item["passphrase"].as_str().unwrap();
        assert_eq!(hex(password.as_bytes()), item["utf8Hex"].as_str().unwrap());
        assert_eq!(unhex(item["pbkdf2DerivedHex"].as_str().unwrap()).len(), 32);
    }
}

#[test]
fn room_record_webcrypto_vectors_marks_v3_v4_history_aad_and_generation() {
    let scope = record_scope();
    let key = derive_room_history_key(&[0x22; 32], &scope).unwrap();
    assert_eq!(hex(&*key), fixture()["historyDerivedHex"].as_str().unwrap());
    let v3 = open_krm1(&vector("marks3Hex"), &scope, 9, &key).unwrap();
    assert_eq!(
        v3,
        RoomMarks {
            room: 9,
            confirmed: 4,
            stop: None,
            parked: None
        }
    );
    let marks = open_krm1(&vector("marks4Hex"), &scope, 9, &key).unwrap();
    assert_eq!(
        marks.parked.as_ref().unwrap().commit_request_body,
        br#"{"commit":1}"#
    );
    assert_eq!(
        marks.parked.as_ref().unwrap().targets[0].public_key,
        [0x55; 32]
    );
    assert_eq!(
        seal_krm1_with_nonce(&marks, &scope, &key, vector_fixed::<12>("sampleNonce12Hex")).unwrap(),
        vector("marks4Hex")
    );
    for generation in [8, 10, u64::MAX] {
        assert!(open_krm1(&vector("marks4Hex"), &scope, generation, &key).is_err());
    }
    let history = open_kry1(&vector("historyHex"), &scope, &key).unwrap();
    assert_eq!(history[0].message.text, "héllo 🔐");
    assert_eq!(
        seal_kry1_with_nonce(
            &history,
            &scope,
            &key,
            vector_fixed::<12>("sampleNonce12Hex")
        )
        .unwrap(),
        vector("historyHex")
    );
    for field in 0..5 {
        let mut bad = scope.clone();
        match field {
            0 => bad.owner_id = id("ff"),
            1 => bad.org_id = id("ff"),
            2 => bad.membership_id = id("ff"),
            3 => bad.device_public_key = "ff".repeat(32),
            _ => bad.room_id = id("ff"),
        }
        assert!(open_kry1(&vector("historyHex"), &bad, &key).is_err());
        assert!(open_krm1(&vector("marks4Hex"), &bad, 9, &key).is_err());
    }
    let mut duplicate = history.clone();
    duplicate.push(history[0].clone());
    assert!(seal_kry1(&duplicate, &scope, &key).is_err());
    let mut descending = history.clone();
    let mut earlier = history[0].clone();
    earlier.sequence = 3;
    descending.push(earlier);
    assert!(seal_kry1(&descending, &scope, &key).is_err());
    for blob in [vec![0; MAX_KRM1_TOTAL_BYTES + 1], vec![0; 3]] {
        assert!(open_krm1(&blob, &scope, 9, &key).is_err());
    }
    assert_eq!(
        open_kry1(&vec![0; MAX_KRY1_TOTAL_BYTES + 1], &scope, &key),
        Err(ConfidentialRecordError::Capacity)
    );
    let mut too_many = marks.clone();
    too_many.parked.as_mut().unwrap().targets =
        vec![marks.parked.as_ref().unwrap().targets[0].clone(); 129];
    assert_eq!(
        seal_krm1(&too_many, &scope, &key),
        Err(ConfidentialRecordError::Capacity)
    );
    let mut too_big = marks.clone();
    too_big.parked.as_mut().unwrap().commit_request_body = vec![0; ROOM_COMMIT_BODY_MAX_BYTES + 1];
    assert_eq!(
        seal_krm1(&too_big, &scope, &key),
        Err(ConfidentialRecordError::Capacity)
    );
    let mut empty_body = marks.clone();
    empty_body
        .parked
        .as_mut()
        .unwrap()
        .commit_request_body
        .clear();
    assert_eq!(
        empty_body.validate(),
        Err(ConfidentialRecordError::InvalidInput)
    );
    let mut duplicate_target = marks.clone();
    let target = duplicate_target.parked.as_ref().unwrap().targets[0].clone();
    duplicate_target
        .parked
        .as_mut()
        .unwrap()
        .targets
        .push(target);
    assert_eq!(
        duplicate_target.validate(),
        Err(ConfidentialRecordError::InvalidInput)
    );
}

fn seal_history_json(plain: &[u8], scope: &RoomRecordScope, key: &[u8; 32]) -> Vec<u8> {
    let aad = format!(
        "KRY1\0{}\0{}\0{}\0{}\0{}",
        scope.owner_id, scope.org_id, scope.membership_id, scope.device_public_key, scope.room_id
    );
    let nonce = [0x82; 12];
    let mut body = Zeroizing::new(plain.to_vec());
    let tag = Aes256Gcm::new_from_slice(key)
        .unwrap()
        .encrypt_inout_detached(
            &Nonce::from(nonce),
            aad.as_bytes(),
            body.as_mut_slice().into(),
        )
        .unwrap();
    let mut record = b"KRY1".to_vec();
    record.extend_from_slice(&nonce);
    record.extend_from_slice(&body);
    record.extend_from_slice(&tag);
    record
}

#[test]
fn history_partial_secret_decodes_and_short_records_are_rejected() {
    let scope = record_scope();
    let key = derive_room_history_key(&[0x22; 32], &scope).unwrap();
    let attachment = format!(
        r#""attachmentId":"{}","attachmentRef":"{}","name":"private name""#,
        id("c1"),
        id("c2")
    );
    for message in [
        r#"{"text":"private text"}"#.to_owned(),
        r#"{"text":"private text","attachments":false}"#.to_owned(),
        format!(r#"{{"text":"private text","attachments":[{{{attachment},"mime":false}}]}}"#),
        format!(
            r#"{{"text":"private text","attachments":[{{{attachment},"mime":"text/plain","size":false}}]}}"#
        ),
        format!(
            r#"{{"text":"private text","attachments":[{{{attachment},"mime":"text/plain","size":1,"unknown":true}}]}}"#
        ),
    ] {
        let plain = Zeroizing::new(format!(
            r#"[{{"sequence":1,"senderDeviceId":"{}","own":false,"message":{message}}}]"#,
            id("b")
        ));
        let record = seal_history_json(plain.as_bytes(), &scope, &key);
        assert_eq!(
            open_kry1(&record, &scope, &key),
            Err(ConfidentialRecordError::InvalidHeader)
        );
    }
    for length in 0..32 {
        assert_eq!(
            open_kry1(&vec![0; length], &scope, &key),
            Err(ConfidentialRecordError::InvalidInput)
        );
    }
    // Exactly 32 bytes can authenticate an empty body; JSON validation still refuses it.
    let empty = seal_history_json(b"", &scope, &key);
    assert_eq!(empty.len(), 32);
    assert_eq!(
        open_kry1(&empty, &scope, &key),
        Err(ConfidentialRecordError::InvalidHeader)
    );
}

#[test]
fn krh1_and_krs1_are_byte_exact_and_bounded() {
    for magic in [b"KRI1", b"KDR1"] {
        let mut nested = vec![0; 109];
        nested[..4].copy_from_slice(magic);
        let record = wrap_krh1(42, &nested).unwrap();
        assert_eq!(&record[..12], b"KRH1\0\0\0\0\0\0\0*");
        assert_eq!(unwrap_krh1(&record).unwrap(), (42, nested.as_slice()));
        assert!(wrap_krh1(u64::MAX, &nested).is_err());
    }
    // Existing Web writer uses STOP_CODES.indexOf(stop) + 1.
    for (stop, byte) in [
        (RoomStop::ReAdmissionRequired, 1),
        (RoomStop::CatchUpRequired, 2),
    ] {
        assert_eq!(encode_krs1(stop), [b'K', b'R', b'S', b'1', byte]);
        assert_eq!(decode_krs1(&encode_krs1(stop)), Ok(stop));
    }
    assert!(decode_krs1(b"KRS1\0").is_err());
    assert!(decode_krs1(b"KRS1\x01\0").is_err());
    assert!(unwrap_krh1(&vec![0; MAX_KRH1_KDR1_BYTES + 1]).is_err());
    let mut too_big = vec![0; MAX_KRH1_KRI1_BYTES + 1];
    too_big[..4].copy_from_slice(b"KRH1");
    too_big[12..16].copy_from_slice(b"KRI1");
    assert!(unwrap_krh1(&too_big).is_err());
}

#[test]
fn text_counts_utf16_units_and_validates_every_attachment_field() {
    for text in ["a".repeat(4000), "é".repeat(4000), "🔐".repeat(2000)] {
        assert!(parse_application_payload(&payload(&text)).is_ok());
        assert!(parse_application_payload(&payload(&(text + "x"))).is_err());
    }
    for bytes in [
        payload(""),
        b"KMA1\x01legacy".to_vec(),
        b"\xff\xfe".to_vec(),
        br#"{"v":1,"text":"\ud800","attachments":[]}"#.to_vec(),
        br#"{"text":"hello","v":1,"attachments":[]}"#.to_vec(),
    ] {
        assert!(parse_application_payload(&bytes).is_err());
    }
    let attachment = RoomAttachmentMeta {
        attachment_id: id("c1"),
        attachment_ref: id("c2"),
        name: "file 🔐".to_owned(),
        mime: "text/plain".to_owned(),
        size: 1,
    };
    let mut message = RoomMessage {
        text: String::new(),
        attachments: vec![attachment.clone()],
    };
    validate_room_message(&message).unwrap();
    for name in ["".to_owned(), "bad\nname".to_owned(), "🔐".repeat(128)] {
        message.attachments[0].name = name;
        assert!(validate_room_message(&message).is_err());
    }
    message.attachments[0] = attachment.clone();
    message.attachments[0].mime = "Text/Plain".to_owned();
    assert!(validate_room_message(&message).is_err());
    message.attachments[0] = attachment.clone();
    message.attachments[0].size = u64::MAX;
    assert!(validate_room_message(&message).is_err());
    message.attachments = vec![attachment; 5];
    assert!(validate_room_message(&message).is_err());
}

#[test]
fn boundary_protection_is_sticky_and_never_grants_plaintext_on_invalid_state() {
    let state = |sender: &str, content: Value| RoomStateValue {
        sender: Some(sender.to_owned()),
        content,
    };
    let creator = "@alice:example.test";
    let ordinary = state(creator, serde_json::json!({}));
    let marked = state(
        creator,
        serde_json::json!({ CONFIDENTIAL_MARKER: "io.kodera.mls.v1" }),
    );
    let encrypted = state(
        creator,
        serde_json::json!({ "algorithm": "io.kodera.mls.v1" }),
    );
    let mut tracker = RoomBoundaryTracker::new();
    assert_eq!(
        tracker.observe("a", None, None, creator, false),
        RoomBoundary::Unknown
    );
    assert!(permits_plaintext(tracker.observe(
        "a",
        Some(&ordinary),
        None,
        creator,
        false
    )));
    assert_eq!(
        tracker.observe("c", Some(&ordinary), None, creator, true),
        RoomBoundary::Community
    );
    assert_eq!(
        tracker.observe("a", Some(&marked), Some(&encrypted), creator, false),
        RoomBoundary::ConfidentialUnavailable
    );
    for creation in [None, Some(&ordinary), Some(&marked)] {
        for encryption in [None, Some(&encrypted)] {
            for community in [false, true] {
                assert!(!permits_plaintext(
                    tracker.observe("a", creation, encryption, creator, community)
                ));
            }
        }
    }
    for (creation, encryption, trusted, community) in [
        (marked.clone(), encrypted.clone(), "invalid", false),
        (marked.clone(), encrypted.clone(), creator, true),
        (
            state("@mallory:example.test", marked.content.clone()),
            encrypted.clone(),
            creator,
            false,
        ),
        (
            marked.clone(),
            state(creator, serde_json::json!({"algorithm":"other"})),
            creator,
            false,
        ),
        (
            marked.clone(),
            state(
                creator,
                serde_json::json!({"algorithm":"io.kodera.mls.v1", "extra":1}),
            ),
            creator,
            false,
        ),
        (
            state(creator, serde_json::json!({ CONFIDENTIAL_MARKER: null })),
            encrypted.clone(),
            creator,
            false,
        ),
    ] {
        let mut t = RoomBoundaryTracker::new();
        assert_eq!(
            t.observe("x", Some(&creation), Some(&encryption), trusted, community),
            RoomBoundary::Invalid
        );
        assert!(!permits_plaintext(t.observe(
            "x",
            Some(&ordinary),
            None,
            creator,
            false
        )));
    }
    tracker.mark_protected("forced");
    assert_eq!(
        tracker.observe("forced", None, None, creator, false),
        RoomBoundary::Invalid
    );
    for boundary in [
        RoomBoundary::Unknown,
        RoomBoundary::Invalid,
        RoomBoundary::ConfidentialUnavailable,
        RoomBoundary::ConfidentialUnverified,
        RoomBoundary::ConfidentialVerified,
    ] {
        assert!(!permits_plaintext(boundary));
    }
    assert!(is_confidential_boundary(RoomBoundary::ConfidentialVerified));
    assert!(!is_confidential_boundary(RoomBoundary::Invalid));
}

#[test]
fn session_classification_requires_exact_roster_own_key_and_pinned_verified_master() {
    let own = SessionRosterEntry {
        device_id: id("a"),
        signing_key: "own-key".to_owned(),
    };
    let other = SessionRosterEntry {
        device_id: id("b"),
        signing_key: "other-key".to_owned(),
    };
    let good = ConfidentialSessionEvidence {
        session_ready: true,
        rekey_required: false,
        roster: vec![own.clone(), other.clone()],
        devices: vec![
            SessionDeviceEvidence {
                device_id: own.device_id.clone(),
                state: DiscoveredDeviceState::Missing,
                signing_key: None,
                master_key: None,
            },
            SessionDeviceEvidence {
                device_id: other.device_id.clone(),
                state: DiscoveredDeviceState::Signed,
                signing_key: Some(other.signing_key.clone()),
                master_key: Some("master".to_owned()),
            },
        ],
        trusted: BTreeMap::from([(other.device_id.clone(), "master".to_owned())]),
        own: Some(own),
    };
    assert_eq!(
        classify_confidential_session(&good),
        RoomBoundary::ConfidentialVerified
    );
    for case in 0..22 {
        let mut e = good.clone();
        match case {
            0 => e.session_ready = false,
            1 => e.roster.clear(),
            2 => e.rekey_required = true,
            3 => e.own = None,
            4 => e.devices.push(e.devices[0].clone()),
            5 => {
                e.devices.pop();
            }
            6 => e.devices[0].device_id = id("ff"),
            7 => e.own.as_mut().unwrap().signing_key = "wrong".to_owned(),
            8 => e.devices[1].state = DiscoveredDeviceState::Invalid,
            9 => e.devices[1].state = DiscoveredDeviceState::Missing,
            10 => e.devices[1].signing_key = None,
            11 => e.devices[1].master_key = None,
            12 => e.devices[1].signing_key = Some("wrong".to_owned()),
            13 => e.trusted.clear(),
            14 => e.own.as_mut().unwrap().device_id = id("ff"),
            15 => {
                e.roster[0].device_id.clear();
                e.devices[0].device_id.clear();
                e.own.as_mut().unwrap().device_id.clear();
            }
            16 => {
                e.roster[0].signing_key.clear();
                e.own.as_mut().unwrap().signing_key.clear();
            }
            17 => {
                e.roster[1].signing_key.clear();
                e.devices[1].signing_key = Some(String::new());
            }
            18 => {
                e.devices[1].master_key = Some(String::new());
                e.trusted.insert(other.device_id.clone(), String::new());
            }
            19 => e.devices[0].signing_key = Some(String::new()),
            20 => e.devices[0].master_key = Some(String::new()),
            _ => e.roster[1] = e.roster[0].clone(),
        }
        let boundary = classify_confidential_session(&e);
        assert_ne!(boundary, RoomBoundary::ConfidentialVerified, "case {case}");
        assert!(!permits_plaintext(boundary));
    }
    let mut duplicated_own = good.clone();
    duplicated_own.roster = vec![good.roster[0].clone(), good.roster[0].clone()];
    duplicated_own.devices[1] = SessionDeviceEvidence {
        device_id: "peer-x".to_owned(),
        state: DiscoveredDeviceState::Invalid,
        signing_key: None,
        master_key: None,
    };
    assert_eq!(
        classify_confidential_session(&duplicated_own),
        RoomBoundary::ConfidentialUnverified
    );
}

#[test]
fn staged_resolution_never_aborts_unknown_timeout_or_unbound_answers() {
    let bytes = b"exact staged commit";
    let digest = sha256(bytes);
    assert_eq!(
        decide_staged_commit_outcome(4, bytes, &StagedCommitOutcome::Unknown),
        StagedCommitDecision::KeepStaged
    );
    let accepted = StagedCommitOutcome::Accepted {
        request_epoch: 4,
        epoch: 5,
        commit_sha256: digest,
        commit_sequence: 7,
    };
    assert_eq!(
        decide_staged_commit_outcome(4, bytes, &accepted),
        StagedCommitDecision::Confirm { sequence: 7 }
    );
    for outcome in [
        StagedCommitOutcome::Accepted {
            request_epoch: 3,
            epoch: 5,
            commit_sha256: digest,
            commit_sequence: 7,
        },
        StagedCommitOutcome::Accepted {
            request_epoch: 4,
            epoch: 6,
            commit_sha256: digest,
            commit_sequence: 7,
        },
        StagedCommitOutcome::Accepted {
            request_epoch: 4,
            epoch: 5,
            commit_sha256: [0; 32],
            commit_sequence: 7,
        },
        StagedCommitOutcome::Accepted {
            request_epoch: 4,
            epoch: 5,
            commit_sha256: digest,
            commit_sequence: u64::MAX,
        },
        StagedCommitOutcome::Refused {
            request_epoch: 4,
            winning_epoch: 4,
            winning_commit_sha256: [1; 32],
            room_epoch: 6,
            recorded: true,
        },
        StagedCommitOutcome::Refused {
            request_epoch: 4,
            winning_epoch: 5,
            winning_commit_sha256: digest,
            room_epoch: 6,
            recorded: true,
        },
        StagedCommitOutcome::Refused {
            request_epoch: 4,
            winning_epoch: 5,
            winning_commit_sha256: [1; 32],
            room_epoch: 4,
            recorded: false,
        },
        StagedCommitOutcome::Refused {
            request_epoch: 4,
            winning_epoch: 5,
            winning_commit_sha256: [1; 32],
            room_epoch: 5,
            recorded: false,
        },
    ] {
        assert_eq!(
            decide_staged_commit_outcome(4, bytes, &outcome),
            StagedCommitDecision::KeepStaged
        );
    }
    for recorded in [true, false] {
        let refused = StagedCommitOutcome::Refused {
            request_epoch: 4,
            winning_epoch: 5,
            winning_commit_sha256: [1; 32],
            room_epoch: 6,
            recorded,
        };
        assert_eq!(
            decide_staged_commit_outcome(4, bytes, &refused),
            StagedCommitDecision::Abort
        );
    }
    assert_eq!(
        decide_staged_commit_outcome(
            4,
            bytes,
            &StagedCommitOutcome::Refused {
                request_epoch: 4,
                winning_epoch: 5,
                winning_commit_sha256: [1; 32],
                room_epoch: 5,
                recorded: true,
            }
        ),
        StagedCommitDecision::Abort
    );
    assert_eq!(
        decide_staged_commit_outcome(u64::MAX, bytes, &accepted),
        StagedCommitDecision::KeepStaged
    );
}

#[derive(Default)]
struct DeviceStore {
    sealed: Vec<u8>,
}
impl MlsDeviceStore for DeviceStore {
    async fn compare_and_swap<'a>(
        &'a mut self,
        write: &'a MlsDeviceWrite<'_>,
    ) -> Result<(), MlsDeviceStoreError> {
        self.sealed = write.sealed.as_bytes().to_vec();
        Ok(())
    }
}
struct Identity {
    scope: RoomRecordScope,
    key: [u8; 32],
    seed: Zeroizing<[u8; 32]>,
    generation: u64,
    sealed: Vec<u8>,
    http: Vec<u8>,
    package: Vec<u8>,
}
impl Identity {
    fn new(suffix: &str, entropy: u8) -> Self {
        let seed = Zeroizing::new([entropy; 32]);
        let scope = MlsDeviceScope::new(
            OrganisationId::parse(&id("a2")).unwrap(),
            RelayId::parse(&id(suffix)).unwrap(),
        );
        let mut store = DeviceStore::default();
        let mut device = finish(OpenMlsDevice::create_and_persist(
            scope,
            suffix.as_bytes(),
            &seed,
            &mut store,
        ))
        .unwrap();
        let device_id = id(&format!("d{suffix}"));
        let key = device.device_key();
        finish(device.admit_and_persist(
            RelayId::parse(&device_id).unwrap(),
            key,
            &seed,
            &mut store,
        ))
        .unwrap();
        let package = finish(device.prepare_key_package_and_persist(&seed, &mut store))
            .unwrap()
            .as_bytes()
            .to_vec();
        let scope = RoomRecordScope {
            owner_id: id("a1"),
            org_id: id("a2"),
            membership_id: id(suffix),
            device_public_key: hex(&key),
            device_id,
            room_id: id("a5"),
        };
        let http = DeviceHttpRecord {
            version: 1,
            record_id: id(&format!("e{suffix}")),
            scope: [
                scope.owner_id.clone(),
                scope.org_id.clone(),
                scope.membership_id.clone(),
                scope.device_public_key.clone(),
            ],
            native_generation: device.generation(),
            sealed_sha256: hex(&sha256(&store.sealed)),
            admission: Some(DeviceHttpAdmission {
                operation_id: id("f1"),
                body_sha256: "11".repeat(32),
                device_id: scope.device_id.clone(),
                response_sha256: "22".repeat(32),
            }),
            pending: None,
            publication: None,
        }
        .encode()
        .unwrap();
        Self {
            scope,
            key,
            seed,
            generation: device.generation(),
            sealed: store.sealed,
            http,
            package,
        }
    }
    fn snapshot(&self) -> RoomDeviceSnapshot<'_> {
        // Host metadata may advance independently; equality with native generation is forbidden.
        RoomDeviceSnapshot {
            public_key: self.key,
            native_generation: self.generation,
            host_generation: self.generation + 5,
            sealed_device: &self.sealed,
            http_record: &self.http,
            marks_generation: 0,
        }
    }
    fn target(&self) -> RoomRosterTarget {
        RoomRosterTarget {
            device_id: self.scope.device_id.clone(),
            public_key: self.key,
        }
    }
    fn peer(&self) -> RoomPeerPackage {
        RoomPeerPackage {
            device_id: self.scope.device_id.clone(),
            public_key: self.key,
            key_package: self.package.clone(),
        }
    }
}
#[derive(Clone, Default)]
struct StoredRoom {
    generation: u64,
    marks_generation: u64,
    epoch: u64,
    cursor: u64,
    checkpoint: Vec<u8>,
    marks: Vec<u8>,
    pending: Vec<RoomPendingSend>,
    history: Option<Vec<u8>>,
}
#[derive(Default)]
struct MockHost {
    stored: RefCell<StoredRoom>,
    roster: RefCell<Vec<RoomRosterTarget>>,
    feed: RefCell<Vec<RoomFeedEnvelope>>,
    head: Cell<u64>,
    revoked: Cell<bool>,
    revoke_after_cas: Cell<bool>,
    revoke_after_cas_checks: Cell<Option<usize>>,
    remaining_authority_checks: Cell<Option<usize>>,
    cancel_after_cas: Cell<bool>,
    cancel_check: Cell<bool>,
    fail: Cell<Option<HostVaultError>>,
    outcome: RefCell<Option<StagedCommitOutcome>>,
    roster_after_cas: RefCell<Option<Vec<RoomRosterTarget>>>,
    events: RefCell<Vec<&'static str>>,
    pin_ok: Cell<bool>,
    verify_ok: Cell<bool>,
    device_generations: RefCell<Option<(u64, u64)>>,
}
#[derive(Clone)]
struct TestHost(Rc<MockHost>);
impl std::ops::Deref for TestHost {
    type Target = MockHost;
    fn deref(&self) -> &MockHost {
        &self.0
    }
}
impl MockHost {
    fn shared(roster: Vec<RoomRosterTarget>) -> TestHost {
        TestHost(Rc::new(Self {
            roster: RefCell::new(roster),
            pin_ok: Cell::new(true),
            verify_ok: Cell::new(true),
            ..Self::default()
        }))
    }
    fn store(&self, req: &RoomCasRequest) -> CasOutcome {
        let mut stored = self.stored.borrow_mut();
        if stored.generation != req.expected_room_generation
            || stored.marks_generation != req.expected_marks_generation
        {
            return CasOutcome::Conflict;
        }
        assert_eq!(req.room_generation, req.expected_room_generation + 1);
        assert_eq!(req.marks_generation, req.expected_marks_generation + 1);
        stored.generation = req.room_generation;
        stored.marks_generation = req.marks_generation;
        stored.epoch = req.epoch;
        stored.cursor = req.cursor;
        stored.checkpoint = req.checkpoint.clone();
        stored.marks = req.marks.clone();
        stored.pending = req.pending_sends.clone();
        if let Some(pin) = &req.history_pin {
            assert_eq!(pin.checkpoint_sha256, sha256(&req.checkpoint));
            stored.history = Some(pin.sealed_history.clone());
        }
        if self.cancel_after_cas.replace(false) {
            self.cancel_check.set(true);
        }
        if self.revoke_after_cas.replace(false) {
            self.revoked.set(true);
        }
        if let Some(checks) = self.revoke_after_cas_checks.take() {
            self.remaining_authority_checks.set(Some(checks));
        }
        if let Some(roster) = self.roster_after_cas.borrow_mut().take() {
            *self.roster.borrow_mut() = roster;
        }
        CasOutcome::Committed(req.acknowledgement())
    }
    fn publish(&self, envelope: RoomFeedEnvelope) {
        self.head.set(self.head.get().max(envelope.sequence));
        self.feed.borrow_mut().push(envelope);
    }
    fn accept(&self, pending: &PendingRoomCommit, sequence: u64) {
        *self.outcome.borrow_mut() = Some(StagedCommitOutcome::Accepted {
            request_epoch: pending.previous_epoch,
            epoch: pending.epoch,
            commit_sha256: sha256(&pending.commit),
            commit_sequence: sequence,
        });
        self.head.set(sequence);
    }
    fn refuse(&self, pending: &PendingRoomCommit) {
        *self.outcome.borrow_mut() = Some(StagedCommitOutcome::Refused {
            request_epoch: pending.previous_epoch,
            winning_epoch: pending.epoch,
            winning_commit_sha256: sha256(b"winning different commit"),
            room_epoch: pending.epoch,
            recorded: true,
        });
    }
}
impl ConfidentialHostVault for TestHost {
    fn check_current(&self) -> Result<bool, HostVaultError> {
        if self.cancel_check.replace(false) {
            return Err(HostVaultError::Cancelled);
        }
        if let Some(checks) = self.remaining_authority_checks.get() {
            if checks == 0 {
                self.remaining_authority_checks.set(None);
                self.revoked.set(true);
            } else {
                self.remaining_authority_checks.set(Some(checks - 1));
            }
        }
        Ok(!self.revoked.get())
    }
    fn current_roster(&self) -> Result<Vec<RoomRosterTarget>, HostVaultError> {
        Ok(self.roster.borrow().clone())
    }
    fn compare_and_swap_initial_room(
        &self,
        req: &InitialRoomCasRequest,
    ) -> Result<CasOutcome, HostVaultError> {
        if let Some(error) = self.fail.take() {
            if error == HostVaultError::CommittedDuringAbort {
                self.store(&req.room);
            }
            return Err(error);
        }
        assert_eq!(
            req.device_host_generation,
            req.expected_device_host_generation + 1
        );
        assert_eq!(
            req.device_native_generation,
            req.expected_device_native_generation + 1
        );
        assert!(req.device_host_generation > req.device_native_generation);
        let rebound = DeviceHttpRecord::decode(&req.device_http_record).unwrap();
        assert_eq!(rebound.native_generation, req.device_native_generation);
        assert_eq!(rebound.sealed_sha256, hex(&sha256(&req.sealed_device)));
        self.device_generations.replace(Some((
            req.device_host_generation,
            req.device_native_generation,
        )));
        let outcome = self.store(&req.room);
        Ok(match outcome {
            CasOutcome::Committed(_) => CasOutcome::Committed(req.acknowledgement()),
            CasOutcome::Conflict => CasOutcome::Conflict,
        })
    }
    fn compare_and_swap_room(&self, req: &RoomCasRequest) -> Result<CasOutcome, HostVaultError> {
        self.events.borrow_mut().push("cas");
        if let Some(error) = self.fail.take() {
            if error == HostVaultError::CommittedDuringAbort {
                self.store(req);
            }
            return Err(error);
        }
        Ok(self.store(req))
    }
    fn current_feed_page(&self, after: u64) -> Result<RoomFeedPage, HostVaultError> {
        Ok(RoomFeedPage {
            page_id: format!("page:{after}:{}", self.head.get()),
            after,
            head: self.head.get(),
            at_head: true,
            envelopes: self
                .feed
                .borrow()
                .iter()
                .filter(|e| e.sequence > after)
                .cloned()
                .collect(),
        })
    }
    fn staged_commit_outcome(
        &self,
        _: &str,
        _: &[u8],
    ) -> Result<StagedCommitOutcome, HostVaultError> {
        Ok(self
            .outcome
            .borrow()
            .clone()
            .unwrap_or(StagedCommitOutcome::Unknown))
    }
    fn pin_history(&self, pin: &HistoryPin) -> Result<bool, HostVaultError> {
        self.events.borrow_mut().push("pin");
        assert!(pin.generation >= pin.expected_generation);
        assert!(!pin.sealed_history.is_empty());
        Ok(self.pin_ok.get())
    }
    fn verify_history_pin(
        &self,
        pin: &HistoryPin,
        ack: &VaultCommitAck,
    ) -> Result<bool, HostVaultError> {
        self.events.borrow_mut().push("verify");
        assert_eq!(pin.checkpoint_sha256, ack.checkpoint_sha256);
        Ok(self.verify_ok.get())
    }
}
fn restore(
    core: &mut ConfidentialRoomCore<TestHost>,
    host: &TestHost,
    identity: &Identity,
) -> Result<(), ConfidentialRoomError> {
    let stored = host.stored.borrow().clone();
    core.restore_room(
        &stored.checkpoint,
        &stored.marks,
        stored.epoch,
        stored.generation,
        stored.marks_generation,
        &identity.seed,
        stored.history.as_deref(),
        &stored.pending,
    )
}
fn envelope(
    kind: RoomEnvelopeKind,
    sender: &Identity,
    epoch: u64,
    sequence: u64,
    ciphertext: Vec<u8>,
) -> RoomFeedEnvelope {
    RoomFeedEnvelope {
        id: id(&format!("{sequence:012x}")),
        kind,
        epoch,
        sequence,
        sender_device_id: sender.scope.device_id.clone(),
        ciphertext,
    }
}

#[test]
fn alice_bob_create_send_restore_rotate_remove_and_history_handoff() {
    let alice = Identity::new("a", 0x61);
    let bob = Identity::new("b", 0x62);
    let roster = vec![alice.target(), bob.target()];
    let a_host = MockHost::shared(roster.clone());
    let b_host = MockHost::shared(roster);
    let mut a = ConfidentialRoomCore::new(a_host.clone(), alice.scope.clone()).unwrap();
    let mut b = ConfidentialRoomCore::new(b_host.clone(), bob.scope.clone()).unwrap();
    let initial = a
        .create_room(&alice.snapshot(), &alice.seed, &[bob.peer()])
        .unwrap()
        .unwrap();
    assert_eq!(initial.previous_epoch, 0);
    assert_eq!(initial.epoch, 1);
    let welcome = envelope(
        RoomEnvelopeKind::Welcome,
        &alice,
        1,
        1,
        initial.welcome.clone().unwrap(),
    );
    b_host.head.set(1);
    b.join_room(&bob.snapshot(), &bob.seed, &welcome).unwrap();
    a_host.accept(&initial, 1);
    a.confirm_staged_commit(&initial.id).unwrap();
    assert_eq!(a.epoch(), Ok(1));
    assert_eq!(b.epoch(), Ok(1));
    let body = payload("Alice → Bob 🔐");
    let sent = a.seal_application_message(&body).unwrap();
    let mut raw_receiver =
        session_from_checkpoint(&b_host.stored.borrow(), &bob, &b_host.roster.borrow());
    let raw = Zeroizing::new(
        raw_receiver
            .open(&MlsCiphertextEnvelope {
                algorithm: CryptoAlgorithm::OpenMlsDraft,
                channel_id: UuidV7::from_bytes_checked(
                    unhex(&bob.scope.room_id.replace('-', ""))
                        .try_into()
                        .unwrap(),
                )
                .unwrap(),
                epoch: sent.epoch,
                sender_device_key: alice.key,
                ciphertext: sent.ciphertext.clone(),
            })
            .unwrap(),
    );
    assert_eq!(&raw[..18], b"kodera-mls-app-v1\0");
    assert_eq!(hex(&raw[..18]), "6b6f646572612d6d6c732d6170702d763100");
    assert_eq!(&raw[18..], body);
    let message = envelope(
        RoomEnvelopeKind::Application,
        &alice,
        sent.epoch,
        2,
        sent.ciphertext,
    );
    a_host.publish(message.clone());
    b_host.publish(message);
    assert_eq!(
        a.open_application_message().unwrap().plaintext.as_slice(),
        body
    );
    b_host.events.borrow_mut().clear();
    assert_eq!(
        b.open_application_message().unwrap().plaintext.as_slice(),
        body
    );
    assert_eq!(*b_host.events.borrow(), vec!["pin", "cas", "verify"]);
    // Receipt survives restore until the page and durable history both hold it.
    restore(&mut b, &b_host, &bob).unwrap();
    assert_eq!(b.replay_delivery(2).unwrap().plaintext.as_slice(), body);
    assert_eq!(b.acknowledge_delivery(2), Ok(true));
    assert_eq!(b.acknowledge_delivery(2), Ok(false));
    let rotation = a.stage_rotate_epoch().unwrap();
    a_host.accept(&rotation, 3);
    a.confirm_staged_commit(&rotation.id).unwrap();
    b_host.publish(envelope(
        RoomEnvelopeKind::Commit,
        &alice,
        rotation.epoch,
        3,
        rotation.commit.clone(),
    ));
    assert_eq!(b.apply_commit(), Ok(2));
    let reply_body = payload("Bob → Alice");
    let sent = b.seal_application_message(&reply_body).unwrap();
    let reply = envelope(
        RoomEnvelopeKind::Application,
        &bob,
        sent.epoch,
        4,
        sent.ciphertext,
    );
    a_host.publish(reply.clone());
    b_host.publish(reply);
    assert_eq!(
        a.open_application_message().unwrap().plaintext.as_slice(),
        reply_body
    );
    assert_eq!(
        b.open_application_message().unwrap().plaintext.as_slice(),
        reply_body
    );
    // Removing Bob cannot release a commit encrypted for any revoked staged leaf.
    *a_host.roster.borrow_mut() = vec![alice.target()];
    let removal = a
        .stage_remove_members(std::slice::from_ref(&bob.scope.device_id))
        .unwrap();
    a_host.accept(&removal, 5);
    a.confirm_staged_commit(&removal.id).unwrap();
    assert_eq!(a.epoch(), Ok(3));
    restore(&mut a, &a_host, &alice).unwrap();
    assert_eq!(a.epoch(), Ok(3));
    a.close();
    a.close();
    assert!(a.is_closed());
    assert_eq!(a.epoch(), Err(ConfidentialRoomError::Closed));
}

#[test]
fn anchor_and_v5_checkpoint_restore_require_exact_scope_epoch_and_inner_generation() {
    let identity = Identity::new("a", 0x51);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let anchor = host.stored.borrow().clone();
    assert_eq!(&anchor.checkpoint[..4], b"KRH1");
    assert_eq!(&anchor.checkpoint[12..16], b"KRI1");
    assert_eq!(anchor.generation, 1);
    assert_eq!(anchor.epoch, 0);
    let k = &anchor.checkpoint[12..];
    assert_eq!(k[4], 0);
    assert_eq!(&k[5..69], &[0; 64]);
    assert_eq!(&k[73..77], b"KMS1");
    restore(&mut room, &host, &identity).unwrap();
    room.seal_application_message(&payload("checkpoint"))
        .unwrap();
    let saved = host.stored.borrow().clone();
    assert_eq!(&saved.checkpoint[12..16], b"KDR1");
    let (inner, inner_offset) = decrypt_v5(&saved, &identity);
    assert_eq!(inner[0], 5);
    assert_eq!(
        u64::from_be_bytes(inner[9..17].try_into().unwrap()),
        saved.generation
    );
    for wrong in [saved.generation - 1, saved.generation + 1] {
        // Re-seal the complete outer frame and marks under the expected generation, while
        // keeping a different inner generation. AAD alone must not mask this exact-equality gate.
        let mut bad = saved.clone();
        let mut plain = inner.clone();
        plain[9..17].copy_from_slice(&wrong.to_be_bytes());
        bad.checkpoint = reseal_v5(&saved, &identity, &plain);
        assert!(room
            .restore_room(
                &bad.checkpoint,
                &bad.marks,
                saved.epoch,
                saved.generation,
                saved.marks_generation,
                &identity.seed,
                None,
                &saved.pending
            )
            .is_err());
    }
    let mut broken_inner = inner.clone();
    let kms_length = u32::from_be_bytes(
        broken_inner[inner_offset..inner_offset + 4]
            .try_into()
            .unwrap(),
    ) as usize;
    broken_inner[inner_offset + 4 + kms_length - 1] ^= 1;
    let inner_tamper = reseal_v5(&saved, &identity, &broken_inner);
    assert_eq!(
        room.restore_room(
            &inner_tamper,
            &saved.marks,
            saved.epoch,
            saved.generation,
            saved.marks_generation,
            &identity.seed,
            None,
            &saved.pending
        ),
        Err(ConfidentialRoomError::AuthenticationFailed)
    );
    assert!(inner_offset > 0);
    for (epoch, generation) in [
        (saved.epoch + 1, saved.generation),
        (saved.epoch, saved.generation + 1),
        (saved.epoch, saved.generation - 1),
        (u64::MAX, u64::MAX),
    ] {
        assert!(room
            .restore_room(
                &saved.checkpoint,
                &saved.marks,
                epoch,
                generation,
                saved.marks_generation,
                &identity.seed,
                None,
                &saved.pending
            )
            .is_err());
    }
    let mut bad_scope = identity.scope.clone();
    bad_scope.owner_id = id("ff");
    let mut wrong = ConfidentialRoomCore::new(host.clone(), bad_scope).unwrap();
    assert!(restore(&mut wrong, &host, &identity).is_err());
    let mut tampered = saved.checkpoint.clone();
    let end = tampered.len() - 1;
    tampered[end] ^= 1;
    assert_eq!(
        room.restore_room(
            &tampered,
            &saved.marks,
            saved.epoch,
            saved.generation,
            saved.marks_generation,
            &identity.seed,
            None,
            &saved.pending
        ),
        Err(ConfidentialRoomError::AuthenticationFailed)
    );
}

fn room_binding(identity: &Identity) -> Vec<u8> {
    let mut binding = b"kodera-native-room-v1:\0".to_vec();
    binding.extend_from_slice(identity.scope.org_id.as_bytes());
    binding.extend_from_slice(&unhex(&identity.scope.room_id.replace('-', "")));
    binding
}
fn checkpoint_aad(stored: &StoredRoom, identity: &Identity) -> Vec<u8> {
    let mut aad = b"kodera-browser-durable-room-v5\0".to_vec();
    aad.extend_from_slice(&room_binding(identity));
    aad.extend_from_slice(identity.scope.owner_id.as_bytes());
    aad.extend_from_slice(identity.scope.membership_id.as_bytes());
    aad.extend_from_slice(identity.scope.device_id.as_bytes());
    aad.extend_from_slice(&identity.key);
    aad.extend_from_slice(&stored.epoch.to_be_bytes());
    aad.extend_from_slice(&stored.generation.to_be_bytes());
    aad
}
fn decrypt_v5(stored: &StoredRoom, identity: &Identity) -> (Zeroizing<Vec<u8>>, usize) {
    let sealed = &stored.checkpoint[12..];
    let key = Zeroizing::new(
        hkdf_sha256::<32>(
            &room_binding(identity),
            &*identity.seed,
            b"kodera-browser-room-kdr1-key-v1\0",
        )
        .unwrap(),
    );
    let cipher = Aes256Gcm::new_from_slice(&*key).unwrap();
    let end = sealed.len() - 16;
    let nonce: [u8; 12] = sealed[4..16].try_into().unwrap();
    let tag: [u8; 16] = sealed[end..].try_into().unwrap();
    let mut plain = Zeroizing::new(sealed[16..end].to_vec());
    cipher
        .decrypt_inout_detached(
            &Nonce::from(nonce),
            &checkpoint_aad(stored, identity),
            plain.as_mut_slice().into(),
            &Tag::from(tag),
        )
        .unwrap();
    let anchor_end = if plain[25] == 0 {
        26
    } else {
        26 + 8 + 8 + 16 + 32
    };
    (plain, anchor_end)
}
fn reseal_v5(stored: &StoredRoom, identity: &Identity, plain: &[u8]) -> Vec<u8> {
    let key = Zeroizing::new(
        hkdf_sha256::<32>(
            &room_binding(identity),
            &*identity.seed,
            b"kodera-browser-room-kdr1-key-v1\0",
        )
        .unwrap(),
    );
    let cipher = Aes256Gcm::new_from_slice(&*key).unwrap();
    let nonce = [0x81; 12];
    let mut body = Zeroizing::new(plain.to_vec());
    let tag = cipher
        .encrypt_inout_detached(
            &Nonce::from(nonce),
            &checkpoint_aad(stored, identity),
            body.as_mut_slice().into(),
        )
        .unwrap();
    let mut sealed = b"KDR1".to_vec();
    sealed.extend_from_slice(&nonce);
    sealed.extend_from_slice(&body);
    sealed.extend_from_slice(&tag);
    wrap_krh1(stored.epoch, &sealed).unwrap()
}
fn session_from_checkpoint(
    stored: &StoredRoom,
    identity: &Identity,
    roster: &[RoomRosterTarget],
) -> OpenMlsSession {
    let kms1 = if stored.generation == 1 {
        SealedMlsState::from_bytes(&stored.checkpoint[12 + 73..]).unwrap()
    } else {
        let (plain, offset) = decrypt_v5(stored, identity);
        let length = u32::from_be_bytes(plain[offset..offset + 4].try_into().unwrap()) as usize;
        SealedMlsState::from_bytes(&plain[offset + 4..offset + 4 + length]).unwrap()
    };
    let key = Zeroizing::new(
        hkdf_sha256::<32>(
            &room_binding(identity),
            &*identity.seed,
            b"kodera-browser-room-kms1-key-v1\0",
        )
        .unwrap(),
    );
    let scope = NativeRoomScope::new(
        OrganisationId::parse(&identity.scope.org_id).unwrap(),
        UuidV7::from_bytes_checked(
            unhex(&identity.scope.room_id.replace('-', ""))
                .try_into()
                .unwrap(),
        )
        .unwrap(),
    );
    OpenMlsSession::restore_checkpoint(
        scope,
        identity.key,
        stored.epoch,
        stored.generation,
        roster.iter().map(|t| t.public_key).collect(),
        &kms1,
        &key,
    )
    .unwrap()
}

#[test]
fn actual_kma1_ciphertext_is_rejected_without_advancing_the_web_ratchet() {
    let alice = Identity::new("a", 0x41);
    let bob = Identity::new("b", 0x42);
    let roster = vec![alice.target(), bob.target()];
    let a_host = MockHost::shared(roster.clone());
    let b_host = MockHost::shared(roster.clone());
    let mut a = ConfidentialRoomCore::new(a_host.clone(), alice.scope.clone()).unwrap();
    let mut b = ConfidentialRoomCore::new(b_host.clone(), bob.scope.clone()).unwrap();
    let pending = a
        .create_room(&alice.snapshot(), &alice.seed, &[bob.peer()])
        .unwrap()
        .unwrap();
    b_host.head.set(1);
    b.join_room(
        &bob.snapshot(),
        &bob.seed,
        &envelope(
            RoomEnvelopeKind::Welcome,
            &alice,
            1,
            1,
            pending.welcome.clone().unwrap(),
        ),
    )
    .unwrap();
    a_host.accept(&pending, 1);
    a.confirm_staged_commit(&pending.id).unwrap();
    let mut session = session_from_checkpoint(&a_host.stored.borrow(), &alice, &roster);
    let malformed = session.seal(b"KMA1\x01not-the-web-frame").unwrap();
    b_host.publish(envelope(
        RoomEnvelopeKind::Application,
        &alice,
        malformed.epoch,
        2,
        malformed.ciphertext,
    ));
    let before = b_host.stored.borrow().clone();
    assert_eq!(
        b.open_application_message().unwrap_err(),
        ConfidentialRoomError::InvalidInput
    );
    assert_eq!(b_host.stored.borrow().generation, before.generation);
    assert_eq!(b_host.stored.borrow().checkpoint, before.checkpoint);
}

#[test]
fn host_cancellation_conflicts_and_completed_abort_keep_distinct_recovery_actions() {
    let identity = Identity::new("a", 0x31);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    host.fail.set(Some(HostVaultError::Cancelled));
    assert_eq!(
        room.create_room(&identity.snapshot(), &identity.seed, &[]),
        Err(ConfidentialRoomError::Cancelled)
    );
    assert_eq!(host.stored.borrow().generation, 0);
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    for (failure, expected) in [
        (HostVaultError::Cancelled, ConfidentialRoomError::Cancelled),
        (
            HostVaultError::StorageConflict,
            ConfidentialRoomError::HostStorageConflict,
        ),
        (
            HostVaultError::StorageUnavailable,
            ConfidentialRoomError::HostStorageUnavailable,
        ),
        (
            HostVaultError::CipherUnavailable,
            ConfidentialRoomError::HostCipherUnavailable,
        ),
        (
            HostVaultError::CallbackFailed,
            ConfidentialRoomError::HostCallbackFailed,
        ),
    ] {
        let saved = host.stored.borrow().clone();
        host.fail.set(Some(failure));
        assert_eq!(
            room.seal_application_message(&payload("retry"))
                .unwrap_err(),
            expected
        );
        assert_eq!(host.stored.borrow().generation, saved.generation);
        assert_eq!(room.generation(), Ok(saved.generation));
        assert_eq!(host.stored.borrow().checkpoint, saved.checkpoint);
    }
    host.fail.set(Some(HostVaultError::CommittedDuringAbort));
    assert_eq!(
        room.seal_application_message(&payload("no output"))
            .unwrap_err(),
        ConfidentialRoomError::Quarantined
    );
    assert_eq!(room.epoch(), Err(ConfidentialRoomError::Quarantined));
    assert_eq!(
        room.pending_commit(),
        Err(ConfidentialRoomError::Quarantined)
    );
    assert_eq!(
        room.seal_application_message(&payload("blocked"))
            .unwrap_err(),
        ConfidentialRoomError::Quarantined
    );
    restore(&mut room, &host, &identity).unwrap();
    assert_eq!(room.epoch(), Ok(0));
    room.seal_application_message(&payload("usable after restore"))
        .unwrap();
}

#[test]
fn post_cas_revocation_withholds_bytes_and_pending_roster_change_withholds_welcome() {
    let alice = Identity::new("a", 0x21);
    let bob = Identity::new("b", 0x22);
    let host = MockHost::shared(vec![alice.target(), bob.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), alice.scope.clone()).unwrap();
    let pending = room
        .create_room(&alice.snapshot(), &alice.seed, &[bob.peer()])
        .unwrap()
        .unwrap();
    let before = host.stored.borrow().generation;
    *host.roster.borrow_mut() = vec![alice.target()];
    assert_eq!(
        room.pending_commit(),
        Err(ConfidentialRoomError::UnauthorisedDevice)
    );
    assert_eq!(
        room.abort_staged_commit(&pending.id),
        Err(ConfidentialRoomError::Conflict)
    );
    assert_eq!(host.stored.borrow().generation, before);
    host.refuse(&pending);
    room.abort_staged_commit(&pending.id).unwrap();
    assert_eq!(room.epoch(), Ok(0));
    assert_eq!(room.pending_commit(), Ok(None));
    let before = host.stored.borrow().generation;
    host.revoke_after_cas.set(true);
    assert_eq!(
        room.seal_application_message(&payload("withheld"))
            .unwrap_err(),
        ConfidentialRoomError::Context
    );
    assert_eq!(host.stored.borrow().generation, before + 1);
    assert_eq!(room.epoch(), Err(ConfidentialRoomError::Context));
    host.revoked.set(false);
    restore(&mut room, &host, &alice).unwrap();
    assert_eq!(room.epoch(), Ok(0));
}

#[test]
fn unknown_staged_outcomes_and_stale_feed_never_authorise_epoch_changes() {
    let identity = Identity::new("a", 0x71);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    host.head.set(1);
    // A terminal page at a head we have not read is inconsistent, not permission to rotate.
    assert_eq!(
        room.stage_rotate_epoch().unwrap_err(),
        ConfidentialRoomError::Conflict
    );
    host.head.set(0);
    let pending = room.stage_rotate_epoch().unwrap();
    let before = host.stored.borrow().generation;
    for _ in 0..3 {
        assert_eq!(
            room.abort_staged_commit(&pending.id),
            Err(ConfidentialRoomError::Conflict)
        );
        assert_eq!(
            room.confirm_staged_commit(&pending.id),
            Err(ConfidentialRoomError::Conflict)
        );
        assert_eq!(
            room.pending_commit().unwrap().unwrap().commit_request_body,
            pending.commit_request_body
        );
    }
    assert_eq!(host.stored.borrow().generation, before);
    restore(&mut room, &host, &identity).unwrap();
    assert_eq!(room.pending_commit().unwrap().unwrap(), pending);
    host.accept(&pending, 1);
    room.confirm_staged_commit(&pending.id).unwrap();
    assert_eq!(room.epoch(), Ok(1));
}

#[test]
fn history_pin_failures_preserve_receipts_and_replay_obligations() {
    let alice = Identity::new("a", 0x11);
    let bob = Identity::new("b", 0x12);
    let roster = vec![alice.target(), bob.target()];
    let a_host = MockHost::shared(roster.clone());
    let b_host = MockHost::shared(roster);
    let mut a = ConfidentialRoomCore::new(a_host.clone(), alice.scope.clone()).unwrap();
    let mut b = ConfidentialRoomCore::new(b_host.clone(), bob.scope.clone()).unwrap();
    let pending = a
        .create_room(&alice.snapshot(), &alice.seed, &[bob.peer()])
        .unwrap()
        .unwrap();
    a_host.accept(&pending, 1);
    a.confirm_staged_commit(&pending.id).unwrap();
    b_host.head.set(1);
    b.join_room(
        &bob.snapshot(),
        &bob.seed,
        &envelope(
            RoomEnvelopeKind::Welcome,
            &alice,
            1,
            1,
            pending.welcome.unwrap(),
        ),
    )
    .unwrap();
    let body = payload("durable delivery");
    let send = a.seal_application_message(&body).unwrap();
    b_host.publish(envelope(
        RoomEnvelopeKind::Application,
        &alice,
        1,
        2,
        send.ciphertext,
    ));
    b_host.pin_ok.set(false);
    let before = b_host.stored.borrow().generation;
    assert_eq!(
        b.open_application_message().unwrap_err(),
        ConfidentialRoomError::HostStorageUnavailable
    );
    assert_eq!(b_host.stored.borrow().generation, before);
    b_host.pin_ok.set(true);
    b_host.verify_ok.set(false);
    assert_eq!(
        b.open_application_message().unwrap_err(),
        ConfidentialRoomError::HostStorageUnavailable
    );
    assert_eq!(b_host.stored.borrow().generation, before + 1);
    b_host.verify_ok.set(true);
    restore(&mut b, &b_host, &bob).unwrap();
    assert_eq!(b.replay_delivery(2).unwrap().plaintext.as_slice(), body);
    let saved = b_host.stored.borrow().clone();
    let key = derive_room_history_key(&bob.seed, &bob.scope).unwrap();
    let good_history = open_kry1(saved.history.as_ref().unwrap(), &bob.scope, &key).unwrap();
    for mismatch in 0..3 {
        let mut history = good_history.clone();
        match mismatch {
            0 => history[0].message.text = "different durable message".to_owned(),
            1 => history[0].sender_device_id = bob.scope.device_id.clone(),
            _ => history[0].message.attachments.push(RoomAttachmentMeta {
                attachment_id: id("c1"),
                attachment_ref: id("c2"),
                name: "unexpected attachment".to_owned(),
                mime: "text/plain".to_owned(),
                size: 1,
            }),
        }
        let sealed = seal_kry1(&history, &bob.scope, &key).unwrap();
        b.restore_room(
            &saved.checkpoint,
            &saved.marks,
            saved.epoch,
            saved.generation,
            saved.marks_generation,
            &bob.seed,
            Some(&sealed),
            &saved.pending,
        )
        .unwrap();
        b_host.events.borrow_mut().clear();
        assert_eq!(
            b.acknowledge_delivery(2),
            Err(ConfidentialRoomError::Storage)
        );
        assert!(b_host.events.borrow().is_empty());
        assert_eq!(b.generation(), Ok(saved.generation));
    }
    restore(&mut b, &b_host, &bob).unwrap();
    assert_eq!(b.replay_delivery(2).unwrap().plaintext.as_slice(), body);
    b_host.verify_ok.set(false);
    let before = b_host.stored.borrow().generation;
    assert_eq!(
        b.acknowledge_delivery(2),
        Err(ConfidentialRoomError::HostStorageUnavailable)
    );
    assert_eq!(b_host.stored.borrow().generation, before);
    b_host.verify_ok.set(true);
    assert_eq!(b.acknowledge_delivery(2), Ok(true));
}

#[test]
fn own_echo_cannot_finalize_a_confirmed_commit_at_or_before_its_sequence() {
    let identity = Identity::new("a", 0x41);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let pending = room.stage_rotate_epoch().unwrap();
    host.accept(&pending, 4);
    room.confirm_staged_commit(&pending.id).unwrap();
    let body = payload("own message after the commit");
    let sent = room.seal_application_message(&body).unwrap();
    let saved = host.stored.borrow().clone();
    assert_eq!(saved.cursor, 0);
    for sequence in [3, 4] {
        host.feed.borrow_mut().clear();
        host.publish(envelope(
            RoomEnvelopeKind::Application,
            &identity,
            sent.epoch,
            sequence,
            sent.ciphertext.clone(),
        ));
        if sequence < 4 {
            host.publish(envelope(
                RoomEnvelopeKind::Commit,
                &identity,
                pending.epoch,
                4,
                pending.commit.clone(),
            ));
        }
        assert_eq!(
            room.open_application_message().unwrap_err(),
            ConfidentialRoomError::Conflict
        );
        assert_eq!(room.generation(), Ok(saved.generation));
        assert_eq!(host.stored.borrow().checkpoint, saved.checkpoint);
        assert_eq!(host.stored.borrow().cursor, 0);
        assert!(room.history().unwrap().is_empty());
    }
    // Both rejected echoes preserved the cache and the parked checkpoint.
    host.feed.borrow_mut().clear();
    host.publish(envelope(
        RoomEnvelopeKind::Application,
        &identity,
        sent.epoch,
        5,
        sent.ciphertext,
    ));
    assert_eq!(
        room.open_application_message()
            .unwrap()
            .plaintext
            .as_slice(),
        body
    );
    assert_eq!(host.stored.borrow().cursor, 5);
    restore(&mut room, &host, &identity).unwrap();
    assert_eq!(room.history().unwrap().len(), 1);
}

#[test]
fn own_echo_replay_after_post_cas_pin_failure_never_duplicates_history() {
    let identity = Identity::new("a", 0x42);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let sent = room
        .seal_application_message(&payload("durable own echo"))
        .unwrap();
    host.publish(envelope(
        RoomEnvelopeKind::Application,
        &identity,
        sent.epoch,
        1,
        sent.ciphertext.clone(),
    ));
    let before = room.generation().unwrap();
    host.verify_ok.set(false);
    assert_eq!(
        room.open_application_message().unwrap_err(),
        ConfidentialRoomError::HostStorageUnavailable
    );
    assert_eq!(room.generation(), Ok(before + 1));
    assert_eq!(room.history().unwrap().len(), 1);
    host.verify_ok.set(true);
    host.publish(envelope(
        RoomEnvelopeKind::Application,
        &identity,
        sent.epoch,
        2,
        sent.ciphertext.clone(),
    ));
    let mut generation = before + 1;
    for restored in [false, true] {
        if restored {
            restore(&mut room, &host, &identity).unwrap();
        }
        host.events.borrow_mut().clear();
        assert_eq!(
            room.open_application_message().unwrap_err(),
            ConfidentialRoomError::Replay
        );
        assert_eq!(room.generation(), Ok(generation));
        assert_eq!(room.history().unwrap().len(), 1);
        assert!(host.events.borrow().is_empty());
        if !restored {
            // Check before restore clears the cache: CAS already retired the echo.
            for _ in 0..16 {
                room.seal_application_message(&payload("next own message"))
                    .unwrap();
            }
            generation = room.generation().unwrap();
        }
    }
}

#[test]
fn authority_revoked_at_final_send_check_cannot_consume_a_plaintext_cache_slot() {
    let identity = Identity::new("a", 0x43);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    // Allow persist's four post-CAS checks; revoke at seal's final release check.
    host.revoke_after_cas_checks.set(Some(4));
    let before = room.generation().unwrap();
    assert_eq!(
        room.seal_application_message(&payload("withheld plaintext"))
            .unwrap_err(),
        ConfidentialRoomError::Context
    );
    assert_eq!(host.stored.borrow().generation, before + 1);
    host.revoked.set(false);
    for _ in 0..16 {
        room.seal_application_message(&payload("authorised message"))
            .unwrap();
    }
}

#[test]
fn stopped_restore_rejects_a_parked_commit_without_replacing_live_state() {
    let identity = Identity::new("a", 0x44);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let key = derive_room_history_key(&identity.seed, &identity.scope).unwrap();
    let stop = RoomStop::CatchUpRequired;
    let marks = RoomMarks {
        room: 1,
        confirmed: 0,
        stop: Some(stop),
        parked: Some(RoomParkedCommit {
            id: id("c1"),
            commit_request_body: b"parked".to_vec(),
            targets: vec![],
        }),
    };
    let sealed = seal_krm1(&marks, &identity.scope, &key).unwrap();
    assert_eq!(
        room.restore_room(
            &encode_krs1(stop),
            &sealed,
            0,
            1,
            1,
            &identity.seed,
            None,
            &[]
        ),
        Err(ConfidentialRoomError::InvalidInput)
    );
    assert_eq!(room.epoch(), Ok(0));
    assert_eq!(room.generation(), Ok(1));
}

#[test]
fn stopped_rooms_keep_history_and_refuse_all_mls_operations() {
    let identity = Identity::new("a", 0x13);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    let key = derive_room_history_key(&identity.seed, &identity.scope).unwrap();
    for (stop, error) in [
        (
            RoomStop::ReAdmissionRequired,
            ConfidentialRoomError::ReAdmissionRequired,
        ),
        (
            RoomStop::CatchUpRequired,
            ConfidentialRoomError::CatchUpRequired,
        ),
    ] {
        let marks = RoomMarks {
            room: 2,
            confirmed: 0,
            stop: Some(stop),
            parked: None,
        };
        let sealed = seal_krm1(&marks, &identity.scope, &key).unwrap();
        assert_eq!(
            room.restore_room(
                &encode_krs1(stop),
                &sealed,
                0,
                2,
                1,
                &identity.seed,
                None,
                &[]
            ),
            Err(error)
        );
        assert_eq!(room.pending_commit(), Err(error));
        assert_eq!(room.epoch(), Err(error));
        assert_eq!(room.stage_rotate_epoch().unwrap_err(), error);
        assert_eq!(
            room.seal_application_message(&payload("stopped"))
                .unwrap_err(),
            error
        );
        assert!(room.history().unwrap().is_empty());
    }
}

#[test]
fn hostile_storage_wire_integers_unicode_and_callback_blobs_never_panic() {
    let identity = Identity::new("a", 0x19);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let saved = host.stored.borrow().clone();
    let scope = envelope_scope();
    let rs = record_scope();
    let key = derive_room_history_key(&[0x22; 32], &rs).unwrap();
    let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        for size in 0..256 {
            let mut bad = vec![0xff; size];
            for magic in [b"KRI1", b"KDR1", b"KRH1", b"KRS1", b"KRY1", b"KRM1"] {
                if bad.len() >= 4 {
                    bad[..4].copy_from_slice(magic);
                }
                let _ = unwrap_krh1(&bad);
                let _ = decode_krs1(&bad);
                let _ = open_krm1(&bad, &rs, 1, &key);
                let _ = open_kry1(&bad, &rs, &key);
                let _ = DeviceHttpRecord::decode(&bad);
                let _ = open_kmve1(&bad, &scope, &[0; 32]);
                let _ = inspect_kvkb1_capsule_header(&bad, &scope.org_id, &scope.account_id, 1);
                let _ = room.restore_room(
                    &bad,
                    &saved.marks,
                    0,
                    1,
                    saved.marks_generation,
                    &identity.seed,
                    None,
                    &[],
                );
            }
        }
        for value in [0, 1, (1 << 53) - 1, 1 << 53, u64::MAX] {
            let _ = room.restore_room(
                &saved.checkpoint,
                &saved.marks,
                value,
                value,
                value,
                &identity.seed,
                None,
                &[],
            );
            let _ = room.acknowledge_delivery(value);
        }
        for cap in [
            ROOM_WIRE_MAX_BYTES,
            ROOM_COMMIT_BODY_MAX_BYTES,
            ROOM_SEND_BODY_MAX_BYTES,
            ROOM_KEY_PACKAGE_MAX_BYTES,
            DISCOVERY_CONTAINER_MAX_BYTES,
            MAX_KMVE1_BYTES,
            MAX_KRH1_KDR1_BYTES,
            MAX_KRH1_KRI1_BYTES,
            MAX_KRM1_TOTAL_BYTES,
            MAX_KRY1_TOTAL_BYTES,
            MAX_PENDING_SEND_ITEM_BYTES,
            MAX_DEVICE_HTTP_RECORD_BYTES,
        ] {
            assert_eq!(
                validate_ingress_length(cap + 1, cap),
                Err(ConfidentialRecordError::Capacity)
            );
        }
        let bad = vec![0; MAX_KRH1_KDR1_BYTES + 1];
        assert_eq!(
            room.restore_room(
                &bad,
                &saved.marks,
                0,
                1,
                saved.marks_generation,
                &identity.seed,
                None,
                &[]
            ),
            Err(ConfidentialRoomError::Capacity)
        );
        let bad = vec![0; MAX_KRM1_TOTAL_BYTES + 1];
        assert_eq!(
            room.restore_room(
                &saved.checkpoint,
                &bad,
                0,
                1,
                saved.marks_generation,
                &identity.seed,
                None,
                &[]
            ),
            Err(ConfidentialRoomError::Capacity)
        );
        let bad = vec![0; MAX_KRY1_TOTAL_BYTES + 1];
        assert_eq!(
            room.restore_room(
                &saved.checkpoint,
                &saved.marks,
                0,
                1,
                saved.marks_generation,
                &identity.seed,
                Some(&bad),
                &[]
            ),
            Err(ConfidentialRoomError::Capacity)
        );
        let peer = RoomPeerPackage {
            device_id: id("ff"),
            public_key: [0; 32],
            key_package: vec![0; ROOM_KEY_PACKAGE_MAX_BYTES + 1],
        };
        assert_eq!(
            room.stage_add_members(&[peer]).unwrap_err(),
            ConfidentialRoomError::Capacity
        );
        let too_many = vec![
            RoomPendingSend {
                id: id("ff"),
                ciphertext: vec![1]
            };
            MAX_PENDING_SENDS_COUNT + 1
        ];
        assert_eq!(
            validate_pending_sends(&too_many),
            Err(ConfidentialRecordError::Capacity)
        );
        let too_big = [RoomPendingSend {
            id: id("ff"),
            ciphertext: vec![0; MAX_PENDING_SEND_ITEM_BYTES + 1],
        }];
        assert_eq!(
            validate_pending_sends(&too_big),
            Err(ConfidentialRecordError::Capacity)
        );
        let too_large_total = (0..3)
            .map(|i| RoomPendingSend {
                id: id(&format!("f{i}")),
                ciphertext: vec![0; MAX_PENDING_SEND_ITEM_BYTES],
            })
            .collect::<Vec<_>>();
        assert_eq!(
            validate_pending_sends(&too_large_total),
            Err(ConfidentialRecordError::Capacity)
        );
        let mut bad_snapshot = identity.snapshot();
        let blob = vec![0; MAX_DEVICE_HTTP_RECORD_BYTES + 1];
        bad_snapshot.http_record = &blob;
        let mut new_room = ConfidentialRoomCore::new(
            MockHost::shared(vec![identity.target()]),
            identity.scope.clone(),
        )
        .unwrap();
        assert_eq!(
            new_room.create_room(&bad_snapshot, &identity.seed, &[]),
            Err(ConfidentialRoomError::Capacity)
        );
        assert!(DeviceHttpRecord::decode(&blob).is_err());
        let mut record = DeviceHttpRecord::decode(&identity.http).unwrap();
        record.native_generation = u64::MAX;
        assert!(record.encode().is_err());
        // Invalid timestamps, rollback and overflow never enter arithmetic unchecked.
        record.native_generation = identity.generation;
        record.publication = None;
        for (first, last) in [(100, 99), (u64::MAX, u64::MAX)] {
            record.pending = Some(DeviceHttpPending {
                operation: DeviceHttpOperation::PublishPackage,
                operation_id: id("f2"),
                body_base64: "eA==".to_owned(),
                body_sha256: hex(&sha256(b"x")),
                native_package_id: Some("33".repeat(32)),
                package_wire_sha256: Some("44".repeat(32)),
                phase: DeviceHttpPhase::Attempted,
                recovery_spent: 0,
                first_attempt_at_ms: Some(first),
                retry_before_ms: Some(last),
            });
            assert!(record.encode().is_err());
        }
    }));
    assert!(outcome.is_ok());
    // No failed parse changed or quarantined the already usable handle.
    assert_eq!(room.generation(), Ok(saved.generation));
}

#[test]
fn wasm_adapter_and_codec_source_bytes_are_frozen_before_native_extraction() {
    for (source, expected) in [
        (
            include_bytes!("../src/browser_room_state.rs").as_slice(),
            "490bfa95d4731ec5c38317fb3ade42a2a26bb0a10ba71efa4ecadc207f051878",
        ),
        (
            include_bytes!("../src/browser_room_bindings.rs").as_slice(),
            "f816b1124fabeeb2ae47b0339a8471baa87e8aa50b90ac8ad6e0f71390698e91",
        ),
        (
            include_bytes!("../src/browser_device_bindings.rs").as_slice(),
            "79320241a1292eb8f8082354048a5eaada3942a382a5b1f6c5b23e80ab18034f",
        ),
        (
            include_bytes!("../src/browser_bindings.rs").as_slice(),
            "105bbd713b534ee73e35fba6b277d7fcc850a3c0f585a8ac30194f78ba10d2d6",
        ),
        (
            include_bytes!("../src/browser_room_host.rs").as_slice(),
            "223ff4a64243a43be21df87475f4c52d68a8b900f73ed876dd3d35e3c280494f",
        ),
    ] {
        assert_eq!(hex(&sha256(source)), expected);
    }
}

#[test]
fn wrapping_seed_restore_and_host_rotation_preserve_cross_signing_and_security_code() {
    let scope = record_scope();
    let v = fixture();
    let derive = |seed: &[u8]| {
        Zeroizing::new(
            hkdf_sha256::<64>(
                v["crossSigningDomainLabel"].as_str().unwrap().as_bytes(),
                seed,
                format!(
                    "kodera-cross-signing-seeds-v1\0{}\0{}\0{}",
                    scope.org_id, scope.membership_id, scope.device_id
                )
                .as_bytes(),
            )
            .unwrap(),
        )
    };
    let original = derive(&[0x22; 32]);
    assert_eq!(hex(&*original), v["crossSeedsHex"].as_str().unwrap());
    let vault = envelope_scope();
    let record = vector("kmve1Hex");
    let (_, rotated) = rotate_kmve1(&record, &vault, &[0x11; 32], &[0x88; 32]).unwrap();
    let opened = open_kmve1(&rotated, &vault, &[0x88; 32]).unwrap();
    assert_eq!(*derive(opened.seed32.as_ref()), *original);
    let backup = open_kvkb1_capsule_with_secret(
        &vector("kvkb1Hex"),
        &scope.org_id,
        &scope.owner_id,
        u64::from(u32::MAX),
        &[0x11; 32],
    )
    .unwrap();
    assert_eq!(*derive(&backup[20..52]), *original);
    let mut statement = format!(
        "kodera-cross-signing-code-v1\0{}\0{}\0",
        scope.org_id, scope.device_id
    )
    .into_bytes();
    statement.extend_from_slice(&unhex(v["masterPublicHex"].as_str().unwrap()));
    let digest = sha256(&statement);
    let code = digest
        .chunks_exact(4)
        .map(|w| format!("{:04}", u32::from_be_bytes(w.try_into().unwrap()) % 10_000))
        .collect::<Vec<_>>();
    assert_eq!(serde_json::to_value(code).unwrap(), v["securityCode"]);
}

#[test]
fn abort_cancellation_keeps_staging_and_completed_abort_quarantines() {
    let identity = Identity::new("a", 0x18);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let pending = room.stage_rotate_epoch().unwrap();
    host.refuse(&pending);
    let generation = room.generation().unwrap();
    host.fail.set(Some(HostVaultError::Cancelled));
    assert_eq!(
        room.abort_staged_commit(&pending.id),
        Err(ConfidentialRoomError::Cancelled)
    );
    assert_eq!(room.generation(), Ok(generation));
    assert_eq!(room.pending_commit().unwrap().unwrap(), pending);
    host.fail.set(Some(HostVaultError::CommittedDuringAbort));
    assert_eq!(
        room.abort_staged_commit(&pending.id),
        Err(ConfidentialRoomError::Quarantined)
    );
    assert_eq!(
        room.pending_commit(),
        Err(ConfidentialRoomError::Quarantined)
    );
    restore(&mut room, &host, &identity).unwrap();
    assert_eq!(room.pending_commit(), Ok(None));
    assert_eq!(room.epoch(), Ok(0));
}

#[test]
fn callback_wire_and_discovery_caps_precede_mls_and_leave_the_handle_unchanged() {
    let identity = Identity::new("a", 0x28);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let generation = room.generation().unwrap();
    host.publish(envelope(
        RoomEnvelopeKind::Application,
        &identity,
        0,
        1,
        vec![0; ROOM_WIRE_MAX_BYTES + 1],
    ));
    assert_eq!(
        room.open_application_message().unwrap_err(),
        ConfidentialRoomError::Capacity
    );
    host.feed.borrow_mut().clear();
    for sequence in 1..=3 {
        host.publish(envelope(
            RoomEnvelopeKind::Application,
            &identity,
            0,
            sequence,
            vec![0; ROOM_WIRE_MAX_BYTES],
        ));
    }
    assert_eq!(
        room.open_application_message().unwrap_err(),
        ConfidentialRoomError::Capacity
    );
    assert_eq!(room.generation(), Ok(generation));
    host.feed.borrow_mut().clear();
    host.head.set(u64::MAX);
    assert_eq!(
        room.open_application_message().unwrap_err(),
        ConfidentialRoomError::InvalidInput
    );
    assert_eq!(room.generation(), Ok(generation));
}

#[test]
fn json_numbers_match_web_safe_integer_semantics() {
    assert!(parse_application_payload(br#"{"v":1e0,"text":"hello","attachments":[]}"#).is_ok());
    assert!(parse_application_payload(br#"{"v":1.0,"text":"hello","attachments":[]}"#).is_ok());
    for version in ["1.1", "18446744073709551615", "-1", "1e30"] {
        let payload = format!("{{\"v\":{version},\"text\":\"hello\",\"attachments\":[]}}");
        assert!(parse_application_payload(payload.as_bytes()).is_err());
    }
    let attachment = format!(
        r#"{{"attachmentId":"{}","attachmentRef":"{}","name":"file","mime":"text/plain","size":1e0}}"#,
        id("f1"),
        id("f2")
    );
    let meta: RoomAttachmentMeta = serde_json::from_str(&attachment).unwrap();
    assert_eq!(meta.size, 1);
    let largest = attachment.replace("1e0", "9007199254740991");
    let meta: RoomAttachmentMeta = serde_json::from_str(&largest).unwrap();
    assert_eq!(meta.size, MAX_SAFE_INTEGER);
    // Supply the exact f64 independently of the JSON parser's decimal conversion.
    let mut largest: Value = serde_json::from_str(&attachment).unwrap();
    largest["size"] = Value::from(MAX_SAFE_INTEGER as f64);
    let meta: RoomAttachmentMeta = serde_json::from_value(largest).unwrap();
    assert_eq!(meta.size, MAX_SAFE_INTEGER);
    for size in [
        "9007199254740992.0",
        "9007199254740992",
        "9.007199254740992e15",
    ] {
        assert!(
            serde_json::from_str::<RoomAttachmentMeta>(&attachment.replace("1e0", size)).is_err()
        );
    }
}

#[test]
fn cancellation_after_acknowledged_cas_cannot_be_reported_as_a_clean_abort() {
    let identity = Identity::new("a", 0x38);
    let host = MockHost::shared(vec![identity.target()]);
    let mut room = ConfidentialRoomCore::new(host.clone(), identity.scope.clone()).unwrap();
    room.create_room(&identity.snapshot(), &identity.seed, &[])
        .unwrap();
    let previous = room.generation().unwrap();
    host.cancel_after_cas.set(true);
    assert_eq!(
        room.seal_application_message(&payload("withheld after commit"))
            .unwrap_err(),
        ConfidentialRoomError::Quarantined
    );
    assert_eq!(host.stored.borrow().generation, previous + 1);
    assert_eq!(room.epoch(), Err(ConfidentialRoomError::Quarantined));
    restore(&mut room, &host, &identity).unwrap();
    assert_eq!(room.epoch(), Ok(0));
}

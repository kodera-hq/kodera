use super::*;
use crate::error::Result;
use kodera_rs::{confidential_records::*, Zeroizing};
use std::sync::{Arc, Mutex};
use uniffi::{Lift, LiftReturn, Lower, RustCallStatus, RustCallStatusCode};

fn uuid(n: u64) -> String {
    format!("00000000-0000-7000-8000-{n:012x}")
}
fn scope(n: u64) -> FfiVaultScope {
    FfiVaultScope {
        vault_id: uuid(n + 100),
        account_id: uuid(1),
        org_id: uuid(2),
        membership_id: uuid(n + 10),
        device_id: None,
    }
}
fn host(n: u8) -> HostSecretInput {
    HostSecretInput(Zeroizing::new(vec![n; 32]))
}
fn backup(n: u8) -> BackupSecretInput {
    BackupSecretInput(Zeroizing::new(vec![n; 32]))
}
fn random_bytes<const N: usize>() -> [u8; N] {
    let mut bytes = [0; N];
    kodera_rs::fill_os_random(&mut bytes).unwrap();
    bytes
}
fn message(text: &str) -> MessageBytes {
    MessageBytes(Zeroizing::new(
        format!("{{\"v\":1,\"text\":\"{text}\",\"attachments\":[]}}").into_bytes(),
    ))
}
// Public challenge from the cross-client SAS vector, assembled as a runtime buffer.
fn public_sas_challenge() -> Vec<u8> {
    std::iter::repeat_n(12, 32).collect()
}
fn make(n: u64) -> FfiCreatedVault {
    create_vault(scope(n), host(7), format!("device-{n}").into_bytes()).unwrap()
}

#[test]
fn malformed_secret_lengths_cross_generated_scaffolding_as_typed_errors() {
    for len in [0, 1, 31, 33, 4096] {
        let lifted =
            <HostSecretInput as Lift<UniFfiTag>>::try_lift(<Vec<u8> as Lower<UniFfiTag>>::lower(
                vec![3; len],
            ))
            .unwrap();
        assert_eq!(lifted.0.len(), len);
        let lifted =
            <BackupSecretInput as Lift<UniFfiTag>>::try_lift(<Vec<u8> as Lower<UniFfiTag>>::lower(
                vec![3; len],
            ))
            .unwrap();
        assert_eq!(lifted.0.len(), len);
        let mut status = RustCallStatus::default();
        let output = crate::device::uniffi_kodera_rs_ffi_fn_func_create_vault(
            <FfiVaultScope as Lower<UniFfiTag>>::lower(scope(3)),
            <Vec<u8> as Lower<UniFfiTag>>::lower(vec![3; len]),
            <Vec<u8> as Lower<UniFfiTag>>::lower(b"identity".to_vec()),
            &mut status,
        );
        assert_eq!(status.code, RustCallStatusCode::Error);
        let result = <std::result::Result<FfiCreatedVault, ConfidentialFfiError> as LiftReturn<
            UniFfiTag,
        >>::lift_foreign_return(output, status);
        assert!(matches!(result, Err(ConfidentialFfiError::InvalidInput)));
        let mut status = RustCallStatus::default();
        let output = crate::device::uniffi_kodera_rs_ffi_fn_func_restore_mobile_backup(
            <FfiVaultScope as Lower<UniFfiTag>>::lower(scope(3)),
            <Vec<u8> as Lower<UniFfiTag>>::lower(Vec::new()),
            0,
            <Vec<u8> as Lower<UniFfiTag>>::lower(vec![3; len]),
            <HostSecretInput as Lower<UniFfiTag>>::lower(host(8)),
            1,
            <Vec<u8> as Lower<UniFfiTag>>::lower(vec![0; 32]),
            1,
            &mut status,
        );
        assert_eq!(status.code, RustCallStatusCode::Error);
        let result = <std::result::Result<FfiRestoredVault, ConfidentialFfiError> as LiftReturn<
            UniFfiTag,
        >>::lift_foreign_return(output, status);
        assert!(matches!(result, Err(ConfidentialFfiError::InvalidInput)));
    }
}
#[test]
fn callback_error_discards_exception_text_and_secrets_are_redacted() {
    let error = ConfidentialFfiError::from(uniffi::UnexpectedUniFFICallbackError::new("boom"));
    assert_eq!(error, ConfidentialFfiError::HostCallbackFailed);
    assert!(!error.to_string().contains("boom"));
    assert_eq!(format!("{:?}", host(71)), "HostSecretInput([redacted])");
    assert_eq!(format!("{:?}", backup(72)), "BackupSecretInput([redacted])");
    assert_eq!(
        format!("{:?}", make(3).device),
        "ConfidentialDevice([redacted])"
    );
}

#[test]
fn vault_custody_rotation_backup_and_fenced_identity_transfer() {
    let created = make(3);
    let original = created.device_public_key.clone();
    assert_eq!(created.native_generation, 1);
    let unlocked = ConfidentialDevice::unlock_vault(
        scope(3),
        created.kmve1_envelope.clone(),
        host(7),
        created.device_checkpoint.clone(),
        original.clone(),
        1,
    )
    .unwrap();
    let rotated = unlocked
        .rotate_host_secret(created.kmve1_envelope.clone(), host(7), host(8))
        .unwrap();
    assert_eq!(rotated.key_version, 2);
    assert!(matches!(
        ConfidentialDevice::unlock_vault(
            scope(3),
            rotated.kmve1_envelope.clone(),
            host(7),
            created.device_checkpoint.clone(),
            original.clone(),
            1
        ),
        Err(ConfidentialFfiError::AuthenticationFailed)
    ));
    let rotated_unlock = ConfidentialDevice::unlock_vault(
        scope(3),
        rotated.kmve1_envelope,
        host(8),
        created.device_checkpoint.clone(),
        original.clone(),
        1,
    )
    .unwrap();
    assert_eq!(rotated_unlock.device_public_key().unwrap(), original);
    for kind in [FfiBackupKdfKind::RecoveryKey, FfiBackupKdfKind::Passphrase] {
        let iterations = if kind == FfiBackupKdfKind::Passphrase {
            600_000
        } else {
            0
        };
        let salt = if kind == FfiBackupKdfKind::Passphrase {
            Some(random_bytes::<16>().to_vec())
        } else {
            None
        };
        let capsule = created
            .device
            .seal_mobile_backup(
                created.device_checkpoint.clone(),
                u64::from(u32::MAX),
                kind,
                iterations,
                salt,
                backup(9),
            )
            .unwrap();
        let header = inspect_kvkb1_header(
            capsule.clone(),
            scope(3).org_id,
            scope(3).account_id,
            u64::from(u32::MAX),
        )
        .unwrap();
        assert_eq!(header.kdf_kind, kind);
        assert_eq!(header.iterations, iterations);
        assert_eq!(header.backup_epoch, u64::from(u32::MAX));
        let restore = |fenced, material| {
            restore_mobile_backup(
                scope(3),
                capsule.clone(),
                u64::from(u32::MAX),
                backup(material),
                host(10),
                fenced,
                original.clone(),
                1,
            )
        };
        assert!(matches!(
            restore(false, 9),
            Err(ConfidentialFfiError::RestoreRequired)
        ));
        assert!(matches!(
            restore(true, 11),
            Err(ConfidentialFfiError::InvalidBackupSecret)
        ));
        let restored = restore(true, 9).unwrap();
        assert_eq!(restored.device_public_key, original);
        assert_eq!(restored.device_checkpoint, created.device_checkpoint);
        assert_eq!(restored.native_generation, 1);
        assert!(restored.device_http_record.is_none());
        assert_eq!(restored.host_generation, None);
        assert_eq!(
            ConfidentialDevice::unlock_vault(
                scope(3),
                restored.kmve1_envelope,
                host(10),
                restored.device_checkpoint,
                original.clone(),
                1
            )
            .unwrap()
            .device_public_key()
            .unwrap(),
            original
        );
    }
    assert!(matches!(
        created.device.seal_mobile_backup(
            created.device_checkpoint.clone(),
            u64::from(u32::MAX) + 1,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(9)
        ),
        Err(ConfidentialFfiError::InvalidEpoch)
    ));
    assert!(matches!(
        ConfidentialDevice::unlock_vault(
            scope(3),
            vec![0; 4097],
            host(7),
            created.device_checkpoint,
            original,
            1
        ),
        Err(ConfidentialFfiError::Capacity)
    ));
    unlocked.close();
    unlocked.close();
    assert!(unlocked.is_closed());
    assert_eq!(unlocked.generation(), Err(ConfidentialFfiError::Closed));
}

struct Identity {
    created: FfiCreatedVault,
    snapshot: FfiRoomDeviceSnapshot,
    peer: FfiPeerPackage,
    target: FfiRosterEntry,
    scope: FfiVaultScope,
}
fn identity(n: u64) -> Identity {
    let created = make(n);
    let device_id = uuid(n + 20);
    created.device.admit_device(device_id.clone(), 1).unwrap();
    let package = created.device.prepare_key_package(2).unwrap();
    let mut scoped = scope(n);
    scoped.device_id = Some(device_id.clone());
    let record = DeviceHttpRecord {
        version: 1,
        record_id: uuid(n + 30),
        scope: [
            scoped.account_id.clone(),
            scoped.org_id.clone(),
            scoped.membership_id.clone(),
            kodera_rs::encode_hex(&created.device_public_key),
        ],
        native_generation: package.native_generation,
        sealed_sha256: kodera_rs::encode_hex(&kodera_rs::sha256(&package.device_checkpoint)),
        admission: Some(DeviceHttpAdmission {
            operation_id: uuid(n + 40),
            body_sha256: kodera_rs::encode_hex(&kodera_rs::sha256(b"public registration request")),
            device_id: device_id.clone(),
            response_sha256: kodera_rs::encode_hex(&kodera_rs::sha256(
                b"public admission response",
            )),
        }),
        pending: None,
        publication: None,
    }
    .encode()
    .unwrap();
    let snapshot = FfiRoomDeviceSnapshot {
        device_checkpoint: package.device_checkpoint,
        native_generation: package.native_generation,
        host_generation: package.native_generation + 5,
        device_http_record: record.clone(),
        marks_generation: 0,
    };
    created
        .device
        .attach_device_record(snapshot.host_generation, record)
        .unwrap();
    Identity {
        peer: FfiPeerPackage {
            device_id: device_id.clone(),
            public_key: created.device_public_key.clone(),
            key_package: package.key_package,
        },
        target: FfiRosterEntry {
            device_id,
            public_key: created.device_public_key.clone(),
        },
        created,
        snapshot,
        scope: scoped,
    }
}
#[derive(Default)]
struct HostState {
    roster: Vec<FfiRosterEntry>,
    feed: Vec<FfiFeedEnvelope>,
    head: u64,
    room: Option<FfiRoomCasRequest>,
    initial: Option<FfiInitialRoomCasRequest>,
    history: Option<Vec<u8>>,
    resolution: Option<FfiCommitResolution>,
    fail: Option<ConfidentialFfiError>,
    revoked: bool,
    revoke_after_cas: bool,
    bad_ack: bool,
    pin: Option<FfiHistoryPin>,
    events: Vec<&'static str>,
    feed_after: Vec<u64>,
    after_initial: Option<Box<dyn FnOnce() + Send>>,
    current_checks: u64,
    revoke_on_check: Option<u64>,
    pin_checks: Vec<u64>,
}
#[derive(Clone, Default)]
struct TestHost(Arc<Mutex<HostState>>);
fn acknowledgement(req: &FfiRoomCasRequest) -> FfiCasAcknowledgement {
    FfiCasAcknowledgement {
        room_generation: req.room_generation,
        marks_generation: req.marks_generation,
        checkpoint_sha256: kodera_rs::sha256(&req.checkpoint).to_vec(),
        marks_sha256: kodera_rs::sha256(&req.marks).to_vec(),
        pending_sends: req
            .pending_sends
            .iter()
            .map(|p| FfiPendingDigest {
                id: p.id.clone(),
                digest: kodera_rs::sha256(&p.ciphertext).to_vec(),
            })
            .collect(),
        device: None,
    }
}
impl TestHost {
    fn new(roster: Vec<FfiRosterEntry>) -> Self {
        Self(Arc::new(Mutex::new(HostState {
            roster,
            ..HostState::default()
        })))
    }
    fn store(state: &mut HostState, req: FfiRoomCasRequest) -> FfiCasOutcome {
        if let Some(error) = state.fail.take() {
            panic!("unexpected mock failure outside callback: {error}");
        }
        let (generation, marks) = state
            .room
            .as_ref()
            .map(|r| (r.room_generation, r.marks_generation))
            .unwrap_or_default();
        if generation != req.expected_room_generation || marks != req.expected_marks_generation {
            return FfiCasOutcome::Conflict;
        }
        let mut ack = acknowledgement(&req);
        if let Some(pin) = &req.history_pin {
            state.history = Some(pin.sealed_history.clone());
        }
        state.room = Some(req);
        if state.revoke_after_cas {
            state.revoked = true;
        }
        if state.bad_ack {
            ack.room_generation += 1;
        }
        FfiCasOutcome::Committed {
            acknowledgement: ack,
        }
    }
    fn publish(&self, e: FfiFeedEnvelope) {
        let mut s = self.0.lock().unwrap();
        s.head = s.head.max(e.sequence);
        s.feed.push(e);
    }
    fn accept(&self, p: &FfiPendingCommit, sequence: u64) {
        let mut s = self.0.lock().unwrap();
        s.resolution = Some(FfiCommitResolution {
            id: p.id.clone(),
            request_sha256: kodera_rs::sha256(&p.commit_request_body).to_vec(),
            outcome: FfiStagedCommitOutcome::Accepted {
                request_epoch: p.previous_epoch,
                epoch: p.epoch,
                commit_sha256: kodera_rs::sha256(&p.commit).to_vec(),
                commit_sequence: sequence,
            },
        });
        s.head = sequence;
    }
    fn refuse(&self, p: &FfiPendingCommit) {
        self.0.lock().unwrap().resolution = Some(FfiCommitResolution {
            id: p.id.clone(),
            request_sha256: kodera_rs::sha256(&p.commit_request_body).to_vec(),
            outcome: FfiStagedCommitOutcome::Refused {
                request_epoch: p.previous_epoch,
                winning_epoch: p.epoch,
                winning_commit_sha256: kodera_rs::sha256(b"different winning commit").to_vec(),
                room_epoch: p.epoch,
                recorded: true,
            },
        });
    }
    fn restore(&self, actor: &ConfidentialRoomActor) -> Result<()> {
        let (r, h) = {
            let s = self.0.lock().unwrap();
            (s.room.clone().unwrap(), s.history.clone())
        };
        actor.restore_room(
            r.checkpoint,
            r.marks,
            r.epoch,
            r.room_generation,
            r.marks_generation,
            h,
            r.pending_sends,
        )
    }
}
impl HostVaultCallback for TestHost {
    fn check_current(&self) -> Result<bool> {
        let (current, hook) = {
            let mut s = self.0.lock().unwrap();
            s.current_checks += 1;
            if s.revoke_on_check == Some(s.current_checks) {
                s.revoked = true;
            }
            let hook = if s.initial.is_some() {
                s.after_initial.take()
            } else {
                None
            };
            (!s.revoked, hook)
        };
        if let Some(hook) = hook {
            hook();
        }
        Ok(current)
    }
    fn fetch_roster(&self) -> Result<Vec<FfiRosterEntry>> {
        Ok(self.0.lock().unwrap().roster.clone())
    }
    fn fetch_feed_page(&self, after: u64) -> Result<FfiFeedPage> {
        let mut s = self.0.lock().unwrap();
        s.feed_after.push(after);
        Ok(FfiFeedPage {
            page_id: format!("page:{after}:{}", s.head),
            after,
            head: s.head,
            at_head: true,
            envelopes: s
                .feed
                .iter()
                .filter(|e| e.sequence > after)
                .cloned()
                .collect(),
            staged_commit: s.resolution.clone(),
        })
    }
    fn pin_history(&self, pin: FfiHistoryPin) -> Result<()> {
        let mut s = self.0.lock().unwrap();
        let checks = s.current_checks;
        s.pin_checks.push(checks);
        s.events.push("pin");
        s.pin = Some(pin);
        Ok(())
    }
    fn verify_history_pin(&self, pin: FfiHistoryPin, ack: FfiCasAcknowledgement) -> Result<bool> {
        let mut s = self.0.lock().unwrap();
        s.events.push("verify");
        if let Some(error) = s.fail.take() {
            return Err(error);
        }
        Ok(pin.checkpoint_sha256 == ack.checkpoint_sha256)
    }
    fn compare_and_swap_initial_room(
        &self,
        req: FfiInitialRoomCasRequest,
    ) -> Result<FfiCasOutcome> {
        let mut s = self.0.lock().unwrap();
        if let Some(e) = s.fail.take() {
            return Err(e);
        }
        let outcome = Self::store(&mut s, req.room.clone());
        s.initial = Some(req.clone());
        Ok(match outcome {
            FfiCasOutcome::Conflict => FfiCasOutcome::Conflict,
            FfiCasOutcome::Committed {
                mut acknowledgement,
            } => {
                acknowledgement.device = Some(FfiDeviceAcknowledgement {
                    host_generation: req.device_host_generation,
                    native_generation: req.device_native_generation,
                    checkpoint_sha256: kodera_rs::sha256(&req.sealed_device).to_vec(),
                    http_record_sha256: kodera_rs::sha256(&req.device_http_record).to_vec(),
                });
                FfiCasOutcome::Committed { acknowledgement }
            }
        })
    }
    fn compare_and_swap_room(&self, req: FfiRoomCasRequest) -> Result<FfiCasOutcome> {
        let mut s = self.0.lock().unwrap();
        s.events.push("cas");
        if let Some(e) = s.fail.take() {
            return Err(e);
        }
        Ok(Self::store(&mut s, req))
    }
}
fn envelope(
    sender: &Identity,
    kind: FfiEnvelopeKind,
    epoch: u64,
    sequence: u64,
    ciphertext: Vec<u8>,
) -> FfiFeedEnvelope {
    FfiFeedEnvelope {
        id: uuid(sequence + 500),
        kind,
        epoch,
        sequence,
        sender_device_id: sender.target.device_id.clone(),
        ciphertext,
    }
}

#[test]
fn alice_bob_live_room_lifecycle_and_durable_history() {
    let alice = identity(3);
    let bob = identity(4);
    let a_host = TestHost::new(vec![alice.target.clone(), bob.target.clone()]);
    let b_host = TestHost::new(vec![alice.target.clone(), bob.target.clone()]);
    let a = alice
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(a_host.clone()))
        .unwrap();
    let b = bob
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(b_host.clone()))
        .unwrap();
    let initial = a
        .create_room(alice.snapshot.clone(), vec![bob.peer.clone()])
        .unwrap()
        .unwrap();
    b_host.0.lock().unwrap().head = 1;
    b.join_room(
        bob.snapshot.clone(),
        envelope(
            &alice,
            FfiEnvelopeKind::Welcome,
            1,
            1,
            initial.welcome.clone().unwrap(),
        ),
    )
    .unwrap();
    assert_eq!(
        a.confirm_staged_commit(initial.id.clone()),
        Err(ConfidentialFfiError::Conflict)
    );
    a_host.accept(&initial, 1);
    a.confirm_staged_commit(initial.id).unwrap();
    let sent = a
        .seal_application_message(message("Alice → Bob 🔐"))
        .unwrap();
    let packet = envelope(
        &alice,
        FfiEnvelopeKind::Application,
        sent.epoch,
        2,
        sent.ciphertext,
    );
    a_host.publish(packet.clone());
    b_host.publish(packet);
    assert_eq!(
        a.open_application_message().unwrap().message.0.as_slice(),
        message("Alice → Bob 🔐").0.as_slice()
    );
    b_host.0.lock().unwrap().events.clear();
    assert_eq!(
        b.open_application_message().unwrap().message.0.as_slice(),
        message("Alice → Bob 🔐").0.as_slice()
    );
    assert_eq!(
        b_host.0.lock().unwrap().events,
        vec!["pin", "cas", "verify"]
    );
    b_host.restore(&b).unwrap();
    assert_eq!(b.replay_delivery(2).unwrap().sequence, 2);
    assert!(b.acknowledge_delivery(2).unwrap());
    assert!(!b.acknowledge_delivery(2).unwrap());
    a.acknowledge_delivery(2).unwrap();
    let rotation = a.stage_rotate_epoch().unwrap();
    a_host.accept(&rotation, 3);
    a.confirm_staged_commit(rotation.id).unwrap();
    b_host.publish(envelope(
        &alice,
        FfiEnvelopeKind::Commit,
        rotation.epoch,
        3,
        rotation.commit,
    ));
    assert_eq!(b.apply_commit().unwrap(), 2);
    let reply = b.seal_application_message(message("Bob → Alice")).unwrap();
    let packet = envelope(
        &bob,
        FfiEnvelopeKind::Application,
        reply.epoch,
        4,
        reply.ciphertext,
    );
    a_host.publish(packet.clone());
    b_host.publish(packet);
    a.open_application_message().unwrap();
    b.open_application_message().unwrap();
    a.acknowledge_delivery(4).unwrap();
    b.acknowledge_delivery(4).unwrap();
    let pending = a.stage_rotate_epoch().unwrap();
    assert_eq!(
        a.abort_staged_commit(pending.id.clone()),
        Err(ConfidentialFfiError::Conflict)
    );
    a_host.refuse(&pending);
    a.abort_staged_commit(pending.id).unwrap();
    assert_eq!(a.read_history().unwrap().len(), 2);
    b.stop_room(FfiRoomStop::CatchUpRequired).unwrap();
    assert_eq!(b.read_history().unwrap().len(), 2);
    assert!(matches!(
        b.seal_application_message(message("stopped")),
        Err(ConfidentialFfiError::CatchUpRequired)
    ));
    assert_eq!(
        b_host.restore(&b),
        Err(ConfidentialFfiError::CatchUpRequired)
    );
    a_host.restore(&a).unwrap();
    a.close();
    a.close();
    assert!(a.is_closed());
    assert!(matches!(
        a.read_history(),
        Err(ConfidentialFfiError::Closed)
    ));
    bob.created.device.close();
    assert!(b.is_closed());
}

#[test]
fn admitted_backup_keeps_cross_signing_identity_and_generation_spaces() {
    let identity = identity(3);
    let d = &identity.created.device;
    let before = d.cross_signing_bundle(1).unwrap();
    let capsule = d
        .seal_mobile_backup(
            identity.snapshot.device_checkpoint.clone(),
            2,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(9),
        )
        .unwrap();
    let restored = restore_mobile_backup(
        identity.scope,
        capsule,
        2,
        backup(9),
        host(8),
        true,
        identity.created.device_public_key.clone(),
        identity.snapshot.native_generation,
    )
    .unwrap();
    let after = restored.device.cross_signing_bundle(1).unwrap();
    assert_eq!(
        restored.host_generation,
        Some(identity.snapshot.host_generation)
    );
    assert_eq!(
        restored.device_http_record,
        Some(identity.snapshot.device_http_record)
    );
    assert_eq!(before.master_key, after.master_key);
    assert_eq!(before.self_signing_key, after.self_signing_key);
    assert_eq!(before.request_body, after.request_body);
    let signed = d.sign_create_room(uuid(99), uuid(88), 100).unwrap();
    assert!(String::from_utf8(signed.body)
        .unwrap()
        .contains("io.kodera.mls.v1"));
    assert!(matches!(
        d.sign_create_room(uuid(99), uuid(88), 99),
        Err(ConfidentialFfiError::InvalidInput)
    ));
}

#[test]
fn policy_and_security_codes_match_web_and_fail_closed() {
    assert_eq!(
        crate::decide_staged_commit_outcome(0, vec![], FfiStagedCommitOutcome::Unknown).unwrap(),
        FfiStagedCommitDecision::KeepStaged
    );
    assert_eq!(
        crate::decide_staged_commit_outcome(u64::MAX, vec![], FfiStagedCommitOutcome::Unknown)
            .unwrap(),
        FfiStagedCommitDecision::KeepStaged
    );
    let tracker = RoomBoundaryClassifier::new();
    assert_eq!(
        tracker
            .observe(
                "!room:example.test".into(),
                None,
                None,
                "@core:example.test".into(),
                false
            )
            .unwrap(),
        FfiRoomBoundary::Unknown
    );
    tracker.mark_protected("!room:example.test".into()).unwrap();
    assert_eq!(
        tracker
            .observe(
                "!room:example.test".into(),
                None,
                None,
                "@core:example.test".into(),
                false
            )
            .unwrap(),
        FfiRoomBoundary::Invalid
    );
    assert!(!crate::permits_plaintext(FfiRoomBoundary::Invalid));
    assert!(!crate::permits_plaintext(
        FfiRoomBoundary::ConfidentialVerified
    ));
    assert!(crate::is_confidential_boundary(
        FfiRoomBoundary::ConfidentialUnavailable
    ));
    assert!(matches!(
        tracker.mark_protected("x".repeat(257)),
        Err(ConfidentialFfiError::Capacity)
    ));
    tracker.close();
    tracker.close();
    assert!(tracker.is_closed());
    let a = FfiSecurityDevice {
        id: "a".into(),
        public_key: vec![1; 32],
    };
    let b = FfiSecurityDevice {
        id: "b".into(),
        public_key: vec![2; 32],
    };
    let codes = derive_security_codes(
        "org".into(),
        "account".into(),
        a.clone(),
        b.clone(),
        public_sas_challenge(),
    )
    .unwrap();
    assert_eq!(
        codes.decimal,
        ["5191", "7681", "6424", "7626", "7202", "9420", "2293", "7683"]
    );
    assert_eq!(
        codes.symbols,
        ["piano", "anchor", "badger", "mushroom", "horse", "mountain", "rainbow"]
    );
    assert!(verify_security_codes(
        "org".into(),
        "account".into(),
        b,
        a,
        public_sas_challenge(),
        codes
    )
    .unwrap());
    let a = FfiSecurityDevice {
        id: "é🔐".into(),
        public_key: vec![1; 32],
    };
    let b = FfiSecurityDevice {
        id: "𐐀".into(),
        public_key: vec![2; 32],
    };
    let x = derive_security_codes(
        "org".into(),
        "account".into(),
        a.clone(),
        b.clone(),
        public_sas_challenge(),
    )
    .unwrap();
    assert!(verify_security_codes(
        "org".into(),
        "account".into(),
        b,
        a,
        public_sas_challenge(),
        x
    )
    .unwrap());
}

#[test]
fn host_cancellation_conflicts_quarantine_and_revocation_release_nothing() {
    for failure in [
        ConfidentialFfiError::HostCipherUnavailable,
        ConfidentialFfiError::HostStorageConflict,
        ConfidentialFfiError::HostStorageUnavailable,
        ConfidentialFfiError::HostCallbackFailed,
        ConfidentialFfiError::Cancelled,
        ConfidentialFfiError::Quarantined,
    ] {
        let identity = identity(3);
        let host = TestHost::new(vec![identity.target.clone()]);
        host.0.lock().unwrap().fail = Some(failure);
        let actor = identity
            .created
            .device
            .clone()
            .open_room_actor(uuid(99), Box::new(host.clone()))
            .unwrap();
        assert_eq!(
            actor
                .create_room(identity.snapshot.clone(), vec![])
                .unwrap_err(),
            failure
        );
        if failure == ConfidentialFfiError::Cancelled {
            assert!(actor.create_room(identity.snapshot, vec![]).is_ok());
        }
        if failure == ConfidentialFfiError::Quarantined {
            assert!(matches!(
                actor.read_history(),
                Err(ConfidentialFfiError::Quarantined)
            ));
        }
    }
    let identity = identity(3);
    let host = TestHost::new(vec![identity.target.clone()]);
    host.0.lock().unwrap().revoke_after_cas = true;
    let actor = identity
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(host))
        .unwrap();
    assert!(matches!(
        actor.create_room(identity.snapshot, vec![]),
        Err(ConfidentialFfiError::Quarantined | ConfidentialFfiError::Context)
    ));
}

#[test]
fn oversized_and_hostile_ingress_never_panics_or_mutates() {
    let identity = identity(3);
    let host = TestHost::new(vec![identity.target.clone()]);
    let actor = identity
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(host.clone()))
        .unwrap();
    let mut snapshot = identity.snapshot.clone();
    snapshot.device_http_record = vec![0; MAX_DEVICE_HTTP_RECORD_BYTES + 1];
    assert!(matches!(
        actor.create_room(snapshot, vec![]),
        Err(ConfidentialFfiError::Capacity)
    ));
    let mut peer = identity.peer.clone();
    peer.key_package = vec![0; ROOM_KEY_PACKAGE_MAX_BYTES + 1];
    assert!(matches!(
        actor.stage_add_members(vec![peer]),
        Err(ConfidentialFfiError::Capacity)
    ));
    assert!(matches!(
        actor.seal_application_message(MessageBytes(Zeroizing::new(vec![
            0;
            MAX_USER_PLAINTEXT_BYTES
                + 1
        ]))),
        Err(ConfidentialFfiError::Capacity)
    ));
    for checkpoint in [vec![], vec![255; 4], b"KDR1".to_vec(), vec![0; 1024]] {
        assert!(actor
            .restore_room(
                checkpoint,
                vec![],
                u64::MAX,
                u64::MAX,
                u64::MAX,
                None,
                vec![]
            )
            .is_err());
    }
    assert!(host.0.lock().unwrap().room.is_none());
    host.0.lock().unwrap().roster = vec![identity.target.clone(); 129];
    assert!(matches!(
        actor.create_room(identity.snapshot.clone(), vec![]),
        Err(ConfidentialFfiError::HostCallbackFailed)
    ));
    host.0.lock().unwrap().roster = vec![identity.target.clone()];
    actor
        .create_room(identity.snapshot.clone(), vec![])
        .unwrap();
    host.publish(envelope(
        &identity,
        FfiEnvelopeKind::Application,
        0,
        1,
        vec![0; ROOM_WIRE_MAX_BYTES + 1],
    ));
    assert!(matches!(
        actor.open_application_message(),
        Err(ConfidentialFfiError::HostCallbackFailed)
    ));
    for len in [0, 1, 41, 262_145] {
        assert!(matches!(
            inspect_kvkb1_header(vec![0; len], uuid(2), uuid(1), 1),
            Err(ConfidentialFfiError::CapsuleBounds)
        ));
    }
}

#[test]
fn poison_is_fail_closed_and_close_erases_owned_state() {
    let created = make(3);
    let d = created.device.clone();
    assert!(std::thread::spawn(move || {
        let _guard = d.state.lock().unwrap();
        panic!("synthetic poison");
    })
    .join()
    .is_err());
    assert_eq!(
        created.device.generation(),
        Err(ConfidentialFfiError::Quarantined)
    );
    created.device.close();
    assert!(created.device.is_closed());
    assert!(created
        .device
        .state
        .lock()
        .unwrap_err()
        .into_inner()
        .is_none());
}

#[test]
fn closed_error_table_has_exactly_34_string_free_abi_discriminants() {
    let variants = [
        ConfidentialFfiError::InvalidInput,
        ConfidentialFfiError::Busy,
        ConfidentialFfiError::Closed,
        ConfidentialFfiError::RestoreRequired,
        ConfidentialFfiError::Context,
        ConfidentialFfiError::Storage,
        ConfidentialFfiError::Conflict,
        ConfidentialFfiError::Crypto,
        ConfidentialFfiError::Capacity,
        ConfidentialFfiError::Replay,
        ConfidentialFfiError::EpochMismatch,
        ConfidentialFfiError::UnauthorisedDevice,
        ConfidentialFfiError::ScopeMismatch,
        ConfidentialFfiError::CapsuleBounds,
        ConfidentialFfiError::InvalidMagic,
        ConfidentialFfiError::InvalidHeader,
        ConfidentialFfiError::InvalidPrincipal,
        ConfidentialFfiError::InvalidEpoch,
        ConfidentialFfiError::InvalidKdfParameters,
        ConfidentialFfiError::InvalidEncoding,
        ConfidentialFfiError::CiphertextTooShort,
        ConfidentialFfiError::OrganisationMismatch,
        ConfidentialFfiError::AccountMismatch,
        ConfidentialFfiError::BackupEpochMismatch,
        ConfidentialFfiError::InvalidBackupSecret,
        ConfidentialFfiError::AuthenticationFailed,
        ConfidentialFfiError::HostCipherUnavailable,
        ConfidentialFfiError::HostStorageConflict,
        ConfidentialFfiError::HostStorageUnavailable,
        ConfidentialFfiError::HostCallbackFailed,
        ConfidentialFfiError::Cancelled,
        ConfidentialFfiError::Quarantined,
        ConfidentialFfiError::ReAdmissionRequired,
        ConfidentialFfiError::CatchUpRequired,
    ];
    let mut tags = std::collections::BTreeSet::new();
    for value in variants {
        let mut bytes = Vec::new();
        <ConfidentialFfiError as Lower<UniFfiTag>>::write(value, &mut bytes);
        assert_eq!(bytes.len(), 4);
        assert!(tags.insert(bytes));
    }
    assert_eq!(tags.len(), 34);
    let source = include_str!("error.rs");
    let body = source
        .split("pub enum ConfidentialFfiError {")
        .nth(1)
        .unwrap()
        .split('}')
        .next()
        .unwrap();
    assert_eq!(body.lines().filter(|l| l.trim().ends_with(',')).count(), 34);
    assert!(!source.contains("flat_error"));
    assert!(include_str!("../../kodera-rs/src/lib.rs")
        .lines()
        .any(|l| l == "#![forbid(unsafe_code)]"));
    assert!(include_str!("lib.rs")
        .lines()
        .any(|l| l == "#![deny(unsafe_code)]"));
    for retired in [
        "crypto_probe",
        "CryptoProbe",
        "BridgeError",
        "Plaintext",
        "wrapping_key_hex",
    ] {
        for source in [
            include_str!("lib.rs"),
            include_str!("device.rs"),
            include_str!("room.rs"),
        ] {
            assert!(!source.contains(retired));
        }
    }
}

mod foreign_callbacks {
    use super::*;
    use std::{mem::ManuallyDrop, ptr::NonNull, sync::Once};
    use uniffi::RustBuffer;
    fn fail(handle: u64, status: &mut RustCallStatus) {
        *status = match handle {
            1 => RustCallStatus::error("boom"),
            2 => RustCallStatus {
                code: RustCallStatusCode::UnexpectedError,
                error_buf: ManuallyDrop::new(RustBuffer::new()),
            },
            3 => RustCallStatus {
                code: RustCallStatusCode::UnexpectedError,
                error_buf: ManuallyDrop::new(RustBuffer::from_vec(vec![255])),
            },
            4 => RustCallStatus {
                code: RustCallStatusCode::Error,
                error_buf: ManuallyDrop::new(RustBuffer::new()),
            },
            5 => RustCallStatus {
                code: RustCallStatusCode::Error,
                error_buf: ManuallyDrop::new(RustBuffer::from_vec(vec![255])),
            },
            6 => RustCallStatus {
                code: RustCallStatusCode::Error,
                error_buf: ManuallyDrop::new(<ConfidentialFfiError as Lower<UniFfiTag>>::lower(
                    ConfidentialFfiError::Cancelled,
                )),
            },
            _ => RustCallStatus::default(),
        };
    }
    extern "C" fn free(_: u64) {}
    extern "C" fn clone_handle(h: u64) -> u64 {
        h
    }
    extern "C" fn current(h: u64, out: &mut i8, status: &mut RustCallStatus) {
        fail(h, status);
        if h == 7 {
            *out = 3;
        }
    }
    extern "C" fn roster(h: u64, out: &mut RustBuffer, status: &mut RustCallStatus) {
        fail(h, status);
        if h == 7 {
            *out = RustBuffer::from_vec(vec![255]);
        }
    }
    extern "C" fn feed(h: u64, _: u64, out: &mut RustBuffer, status: &mut RustCallStatus) {
        fail(h, status);
        if h == 7 {
            *out = RustBuffer::from_vec(vec![255]);
        }
    }
    extern "C" fn pin(h: u64, input: RustBuffer, _: &mut (), status: &mut RustCallStatus) {
        let _ = <FfiHistoryPin as Lift<UniFfiTag>>::try_lift(input).unwrap();
        fail(h, status);
    }
    extern "C" fn verify(
        h: u64,
        pin: RustBuffer,
        ack: RustBuffer,
        _: &mut i8,
        status: &mut RustCallStatus,
    ) {
        let _ = <FfiHistoryPin as Lift<UniFfiTag>>::try_lift(pin).unwrap();
        let _ = <FfiCasAcknowledgement as Lift<UniFfiTag>>::try_lift(ack).unwrap();
        fail(h, status);
    }
    extern "C" fn initial(
        h: u64,
        input: RustBuffer,
        _: &mut RustBuffer,
        status: &mut RustCallStatus,
    ) {
        let _ = <FfiInitialRoomCasRequest as Lift<UniFfiTag>>::try_lift(input).unwrap();
        fail(h, status);
    }
    extern "C" fn room(h: u64, input: RustBuffer, _: &mut RustBuffer, status: &mut RustCallStatus) {
        let _ = <FfiRoomCasRequest as Lift<UniFfiTag>>::try_lift(input).unwrap();
        fail(h, status);
    }
    fn initialize() {
        static ONCE: Once = Once::new();
        ONCE.call_once(|| {
            let vtable = Box::leak(Box::new(
                crate::callback::UniFfiTraitVtableHostVaultCallback {
                    uniffi_free: free,
                    uniffi_clone: clone_handle,
                    check_current: current,
                    fetch_roster: roster,
                    fetch_feed_page: feed,
                    pin_history: pin,
                    verify_history_pin: verify,
                    compare_and_swap_initial_room: initial,
                    compare_and_swap_room: room,
                },
            ));
            crate::callback::uniffi_kodera_rs_ffi_fn_init_callback_vtable_hostvaultcallback(
                NonNull::from(vtable),
            );
        });
    }
    #[test]
    fn generated_callback_vtable_discards_unexpected_and_malformed_error_buffers() {
        initialize();
        let scope = FfiRoomScope {
            owner_id: uuid(1),
            org_id: uuid(2),
            membership_id: uuid(3),
            device_public_key: "00".repeat(32),
            device_id: uuid(4),
            room_id: uuid(5),
        };
        let pin = FfiHistoryPin {
            scope: scope.clone(),
            expected_generation: 1,
            generation: 2,
            checkpoint_sha256: vec![0; 32],
            cursor: 0,
            receipts: vec![],
            sealed_history: vec![],
        };
        let req = FfiRoomCasRequest {
            scope: scope.clone(),
            expected_room_generation: 1,
            room_generation: 2,
            expected_marks_generation: 1,
            marks_generation: 2,
            epoch: 0,
            cursor: 0,
            checkpoint: vec![],
            marks: vec![],
            pending_sends: vec![],
            history_pin: Some(pin.clone()),
        };
        let ack = acknowledgement(&req);
        let initial = FfiInitialRoomCasRequest {
            scope,
            expected_device_host_generation: 1,
            device_host_generation: 2,
            expected_device_native_generation: 1,
            device_native_generation: 2,
            sealed_device: vec![],
            device_http_record: vec![],
            room: req.clone(),
            welcome: None,
        };
        for handle in 1..=6 {
            let callback =
                <Box<dyn HostVaultCallback> as Lift<UniFfiTag>>::try_lift(handle).unwrap();
            let expected = if handle == 6 {
                ConfidentialFfiError::Cancelled
            } else {
                ConfidentialFfiError::HostCallbackFailed
            };
            assert_eq!(callback.check_current(), Err(expected));
            assert_eq!(callback.fetch_roster().unwrap_err(), expected);
            assert_eq!(callback.fetch_feed_page(0).unwrap_err(), expected);
            assert_eq!(callback.pin_history(pin.clone()), Err(expected));
            assert_eq!(
                callback.verify_history_pin(pin.clone(), ack.clone()),
                Err(expected)
            );
            assert_eq!(
                callback
                    .compare_and_swap_initial_room(initial.clone())
                    .unwrap_err(),
                expected
            );
            assert_eq!(
                callback.compare_and_swap_room(req.clone()).unwrap_err(),
                expected
            );
        }
        let callback = <Box<dyn HostVaultCallback> as Lift<UniFfiTag>>::try_lift(7).unwrap();
        assert_eq!(
            callback.check_current(),
            Err(ConfidentialFfiError::HostCallbackFailed)
        );
        assert_eq!(
            callback.fetch_roster().unwrap_err(),
            ConfidentialFfiError::HostCallbackFailed
        );
        assert_eq!(
            callback.fetch_feed_page(0).unwrap_err(),
            ConfidentialFfiError::HostCallbackFailed
        );
    }
}

#[test]
fn all_secret_entrypoints_refuse_invalid_lengths_and_hostile_storage() {
    let created = make(3);
    for len in [0, 1, 31, 33, 4096] {
        let invalid_host = || HostSecretInput(Zeroizing::new(vec![5; len]));
        let invalid_backup = || BackupSecretInput(Zeroizing::new(vec![5; len]));
        assert!(matches!(
            ConfidentialDevice::unlock_vault(
                scope(3),
                created.kmve1_envelope.clone(),
                invalid_host(),
                created.device_checkpoint.clone(),
                created.device_public_key.clone(),
                1
            ),
            Err(ConfidentialFfiError::InvalidInput)
        ));
        assert!(matches!(
            created.device.rotate_host_secret(
                created.kmve1_envelope.clone(),
                invalid_host(),
                host(7)
            ),
            Err(ConfidentialFfiError::InvalidInput)
        ));
        assert!(matches!(
            created.device.rotate_host_secret(
                created.kmve1_envelope.clone(),
                host(7),
                invalid_host()
            ),
            Err(ConfidentialFfiError::InvalidInput)
        ));
        assert!(matches!(
            created.device.seal_mobile_backup(
                created.device_checkpoint.clone(),
                1,
                FfiBackupKdfKind::RecoveryKey,
                0,
                None,
                invalid_backup()
            ),
            Err(ConfidentialFfiError::InvalidInput)
        ));
        assert!(matches!(
            restore_mobile_backup(
                scope(3),
                vec![],
                1,
                backup(9),
                invalid_host(),
                true,
                created.device_public_key.clone(),
                1
            ),
            Err(ConfidentialFfiError::InvalidInput)
        ));
    }
    let capsule = created
        .device
        .seal_mobile_backup(
            created.device_checkpoint.clone(),
            1,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(9),
        )
        .unwrap();
    // Every byte is authenticated or structural. No altered envelope can unlock.
    for at in 0..created.kmve1_envelope.len() {
        let mut bytes = created.kmve1_envelope.clone();
        bytes[at] ^= 1;
        assert!(ConfidentialDevice::unlock_vault(
            scope(3),
            bytes,
            host(7),
            created.device_checkpoint.clone(),
            created.device_public_key.clone(),
            1
        )
        .is_err());
    }
    for at in 0..capsule.len() {
        let mut bytes = capsule.clone();
        bytes[at] ^= 1;
        assert!(restore_mobile_backup(
            scope(3),
            bytes,
            1,
            backup(9),
            host(8),
            true,
            created.device_public_key.clone(),
            1
        )
        .is_err());
    }
    assert!(matches!(
        ConfidentialDevice::unlock_vault(
            scope(3),
            created.kmve1_envelope,
            host(7),
            vec![0; 17 * 1024 * 1024 + 1],
            created.device_public_key,
            1
        ),
        Err(ConfidentialFfiError::Capacity)
    ));
}

#[test]
fn terminal_stops_cannot_resume_from_an_older_live_checkpoint() {
    let identity = identity(3);
    let host = TestHost::new(vec![identity.target.clone()]);
    let actor = identity
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(host.clone()))
        .unwrap();
    actor
        .create_room(identity.snapshot.clone(), vec![])
        .unwrap();
    let prior = host.0.lock().unwrap().room.clone().unwrap();
    actor.stop_room(FfiRoomStop::ReAdmissionRequired).unwrap();
    actor.stop_room(FfiRoomStop::ReAdmissionRequired).unwrap();
    assert_eq!(
        actor.restore_room(
            prior.checkpoint,
            prior.marks,
            prior.epoch,
            prior.room_generation,
            prior.marks_generation,
            None,
            prior.pending_sends
        ),
        Err(ConfidentialFfiError::ReAdmissionRequired)
    );
    assert!(matches!(
        actor.stage_rotate_epoch(),
        Err(ConfidentialFfiError::ReAdmissionRequired)
    ));
    assert!(actor.read_history().unwrap().is_empty());
}

#[test]
fn admission_requires_a_fresh_http_record_before_backup() {
    let created = make(3);
    let mut record = DeviceHttpRecord {
        version: 1,
        record_id: uuid(33),
        scope: [
            scope(3).account_id,
            scope(3).org_id,
            scope(3).membership_id,
            kodera_rs::encode_hex(&created.device_public_key),
        ],
        native_generation: 1,
        sealed_sha256: kodera_rs::encode_hex(&kodera_rs::sha256(&created.device_checkpoint)),
        admission: None,
        pending: None,
        publication: None,
    };
    let stale = record.encode().unwrap();
    created
        .device
        .attach_device_record(2, stale.clone())
        .unwrap();
    let seal = |checkpoint| {
        created.device.seal_mobile_backup(
            checkpoint,
            1,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(9),
        )
    };
    seal(created.device_checkpoint.clone()).unwrap();
    let admitted = created.device.admit_device(uuid(23), 1).unwrap();
    assert_eq!(
        seal(admitted.device_checkpoint.clone()),
        Err(ConfidentialFfiError::RestoreRequired)
    );
    assert_eq!(
        created.device.attach_device_record(3, stale),
        Err(ConfidentialFfiError::InvalidInput)
    );
    record.native_generation = admitted.native_generation;
    record.sealed_sha256 = kodera_rs::encode_hex(&kodera_rs::sha256(&admitted.device_checkpoint));
    record.admission = Some(DeviceHttpAdmission {
        operation_id: uuid(43),
        body_sha256: kodera_rs::encode_hex(&kodera_rs::sha256(b"registration")),
        device_id: uuid(23),
        response_sha256: kodera_rs::encode_hex(&kodera_rs::sha256(b"admission")),
    });
    let fresh = record.encode().unwrap();
    created
        .device
        .attach_device_record(3, fresh.clone())
        .unwrap();
    let capsule = seal(admitted.device_checkpoint.clone()).unwrap();
    let mut admitted_scope = scope(3);
    admitted_scope.device_id = Some(uuid(23));
    let restored = restore_mobile_backup(
        admitted_scope.clone(),
        capsule,
        1,
        backup(9),
        host(8),
        true,
        created.device_public_key.clone(),
        admitted.native_generation,
    )
    .unwrap();
    assert_eq!(restored.device_http_record, Some(fresh.clone()));
    assert_eq!(restored.host_generation, Some(3));
    assert_eq!(restored.device_checkpoint, admitted.device_checkpoint);
    let restarted = ConfidentialDevice::unlock_vault(
        admitted_scope,
        restored.kmve1_envelope,
        host(8),
        restored.device_checkpoint.clone(),
        restored.device_public_key,
        restored.native_generation,
    )
    .unwrap();
    assert_eq!(
        restarted.seal_mobile_backup(
            restored.device_checkpoint.clone(),
            2,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(9)
        ),
        Err(ConfidentialFfiError::RestoreRequired)
    );
    restarted
        .attach_device_record(
            restored.host_generation.unwrap(),
            restored.device_http_record.unwrap(),
        )
        .unwrap();
    restarted
        .seal_mobile_backup(
            restored.device_checkpoint,
            2,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(9),
        )
        .unwrap();
}

#[test]
fn stop_refuses_staged_commits_and_revoked_authority_without_writes() {
    let identity = identity(3);
    let host = TestHost::new(vec![identity.target.clone()]);
    let actor = identity
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(host.clone()))
        .unwrap();
    actor.create_room(identity.snapshot, vec![]).unwrap();
    let bridge = actor.test_bridge();
    let prior = bridge.last_room.lock().unwrap().clone();
    let staged = actor.stage_rotate_epoch().unwrap();
    // A stale wrapper snapshot must not hide a commit that is still live in the core.
    *bridge.last_room.lock().unwrap() = prior;
    host.0.lock().unwrap().events.clear();
    assert_eq!(
        actor.stop_room(FfiRoomStop::CatchUpRequired),
        Err(ConfidentialFfiError::Busy)
    );
    assert!(host.0.lock().unwrap().events.is_empty());
    assert_eq!(actor.pending_commit().unwrap().unwrap().id, staged.id);
    *bridge.last_room.lock().unwrap() = host.0.lock().unwrap().room.clone();
    host.refuse(&staged);
    actor.abort_staged_commit(staged.id).unwrap();
    {
        let mut state = host.0.lock().unwrap();
        state.events.clear();
        state.revoked = true;
    }
    assert_eq!(
        actor.stop_room(FfiRoomStop::CatchUpRequired),
        Err(ConfidentialFfiError::Context)
    );
    assert!(host.0.lock().unwrap().events.is_empty());
}

#[test]
fn phase_one_pin_and_cas_conflict_preserve_last_verified_pin() {
    use crate::callback::CallbackHostBridge;
    use kodera_rs::confidential_room::*;
    use std::sync::atomic::AtomicBool;
    let host = TestHost::default();
    let bridge = CallbackHostBridge::new(
        Arc::new(host.clone()),
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    );
    let pin = HistoryPin {
        scope: RoomRecordScope {
            owner_id: uuid(1),
            org_id: uuid(2),
            membership_id: uuid(13),
            device_public_key: kodera_rs::encode_hex(&random_bytes::<32>()),
            device_id: uuid(23),
            room_id: uuid(99),
        },
        expected_generation: 0,
        generation: 1,
        checkpoint_sha256: kodera_rs::sha256(b"prior checkpoint"),
        cursor: 7,
        receipts: vec![],
        sealed_history: vec![],
    };
    let ack = VaultCommitAck {
        room_generation: 1,
        marks_generation: 1,
        checkpoint_sha256: pin.checkpoint_sha256,
        marks_sha256: kodera_rs::sha256(b"prior marks"),
        pending_sends: vec![],
        device: None,
    };
    bridge.pin_history(&pin).unwrap();
    assert!(bridge.last_pin.lock().unwrap().is_none());
    assert!(bridge.verify_history_pin(&pin, &ack).unwrap());
    let mut proposed = pin.clone();
    proposed.expected_generation = 1;
    proposed.generation = 2;
    proposed.cursor = 8;
    proposed.checkpoint_sha256 = kodera_rs::sha256(b"proposed checkpoint");
    bridge.pin_history(&proposed).unwrap();
    let req = RoomCasRequest {
        scope: proposed.scope.clone(),
        expected_room_generation: 1,
        room_generation: 2,
        expected_marks_generation: 1,
        marks_generation: 2,
        epoch: 0,
        cursor: 8,
        checkpoint: b"proposed checkpoint".to_vec(),
        marks: vec![],
        pending_sends: vec![],
        history_pin: Some(proposed.clone()),
    };
    assert_eq!(
        bridge.compare_and_swap_room(&req).unwrap(),
        CasOutcome::Conflict
    );
    let assert_prior = || {
        let last = bridge.last_pin.lock().unwrap();
        let last = last.as_ref().unwrap();
        assert_eq!(last.generation, pin.generation);
        assert_eq!(last.cursor, pin.cursor);
        assert_eq!(last.checkpoint_sha256, pin.checkpoint_sha256);
    };
    assert_prior();
    assert!(!bridge.verify_history_pin(&proposed, &ack).unwrap());
    assert_prior();
    host.0.lock().unwrap().fail = Some(ConfidentialFfiError::HostCallbackFailed);
    assert!(bridge
        .verify_history_pin(&proposed, &req.acknowledgement())
        .is_err());
    assert_prior();
    assert!(bridge
        .verify_history_pin(&proposed, &req.acknowledgement())
        .unwrap());
    assert_eq!(
        bridge.last_pin.lock().unwrap().as_ref().unwrap().generation,
        2
    );
}

#[test]
fn join_and_restore_use_the_durable_cursor_for_staged_outcomes() {
    let alice = identity(3);
    let bob = identity(4);
    let a_host = TestHost::new(vec![alice.target.clone(), bob.target.clone()]);
    let b_host = TestHost::new(vec![alice.target.clone(), bob.target.clone()]);
    let a = alice
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(a_host))
        .unwrap();
    let b = bob
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(b_host.clone()))
        .unwrap();
    let initial = a
        .create_room(alice.snapshot.clone(), vec![bob.peer.clone()])
        .unwrap()
        .unwrap();
    b_host.0.lock().unwrap().head = 7;
    b.join_room(
        bob.snapshot.clone(),
        envelope(
            &alice,
            FfiEnvelopeKind::Welcome,
            1,
            7,
            initial.welcome.unwrap(),
        ),
    )
    .unwrap();
    let staged = b.stage_rotate_epoch().unwrap();
    b_host.0.lock().unwrap().feed_after.clear();
    assert_eq!(
        b.confirm_staged_commit(staged.id.clone()),
        Err(ConfidentialFfiError::Conflict)
    );
    assert_eq!(b_host.0.lock().unwrap().feed_after.first(), Some(&7));
    b_host.accept(&staged, 8);
    b.confirm_staged_commit(staged.id).unwrap();
    let sent = b
        .seal_application_message(message("advance cursor"))
        .unwrap();
    b_host.publish(envelope(
        &bob,
        FfiEnvelopeKind::Application,
        sent.epoch,
        9,
        sent.ciphertext,
    ));
    b.open_application_message().unwrap();
    b.acknowledge_delivery(9).unwrap();
    let staged = b.stage_rotate_epoch().unwrap();
    let restored = bob
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(b_host.clone()))
        .unwrap();
    b_host.restore(&restored).unwrap();
    b_host.0.lock().unwrap().feed_after.clear();
    assert_eq!(
        restored.confirm_staged_commit(staged.id),
        Err(ConfidentialFfiError::Conflict)
    );
    assert_eq!(b_host.0.lock().unwrap().feed_after.first(), Some(&8));
}

#[test]
fn http_record_host_generation_bounds_round_trip_and_reject_invalid_archives() {
    let identity = identity(3);
    for generation in [0, 1, MAX_SAFE_INTEGER, MAX_SAFE_INTEGER + 1, u64::MAX] {
        assert_eq!(
            identity
                .created
                .device
                .attach_device_record(generation, identity.snapshot.device_http_record.clone()),
            Err(ConfidentialFfiError::InvalidInput)
        );
    }
    for generation in [identity.snapshot.native_generation, MAX_SAFE_INTEGER - 1] {
        identity
            .created
            .device
            .attach_device_record(generation, identity.snapshot.device_http_record.clone())
            .unwrap();
        let capsule = identity
            .created
            .device
            .seal_mobile_backup(
                identity.snapshot.device_checkpoint.clone(),
                1,
                FfiBackupKdfKind::RecoveryKey,
                0,
                None,
                backup(9),
            )
            .unwrap();
        let secret = random_bytes::<32>();
        let archive = kodera_rs::open_kvkb1_capsule_with_secret(
            &capsule,
            &identity.scope.org_id,
            &identity.scope.account_id,
            1,
            backup(9).0.as_slice().try_into().unwrap(),
        )
        .unwrap();
        let header_len = u32::from_be_bytes(archive[..4].try_into().unwrap()) as usize;
        let header = std::str::from_utf8(&archive[8..8 + header_len]).unwrap();
        let record_id = DeviceHttpRecord::decode(&identity.snapshot.device_http_record)
            .unwrap()
            .record_id;
        for invalid in [0, 1, MAX_SAFE_INTEGER, u64::MAX] {
            let header = header.replace(
                &format!(",{generation},\"{record_id}\"]"),
                &format!(",{invalid},\"{record_id}\"]"),
            );
            let mut altered = Zeroizing::new(Vec::new());
            altered.extend_from_slice(&(header.len() as u32).to_be_bytes());
            altered.extend_from_slice(&archive[4..8]);
            altered.extend_from_slice(header.as_bytes());
            altered.extend_from_slice(&archive[8 + header_len..]);
            let capsule = kodera_rs::seal_mobile_kvkb1_capsule_with_secret(
                &identity.scope.org_id,
                &identity.scope.account_id,
                1,
                kodera_rs::KeyBackupKdfKind::RecoveryKey,
                0,
                &secret,
                None,
                &altered,
            )
            .unwrap();
            assert!(matches!(
                restore_mobile_backup(
                    identity.scope.clone(),
                    capsule,
                    1,
                    BackupSecretInput(Zeroizing::new(secret.to_vec())),
                    host(8),
                    true,
                    identity.created.device_public_key.clone(),
                    identity.snapshot.native_generation
                ),
                Err(ConfidentialFfiError::InvalidHeader)
            ));
        }
        let restored = restore_mobile_backup(
            identity.scope.clone(),
            capsule,
            1,
            backup(9),
            host(8),
            true,
            identity.created.device_public_key.clone(),
            identity.snapshot.native_generation,
        )
        .unwrap();
        assert_eq!(restored.host_generation, Some(generation));
        assert_eq!(
            restored.device_http_record,
            Some(identity.snapshot.device_http_record.clone())
        );
    }
}

#[test]
fn active_room_limit_is_128_and_dropped_actors_release_capacity() {
    let identity = identity(3);
    let mut rooms = Vec::new();
    for n in 0..128 {
        rooms.push(
            identity
                .created
                .device
                .clone()
                .open_room_actor(uuid(1000 + n), Box::new(TestHost::default()))
                .unwrap(),
        );
    }
    assert!(matches!(
        identity
            .created
            .device
            .clone()
            .open_room_actor(uuid(2000), Box::new(TestHost::default())),
        Err(ConfidentialFfiError::Capacity)
    ));
    rooms.pop();
    identity
        .created
        .device
        .clone()
        .open_room_actor(uuid(2000), Box::new(TestHost::default()))
        .unwrap();
}

#[test]
fn rotation_rejects_an_authenticated_envelope_with_a_different_seed() {
    use kodera_rs::mobile_vault_envelope::*;
    let created = make(3);
    let scope = scope(3);
    let envelope_scope = MobileVaultEnvelopeScope {
        vault_id: scope.vault_id,
        account_id: scope.account_id,
        org_id: scope.org_id,
        membership_id: scope.membership_id,
        device_key: kodera_rs::encode_hex(&created.device_public_key),
    };
    let seed = random_bytes::<32>();
    let envelope = seal_kmve1(
        &envelope_scope,
        1,
        host(7).0.as_slice().try_into().unwrap(),
        &seed,
    )
    .unwrap();
    assert!(matches!(
        created
            .device
            .rotate_host_secret(envelope, host(7), host(8)),
        Err(ConfidentialFfiError::ScopeMismatch)
    ));
}

#[test]
fn post_initial_cas_reconciliation_failures_quarantine_the_device() {
    use std::sync::atomic::Ordering;
    for fault in 0..3 {
        let identity = identity(3);
        let host = TestHost::new(vec![identity.target.clone()]);
        let actor = identity
            .created
            .device
            .clone()
            .open_room_actor(uuid(99), Box::new(host.clone()))
            .unwrap();
        let bridge = actor.test_bridge();
        host.0.lock().unwrap().after_initial = Some(Box::new(move || {
            if fault == 0 {
                assert!(std::thread::spawn(move || {
                    let _guard = bridge.last_initial.lock().unwrap();
                    panic!("synthetic poison after initial commit");
                })
                .join()
                .is_err());
            } else {
                let mut initial = bridge.last_initial.lock().unwrap();
                let req = initial.as_mut().unwrap();
                if fault == 1 {
                    req.sealed_device.clear();
                } else {
                    req.device_native_generation += 1;
                }
            }
        }));
        assert!(matches!(
            actor.create_room(identity.snapshot, vec![]),
            Err(ConfidentialFfiError::Quarantined)
        ));
        assert!(host.0.lock().unwrap().initial.is_some());
        assert!(identity.created.device.quarantined.load(Ordering::Acquire));
        assert_eq!(
            identity.created.device.generation(),
            Err(ConfidentialFfiError::Quarantined)
        );
        assert!(matches!(
            actor.read_history(),
            Err(ConfidentialFfiError::Quarantined)
        ));
    }
}

#[test]
fn poisoned_boundary_and_room_mutexes_report_quarantined() {
    let boundary = RoomBoundaryClassifier::new();
    assert!(
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| boundary.test_poison())).is_err()
    );
    assert!(boundary.is_closed());
    assert_eq!(
        boundary.mark_protected(uuid(99)),
        Err(ConfidentialFfiError::Quarantined)
    );
    boundary.close();
    assert_eq!(
        boundary.mark_protected(uuid(99)),
        Err(ConfidentialFfiError::Closed)
    );

    let identity = identity(3);
    let host = TestHost::new(vec![identity.target.clone()]);
    let actor = identity
        .created
        .device
        .clone()
        .open_room_actor(uuid(99), Box::new(host.clone()))
        .unwrap();
    host.0.lock().unwrap().after_initial = Some(Box::new(|| panic!("synthetic room poison")));
    assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let _ = actor.create_room(identity.snapshot, vec![]);
    }))
    .is_err());
    assert!(actor.is_closed());
    assert!(matches!(
        actor.read_history(),
        Err(ConfidentialFfiError::Quarantined)
    ));
    actor.close();
    assert!(matches!(
        actor.read_history(),
        Err(ConfidentialFfiError::Closed)
    ));
}

#[test]
fn os_random_fills_runtime_buffers() {
    let first = random_bytes::<32>();
    let second = random_bytes::<32>();
    assert_ne!(first, second);
    kodera_rs::fill_os_random(&mut []).unwrap();
}

#[test]
fn revocation_at_the_pre_pin_fence_writes_no_history() {
    let fixture = || {
        let identity = identity(3);
        let host = TestHost::new(vec![identity.target.clone()]);
        let actor = identity
            .created
            .device
            .clone()
            .open_room_actor(uuid(99), Box::new(host.clone()))
            .unwrap();
        actor.create_room(identity.snapshot, vec![]).unwrap();
        {
            let mut s = host.0.lock().unwrap();
            s.events.clear();
            s.current_checks = 0;
        }
        (actor, host)
    };
    let (control, control_host) = fixture();
    control.stop_room(FfiRoomStop::CatchUpRequired).unwrap();
    let pre_pin_check = control_host.0.lock().unwrap().pin_checks[0];
    let (actor, host) = fixture();
    host.0.lock().unwrap().revoke_on_check = Some(pre_pin_check);
    assert_eq!(
        actor.stop_room(FfiRoomStop::CatchUpRequired),
        Err(ConfidentialFfiError::Context)
    );
    assert!(host.0.lock().unwrap().events.is_empty());
}

mod ed25519_test_verify {
    type Gf = [i64; 16];

    const K: [u64; 80] = [
        0x428a2f98d728ae22,
        0x7137449123ef65cd,
        0xb5c0fbcfec4d3b2f,
        0xe9b5dba58189dbbc,
        0x3956c25bf348b538,
        0x59f111f1b605d019,
        0x923f82a4af194f9b,
        0xab1c5ed5da6d8118,
        0xd807aa98a3030242,
        0x12835b0145706fbe,
        0x243185be4ee4b28c,
        0x550c7dc3d5ffb4e2,
        0x72be5d74f27b896f,
        0x80deb1fe3b1696b1,
        0x9bdc06a725c71235,
        0xc19bf174cf692694,
        0xe49b69c19ef14ad2,
        0xefbe4786384f25e3,
        0x0fc19dc68b8cd5b5,
        0x240ca1cc77ac9c65,
        0x2de92c6f592b0275,
        0x4a7484aa6ea6e483,
        0x5cb0a9dcbd41fbd4,
        0x76f988da831153b5,
        0x983e5152ee66dfab,
        0xa831c66d2db43210,
        0xb00327c898fb213f,
        0xbf597fc7beef0ee4,
        0xc6e00bf33da88fc2,
        0xd5a79147930aa725,
        0x06ca6351e003826f,
        0x142929670a0e6e70,
        0x27b70a8546d22ffc,
        0x2e1b21385c26c926,
        0x4d2c6dfc5ac42aed,
        0x53380d139d95b3df,
        0x650a73548baf63de,
        0x766a0abb3c77b2a8,
        0x81c2c92e47edaee6,
        0x92722c851482353b,
        0xa2bfe8a14cf10364,
        0xa81a664bbc423001,
        0xc24b8b70d0f89791,
        0xc76c51a30654be30,
        0xd192e819d6ef5218,
        0xd69906245565a910,
        0xf40e35855771202a,
        0x106aa07032bbd1b8,
        0x19a4c116b8d2d0c8,
        0x1e376c085141ab53,
        0x2748774cdf8eeb99,
        0x34b0bcb5e19b48a8,
        0x391c0cb3c5c95a63,
        0x4ed8aa4ae3418acb,
        0x5b9cca4f7763e373,
        0x682e6ff3d6b2b8a3,
        0x748f82ee5defb2fc,
        0x78a5636f43172f60,
        0x84c87814a1f0ab72,
        0x8cc702081a6439ec,
        0x90befffa23631e28,
        0xa4506cebde82bde9,
        0xbef9a3f7b2c67915,
        0xc67178f2e372532b,
        0xca273eceea26619c,
        0xd186b8c721c0c207,
        0xeada7dd6cde0eb1e,
        0xf57d4f7fee6ed178,
        0x06f067aa72176fba,
        0x0a637dc5a2c898a6,
        0x113f9804bef90dae,
        0x1b710b35131c471b,
        0x28db77f523047d84,
        0x32caab7b40c72493,
        0x3c9ebe0a15c9bebc,
        0x431d67c49c100d4c,
        0x4cc5d4becb3e42b6,
        0x597f299cfc657e2a,
        0x5fcb6fab3ad6faec,
        0x6c44198c4a475817,
    ];

    fn sha512(parts: &[&[u8]]) -> [u8; 64] {
        let mut msg = Vec::new();
        for part in parts {
            msg.extend_from_slice(part);
        }
        let bit_len = (msg.len() as u128) * 8;
        msg.push(0x80);
        while (msg.len() % 128) != 112 {
            msg.push(0);
        }
        msg.extend_from_slice(&bit_len.to_be_bytes());
        let mut h: [u64; 8] = [
            0x6a09e667f3bcc908,
            0xbb67ae8584caa73b,
            0x3c6ef372fe94f82b,
            0xa54ff53a5f1d36f1,
            0x510e527fade682d1,
            0x9b05688c2b3e6c1f,
            0x1f83d9abfb41bd6b,
            0x5be0cd19137e2179,
        ];
        for block in msg.as_chunks::<128>().0 {
            let mut w = [0u64; 80];
            for i in 0..16 {
                w[i] = u64::from_be_bytes(block[8 * i..8 * (i + 1)].try_into().unwrap());
            }
            for i in 16..80 {
                let s0 = w[i - 15].rotate_right(1) ^ w[i - 15].rotate_right(8) ^ (w[i - 15] >> 7);
                let s1 = w[i - 2].rotate_right(19) ^ w[i - 2].rotate_right(61) ^ (w[i - 2] >> 6);
                w[i] = w[i - 16]
                    .wrapping_add(s0)
                    .wrapping_add(w[i - 7])
                    .wrapping_add(s1);
            }
            let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
            for i in 0..80 {
                let s1 = e.rotate_right(14) ^ e.rotate_right(18) ^ e.rotate_right(41);
                let ch = (e & f) ^ ((!e) & g);
                let t1 = hh
                    .wrapping_add(s1)
                    .wrapping_add(ch)
                    .wrapping_add(K[i])
                    .wrapping_add(w[i]);
                let s0 = a.rotate_right(28) ^ a.rotate_right(34) ^ a.rotate_right(39);
                let maj = (a & b) ^ (a & c) ^ (b & c);
                let t2 = s0.wrapping_add(maj);
                hh = g;
                g = f;
                f = e;
                e = d.wrapping_add(t1);
                d = c;
                c = b;
                b = a;
                a = t1.wrapping_add(t2);
            }
            for (slot, delta) in h.iter_mut().zip([a, b, c, d, e, f, g, hh]) {
                *slot = slot.wrapping_add(delta);
            }
        }
        let mut out = [0u8; 64];
        for (i, word) in h.iter().enumerate() {
            out[8 * i..8 * (i + 1)].copy_from_slice(&word.to_be_bytes());
        }
        out
    }

    const D: Gf = [
        0x78a3, 0x1359, 0x4dca, 0x75eb, 0xd8ab, 0x4141, 0x0a4d, 0x0070, 0xe898, 0x7779, 0x4079,
        0x8cc7, 0xfe73, 0x2b6f, 0x6cee, 0x5203,
    ];
    const D2: Gf = [
        0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0, 0xd130, 0xeef3, 0x80f2,
        0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406,
    ];
    const I: Gf = [
        0xa0b0, 0x4a0e, 0x1b27, 0xc4ee, 0xe478, 0xad2f, 0x1806, 0x2f43, 0xd7a7, 0x3dfb, 0x0099,
        0x2b4d, 0xdf0b, 0x4fc1, 0x2480, 0x2b83,
    ];
    const GF0: Gf = [0; 16];
    const GF1: Gf = [1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
    const L: [i64; 32] = [
        0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde,
        0x14, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10,
    ];

    fn car(o: &mut Gf) {
        for i in 0..16 {
            o[i] += 1 << 16;
            let c = o[i] >> 16;
            let next = if i < 15 { i + 1 } else { 0 };
            o[next] += (c - 1) * if i == 15 { 38 } else { 1 };
            o[i] -= c << 16;
        }
    }

    fn add(a: &Gf, b: &Gf) -> Gf {
        let mut o = [0i64; 16];
        for i in 0..16 {
            o[i] = a[i] + b[i];
        }
        o
    }

    fn sub(a: &Gf, b: &Gf) -> Gf {
        let mut o = [0i64; 16];
        for i in 0..16 {
            o[i] = a[i] - b[i];
        }
        o
    }

    fn mul(a: &Gf, b: &Gf) -> Gf {
        let mut t = [0i64; 31];
        for i in 0..16 {
            for j in 0..16 {
                t[i + j] += a[i] * b[j];
            }
        }
        for i in 0..15 {
            t[i] += 38 * t[i + 16];
        }
        let mut o = [0i64; 16];
        o.copy_from_slice(&t[..16]);
        car(&mut o);
        car(&mut o);
        o
    }

    fn sq(a: &Gf) -> Gf {
        mul(a, a)
    }

    fn pow2523(i: &Gf) -> Gf {
        let mut c = *i;
        for a in (0..=250).rev() {
            c = sq(&c);
            if a != 1 {
                c = mul(&c, i);
            }
        }
        c
    }

    fn pack(n: &Gf) -> [u8; 32] {
        let mut t = *n;
        car(&mut t);
        car(&mut t);
        car(&mut t);
        for _ in 0..2 {
            let mut m = [0i64; 16];
            m[0] = t[0] - 0xffed;
            for i in 1..15 {
                m[i] = t[i] - 0xffff - ((m[i - 1] >> 16) & 1);
                m[i - 1] &= 0xffff;
            }
            m[15] = t[15] - 0x7fff - ((m[14] >> 16) & 1);
            let b = (m[15] >> 16) & 1;
            m[14] &= 0xffff;
            if b == 0 {
                t = m;
            }
        }
        let mut out = [0u8; 32];
        for i in 0..16 {
            out[2 * i] = (t[i] & 0xff) as u8;
            out[2 * i + 1] = ((t[i] >> 8) & 0xff) as u8;
        }
        out
    }

    fn unpack(bytes: &[u8; 32]) -> Option<Gf> {
        let mut o = [0i64; 16];
        for i in 0..16 {
            o[i] = i64::from(bytes[2 * i]) + (i64::from(bytes[2 * i + 1]) << 8);
        }
        o[15] &= 0x7fff;
        let canonical = pack(&o);
        let mut masked = *bytes;
        masked[31] &= 0x7f;
        if canonical != masked {
            return None;
        }
        Some(o)
    }

    fn decompress(bytes: &[u8; 32]) -> Option<[Gf; 4]> {
        let y = unpack(bytes)?;
        let y2 = sq(&y);
        let u = sub(&y2, &GF1);
        let v = add(&mul(&y2, &D), &GF1);
        let v3 = mul(&sq(&v), &v);
        let v7 = mul(&sq(&v3), &v);
        let mut x = mul(&mul(&u, &v3), &pow2523(&mul(&u, &v7)));
        let vx2 = mul(&v, &sq(&x));
        if pack(&vx2) != pack(&u) {
            if pack(&vx2) != pack(&sub(&GF0, &u)) {
                return None;
            }
            x = mul(&x, &I);
        }
        let sign = bytes[31] >> 7;
        let x_packed = pack(&x);
        if x_packed == [0u8; 32] && sign == 1 {
            return None;
        }
        if (x_packed[0] & 1) != sign {
            x = sub(&GF0, &x);
        }
        let t = mul(&x, &y);
        Some([x, y, GF1, t])
    }

    fn point_add(p: &[Gf; 4], q: &[Gf; 4]) -> [Gf; 4] {
        let a = mul(&sub(&p[1], &p[0]), &sub(&q[1], &q[0]));
        let b = mul(&add(&p[1], &p[0]), &add(&q[1], &q[0]));
        let c = mul(&mul(&p[3], &q[3]), &D2);
        let d = mul(&add(&p[2], &p[2]), &q[2]);
        let e = sub(&b, &a);
        let f = sub(&d, &c);
        let g = add(&d, &c);
        let h = add(&b, &a);
        [mul(&e, &f), mul(&g, &h), mul(&f, &g), mul(&e, &h)]
    }

    fn scalar_mul(p: &[Gf; 4], s: &[u8; 32]) -> [Gf; 4] {
        let mut q = [GF0, GF1, GF1, GF0];
        let mut base = *p;
        for byte in s {
            for bit in 0..8 {
                if ((byte >> bit) & 1) != 0 {
                    q = point_add(&q, &base);
                }
                base = point_add(&base, &base);
            }
        }
        q
    }

    fn points_eq(p: &[Gf; 4], q: &[Gf; 4]) -> bool {
        pack(&mul(&p[0], &q[2])) == pack(&mul(&q[0], &p[2]))
            && pack(&mul(&p[1], &q[2])) == pack(&mul(&q[1], &p[2]))
    }

    fn scalar_is_canonical(s: &[u8; 32]) -> bool {
        for i in (0..32).rev() {
            let lhs = i64::from(s[i]);
            if lhs < L[i] {
                return true;
            }
            if lhs > L[i] {
                return false;
            }
        }
        false
    }

    fn reduce_mod_l(h: &[u8; 64]) -> [u8; 32] {
        let mut x = [0i64; 64];
        for i in 0..64 {
            x[i] = i64::from(h[i]);
        }
        for i in (32..64).rev() {
            let mut carry = 0i64;
            for j in (i - 32)..(i - 12) {
                x[j] += carry - 16 * x[i] * L[j - (i - 32)];
                carry = (x[j] + 128) >> 8;
                x[j] -= carry << 8;
            }
            x[i - 12] += carry;
            x[i] = 0;
        }
        let mut carry = 0i64;
        for j in 0..32 {
            x[j] += carry - (x[31] >> 4) * L[j];
            carry = x[j] >> 8;
            x[j] &= 0xff;
        }
        for j in 0..32 {
            x[j] -= carry * L[j];
        }
        let mut out = [0u8; 32];
        for i in 0..32 {
            x[i + 1] += x[i] >> 8;
            out[i] = (x[i] & 0xff) as u8;
        }
        out
    }

    pub(super) fn verify(pk: &[u8; 32], msg: &[u8], sig: &[u8; 64]) -> bool {
        let r_bytes: [u8; 32] = sig[..32].try_into().unwrap();
        let s_bytes: [u8; 32] = sig[32..].try_into().unwrap();
        if !scalar_is_canonical(&s_bytes) {
            return false;
        }
        let Some(a_point) = decompress(pk) else {
            return false;
        };
        let Some(r_point) = decompress(&r_bytes) else {
            return false;
        };
        let mut b_enc = [0x66u8; 32];
        b_enc[0] = 0x58;
        let b_point = decompress(&b_enc).unwrap();
        let k = reduce_mod_l(&sha512(&[&r_bytes, pk, msg]));
        let lhs = scalar_mul(&b_point, &s_bytes);
        let rhs = point_add(&r_point, &scalar_mul(&a_point, &k));
        points_eq(&lhs, &rhs)
    }

    pub(super) fn decode_base64_64(encoded: &str) -> [u8; 64] {
        assert_eq!(encoded.len(), 88);
        assert!(encoded.ends_with("=="));
        let val = |b: u8| -> u8 {
            match b {
                b'A'..=b'Z' => b - b'A',
                b'a'..=b'z' => b - b'a' + 26,
                b'0'..=b'9' => b - b'0' + 52,
                b'+' => 62,
                b'/' => 63,
                _ => panic!("non-base64 byte: {b}"),
            }
        };
        let mut out = Vec::with_capacity(64);
        for chunk in encoded.as_bytes().as_chunks::<4>().0 {
            let a = u32::from(val(chunk[0]));
            let b = u32::from(val(chunk[1]));
            let c = if chunk[2] == b'=' {
                0
            } else {
                u32::from(val(chunk[2]))
            };
            let d = if chunk[3] == b'=' {
                0
            } else {
                u32::from(val(chunk[3]))
            };
            let triple = (a << 18) | (b << 12) | (c << 6) | d;
            out.push(((triple >> 16) & 0xff) as u8);
            if chunk[2] != b'=' {
                out.push(((triple >> 8) & 0xff) as u8);
            }
            if chunk[3] != b'=' {
                out.push((triple & 0xff) as u8);
            }
        }
        out.try_into().unwrap()
    }
}

#[test]
fn sign_revoke_device_and_retire_room_device_match_core_and_verify_ed25519() {
    // Sanity-check RFC 8032 §7.1 Test Vector 1 (empty message) against the verifier.
    let rfc_pk: [u8; 32] =
        kodera_rs::decode_hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
            .unwrap()
            .try_into()
            .unwrap();
    let rfc_sig: [u8; 64] = kodera_rs::decode_hex(
        "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155\
         5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
    )
    .unwrap()
    .try_into()
    .unwrap();
    assert!(ed25519_test_verify::verify(&rfc_pk, b"", &rfc_sig));
    assert!(!ed25519_test_verify::verify(&rfc_pk, b"x", &rfc_sig));

    let alice = identity(3);
    let bob = identity(4);
    let device = &alice.created.device;
    let own_pk: [u8; 32] = device.device_public_key().unwrap().try_into().unwrap();
    let other_pk: [u8; 32] = bob
        .created
        .device
        .device_public_key()
        .unwrap()
        .try_into()
        .unwrap();
    let own_id = alice.target.device_id.clone();
    let peer_id = bob.target.device_id.clone();
    let room_id = uuid(99);
    let generation_before = device.generation().unwrap();

    // 1. sign_revoke_device (both peer revocation and self revocation).
    for target_id in [&peer_id, &own_id] {
        let ffi_body = device.sign_revoke_device(target_id.clone()).unwrap();
        let core_body = {
            let guard = device.state.lock().unwrap();
            let s = guard.as_ref().unwrap();
            let target = kodera_rs::RelayId::parse(target_id).unwrap();
            s.device
                .sign_relay_request(kodera_rs::RelayStatement::RevokeDevice { target: &target })
                .unwrap()
                .body()
                .to_vec()
        };
        assert_eq!(ffi_body, core_body);

        let body_str = std::str::from_utf8(&ffi_body).unwrap();
        let prefix = format!("{{\"deviceId\":\"{own_id}\",\"signature\":\"");
        let suffix = format!("\",\"targetDeviceId\":\"{target_id}\"}}");
        let sig_b64 = body_str
            .strip_prefix(&prefix)
            .and_then(|s| s.strip_suffix(&suffix))
            .expect("canonical revoke-device JSON layout");
        let sig = ed25519_test_verify::decode_base64_64(sig_b64);

        let transcript = format!(
            "kodera-e2ee-relay-v1\0[\"revoke-device\",\"{}\",\"{}\",null,{{\"deviceId\":\"{own_id}\",\"targetDeviceId\":\"{target_id}\"}}]",
            alice.scope.org_id, alice.scope.membership_id
        );
        assert!(ed25519_test_verify::verify(
            &own_pk,
            transcript.as_bytes(),
            &sig
        ));
        assert!(!ed25519_test_verify::verify(
            &other_pk,
            transcript.as_bytes(),
            &sig
        ));
        let mut tampered_sig = sig;
        tampered_sig[0] ^= 1;
        assert!(!ed25519_test_verify::verify(
            &own_pk,
            transcript.as_bytes(),
            &tampered_sig
        ));
    }

    // 2. sign_retire_room_device (peer and self, across boundary epochs).
    let mut epoch_bodies = Vec::new();
    for epoch in [0u64, 7, MAX_SAFE_INTEGER] {
        for target_id in [&peer_id, &own_id] {
            let ffi_body = device
                .sign_retire_room_device(room_id.clone(), target_id.clone(), epoch)
                .unwrap();
            let core_body = {
                let guard = device.state.lock().unwrap();
                let s = guard.as_ref().unwrap();
                let room_uuid = kodera_rs::mobile_ffi::parse_uuid_v7_str(&room_id).unwrap();
                let room = kodera_rs::NativeRoomScope::new(
                    s.device.scope().organisation().clone(),
                    room_uuid,
                );
                let target = kodera_rs::RelayId::parse(target_id).unwrap();
                s.device
                    .sign_relay_request(kodera_rs::RelayStatement::RetireRoomDevice {
                        room: &room,
                        target: &target,
                        epoch,
                    })
                    .unwrap()
                    .body()
                    .to_vec()
            };
            assert_eq!(ffi_body, core_body);

            let body_str = std::str::from_utf8(&ffi_body).unwrap();
            let prefix = format!("{{\"deviceId\":\"{own_id}\",\"epoch\":{epoch},\"signature\":\"");
            let suffix = format!("\",\"targetDeviceId\":\"{target_id}\"}}");
            let sig_b64 = body_str
                .strip_prefix(&prefix)
                .and_then(|s| s.strip_suffix(&suffix))
                .expect("canonical retire-room-device JSON layout");
            let sig = ed25519_test_verify::decode_base64_64(sig_b64);

            let transcript = format!(
                "kodera-e2ee-relay-v1\0[\"retire-room-device\",\"{}\",\"{}\",\"{room_id}\",{{\"deviceId\":\"{own_id}\",\"epoch\":{epoch},\"targetDeviceId\":\"{target_id}\"}}]",
                alice.scope.org_id, alice.scope.membership_id
            );
            assert!(ed25519_test_verify::verify(
                &own_pk,
                transcript.as_bytes(),
                &sig
            ));
            assert!(!ed25519_test_verify::verify(
                &other_pk,
                transcript.as_bytes(),
                &sig
            ));
            let wrong_epoch_transcript = format!(
                "kodera-e2ee-relay-v1\0[\"retire-room-device\",\"{}\",\"{}\",\"{room_id}\",{{\"deviceId\":\"{own_id}\",\"epoch\":{},\"targetDeviceId\":\"{target_id}\"}}]",
                alice.scope.org_id,
                alice.scope.membership_id,
                epoch.saturating_add(1)
            );
            assert!(!ed25519_test_verify::verify(
                &own_pk,
                wrong_epoch_transcript.as_bytes(),
                &sig
            ));
            if target_id == &peer_id {
                epoch_bodies.push(ffi_body);
            }
        }
    }
    assert_ne!(epoch_bodies[0], epoch_bodies[1]);
    assert_ne!(epoch_bodies[1], epoch_bodies[2]);
    assert_eq!(device.generation().unwrap(), generation_before);
}

#[test]
fn sign_revoke_device_and_retire_room_device_fail_closed_on_bad_inputs_and_handles() {
    let alice = identity(3);
    let device = &alice.created.device;
    let valid_room = uuid(99);
    let valid_target = uuid(24);
    let uuid_v4 = "00000000-0000-4000-8000-000000000099".to_owned();

    // Invalid, empty, and non-canonical UUIDs fail closed with InvalidInput.
    let bad_ids = [
        "",
        " ",
        "not-a-uuid",
        "00000000-0000-0000-0000-000000000000", // nil UUID
        "00000000-0000-7000-8000-00000000000A", // uppercase hex
        "00000000000070008000000000000001",     // missing hyphens
        "00000000-0000-7000-8000-00000000000g", // non-hex
    ];
    for bad in bad_ids {
        assert_eq!(
            device.sign_revoke_device(bad.to_owned()),
            Err(ConfidentialFfiError::InvalidInput),
            "revoke should reject {bad:?}"
        );
        assert_eq!(
            device.sign_retire_room_device(bad.to_owned(), valid_target.clone(), 1),
            Err(ConfidentialFfiError::InvalidInput),
            "retire should reject room_id {bad:?}"
        );
        assert_eq!(
            device.sign_retire_room_device(valid_room.clone(), bad.to_owned(), 1),
            Err(ConfidentialFfiError::InvalidInput),
            "retire should reject target_device_id {bad:?}"
        );
    }

    // Over-length identifiers hit the bounded Capacity cap before parsing.
    let oversized = "0".repeat(37);
    assert_eq!(
        device.sign_revoke_device(oversized.clone()),
        Err(ConfidentialFfiError::Capacity)
    );
    assert_eq!(
        device.sign_retire_room_device(oversized.clone(), valid_target.clone(), 1),
        Err(ConfidentialFfiError::Capacity)
    );
    assert_eq!(
        device.sign_retire_room_device(valid_room.clone(), oversized, 1),
        Err(ConfidentialFfiError::Capacity)
    );

    // Non-v7 UUID is rejected for room_id (rooms require canonical UUIDv7).
    assert_eq!(
        device.sign_retire_room_device(uuid_v4, valid_target.clone(), 1),
        Err(ConfidentialFfiError::InvalidInput)
    );

    // Out-of-range epochs fail closed.
    for bad_epoch in [MAX_SAFE_INTEGER + 1, u64::MAX] {
        assert_eq!(
            device.sign_retire_room_device(valid_room.clone(), valid_target.clone(), bad_epoch),
            Err(ConfidentialFfiError::InvalidInput)
        );
    }

    // Unadmitted device handle fails closed with UnauthorisedDevice.
    let unadmitted = make(9);
    assert_eq!(
        unadmitted.device.sign_revoke_device(valid_target.clone()),
        Err(ConfidentialFfiError::UnauthorisedDevice)
    );
    assert_eq!(
        unadmitted
            .device
            .sign_retire_room_device(valid_room.clone(), valid_target.clone(), 1),
        Err(ConfidentialFfiError::UnauthorisedDevice)
    );

    // Locked / busy device handle fails closed with Busy.
    {
        let _held = device.state.lock().unwrap();
        assert_eq!(
            device.sign_revoke_device(valid_target.clone()),
            Err(ConfidentialFfiError::Busy)
        );
        assert_eq!(
            device.sign_retire_room_device(valid_room.clone(), valid_target.clone(), 1),
            Err(ConfidentialFfiError::Busy)
        );
    }

    // Quarantined / retired device handle fails closed with Quarantined.
    let quarantined = identity(5);
    quarantined
        .created
        .device
        .quarantined
        .store(true, std::sync::atomic::Ordering::Release);
    assert_eq!(
        quarantined
            .created
            .device
            .sign_revoke_device(valid_target.clone()),
        Err(ConfidentialFfiError::Quarantined)
    );
    assert_eq!(
        quarantined.created.device.sign_retire_room_device(
            valid_room.clone(),
            valid_target.clone(),
            1
        ),
        Err(ConfidentialFfiError::Quarantined)
    );

    // Closed device handle fails closed with Closed.
    device.close();
    assert_eq!(
        device.sign_revoke_device(valid_target.clone()),
        Err(ConfidentialFfiError::Closed)
    );
    assert_eq!(
        device.sign_retire_room_device(valid_room, valid_target, 1),
        Err(ConfidentialFfiError::Closed)
    );
}

#[test]
fn sign_publish_key_backup_validates_capsule_and_signs_request() {
    let id = identity(6);
    let peer = identity(7);
    let device = &id.created.device;
    let own_pk: [u8; 32] = id.created.device_public_key.clone().try_into().unwrap();
    let other_pk: [u8; 32] = peer.created.device_public_key.clone().try_into().unwrap();
    let capsule = device
        .seal_mobile_backup(
            id.snapshot.device_checkpoint.clone(),
            1,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(42),
        )
        .unwrap();
    let signed = device.sign_publish_key_backup(1, capsule.clone()).unwrap();

    // Matches Core's exact RelayStatement::PublishKeyBackup serialization byte-for-byte.
    let core_body = {
        let guard = device.state.lock().unwrap();
        let s = guard.as_ref().unwrap();
        s.device
            .sign_relay_request(kodera_rs::RelayStatement::PublishKeyBackup {
                backup_epoch: 1,
                capsule: &capsule,
            })
            .unwrap()
            .body()
            .to_vec()
    };
    assert_eq!(signed, core_body);

    // Structural parse of canonical sorted JSON layout:
    // {"backupEpoch":1,"capsule":"<b64>","deviceId":"<uuid>","signature":"<b64>"}
    let body_text = std::str::from_utf8(&signed).unwrap();
    let rest = body_text
        .strip_prefix("{\"backupEpoch\":1,\"capsule\":\"")
        .expect("canonical publish-key-backup prefix");
    let mid_marker = format!("\",\"deviceId\":\"{}\",\"signature\":\"", id.target.device_id);
    let (capsule_b64, sig_and_tail) = rest
        .split_once(&mid_marker)
        .expect("canonical publish-key-backup deviceId and signature fields");
    let sig_b64 = sig_and_tail
        .strip_suffix("\"}")
        .expect("canonical publish-key-backup suffix");
    assert!(!capsule_b64.contains('"') && !sig_b64.contains('"'));

    // Verify exact base64 encoding of capsule and cryptographic Ed25519 signature over relay transcript.
    assert_eq!(
        capsule_b64,
        {
            const ALPHABET: &[u8; 64] =
                b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
            let mut out = String::with_capacity(4 * capsule.len().div_ceil(3));
            for c in capsule.chunks(3) {
                let a = c[0] as usize;
                let b = c.get(1).copied().unwrap_or(0) as usize;
                let d = c.get(2).copied().unwrap_or(0) as usize;
                out.push(ALPHABET[a >> 2] as char);
                out.push(ALPHABET[((a & 3) << 4) | (b >> 4)] as char);
                out.push(if c.len() > 1 {
                    ALPHABET[((b & 15) << 2) | (d >> 6)] as char
                } else {
                    '='
                });
                out.push(if c.len() > 2 {
                    ALPHABET[d & 63] as char
                } else {
                    '='
                });
            }
            out
        }
    );
    let sig = ed25519_test_verify::decode_base64_64(sig_b64);
    let transcript = format!(
        "kodera-e2ee-relay-v1\0[\"publish-key-backup\",\"{}\",\"{}\",null,{{\"backupEpoch\":1,\"capsule\":\"{capsule_b64}\",\"deviceId\":\"{}\"}}]",
        id.scope.org_id, id.scope.membership_id, id.target.device_id
    );
    assert!(ed25519_test_verify::verify(
        &own_pk,
        transcript.as_bytes(),
        &sig
    ));
    assert!(!ed25519_test_verify::verify(
        &other_pk,
        transcript.as_bytes(),
        &sig
    ));
    let mut tampered = sig;
    tampered[0] ^= 0x01;
    assert!(!ed25519_test_verify::verify(
        &own_pk,
        transcript.as_bytes(),
        &tampered
    ));

    // Negative epoch bounds & epoch mismatch.
    for bad_epoch in [0u64, MAX_SAFE_INTEGER + 1, u64::MAX] {
        assert_eq!(
            device.sign_publish_key_backup(bad_epoch, capsule.clone()),
            Err(ConfidentialFfiError::InvalidEpoch)
        );
    }
    assert_eq!(
        device.sign_publish_key_backup(2, capsule.clone()),
        Err(ConfidentialFfiError::BackupEpochMismatch)
    );

    // Undersized and oversized capsules fail closed with CapsuleBounds.
    assert_eq!(
        device.sign_publish_key_backup(1, vec![0; 10]),
        Err(ConfidentialFfiError::CapsuleBounds)
    );
    assert_eq!(
        device.sign_publish_key_backup(1, vec![0; kodera_rs::MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES + 1]),
        Err(ConfidentialFfiError::CapsuleBounds)
    );

    // Wrong-organisation and wrong-account capsules fail closed with ScopeMismatch.
    let mut other_org_scope = scope(8);
    other_org_scope.org_id = uuid(900);
    let other_org_vault = create_vault(other_org_scope, host(7), b"other-org".to_vec()).unwrap();
    let other_org_capsule = other_org_vault
        .device
        .seal_mobile_backup(
            other_org_vault.device_checkpoint.clone(),
            1,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(42),
        )
        .unwrap();
    assert_eq!(
        device.sign_publish_key_backup(1, other_org_capsule),
        Err(ConfidentialFfiError::OrganisationMismatch)
    );

    let mut other_account_scope = scope(9);
    other_account_scope.account_id = uuid(901);
    let other_account_vault =
        create_vault(other_account_scope, host(7), b"other-acct".to_vec()).unwrap();
    let other_account_capsule = other_account_vault
        .device
        .seal_mobile_backup(
            other_account_vault.device_checkpoint.clone(),
            1,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(42),
        )
        .unwrap();
    assert_eq!(
        device.sign_publish_key_backup(1, other_account_capsule),
        Err(ConfidentialFfiError::AccountMismatch)
    );

    // Unadmitted device fails closed with UnauthorisedDevice.
    let unadmitted = make(10);
    let unadm_capsule = unadmitted
        .device
        .seal_mobile_backup(
            unadmitted.device_checkpoint.clone(),
            1,
            FfiBackupKdfKind::RecoveryKey,
            0,
            None,
            backup(42),
        )
        .unwrap();
    assert_eq!(
        unadmitted.device.sign_publish_key_backup(1, unadm_capsule),
        Err(ConfidentialFfiError::UnauthorisedDevice)
    );

    // Closed handle fails closed with Closed.
    device.close();
    assert_eq!(
        device.sign_publish_key_backup(1, capsule),
        Err(ConfidentialFfiError::Closed)
    );
}

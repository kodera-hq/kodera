//! Dedicated worker WASM ABI for confidential MLS/Megolm rooms, epoch secret
//! exporters, signed `KVKB1` key backups, and cross-signing bundles.
//!
//! Keep instances strictly inside the dedicated confidential Web Worker; never
//! hold a `RefCell` borrow across JS calls/awaits, wipe staged JS secrets
//! immediately, and release outputs only after CAS + `checkCurrent` fences pass.

use std::cell::{Cell, RefCell};
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::rc::Rc;

use base64::{engine::general_purpose::STANDARD, Engine as _};
use js_sys::{futures::future_to_promise, Object, Promise, Reflect, Uint8Array};
use serde::Deserialize;
use serde_json::json;
use sha2::{Digest, Sha256};
use vodozemac::megolm::SessionKey;
use wasm_bindgen::prelude::*;

use crate::browser_room_state::{
    decode_kri1, derive_room_keys, deterministic_pending_id, encode_kri1, hex,
    parse_uuid_v7_or_canonical, validate_kwe1_identifier, verify_own_roster_entry, DeliveryReceipt,
    InboundPickleSnapshot, InitialAnchor, LiveRoom, PendingOutboundCommit, ReceiptKind,
    RoomBinding, RoomFailure, ZeroizingKey, ZeroizingSalt, ZeroizingVec, KWE1_PREFIX_BYTES,
    MAX_HANDSHAKE_BYTES, MAX_KDR1_TOTAL_BYTES, MAX_KEY_PACKAGE_BYTES, MAX_KNOWN_MEGOLM_SESSIONS,
    MAX_KRI1_KMS1_BYTES, MAX_MEMBERS, MAX_MLS_WIRE_BYTES, MAX_OUTBOX_ITEM_BYTES, MAX_SAFE_INTEGER,
    MAX_SEEN_DIGESTS, MAX_UNACKNOWLEDGED_RECEIPTS, MAX_USER_PLAINTEXT_BYTES,
    MAX_WORKER_VAULT_BYTES, MEGOLM_INNER_MSG_PREFIX, MLS_APP_MSG_PREFIX, MLS_MEGOLM_KEY_PREFIX,
};
use crate::mls_engine::{sign_room_relay_request, RoomRelayStatement};
use crate::{
    open_kvkb1_capsule_with_secret, seal_kvkb1_capsule_with_secret, validate_relay_kvkb1_capsule,
    CryptoAlgorithm, Ed25519PublicKey, KeyBackupKdfKind, MegolmEpochKey, MegolmEpochReceiver,
    MegolmEpochSender, MegolmPacket, MlsCiphertextEnvelope, MlsDeviceScope, MlsDeviceStore,
    MlsDeviceStoreError, MlsDeviceWrappingKeys, MlsDeviceWrite, MlsExporterDomain,
    NativeCryptoError, NativeRoomScope, OpenMlsDevice, OpenMlsSession, OrganisationId,
    PendingMlsWelcome, RelayAlgorithm, RelayId, RelayStatement, SealedDurableMlsRoom,
    SealedMlsDeviceState, SealedMlsState, MAX_NATIVE_MESSAGE_BYTES,
    MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES, MAX_SEALED_MLS_DEVICE_BYTES, MIN_KVKB1_CAPSULE_BYTES,
};

#[wasm_bindgen(inline_js = r#"
const U8 = Uint8Array;
const AB = ArrayBuffer;
const AC = AbortController;
const MapCtor = Map;
const mapSet = Map.prototype.set;
const mapGet = Map.prototype.get;
const mapDel = Map.prototype.delete;
const abortSignalOf = Object.getOwnPropertyDescriptor(AC.prototype, 'signal').get;
const abortCall = AC.prototype.abort;
const casControllers = new MapCtor();
const typed = Object.getPrototypeOf(U8.prototype);
const bufferOf = Object.getOwnPropertyDescriptor(typed, 'buffer').get;
const lengthOf = Object.getOwnPropertyDescriptor(typed, 'byteLength').get;
const resizable = Object.getOwnPropertyDescriptor(AB.prototype, 'resizable')?.get;
const view = AB.isView;
const proto = Object.getPrototypeOf;
const isArray = Array.isArray;
const set = U8.prototype.set;
const fill = U8.prototype.fill;
const NativePromise = Promise;
const then = NativePromise.prototype.then;
const stringify = JSON.stringify;
const parseJson = JSON.parse;
const descriptors = Object.getOwnPropertyDescriptors;
const ownProp = Object.getOwnPropertyDescriptor;
const ownKeys = Reflect.ownKeys;
const hasOwn = Object.hasOwn;
const nativeBtoa = btoa;
const fromCharCode = String.fromCharCode;

function branded(pending) {
    return new NativePromise((resolve, reject) => then.call(pending, resolve, reject));
}
function own(value, names) {
    if (!value || typeof value !== 'object' || proto(value) !== Object.prototype) {
        throw new Error('InvalidInput');
    }
    const fields = descriptors(value);
    const keys = ownKeys(fields);
    if (keys.some((key) => typeof key !== 'string') ||
        keys.slice().sort().join(',') !== names.slice().sort().join(',')) {
        throw new Error('InvalidInput');
    }
    const out = {};
    for (const name of names) {
        if (!hasOwn(fields[name], 'value')) throw new Error('InvalidInput');
        out[name] = fields[name].value;
    }
    return out;
}
function arrayItem(arr, index) {
    const desc = ownProp(arr, index);
    if (!desc || !hasOwn(desc, 'value')) throw new Error('InvalidInput');
    return desc.value;
}
function arrayLen(arr, min, max) {
    if (!isArray(arr)) throw new Error('InvalidInput');
    const desc = ownProp(arr, 'length');
    if (!desc || !hasOwn(desc, 'value') || typeof desc.value !== 'number' ||
        !Number.isSafeInteger(desc.value) || desc.value < min || desc.value > max) {
        throw new Error('InvalidInput');
    }
    return desc.value;
}
function checkUuid(value) {
    if (typeof value !== 'string' || value.length !== 36 ||
        !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value) ||
        value === '00000000-0000-0000-0000-000000000000') throw new Error('InvalidInput');
    return value;
}
function bytesToBase64(bytes) {
    let binary = '';
    const chunk = 0x4000;
    const len = lengthOf.call(bytes);
    for (let offset = 0; offset < len; offset += chunk) {
        binary += fromCharCode(...bytes.subarray(offset, offset + chunk));
    }
    return nativeBtoa(binary);
}
export function kdrCapture(value, min, max) {
    if (!view(value) || proto(value) !== U8.prototype) throw new Error('InvalidInput');
    const buffer = bufferOf.call(value);
    if (!(buffer instanceof AB) || (resizable && resizable.call(buffer))) throw new Error('InvalidInput');
    const length = lengthOf.call(value);
    if (length < min || length > max) throw new Error('InvalidInput');
    const copy = new U8(length);
    set.call(copy, value);
    return copy;
}
export function kdrErase(value) { fill.call(value, 0); }
export function kdrUuid(value) { return checkUuid(value); }
export function kdrAscii(value, min, max) {
    if (typeof value !== 'string' || value.length < min || value.length > max ||
        /[^\x20-\x7e]/.test(value)) throw new Error('InvalidInput');
    return value;
}
export function kdrPublicBytes(bytes) {
    const copy = new U8(lengthOf.call(bytes));
    set.call(copy, bytes);
    return copy;
}
export function kdrCheckDeviceHost(host) {
    if (!host || typeof host !== 'object' ||
        typeof host.checkCurrent !== 'function' ||
        typeof host.compareAndSwapDevice !== 'function') {
        throw new Error('InvalidInput');
    }
}
export function kdrCheckRoomHost(host) {
    if (!host || typeof host !== 'object' ||
        typeof host.checkCurrent !== 'function' ||
        typeof host.compareAndSwapInitialRoom !== 'function' ||
        typeof host.compareAndSwapRoom !== 'function') {
        throw new Error('InvalidInput');
    }
}
export function kdrCurrent(host, context) {
    if (!host || typeof host !== 'object' || typeof host.checkCurrent !== 'function') {
        throw new Error('Context');
    }
    const result = host.checkCurrent(context);
    if (typeof result !== 'boolean') throw new Error('Context');
    return result;
}
export function kdrCasDevice(host, metadata, sealedDevice) {
    return branded(host.compareAndSwapDevice(metadata, kdrPublicBytes(sealedDevice)));
}
export function kdrCasInitialRoom(opKey, host, metadata, sealedDevice, sealedRoom) {
    const ctrl = new AC();
    mapSet.call(casControllers, opKey, ctrl);
    const sig = abortSignalOf.call(ctrl);
    const clear = () => { mapDel.call(casControllers, opKey); };
    try {
        const p = branded(host.compareAndSwapInitialRoom(
            metadata,
            kdrPublicBytes(sealedDevice),
            kdrPublicBytes(sealedRoom),
            sig,
        ));
        then.call(p, clear, clear);
        return p;
    } catch (err) {
        clear();
        throw err;
    }
}
export function kdrCasRoom(opKey, host, metadata, sealedRoom, pendingId, pendingBody) {
    const ctrl = new AC();
    mapSet.call(casControllers, opKey, ctrl);
    const sig = abortSignalOf.call(ctrl);
    const clear = () => { mapDel.call(casControllers, opKey); };
    try {
        const pendingSends = pendingId === null || pendingId === undefined
            ? []
            : [{ id: checkUuid(pendingId), ciphertext: kdrPublicBytes(pendingBody) }];
        const p = branded(host.compareAndSwapRoom(
            metadata,
            kdrPublicBytes(sealedRoom),
            pendingSends,
            sig,
        ));
        then.call(p, clear, clear);
        return p;
    } catch (err) {
        clear();
        throw err;
    }
}
export function kdrAbortCas(opKey) {
    const ctrl = mapGet.call(casControllers, opKey);
    if (ctrl) {
        mapDel.call(casControllers, opKey);
        abortCall.call(ctrl);
    }
}
export function kdrVerifyAck(ack, expectedJson) {
    const expected = parseJson(expectedJson);
    const names = ownKeys(expected);
    const actual = own(ack, names);
    for (const key of names) {
        if (actual[key] !== expected[key]) throw new Error('Storage');
    }
}
export function kdrParsePeers(value) {
    const len = arrayLen(value, 0, 127);
    const items = [];
    for (let i = 0; i < len; i += 1) {
        const entry = own(arrayItem(value, i), ['deviceId', 'publicKey', 'keyPackage']);
        const deviceId = checkUuid(entry.deviceId);
        const pub = kdrCapture(entry.publicKey, 32, 32);
        const pkg = kdrCapture(entry.keyPackage, 1, 16384);
        items.push({
            deviceId,
            publicKeyBase64: bytesToBase64(pub),
            keyPackageBase64: bytesToBase64(pkg),
        });
    }
    return stringify(items);
}
export function kdrParseRoster(value) {
    const len = arrayLen(value, 0, 128);
    const items = [];
    for (let i = 0; i < len; i += 1) {
        const entry = own(arrayItem(value, i), ['deviceId', 'publicKey']);
        const deviceId = checkUuid(entry.deviceId);
        const pub = kdrCapture(entry.publicKey, 32, 32);
        items.push({
            deviceId,
            publicKeyBase64: bytesToBase64(pub),
        });
    }
    return stringify(items);
}
export function kdrParseUuidList(value, min, max) {
    const len = arrayLen(value, min, max);
    const items = [];
    for (let i = 0; i < len; i += 1) {
        items.push(checkUuid(arrayItem(value, i)));
    }
    return stringify(items);
}
"#)]
extern "C" {
    #[wasm_bindgen(catch, js_name = kdrCapture)]
    fn capture(value: &JsValue, min: u32, max: u32) -> Result<Uint8Array, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrErase)]
    fn erase(value: &Uint8Array) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrUuid)]
    fn bounded_uuid(value: &JsValue) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrAscii)]
    fn bounded_ascii(value: &JsValue, min: u32, max: u32) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrPublicBytes)]
    fn public_bytes(bytes: &Uint8Array) -> Result<Uint8Array, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCheckDeviceHost)]
    fn check_device_host(host: &JsValue) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCheckRoomHost)]
    fn check_room_host(host: &JsValue) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCurrent)]
    fn check_current(host: &JsValue, context: &str) -> Result<bool, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCasDevice)]
    fn cas_device(host: &JsValue, metadata: &str, sealed: &Uint8Array) -> Result<Promise, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCasInitialRoom)]
    fn cas_initial_room(
        op_key: &str,
        host: &JsValue,
        metadata: &str,
        sealed_device: &Uint8Array,
        sealed_room: &Uint8Array,
    ) -> Result<Promise, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCasRoom)]
    fn cas_room(
        op_key: &str,
        host: &JsValue,
        metadata: &str,
        sealed_room: &Uint8Array,
        pending_id: &JsValue,
        pending_body: &JsValue,
    ) -> Result<Promise, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrAbortCas)]
    fn abort_cas(op_key: &str) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrVerifyAck)]
    fn verify_ack(ack: &JsValue, expected_json: &str) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrParsePeers)]
    fn parse_peers_json(value: &JsValue) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrParseRoster)]
    fn parse_roster_json(value: &JsValue) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrParseUuidList)]
    fn parse_uuid_list_json(value: &JsValue, min: u32, max: u32) -> Result<String, JsValue>;
}

impl RoomFailure {
    fn js(self) -> JsValue {
        JsValue::from_str(self.as_str())
    }
}

fn parse_uuid_str(value: &JsValue) -> Result<String, RoomFailure> {
    bounded_uuid(value).map_err(|_| RoomFailure::InvalidInput)
}

fn parse_relay_id(value: &JsValue) -> Result<RelayId, RoomFailure> {
    RelayId::parse(&parse_uuid_str(value)?).map_err(RoomFailure::from)
}

fn parse_org_id(value: &JsValue) -> Result<OrganisationId, RoomFailure> {
    OrganisationId::parse(&parse_uuid_str(value)?).map_err(|_| RoomFailure::InvalidInput)
}

fn capture_public_bytes(value: &JsValue, min: u32, max: u32) -> Result<Vec<u8>, RoomFailure> {
    let copy = capture(value, min, max).map_err(|_| RoomFailure::InvalidInput)?;
    Ok(copy.to_vec())
}

fn capture_secret_bytes(value: &JsValue, min: u32, max: u32) -> Result<ZeroizingVec, RoomFailure> {
    let copy = capture(value, min, max).map_err(|_| RoomFailure::InvalidInput)?;
    let vec = ZeroizingVec(copy.to_vec());
    erase(&copy).map_err(|_| RoomFailure::InvalidInput)?;
    Ok(vec)
}

fn capture_secret_key32(value: &JsValue) -> Result<ZeroizingKey, RoomFailure> {
    let secret = capture_secret_bytes(value, 32, 32)?;
    let key: [u8; 32] = secret
        .0
        .as_slice()
        .try_into()
        .map_err(|_| RoomFailure::InvalidInput)?;
    Ok(ZeroizingKey(key))
}

fn capture_optional_salt16(value: &JsValue) -> Result<Option<ZeroizingSalt>, RoomFailure> {
    if value.is_null() || value.is_undefined() {
        return Ok(None);
    }
    let secret = capture_secret_bytes(value, 16, 16)?;
    let salt: [u8; 16] = secret
        .0
        .as_slice()
        .try_into()
        .map_err(|_| RoomFailure::InvalidInput)?;
    Ok(Some(ZeroizingSalt(salt)))
}

fn parse_safe_u64(value: &JsValue, min: u64) -> Result<u64, RoomFailure> {
    let num = value.as_f64().ok_or(RoomFailure::InvalidInput)?;
    if !num.is_finite()
        || num.fract() != 0.0
        || num < (min as f64)
        || num > (MAX_SAFE_INTEGER as f64)
    {
        return Err(RoomFailure::InvalidInput);
    }
    Ok(num as u64)
}

fn output_bytes(bytes: &[u8]) -> Result<Uint8Array, RoomFailure> {
    let staging = Uint8Array::from(bytes);
    let isolated = public_bytes(&staging).map_err(|_| RoomFailure::Storage)?;
    let _ = erase(&staging);
    Ok(isolated)
}

fn set_prop(target: &Object, key: &str, value: JsValue) -> Result<(), RoomFailure> {
    Reflect::set(target, &JsValue::from_str(key), &value).map_err(|_| RoomFailure::Storage)?;
    Ok(())
}

/// Unwraps either a raw `KDV1` `SealedMlsDeviceState` + explicit 32-byte `wrapping_seed`,
/// or a `KWE1` worker vault (`56`-byte prefix containing `[4..20]` non-nil UUID +
/// `[20..52]` wrapping seed + nested `KDV1`) when `wrapping_seed` is `null` or `undefined`.
fn extract_device_vault_and_seed(
    sealed_or_kwe1: &JsValue,
    wrapping_seed: &JsValue,
) -> Result<(SealedMlsDeviceState, ZeroizingKey), RoomFailure> {
    if wrapping_seed.is_null() || wrapping_seed.is_undefined() {
        let raw = capture_secret_bytes(
            sealed_or_kwe1,
            (KWE1_PREFIX_BYTES + 36) as u32,
            MAX_SEALED_MLS_DEVICE_BYTES as u32,
        )?;
        let slice = raw.0.as_slice();
        if &slice[0..4] != b"KWE1" || &slice[KWE1_PREFIX_BYTES..KWE1_PREFIX_BYTES + 4] != b"KDV1" {
            return Err(RoomFailure::InvalidInput);
        }
        validate_kwe1_identifier(&slice[4..20])?;
        let nested_len = u32::from_be_bytes([slice[52], slice[53], slice[54], slice[55]]) as usize;
        if !(36..=MAX_WORKER_VAULT_BYTES).contains(&nested_len)
            || KWE1_PREFIX_BYTES + nested_len != slice.len()
        {
            return Err(RoomFailure::InvalidInput);
        }
        let seed_arr: [u8; 32] = slice[20..52]
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        let sealed = SealedMlsDeviceState::from_bytes(&slice[KWE1_PREFIX_BYTES..])
            .map_err(RoomFailure::from)?;
        Ok((sealed, ZeroizingKey(seed_arr)))
    } else {
        let seed = capture_secret_key32(wrapping_seed)?;
        let kdv1 = capture_public_bytes(sealed_or_kwe1, 36, MAX_WORKER_VAULT_BYTES as u32)?;
        let sealed = SealedMlsDeviceState::from_bytes(&kdv1).map_err(RoomFailure::from)?;
        Ok((sealed, seed))
    }
}

fn extract_room_wrapping_seed(
    wrapping_seed_or_kwe1: &JsValue,
) -> Result<ZeroizingKey, RoomFailure> {
    let seed_raw = capture_secret_bytes(
        wrapping_seed_or_kwe1,
        32,
        MAX_SEALED_MLS_DEVICE_BYTES as u32,
    )?;
    if seed_raw.0.len() == 32 {
        let arr: [u8; 32] = seed_raw
            .0
            .as_slice()
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        Ok(ZeroizingKey(arr))
    } else if seed_raw.0.len() >= KWE1_PREFIX_BYTES + 36 && &seed_raw.0[0..4] == b"KWE1" {
        validate_kwe1_identifier(&seed_raw.0[4..20])?;
        let nested_len = u32::from_be_bytes([
            seed_raw.0[52],
            seed_raw.0[53],
            seed_raw.0[54],
            seed_raw.0[55],
        ]) as usize;
        if !(36..=MAX_WORKER_VAULT_BYTES).contains(&nested_len)
            || KWE1_PREFIX_BYTES + nested_len != seed_raw.0.len()
            || &seed_raw.0[56..60] != b"KDV1"
        {
            return Err(RoomFailure::InvalidInput);
        }
        let _ = SealedMlsDeviceState::from_bytes(&seed_raw.0[KWE1_PREFIX_BYTES..])
            .map_err(RoomFailure::from)?;
        let arr: [u8; 32] = seed_raw.0[20..52]
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        Ok(ZeroizingKey(arr))
    } else {
        Err(RoomFailure::InvalidInput)
    }
}

struct StagedDeviceWrite {
    expected_device_gen: u64,
    next_device_gen: u64,
    sealed_device: Vec<u8>,
    initial_room: Option<(u64, u64, u64, Vec<u8>)>,
}

struct MemoryDeviceStore {
    staged: Option<StagedDeviceWrite>,
}

impl MlsDeviceStore for MemoryDeviceStore {
    async fn compare_and_swap<'a>(
        &'a mut self,
        write: &'a MlsDeviceWrite<'_>,
    ) -> Result<(), MlsDeviceStoreError> {
        if write.sealed.as_bytes().len() > MAX_WORKER_VAULT_BYTES
            || write.generation != write.expected_generation.saturating_add(1)
        {
            return Err(MlsDeviceStoreError::Unavailable);
        }
        let initial_room = if let Some(room) = &write.initial_room {
            if room.sealed.as_bytes().len() > MAX_KRI1_KMS1_BYTES
                || room.expected_generation != 0
                || room.generation != 1
            {
                return Err(MlsDeviceStoreError::Unavailable);
            }
            Some((
                room.epoch,
                room.expected_generation,
                room.generation,
                room.sealed.as_bytes().to_vec(),
            ))
        } else {
            None
        };
        self.staged = Some(StagedDeviceWrite {
            expected_device_gen: write.expected_generation,
            next_device_gen: write.generation,
            sealed_device: write.sealed.as_bytes().to_vec(),
            initial_room,
        });
        Ok(())
    }
}

#[derive(Deserialize)]
struct PeerInput {
    #[serde(rename = "deviceId")]
    device_id: String,
    #[serde(rename = "publicKeyBase64")]
    public_key_base64: String,
    #[serde(rename = "keyPackageBase64")]
    key_package_base64: String,
}

#[derive(Deserialize)]
struct RosterInput {
    #[serde(rename = "deviceId")]
    device_id: String,
    #[serde(rename = "publicKeyBase64")]
    public_key_base64: String,
}

struct ParsedPeer {
    device_id: RelayId,
    public_key: Ed25519PublicKey,
    key_package: Vec<u8>,
}

fn snapshot_peers(value: &JsValue) -> Result<Vec<ParsedPeer>, RoomFailure> {
    let raw_json = parse_peers_json(value).map_err(|_| RoomFailure::InvalidInput)?;
    let rows: Vec<PeerInput> =
        serde_json::from_str(&raw_json).map_err(|_| RoomFailure::InvalidInput)?;
    let mut out = Vec::with_capacity(rows.len());
    let mut seen_ids = HashSet::with_capacity(rows.len());
    let mut seen_keys = HashSet::with_capacity(rows.len());
    for row in rows {
        let id = RelayId::parse(&row.device_id).map_err(RoomFailure::from)?;
        let pk_vec = STANDARD
            .decode(&row.public_key_base64)
            .map_err(|_| RoomFailure::InvalidInput)?;
        let pk: Ed25519PublicKey = pk_vec.try_into().map_err(|_| RoomFailure::InvalidInput)?;
        let kp = STANDARD
            .decode(&row.key_package_base64)
            .map_err(|_| RoomFailure::InvalidInput)?;
        if kp.is_empty()
            || kp.len() > MAX_KEY_PACKAGE_BYTES
            || !seen_ids.insert(id.clone())
            || !seen_keys.insert(pk)
        {
            return Err(RoomFailure::InvalidInput);
        }
        out.push(ParsedPeer {
            device_id: id,
            public_key: pk,
            key_package: kp,
        });
    }
    Ok(out)
}

fn snapshot_roster_map(
    value: &JsValue,
) -> Result<BTreeMap<RelayId, Ed25519PublicKey>, RoomFailure> {
    let raw_json = parse_roster_json(value).map_err(|_| RoomFailure::InvalidInput)?;
    let rows: Vec<RosterInput> =
        serde_json::from_str(&raw_json).map_err(|_| RoomFailure::InvalidInput)?;
    if rows.len() > MAX_MEMBERS {
        return Err(RoomFailure::InvalidInput);
    }
    let mut map = BTreeMap::new();
    let mut keys = HashSet::with_capacity(rows.len());
    for row in rows {
        let id = RelayId::parse(&row.device_id).map_err(RoomFailure::from)?;
        let pk_vec = STANDARD
            .decode(&row.public_key_base64)
            .map_err(|_| RoomFailure::InvalidInput)?;
        let pk: Ed25519PublicKey = pk_vec.try_into().map_err(|_| RoomFailure::InvalidInput)?;
        if !keys.insert(pk) || map.insert(id, pk).is_some() {
            return Err(RoomFailure::InvalidInput);
        }
    }
    Ok(map)
}

// ---------------------------------------------------------------------------
// 1. Admitted Device Statement, KeyPackage & KVKB1 WASM Actor
// ---------------------------------------------------------------------------

struct DeviceBinding {
    owner: RelayId,
    scope: MlsDeviceScope,
    device_id: RelayId,
}

impl DeviceBinding {
    fn context_json(&self, key: Option<&Ed25519PublicKey>, generation: u64) -> String {
        json!({
            "version": 1,
            "ownerId": self.owner.as_str(),
            "organisationId": self.scope.organisation().as_str(),
            "membershipId": self.scope.membership().as_str(),
            "admittedDeviceId": self.device_id.as_str(),
            "devicePublicKey": key.map(|k| hex(k)),
            "generation": generation,
        })
        .to_string()
    }
}

struct LiveDevice {
    device: OpenMlsDevice,
    seed: ZeroizingKey,
}

struct DeviceActor {
    host: JsValue,
    binding: DeviceBinding,
    closed: Cell<bool>,
    busy: Cell<bool>,
    restore_required: Cell<bool>,
    operation: Cell<u64>,
    state: RefCell<Option<LiveDevice>>,
}

struct DeviceOp {
    actor: Rc<DeviceActor>,
    id: u64,
    state: Option<LiveDevice>,
    complete: bool,
}

impl DeviceActor {
    fn idle(&self) -> Result<(), RoomFailure> {
        if self.closed.get() {
            Err(RoomFailure::Closed)
        } else if self.busy.get() {
            Err(RoomFailure::Busy)
        } else if self.restore_required.get() {
            Err(RoomFailure::RestoreRequired)
        } else {
            Ok(())
        }
    }

    fn begin(self: &Rc<Self>, existing: bool) -> Result<DeviceOp, RoomFailure> {
        self.idle()?;
        let mut slot = self.state.try_borrow_mut().map_err(|_| RoomFailure::Busy)?;
        if slot.is_some() != existing {
            return Err(RoomFailure::InvalidInput);
        }
        let id = self
            .operation
            .get()
            .checked_add(1)
            .ok_or(RoomFailure::Capacity)?;
        let state = slot.take();
        drop(slot);
        self.operation.set(id);
        self.busy.set(true);
        self.restore_required.set(true);
        Ok(DeviceOp {
            actor: Rc::clone(self),
            id,
            state,
            complete: false,
        })
    }
}

impl DeviceOp {
    fn active(&self) -> Result<(), RoomFailure> {
        if self.actor.closed.get() {
            Err(RoomFailure::Closed)
        } else if !self.actor.busy.get() || self.actor.operation.get() != self.id {
            Err(RoomFailure::RestoreRequired)
        } else {
            Ok(())
        }
    }

    fn fence(&self, key: Option<&Ed25519PublicKey>, generation: u64) -> Result<(), RoomFailure> {
        self.active()?;
        let ctx = self.actor.binding.context_json(key, generation);
        let ok = check_current(&self.actor.host, &ctx).map_err(|_| RoomFailure::Context)?;
        self.active()?;
        if !ok {
            return Err(RoomFailure::Context);
        }
        Ok(())
    }

    async fn cas_device_vault(
        &self,
        device_key: &Ed25519PublicKey,
        expected_generation: u64,
        next_generation: u64,
        sealed_device: &[u8],
    ) -> Result<(), RoomFailure> {
        self.active()?;
        let digest = hex(Sha256::digest(sealed_device).as_ref());
        let metadata = json!({
            "version": 1,
            "ownerId": self.actor.binding.owner.as_str(),
            "organisationId": self.actor.binding.scope.organisation().as_str(),
            "membershipId": self.actor.binding.scope.membership().as_str(),
            "admittedDeviceId": self.actor.binding.device_id.as_str(),
            "devicePublicKey": hex(device_key),
            "expectedDeviceGeneration": expected_generation,
            "deviceGeneration": next_generation,
            "sealedDeviceSha256": digest,
        })
        .to_string();
        let expected_ack = json!({
            "deviceGeneration": next_generation,
            "sealedDeviceSha256": digest,
        })
        .to_string();
        let view = Uint8Array::from(sealed_device);
        let pending =
            cas_device(&self.actor.host, &metadata, &view).map_err(|_| RoomFailure::Storage)?;
        let _ = erase(&view);
        self.active()?;
        let ack = pending.await.map_err(|_| RoomFailure::Storage)?;
        self.active()?;
        verify_ack(&ack, &expected_ack).map_err(|_| RoomFailure::Storage)?;
        self.fence(Some(device_key), next_generation)
    }

    fn finish(mut self, live: LiveDevice) -> Result<(), RoomFailure> {
        self.active()?;
        if live.device.requires_restore()
            || live.device.admitted_id() != Some(&self.actor.binding.device_id)
        {
            return Err(RoomFailure::RestoreRequired);
        }
        let mut slot = self
            .actor
            .state
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy)?;
        if slot.is_some() {
            return Err(RoomFailure::RestoreRequired);
        }
        *slot = Some(live);
        drop(slot);
        self.actor.restore_required.set(false);
        self.actor.busy.set(false);
        self.complete = true;
        Ok(())
    }
}

impl Drop for DeviceOp {
    fn drop(&mut self) {
        if !self.complete && self.actor.operation.get() == self.id {
            self.actor.restore_required.set(true);
            self.actor.busy.set(false);
        }
    }
}

/// Worker-local admitted device handle for KeyPackage replenishment, room-relay
/// statement signing, `KVKB1` key-backup signing/capsule operations, and
/// cross-signing verification bundle publication.
#[wasm_bindgen]
pub struct BrowserConfidentialDevice {
    actor: Rc<DeviceActor>,
}

#[wasm_bindgen]
impl BrowserConfidentialDevice {
    #[wasm_bindgen(constructor)]
    pub fn new(
        host: JsValue,
        owner: JsValue,
        organisation: JsValue,
        membership: JsValue,
        device_id: JsValue,
    ) -> Result<BrowserConfidentialDevice, JsValue> {
        check_device_host(&host).map_err(|_| RoomFailure::InvalidInput.js())?;
        let owner = parse_relay_id(&owner).map_err(RoomFailure::js)?;
        let organisation = parse_org_id(&organisation).map_err(RoomFailure::js)?;
        let membership = parse_relay_id(&membership).map_err(RoomFailure::js)?;
        let device_id = parse_relay_id(&device_id).map_err(RoomFailure::js)?;
        Ok(Self {
            actor: Rc::new(DeviceActor {
                host,
                binding: DeviceBinding {
                    owner,
                    scope: MlsDeviceScope::new(organisation, membership),
                    device_id,
                },
                closed: Cell::new(false),
                busy: Cell::new(false),
                restore_required: Cell::new(false),
                operation: Cell::new(0),
                state: RefCell::new(None),
            }),
        })
    }

    #[wasm_bindgen(js_name = openDevice)]
    pub fn open_device(
        &self,
        public_key: JsValue,
        expected_generation: JsValue,
        sealed_or_kwe1: JsValue,
        wrapping_seed: JsValue,
    ) -> Result<Promise, JsValue> {
        self.actor.idle().map_err(RoomFailure::js)?;
        let key: Ed25519PublicKey = capture_public_bytes(&public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let generation = parse_safe_u64(&expected_generation, 1).map_err(RoomFailure::js)?;
        let (sealed, seed) = extract_device_vault_and_seed(&sealed_or_kwe1, &wrapping_seed)
            .map_err(RoomFailure::js)?;
        let op = self.actor.begin(false).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            let outcome = (|| {
                op.fence(Some(&key), generation)?;
                let device = OpenMlsDevice::restore_device(
                    op.actor.binding.scope.clone(),
                    key,
                    Some(op.actor.binding.device_id.clone()),
                    generation,
                    &sealed,
                    &seed.0,
                )
                .map_err(RoomFailure::from)?;
                op.fence(Some(&device.device_key()), device.generation())?;
                op.finish(LiveDevice { device, seed })?;
                Ok(JsValue::UNDEFINED)
            })();
            outcome.map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = admitDevice)]
    pub fn admit_device(
        &self,
        public_key: JsValue,
        expected_generation: JsValue,
        sealed_or_kwe1: JsValue,
        wrapping_seed: JsValue,
    ) -> Result<Promise, JsValue> {
        self.actor.idle().map_err(RoomFailure::js)?;
        let key: Ed25519PublicKey = capture_public_bytes(&public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let generation = parse_safe_u64(&expected_generation, 1).map_err(RoomFailure::js)?;
        let (sealed, seed) = extract_device_vault_and_seed(&sealed_or_kwe1, &wrapping_seed)
            .map_err(RoomFailure::js)?;
        let op = self.actor.begin(false).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                op.fence(Some(&key), generation)?;
                let mut device = OpenMlsDevice::restore_device(
                    op.actor.binding.scope.clone(),
                    key,
                    None,
                    generation,
                    &sealed,
                    &seed.0,
                )
                .map_err(RoomFailure::from)?;
                let mut mem_store = MemoryDeviceStore { staged: None };
                device
                    .admit_and_persist(
                        op.actor.binding.device_id.clone(),
                        key,
                        &seed.0,
                        &mut mem_store,
                    )
                    .await
                    .map_err(RoomFailure::from)?;
                let staged = mem_store
                    .staged
                    .take()
                    .ok_or(RoomFailure::RestoreRequired)?;
                op.cas_device_vault(
                    &device.device_key(),
                    staged.expected_device_gen,
                    staged.next_device_gen,
                    &staged.sealed_device,
                )
                .await?;
                let next_gen = device.generation();
                op.finish(LiveDevice { device, seed })?;
                let out = Object::new();
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(
                    &out,
                    "sealedDevice",
                    output_bytes(&staged.sealed_device)?.into(),
                )?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = publicKey)]
    pub fn public_key(&self) -> Result<Uint8Array, JsValue> {
        self.with_live(|live, _| output_bytes(&live.device.device_key()))
            .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = deviceId)]
    pub fn device_id(&self) -> Result<String, JsValue> {
        self.with_live(|_, op| Ok(op.actor.binding.device_id.as_str().to_owned()))
            .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = generation)]
    pub fn generation(&self) -> Result<f64, JsValue> {
        self.with_live(|live, _| Ok(live.device.generation() as f64))
            .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = prepareKeyPackage)]
    pub fn prepare_key_package(&self) -> Result<Promise, JsValue> {
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let prev_gen = live.device.generation();
                op.fence(Some(&live.device.device_key()), prev_gen)?;
                let mut mem_store = MemoryDeviceStore { staged: None };
                let prepared = match live
                    .device
                    .prepare_key_package_and_persist(&live.seed.0, &mut mem_store)
                    .await
                    .map_err(RoomFailure::from)
                {
                    Ok(p) => p,
                    Err(err) => {
                        if !live.device.requires_restore() {
                            op.fence(Some(&live.device.device_key()), prev_gen)?;
                            op.finish(live)?;
                        }
                        return Err(err);
                    }
                };
                let staged = mem_store
                    .staged
                    .take()
                    .ok_or(RoomFailure::RestoreRequired)?;
                let request = live
                    .device
                    .sign_relay_request(RelayStatement::PublishKeyPackage {
                        package: prepared.id(),
                    })
                    .map_err(RoomFailure::from)?;
                op.cas_device_vault(
                    &live.device.device_key(),
                    staged.expected_device_gen,
                    staged.next_device_gen,
                    &staged.sealed_device,
                )
                .await?;
                let out = Object::new();
                set_prop(
                    &out,
                    "generation",
                    JsValue::from_f64(live.device.generation() as f64),
                )?;
                set_prop(
                    &out,
                    "packageIdHex",
                    JsValue::from_str(&hex(prepared.id().as_bytes())),
                )?;
                set_prop(
                    &out,
                    "keyPackage",
                    output_bytes(prepared.as_bytes())?.into(),
                )?;
                set_prop(&out, "requestBody", output_bytes(request.body())?.into())?;
                set_prop(
                    &out,
                    "sealedDevice",
                    output_bytes(&staged.sealed_device)?.into(),
                )?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = signCreateRoom)]
    pub fn sign_create_room(
        &self,
        channel_id: JsValue,
        algorithm: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let channel = parse_relay_id(&channel_id).map_err(RoomFailure::js)?;
        let alg_raw =
            bounded_ascii(&algorithm, 1, 64).map_err(|_| RoomFailure::InvalidInput.js())?;
        let alg = match alg_raw.as_str() {
            "io.kodera.mls.v1" => RelayAlgorithm::OpenMls,
            "m.megolm.v1.aes-sha2" => RelayAlgorithm::Megolm,
            _ => return Err(RoomFailure::InvalidInput.js()),
        };
        self.with_live(|live, _| {
            let signed = live
                .device
                .sign_relay_request(RelayStatement::CreateRoom {
                    channel: &channel,
                    algorithm: alg,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signClaimKeyPackage)]
    pub fn sign_claim_key_package(
        &self,
        room_id: JsValue,
        target_device_id: JsValue,
        epoch: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let room_str = parse_uuid_str(&room_id).map_err(RoomFailure::js)?;
        let room_uuid = parse_uuid_v7_or_canonical(&room_str).map_err(RoomFailure::js)?;
        let target = parse_relay_id(&target_device_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&epoch, 0).map_err(RoomFailure::js)?;
        self.with_live(|live, op| {
            let room_scope =
                NativeRoomScope::new(op.actor.binding.scope.organisation().clone(), room_uuid);
            let signed = live
                .device
                .sign_relay_request(RelayStatement::ClaimKeyPackage {
                    room: &room_scope,
                    target: &target,
                    epoch: epoch_val,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signRetireRoomDevice)]
    pub fn sign_retire_room_device(
        &self,
        room_id: JsValue,
        target_device_id: JsValue,
        epoch: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let room_str = parse_uuid_str(&room_id).map_err(RoomFailure::js)?;
        let room_uuid = parse_uuid_v7_or_canonical(&room_str).map_err(RoomFailure::js)?;
        let target = parse_relay_id(&target_device_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&epoch, 0).map_err(RoomFailure::js)?;
        self.with_live(|live, op| {
            let room_scope =
                NativeRoomScope::new(op.actor.binding.scope.organisation().clone(), room_uuid);
            let signed = live
                .device
                .sign_relay_request(RelayStatement::RetireRoomDevice {
                    room: &room_scope,
                    target: &target,
                    epoch: epoch_val,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signRevokeDevice)]
    pub fn sign_revoke_device(&self, target_device_id: JsValue) -> Result<Uint8Array, JsValue> {
        let target = parse_relay_id(&target_device_id).map_err(RoomFailure::js)?;
        self.with_live(|live, _| {
            let signed = live
                .device
                .sign_relay_request(RelayStatement::RevokeDevice { target: &target })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signPublishKeyBackup)]
    pub fn sign_publish_key_backup(
        &self,
        backup_epoch: JsValue,
        capsule: JsValue,
        expected_account_id: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let epoch_val = parse_safe_u64(&backup_epoch, 1).map_err(RoomFailure::js)?;
        let capsule_bytes = capture_public_bytes(
            &capsule,
            MIN_KVKB1_CAPSULE_BYTES as u32,
            MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES as u32,
        )
        .map_err(RoomFailure::js)?;
        let account_id = parse_uuid_str(&expected_account_id).map_err(RoomFailure::js)?;
        self.with_live(|live, op| {
            validate_relay_kvkb1_capsule(
                &capsule_bytes,
                op.actor.binding.scope.organisation().as_str(),
                &account_id,
                epoch_val,
            )
            .map_err(|_| RoomFailure::InvalidInput)?;
            let signed = live
                .device
                .sign_relay_request(RelayStatement::PublishKeyBackup {
                    backup_epoch: epoch_val,
                    capsule: &capsule_bytes,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = prepareDiscardKeyBackup)]
    pub fn prepare_discard_key_backup(&self) -> Result<JsValue, JsValue> {
        self.with_live(|_, op| {
            let out = Object::new();
            set_prop(&out, "method", JsValue::from_str("DELETE"))?;
            set_prop(
                &out,
                "organisationId",
                JsValue::from_str(op.actor.binding.scope.organisation().as_str()),
            )?;
            set_prop(
                &out,
                "deviceId",
                JsValue::from_str(op.actor.binding.device_id.as_str()),
            )?;
            set_prop(&out, "hasBody", JsValue::FALSE)?;
            Ok(out.into())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = prepareVerificationBundle)]
    pub fn prepare_verification_bundle(
        &self,
        revision: JsValue,
        master_seed: JsValue,
        self_signing_seed: JsValue,
    ) -> Result<JsValue, JsValue> {
        let rev = parse_safe_u64(&revision, 1).map_err(RoomFailure::js)?;
        let m_seed = capture_secret_key32(&master_seed).map_err(RoomFailure::js)?;
        let s_seed = capture_secret_key32(&self_signing_seed).map_err(RoomFailure::js)?;
        self.with_live(|live, _| {
            let (master_pk, self_signing_pk, signed) = live
                .device
                .prepare_verification_bundle(rev, &m_seed.0, &s_seed.0)
                .map_err(RoomFailure::from)?;
            let out = Object::new();
            set_prop(&out, "revision", JsValue::from_f64(rev as f64))?;
            set_prop(&out, "masterKey", output_bytes(&master_pk)?.into())?;
            set_prop(
                &out,
                "selfSigningKey",
                output_bytes(&self_signing_pk)?.into(),
            )?;
            set_prop(&out, "requestBody", output_bytes(signed.body())?.into())?;
            Ok(out.into())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signVerificationBundle)]
    pub fn sign_verification_bundle(
        &self,
        revision: JsValue,
        master_key: JsValue,
        self_signing_key: JsValue,
        cross_signing_signature: JsValue,
        device_signature: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let rev = parse_safe_u64(&revision, 1).map_err(RoomFailure::js)?;
        let m_pk: Ed25519PublicKey = capture_public_bytes(&master_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let s_pk: Ed25519PublicKey = capture_public_bytes(&self_signing_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let c_sig: [u8; 64] = capture_public_bytes(&cross_signing_signature, 64, 64)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let d_sig: [u8; 64] = capture_public_bytes(&device_signature, 64, 64)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        self.with_live(|live, _| {
            let signed = live
                .device
                .sign_relay_request(RelayStatement::PublishVerificationBundle {
                    revision: rev,
                    master_key: &m_pk,
                    self_signing_key: &s_pk,
                    cross_signing_signature: &c_sig,
                    device_signature: &d_sig,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[allow(clippy::too_many_arguments)]
    #[wasm_bindgen(js_name = sealKvkb1Capsule)]
    pub fn seal_kvkb1_capsule(
        &self,
        account_id: JsValue,
        backup_epoch: JsValue,
        kdf_kind: JsValue,
        iterations: JsValue,
        secret_material: JsValue,
        salt: JsValue,
        plaintext: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let account = parse_uuid_str(&account_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&backup_epoch, 1).map_err(RoomFailure::js)?;
        let kdf_raw =
            bounded_ascii(&kdf_kind, 1, 32).map_err(|_| RoomFailure::InvalidInput.js())?;
        let kdf = KeyBackupKdfKind::parse(&kdf_raw).map_err(|_| RoomFailure::InvalidInput.js())?;
        let iter_u64 = parse_safe_u64(&iterations, 0).map_err(RoomFailure::js)?;
        let iter_u32 = u32::try_from(iter_u64).map_err(|_| RoomFailure::InvalidInput.js())?;
        let secret = capture_secret_key32(&secret_material).map_err(RoomFailure::js)?;
        let explicit_salt = capture_optional_salt16(&salt).map_err(RoomFailure::js)?;
        let plain = capture_secret_bytes(
            &plaintext,
            1,
            (MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES - MIN_KVKB1_CAPSULE_BYTES) as u32,
        )
        .map_err(RoomFailure::js)?;
        self.with_live(|_, op| {
            let capsule = seal_kvkb1_capsule_with_secret(
                op.actor.binding.scope.organisation().as_str(),
                &account,
                epoch_val,
                kdf,
                iter_u32,
                &secret.0,
                explicit_salt.as_ref().map(|s| s.0),
                &plain.0,
            )
            .map_err(|_| RoomFailure::InvalidInput)?;
            output_bytes(&capsule)
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = openKvkb1Capsule)]
    pub fn open_kvkb1_capsule(
        &self,
        account_id: JsValue,
        expected_epoch: JsValue,
        secret_material: JsValue,
        capsule: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let account = parse_uuid_str(&account_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&expected_epoch, 1).map_err(RoomFailure::js)?;
        let secret = capture_secret_key32(&secret_material).map_err(RoomFailure::js)?;
        let capsule_bytes = capture_public_bytes(
            &capsule,
            MIN_KVKB1_CAPSULE_BYTES as u32,
            MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES as u32,
        )
        .map_err(RoomFailure::js)?;
        self.with_live(|_, op| {
            let plain = ZeroizingVec(
                open_kvkb1_capsule_with_secret(
                    &capsule_bytes,
                    op.actor.binding.scope.organisation().as_str(),
                    &account,
                    epoch_val,
                    &secret.0,
                )
                .map_err(|_| RoomFailure::Crypto)?,
            );
            output_bytes(&plain.0)
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = validateKvkb1Capsule)]
    pub fn validate_kvkb1_capsule(
        &self,
        account_id: JsValue,
        expected_epoch: JsValue,
        capsule: JsValue,
    ) -> Result<JsValue, JsValue> {
        let account = parse_uuid_str(&account_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&expected_epoch, 1).map_err(RoomFailure::js)?;
        let capsule_bytes = capture_public_bytes(
            &capsule,
            MIN_KVKB1_CAPSULE_BYTES as u32,
            MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES as u32,
        )
        .map_err(RoomFailure::js)?;
        self.with_live(|_, op| {
            let parsed = validate_relay_kvkb1_capsule(
                &capsule_bytes,
                op.actor.binding.scope.organisation().as_str(),
                &account,
                epoch_val,
            )
            .map_err(|_| RoomFailure::InvalidInput)?;
            let digest = Sha256::digest(&capsule_bytes);
            let out = Object::new();
            set_prop(
                &out,
                "backupEpoch",
                JsValue::from_f64(parsed.backup_epoch as f64),
            )?;
            set_prop(&out, "kdfKind", JsValue::from_str(parsed.kdf_kind.as_str()))?;
            set_prop(
                &out,
                "iterations",
                JsValue::from_f64(parsed.iterations as f64),
            )?;
            set_prop(&out, "salt", output_bytes(&parsed.salt)?.into())?;
            set_prop(
                &out,
                "capsuleSha256",
                JsValue::from_str(&hex(digest.as_ref())),
            )?;
            Ok(out.into())
        })
        .map_err(RoomFailure::js)
    }

    pub fn close(&self) {
        self.actor.closed.set(true);
        self.actor.restore_required.set(true);
        if let Ok(mut slot) = self.actor.state.try_borrow_mut() {
            slot.take();
        }
    }
}

impl BrowserConfidentialDevice {
    fn with_live<T>(
        &self,
        f: impl FnOnce(&mut LiveDevice, &DeviceOp) -> Result<T, RoomFailure>,
    ) -> Result<T, RoomFailure> {
        let mut op = self.actor.begin(true)?;
        let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
        op.fence(Some(&live.device.device_key()), live.device.generation())?;
        match f(&mut live, &op) {
            Ok(out) => {
                op.fence(Some(&live.device.device_key()), live.device.generation())?;
                op.finish(live)?;
                Ok(out)
            }
            Err(err) => {
                op.fence(Some(&live.device.device_key()), live.device.generation())?;
                op.finish(live)?;
                Err(err)
            }
        }
    }
}

impl Drop for BrowserConfidentialDevice {
    fn drop(&mut self) {
        self.close();
    }
}

// ---------------------------------------------------------------------------
// 2. Confidential Room WASM Actor (`KRI1` Gen-1 & `KDR1` v4 Durable State)
// ---------------------------------------------------------------------------

thread_local! {
    static NEXT_ROOM_ACTOR_ID: Cell<u64> = const { Cell::new(1) };
}

struct RoomActor {
    actor_id: u64,
    host: JsValue,
    binding: RoomBinding,
    closed: Cell<bool>,
    busy: Cell<bool>,
    restore_required: Cell<bool>,
    operation: Cell<u64>,
    active_op_id: Cell<u64>,
    state: RefCell<Option<LiveRoom>>,
    deferred_roster: RefCell<Option<BTreeMap<RelayId, Ed25519PublicKey>>>,
    known_directory: RefCell<BTreeMap<RelayId, Ed25519PublicKey>>,
}

struct RoomOp {
    actor: Rc<RoomActor>,
    id: u64,
    state: Option<LiveRoom>,
    complete: bool,
}

impl RoomActor {
    fn op_key(&self, id: u64) -> String {
        format!("{}:{id}", self.actor_id)
    }

    fn abort_active_cas(&self) {
        let cur = self.active_op_id.get();
        if cur != 0 {
            let _ = abort_cas(&self.op_key(cur));
        }
    }

    fn idle(&self) -> Result<(), RoomFailure> {
        if self.closed.get() {
            Err(RoomFailure::Closed)
        } else if self.busy.get() {
            Err(RoomFailure::Busy)
        } else if self.restore_required.get() {
            Err(RoomFailure::RestoreRequired)
        } else {
            Ok(())
        }
    }

    fn begin(self: &Rc<Self>, existing: bool) -> Result<RoomOp, RoomFailure> {
        self.idle()?;
        let mut slot = self.state.try_borrow_mut().map_err(|_| RoomFailure::Busy)?;
        if slot.is_some() != existing {
            return Err(RoomFailure::InvalidInput);
        }
        let id = self
            .operation
            .get()
            .checked_add(1)
            .ok_or(RoomFailure::Capacity)?;
        let state = slot.take();
        drop(slot);
        self.operation.set(id);
        self.active_op_id.set(id);
        self.busy.set(true);
        self.restore_required.set(true);
        Ok(RoomOp {
            actor: Rc::clone(self),
            id,
            state,
            complete: false,
        })
    }
}

impl RoomOp {
    fn active(&self) -> Result<(), RoomFailure> {
        if self.actor.closed.get() {
            Err(RoomFailure::Closed)
        } else if !self.actor.busy.get() || self.actor.operation.get() != self.id {
            Err(RoomFailure::RestoreRequired)
        } else {
            Ok(())
        }
    }

    fn fence(
        &self,
        key: Option<&Ed25519PublicKey>,
        epoch: Option<u64>,
        generation: u64,
    ) -> Result<(), RoomFailure> {
        self.active()?;
        let ctx = self.actor.binding.context_json(key, epoch, generation);
        let ok = check_current(&self.actor.host, &ctx).map_err(|_| RoomFailure::Context)?;
        self.active()?;
        if !ok {
            return Err(RoomFailure::Context);
        }
        Ok(())
    }

    fn check_deferred_pre_cas(
        &self,
        live: &LiveRoom,
        require_unchanged_roster: bool,
    ) -> Result<(), RoomFailure> {
        self.active()?;
        let def_guard = self
            .actor
            .deferred_roster
            .try_borrow()
            .map_err(|_| RoomFailure::Busy)?;
        let Some(def_roster) = def_guard.as_ref() else {
            return Ok(());
        };
        let own_key = live.session.device_key();
        let retained =
            live.check_roster_and_retain(&self.actor.binding.device_id, &own_key, def_roster)?;
        if let Some(p) = &live.pending_commit {
            for map in [&p.rollback_roster, &p.rollback_leaf_directory] {
                for (id, pk) in map {
                    if let Some(fpk) = def_roster.get(id) {
                        if fpk != pk {
                            return Err(RoomFailure::UnauthorisedDevice);
                        }
                    }
                    if def_roster.iter().any(|(fid, fpk)| fpk == pk && fid != id) {
                        return Err(RoomFailure::UnauthorisedDevice);
                    }
                }
            }
        }
        if require_unchanged_roster && retained.len() != live.roster.len() {
            return Err(RoomFailure::UnauthorisedDevice);
        }
        Ok(())
    }

    async fn cas_initial_room(
        &self,
        device_key: &Ed25519PublicKey,
        expected_device_gen: u64,
        next_device_gen: u64,
        epoch: u64,
        sealed_device: &[u8],
        sealed_room: &[u8],
    ) -> Result<(), RoomFailure> {
        self.fence(Some(device_key), Some(epoch), 0)?;
        let dev_sha = hex(Sha256::digest(sealed_device).as_ref());
        let room_sha = hex(Sha256::digest(sealed_room).as_ref());
        let metadata = json!({
            "version": 1,
            "ownerId": self.actor.binding.owner.as_str(),
            "organisationId": self.actor.binding.room.organisation().as_str(),
            "membershipId": self.actor.binding.membership.as_str(),
            "roomId": self.actor.binding.room.room().to_string(),
            "admittedDeviceId": self.actor.binding.device_id.as_str(),
            "devicePublicKey": hex(device_key),
            "expectedDeviceGeneration": expected_device_gen,
            "deviceGeneration": next_device_gen,
            "expectedRoomGeneration": 0,
            "roomGeneration": 1,
            "epoch": epoch,
            "sealedDeviceSha256": dev_sha,
            "sealedRoomSha256": room_sha,
        })
        .to_string();
        let expected_ack = json!({
            "deviceGeneration": next_device_gen,
            "roomGeneration": 1,
            "sealedDeviceSha256": dev_sha,
            "sealedRoomSha256": room_sha,
        })
        .to_string();
        let op_key = self.actor.op_key(self.id);
        let dev_view = Uint8Array::from(sealed_device);
        let room_view = Uint8Array::from(sealed_room);
        let pending = cas_initial_room(&op_key, &self.actor.host, &metadata, &dev_view, &room_view)
            .map_err(|_| RoomFailure::Storage);
        let _ = erase(&dev_view);
        let _ = erase(&room_view);
        let pending = pending?;
        self.active()?;
        let ack = pending.await.map_err(|_| RoomFailure::Storage)?;
        self.active()?;
        verify_ack(&ack, &expected_ack).map_err(|_| RoomFailure::Storage)?;
        self.fence(Some(device_key), Some(epoch), 1)
    }

    async fn cas_room_state(
        &self,
        device_key: &Ed25519PublicKey,
        expected_generation: u64,
        next_generation: u64,
        epoch: u64,
        sealed_room: &[u8],
        pending_send: Option<(&RelayId, &[u8])>,
    ) -> Result<(), RoomFailure> {
        self.fence(Some(device_key), Some(epoch), expected_generation)?;
        let room_sha = hex(Sha256::digest(sealed_room).as_ref());
        let pending_id_str = pending_send.map(|(id, _)| id.as_str());
        let pending_sha = pending_send.map(|(_, body)| hex(Sha256::digest(body).as_ref()));
        let metadata = json!({
            "version": 1,
            "ownerId": self.actor.binding.owner.as_str(),
            "organisationId": self.actor.binding.room.organisation().as_str(),
            "membershipId": self.actor.binding.membership.as_str(),
            "roomId": self.actor.binding.room.room().to_string(),
            "admittedDeviceId": self.actor.binding.device_id.as_str(),
            "devicePublicKey": hex(device_key),
            "expectedRoomGeneration": expected_generation,
            "roomGeneration": next_generation,
            "epoch": epoch,
            "sealedRoomSha256": room_sha,
            "pendingSendId": pending_id_str,
            "pendingSendSha256": pending_sha,
        })
        .to_string();
        let expected_ack = json!({
            "roomGeneration": next_generation,
            "sealedRoomSha256": room_sha,
            "pendingSendId": pending_id_str,
            "pendingSendSha256": pending_sha,
        })
        .to_string();
        let op_key = self.actor.op_key(self.id);
        let room_view = Uint8Array::from(sealed_room);
        let (pending_id_js, pending_body_js, staging_opt) = match pending_send {
            None => (JsValue::NULL, JsValue::NULL, None),
            Some((id, body)) => {
                let staging = Uint8Array::from(body);
                let body_js: JsValue = staging.clone().into();
                (JsValue::from_str(id.as_str()), body_js, Some(staging))
            }
        };
        let pending = cas_room(
            &op_key,
            &self.actor.host,
            &metadata,
            &room_view,
            &pending_id_js,
            &pending_body_js,
        )
        .map_err(|_| RoomFailure::Storage);
        let _ = erase(&room_view);
        if let Some(staging) = staging_opt {
            let _ = erase(&staging);
        }
        let pending = pending?;
        self.active()?;
        let ack = pending.await.map_err(|_| RoomFailure::Storage)?;
        self.active()?;
        verify_ack(&ack, &expected_ack).map_err(|_| RoomFailure::Storage)?;
        self.fence(Some(device_key), Some(epoch), next_generation)
    }

    fn sync_known(&self, live: &LiveRoom) -> Result<(), RoomFailure> {
        let mut known = self
            .actor
            .known_directory
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy)?;
        known.clear();
        for (id, pk) in live.leaf_directory.iter().chain(live.roster.iter()) {
            known.insert(id.clone(), *pk);
        }
        if let Some(p) = &live.pending_commit {
            for (id, pk) in p
                .rollback_leaf_directory
                .iter()
                .chain(p.rollback_roster.iter())
            {
                known.insert(id.clone(), *pk);
            }
        }
        Ok(())
    }

    fn finish(mut self, mut live: LiveRoom) -> Result<(), RoomFailure> {
        self.active()?;
        let deferred = self
            .actor
            .deferred_roster
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy)?
            .take();
        if let Some(def_roster) = deferred {
            let own_key = live.session.device_key();
            let check_res = (|| {
                let r = live.check_roster_and_retain(
                    &self.actor.binding.device_id,
                    &own_key,
                    &def_roster,
                )?;
                if let Some(p) = &live.pending_commit {
                    for map in [&p.rollback_roster, &p.rollback_leaf_directory] {
                        for (id, pk) in map {
                            if let Some(fpk) = def_roster.get(id) {
                                if fpk != pk {
                                    return Err(RoomFailure::UnauthorisedDevice);
                                }
                            }
                            if def_roster.iter().any(|(fid, fpk)| fpk == pk && fid != id) {
                                return Err(RoomFailure::UnauthorisedDevice);
                            }
                        }
                    }
                }
                Ok(r)
            })();
            match check_res {
                Ok(retained) => live.apply_retained_revocations(retained),
                Err(err) => {
                    let _ = live.session.replace_authorised_roster(HashSet::new());
                    return Err(err);
                }
            }
        }
        self.sync_known(&live)?;
        let mut slot = self
            .actor
            .state
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy)?;
        if slot.is_some() {
            return Err(RoomFailure::RestoreRequired);
        }
        *slot = Some(live);
        drop(slot);
        self.actor.active_op_id.set(0);
        self.actor.restore_required.set(false);
        self.actor.busy.set(false);
        self.complete = true;
        Ok(())
    }
}

impl Drop for RoomOp {
    fn drop(&mut self) {
        if !self.complete {
            let _ = abort_cas(&self.actor.op_key(self.id));
            if self.actor.active_op_id.get() == self.id {
                self.actor.active_op_id.set(0);
                self.actor.restore_required.set(true);
                self.actor.busy.set(false);
                if let Ok(mut d) = self.actor.deferred_roster.try_borrow_mut() {
                    d.take();
                }
            }
        }
    }
}

/// Worker-local confidential room actor supporting RFC 9420 MLS (`io.kodera.mls.v1`),
/// hybrid Vodozemac Megolm (`m.megolm.v1.aes-sha2`) room-key distribution & ratcheting,
/// `KRI1`/`KDR1` durable state persistence, pending-commit recovery/rollback, and
/// domain-separated epoch secret export.
#[wasm_bindgen]
pub struct BrowserConfidentialRoom {
    actor: Rc<RoomActor>,
}

#[wasm_bindgen]
impl BrowserConfidentialRoom {
    #[wasm_bindgen(constructor)]
    pub fn new(
        host: JsValue,
        owner: JsValue,
        organisation: JsValue,
        membership: JsValue,
        room_id: JsValue,
        device_id: JsValue,
    ) -> Result<BrowserConfidentialRoom, JsValue> {
        check_room_host(&host).map_err(|_| RoomFailure::InvalidInput.js())?;
        let owner = parse_relay_id(&owner).map_err(RoomFailure::js)?;
        let organisation = parse_org_id(&organisation).map_err(RoomFailure::js)?;
        let membership = parse_relay_id(&membership).map_err(RoomFailure::js)?;
        let room_str = parse_uuid_str(&room_id).map_err(RoomFailure::js)?;
        let room_uuid = parse_uuid_v7_or_canonical(&room_str).map_err(RoomFailure::js)?;
        let device_id = parse_relay_id(&device_id).map_err(RoomFailure::js)?;
        let actor_id = NEXT_ROOM_ACTOR_ID.with(|cell| {
            let cur = cell.get();
            cell.set(cur.saturating_add(1));
            cur
        });
        Ok(Self {
            actor: Rc::new(RoomActor {
                actor_id,
                host,
                binding: RoomBinding {
                    owner,
                    room: NativeRoomScope::new(organisation, room_uuid),
                    membership,
                    device_id,
                },
                closed: Cell::new(false),
                busy: Cell::new(false),
                restore_required: Cell::new(false),
                operation: Cell::new(0),
                active_op_id: Cell::new(0),
                state: RefCell::new(None),
                deferred_roster: RefCell::new(None),
                known_directory: RefCell::new(BTreeMap::new()),
            }),
        })
    }

    #[wasm_bindgen(js_name = createRoom)]
    pub fn create_room(
        &self,
        device_public_key: JsValue,
        device_generation: JsValue,
        sealed_device_or_kwe1: JsValue,
        wrapping_seed: JsValue,
        claimed_peers: JsValue,
    ) -> Result<Promise, JsValue> {
        self.actor.idle().map_err(RoomFailure::js)?;
        let dev_key: Ed25519PublicKey = capture_public_bytes(&device_public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let dev_gen = parse_safe_u64(&device_generation, 1).map_err(RoomFailure::js)?;
        let (sealed_dev, seed) =
            extract_device_vault_and_seed(&sealed_device_or_kwe1, &wrapping_seed)
                .map_err(RoomFailure::js)?;
        let peers = snapshot_peers(&claimed_peers).map_err(RoomFailure::js)?;
        if peers
            .iter()
            .any(|p| p.device_id == self.actor.binding.device_id || p.public_key == dev_key)
        {
            return Err(RoomFailure::InvalidInput.js());
        }
        let op = self.actor.begin(false).map_err(RoomFailure::js)?;
        {
            let mut k = self
                .actor
                .known_directory
                .try_borrow_mut()
                .map_err(|_| RoomFailure::Busy.js())?;
            k.clear();
            k.insert(self.actor.binding.device_id.clone(), dev_key);
            for p in &peers {
                k.insert(p.device_id.clone(), p.public_key);
            }
        }
        Ok(future_to_promise(async move {
            async {
                op.fence(Some(&dev_key), None, 0)?;
                let dev_scope = MlsDeviceScope::new(
                    op.actor.binding.room.organisation().clone(),
                    op.actor.binding.membership.clone(),
                );
                let mut device = OpenMlsDevice::restore_device(
                    dev_scope,
                    dev_key,
                    Some(op.actor.binding.device_id.clone()),
                    dev_gen,
                    &sealed_dev,
                    &seed.0,
                )
                .map_err(RoomFailure::from)?;
                let room_keys = derive_room_keys(&op.actor.binding.room, &seed.0)?;
                let mut mem_store = MemoryDeviceStore { staged: None };
                let session = device
                    .create_room_and_persist(
                        op.actor.binding.room.clone(),
                        MlsDeviceWrappingKeys {
                            device: &seed.0,
                            room: &room_keys.kms1_key.0,
                        },
                        &mut mem_store,
                    )
                    .await
                    .map_err(RoomFailure::from)?;
                let staged = mem_store
                    .staged
                    .take()
                    .ok_or(RoomFailure::RestoreRequired)?;
                let (_, _, _, initial_kms1) =
                    staged.initial_room.ok_or(RoomFailure::RestoreRequired)?;
                let kri1 = encode_kri1(&InitialAnchor::Creator, &initial_kms1)?;

                let mut creator_roster = BTreeMap::new();
                creator_roster.insert(op.actor.binding.device_id.clone(), dev_key);
                let mut live = LiveRoom {
                    session,
                    wrapping_seed: seed,
                    anchor: InitialAnchor::Creator,
                    generation: 1,
                    last_sequence: 0,
                    roster: creator_roster.clone(),
                    leaf_directory: creator_roster,
                    seen_mls_digests: Vec::new(),
                    next_megolm_sender_epoch: 1,
                    min_megolm_epoch_by_sender: BTreeMap::new(),
                    known_megolm_session_ids: BTreeSet::new(),
                    outbound_megolm: None,
                    inbound_megolm: BTreeMap::new(),
                    pending_commit: None,
                    unacknowledged_receipts: Vec::new(),
                };

                let out = Object::new();
                if peers.is_empty() {
                    op.check_deferred_pre_cas(&live, true)?;
                    op.cas_initial_room(
                        &dev_key,
                        staged.expected_device_gen,
                        staged.next_device_gen,
                        0,
                        &staged.sealed_device,
                        &kri1,
                    )
                    .await?;
                    set_prop(&out, "epoch", JsValue::from_f64(0.0))?;
                    set_prop(&out, "generation", JsValue::from_f64(1.0))?;
                    set_prop(
                        &out,
                        "deviceGeneration",
                        JsValue::from_f64(device.generation() as f64),
                    )?;
                    set_prop(&out, "commit", JsValue::NULL)?;
                    set_prop(&out, "welcome", JsValue::NULL)?;
                    set_prop(&out, "commitRequestBody", JsValue::NULL)?;
                    set_prop(&out, "pendingCommitId", JsValue::NULL)?;
                    set_prop(&out, "initialRoom", output_bytes(&kri1)?.into())?;
                    set_prop(&out, "sealedRoom", output_bytes(&kri1)?.into())?;
                    set_prop(
                        &out,
                        "sealedDevice",
                        output_bytes(&staged.sealed_device)?.into(),
                    )?;
                    op.finish(live)?;
                    Ok(out.into())
                } else {
                    let (rollback_kms1, rb_out, rb_in) =
                        live.capture_commit_rollback(&op.actor.binding, 1)?;
                    let rollback_roster = live.roster.clone();
                    let rollback_leaf_dir = live.leaf_directory.clone();
                    let mut roster = rollback_roster.clone();
                    for peer in &peers {
                        roster.insert(peer.device_id.clone(), peer.public_key);
                    }
                    let auth_set: HashSet<Ed25519PublicKey> = roster.values().copied().collect();
                    live.session
                        .replace_authorised_roster(auth_set.clone())
                        .map_err(RoomFailure::from)?;
                    let additions: Vec<(&[u8], Ed25519PublicKey)> = peers
                        .iter()
                        .map(|p| (p.key_package.as_slice(), p.public_key))
                        .collect();
                    let bundle = live
                        .session
                        .add_members(&additions)
                        .map_err(RoomFailure::from)?;
                    let actual_leaves: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    if actual_leaves != auth_set {
                        return Err(RoomFailure::InvalidInput);
                    }
                    let welcome_bytes =
                        bundle.welcome.clone().ok_or(RoomFailure::RestoreRequired)?;
                    let roster_ids: Vec<RelayId> = roster.keys().cloned().collect();
                    let commit_req = device
                        .sign_relay_request(RelayStatement::CommitEpoch {
                            room: &op.actor.binding.room,
                            epoch: 0,
                            devices: &roster_ids,
                            ciphertext: &bundle.commit,
                            welcome: Some(&welcome_bytes),
                        })
                        .map_err(RoomFailure::from)?;
                    let req_body = commit_req.body().to_vec();
                    if req_body.len() > MAX_OUTBOX_ITEM_BYTES {
                        return Err(RoomFailure::Capacity);
                    }
                    let pending_id = deterministic_pending_id(&req_body)?;
                    live.leaf_directory = roster.clone();
                    live.roster = roster;
                    live.generation = 2;
                    live.pending_commit = Some(PendingOutboundCommit {
                        id: pending_id.clone(),
                        is_removal: false,
                        confirmed_sequence: None,
                        previous_epoch: 0,
                        epoch: bundle.epoch,
                        commit_bytes: bundle.commit.clone(),
                        welcome_bytes: Some(welcome_bytes.clone()),
                        request_body: req_body.clone(),
                        rollback_generation: 1,
                        rollback_kms1,
                        rollback_roster,
                        rollback_leaf_directory: rollback_leaf_dir,
                        rollback_seen_digests: Vec::new(),
                        rollback_next_megolm_epoch: 1,
                        rollback_min_megolm_epochs: BTreeMap::new(),
                        rollback_known_megolm_sids: BTreeSet::new(),
                        rollback_outbound_megolm: rb_out,
                        rollback_inbound_megolm: rb_in,
                    });
                    let kdr1 = live.seal_kdr1(&op.actor.binding, 2)?;
                    op.sync_known(&live)?;
                    op.check_deferred_pre_cas(&live, true)?;
                    op.cas_initial_room(
                        &dev_key,
                        staged.expected_device_gen,
                        staged.next_device_gen,
                        0,
                        &staged.sealed_device,
                        &kri1,
                    )
                    .await?;
                    op.check_deferred_pre_cas(&live, true)?;
                    op.cas_room_state(
                        &dev_key,
                        1,
                        2,
                        bundle.epoch,
                        kdr1.as_bytes(),
                        Some((&pending_id, &req_body)),
                    )
                    .await?;
                    set_prop(&out, "epoch", JsValue::from_f64(bundle.epoch as f64))?;
                    set_prop(&out, "generation", JsValue::from_f64(2.0))?;
                    set_prop(
                        &out,
                        "deviceGeneration",
                        JsValue::from_f64(device.generation() as f64),
                    )?;
                    set_prop(&out, "commit", output_bytes(&bundle.commit)?.into())?;
                    set_prop(&out, "welcome", output_bytes(&welcome_bytes)?.into())?;
                    set_prop(&out, "commitRequestBody", output_bytes(&req_body)?.into())?;
                    set_prop(
                        &out,
                        "pendingCommitId",
                        JsValue::from_str(pending_id.as_str()),
                    )?;
                    set_prop(&out, "initialRoom", output_bytes(&kri1)?.into())?;
                    set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                    set_prop(
                        &out,
                        "sealedDevice",
                        output_bytes(&staged.sealed_device)?.into(),
                    )?;
                    op.finish(live)?;
                    Ok(out.into())
                }
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[allow(clippy::too_many_arguments)]
    #[wasm_bindgen(js_name = joinRoom)]
    pub fn join_room(
        &self,
        device_public_key: JsValue,
        device_generation: JsValue,
        sealed_device_or_kwe1: JsValue,
        wrapping_seed: JsValue,
        welcome_envelope_id: JsValue,
        welcome_sequence: JsValue,
        expected_epoch: JsValue,
        welcome_bytes: JsValue,
        authorised_roster: JsValue,
    ) -> Result<Promise, JsValue> {
        self.actor.idle().map_err(RoomFailure::js)?;
        let dev_key: Ed25519PublicKey = capture_public_bytes(&device_public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let dev_gen = parse_safe_u64(&device_generation, 1).map_err(RoomFailure::js)?;
        let (sealed_dev, seed) =
            extract_device_vault_and_seed(&sealed_device_or_kwe1, &wrapping_seed)
                .map_err(RoomFailure::js)?;
        let env_id = parse_relay_id(&welcome_envelope_id).map_err(RoomFailure::js)?;
        let seq = parse_safe_u64(&welcome_sequence, 1).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&expected_epoch, 1).map_err(RoomFailure::js)?;
        let welcome = capture_public_bytes(&welcome_bytes, 16, MAX_HANDSHAKE_BYTES as u32)
            .map_err(RoomFailure::js)?;
        let roster = snapshot_roster_map(&authorised_roster).map_err(RoomFailure::js)?;
        verify_own_roster_entry(&roster, &self.actor.binding.device_id, &dev_key)
            .map_err(RoomFailure::js)?;
        let op = self.actor.begin(false).map_err(RoomFailure::js)?;
        *self
            .actor
            .known_directory
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy.js())? = roster.clone();
        Ok(future_to_promise(async move {
            async {
                op.fence(Some(&dev_key), Some(epoch_val), 0)?;
                let dev_scope = MlsDeviceScope::new(
                    op.actor.binding.room.organisation().clone(),
                    op.actor.binding.membership.clone(),
                );
                let mut device = OpenMlsDevice::restore_device(
                    dev_scope,
                    dev_key,
                    Some(op.actor.binding.device_id.clone()),
                    dev_gen,
                    &sealed_dev,
                    &seed.0,
                )
                .map_err(RoomFailure::from)?;
                let pkg_id = device
                    .matching_welcome_package(&welcome)
                    .map_err(RoomFailure::from)?;
                let room_keys = derive_room_keys(&op.actor.binding.room, &seed.0)?;
                let auth_keys: HashSet<Ed25519PublicKey> = roster.values().copied().collect();
                let mut mem_store = MemoryDeviceStore { staged: None };
                let session = device
                    .join_and_persist(
                        PendingMlsWelcome {
                            package: pkg_id,
                            scope: op.actor.binding.room.clone(),
                            expected_epoch: epoch_val,
                            welcome: &welcome,
                            authorised: auth_keys.clone(),
                        },
                        MlsDeviceWrappingKeys {
                            device: &seed.0,
                            room: &room_keys.kms1_key.0,
                        },
                        &mut mem_store,
                    )
                    .await
                    .map_err(RoomFailure::from)?;
                let joined_leaves: HashSet<Ed25519PublicKey> = session
                    .group_member_keys()
                    .map_err(RoomFailure::from)?
                    .into_iter()
                    .collect();
                if joined_leaves != auth_keys {
                    return Err(RoomFailure::UnauthorisedDevice);
                }
                let staged = mem_store
                    .staged
                    .take()
                    .ok_or(RoomFailure::RestoreRequired)?;
                let (_, _, _, initial_kms1) =
                    staged.initial_room.ok_or(RoomFailure::RestoreRequired)?;
                let welcome_sha: [u8; 32] = Sha256::digest(&welcome).into();
                let anchor = InitialAnchor::Welcome {
                    epoch: epoch_val,
                    sequence: seq,
                    envelope: env_id,
                    digest: welcome_sha,
                };
                let kri1 = encode_kri1(&anchor, &initial_kms1)?;
                let leaf_directory = roster.clone();
                let live = LiveRoom {
                    session,
                    wrapping_seed: seed,
                    anchor,
                    generation: 1,
                    last_sequence: seq,
                    roster,
                    leaf_directory,
                    seen_mls_digests: Vec::new(),
                    next_megolm_sender_epoch: 1,
                    min_megolm_epoch_by_sender: BTreeMap::new(),
                    known_megolm_session_ids: BTreeSet::new(),
                    outbound_megolm: None,
                    inbound_megolm: BTreeMap::new(),
                    pending_commit: None,
                    unacknowledged_receipts: Vec::new(),
                };
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_initial_room(
                    &dev_key,
                    staged.expected_device_gen,
                    staged.next_device_gen,
                    epoch_val,
                    &staged.sealed_device,
                    &kri1,
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "epoch", JsValue::from_f64(epoch_val as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(1.0))?;
                set_prop(
                    &out,
                    "deviceGeneration",
                    JsValue::from_f64(device.generation() as f64),
                )?;
                set_prop(&out, "sealedRoom", output_bytes(&kri1)?.into())?;
                set_prop(
                    &out,
                    "sealedDevice",
                    output_bytes(&staged.sealed_device)?.into(),
                )?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = restoreRoom)]
    pub fn restore_room(
        &self,
        device_public_key: JsValue,
        expected_epoch: JsValue,
        expected_generation: JsValue,
        sealed_room: JsValue,
        wrapping_seed_or_kwe1: JsValue,
        authorised_roster: JsValue,
    ) -> Result<Promise, JsValue> {
        self.actor.idle().map_err(RoomFailure::js)?;
        let dev_key: Ed25519PublicKey = capture_public_bytes(&device_public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let epoch_val = parse_safe_u64(&expected_epoch, 0).map_err(RoomFailure::js)?;
        let gen_val = parse_safe_u64(&expected_generation, 1).map_err(RoomFailure::js)?;
        let room_bytes = capture_public_bytes(&sealed_room, 33, MAX_KDR1_TOTAL_BYTES as u32)
            .map_err(RoomFailure::js)?;
        let seed = extract_room_wrapping_seed(&wrapping_seed_or_kwe1).map_err(RoomFailure::js)?;
        let roster = snapshot_roster_map(&authorised_roster).map_err(RoomFailure::js)?;
        verify_own_roster_entry(&roster, &self.actor.binding.device_id, &dev_key)
            .map_err(RoomFailure::js)?;
        let op = self.actor.begin(false).map_err(RoomFailure::js)?;
        *self
            .actor
            .known_directory
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy.js())? = roster.clone();
        Ok(future_to_promise(async move {
            let outcome = (|| {
                op.fence(Some(&dev_key), Some(epoch_val), gen_val)?;
                let live = if gen_val == 1 {
                    let (anchor, kms1) = decode_kri1(&room_bytes)?;
                    let last_seq = match &anchor {
                        InitialAnchor::Creator => {
                            if epoch_val != 0 {
                                return Err(RoomFailure::EpochMismatch);
                            }
                            0
                        }
                        InitialAnchor::Welcome {
                            epoch: w_ep,
                            sequence: w_seq,
                            ..
                        } => {
                            if *w_ep != epoch_val {
                                return Err(RoomFailure::EpochMismatch);
                            }
                            *w_seq
                        }
                    };
                    let room_keys = derive_room_keys(&op.actor.binding.room, &seed.0)?;
                    let auth_keys: HashSet<Ed25519PublicKey> = roster.values().copied().collect();
                    let session = OpenMlsSession::restore_checkpoint(
                        op.actor.binding.room.clone(),
                        dev_key,
                        epoch_val,
                        1,
                        auth_keys,
                        &kms1,
                        &room_keys.kms1_key.0,
                    )
                    .map_err(RoomFailure::from)?;
                    let leaf_directory = roster.clone();
                    LiveRoom {
                        session,
                        wrapping_seed: seed,
                        anchor,
                        generation: 1,
                        last_sequence: last_seq,
                        roster,
                        leaf_directory,
                        seen_mls_digests: Vec::new(),
                        next_megolm_sender_epoch: 1,
                        min_megolm_epoch_by_sender: BTreeMap::new(),
                        known_megolm_session_ids: BTreeSet::new(),
                        outbound_megolm: None,
                        inbound_megolm: BTreeMap::new(),
                        pending_commit: None,
                        unacknowledged_receipts: Vec::new(),
                    }
                } else {
                    let kdr1 = SealedDurableMlsRoom::from_bytes(&room_bytes)
                        .map_err(|_| RoomFailure::InvalidInput)?;
                    LiveRoom::restore_kdr1(
                        &op.actor.binding,
                        dev_key,
                        epoch_val,
                        gen_val,
                        &kdr1,
                        seed,
                        roster,
                    )?
                };
                op.sync_known(&live)?;
                op.fence(
                    Some(&live.session.device_key()),
                    Some(live.session.epoch()),
                    live.generation,
                )?;
                let out = Object::new();
                set_prop(
                    &out,
                    "epoch",
                    JsValue::from_f64(live.session.epoch() as f64),
                )?;
                set_prop(
                    &out,
                    "generation",
                    JsValue::from_f64(live.generation as f64),
                )?;
                set_prop(
                    &out,
                    "hasPendingCommit",
                    JsValue::from_bool(live.has_unconfirmed_pending_commit()),
                )?;
                op.finish(live)?;
                Ok(out.into())
            })();
            outcome.map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = pendingCommit)]
    pub fn pending_commit(&self) -> Result<JsValue, JsValue> {
        self.with_live(|live, _| {
            let Some(pending) = live
                .pending_commit
                .as_ref()
                .filter(|p| p.confirmed_sequence.is_none())
            else {
                return Ok(JsValue::NULL);
            };
            let out = Object::new();
            set_prop(&out, "id", JsValue::from_str(pending.id.as_str()))?;
            set_prop(
                &out,
                "previousEpoch",
                JsValue::from_f64(pending.previous_epoch as f64),
            )?;
            set_prop(&out, "epoch", JsValue::from_f64(pending.epoch as f64))?;
            set_prop(&out, "commit", output_bytes(&pending.commit_bytes)?.into())?;
            let welcome_js = match &pending.welcome_bytes {
                None => JsValue::NULL,
                Some(w) => output_bytes(w)?.into(),
            };
            set_prop(&out, "welcome", welcome_js)?;
            set_prop(
                &out,
                "commitRequestBody",
                output_bytes(&pending.request_body)?.into(),
            )?;
            Ok(out.into())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = confirmPendingCommit)]
    pub fn confirm_pending_commit(
        &self,
        pending_commit_id: JsValue,
        sequence: JsValue,
    ) -> Result<Promise, JsValue> {
        let expected_id = parse_relay_id(&pending_commit_id).map_err(RoomFailure::js)?;
        let seq = parse_safe_u64(&sequence, 1).map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                let precheck: Result<u64, RoomFailure> = (|| {
                    let Some(pending) = &live.pending_commit else {
                        return Err(RoomFailure::InvalidInput);
                    };
                    if pending.id != expected_id {
                        return Err(RoomFailure::Conflict);
                    }
                    if let Some(existing_cs) = pending.confirmed_sequence {
                        if existing_cs != seq {
                            return Err(RoomFailure::Conflict);
                        }
                    }
                    if seq <= live.last_sequence {
                        return Err(RoomFailure::Replay);
                    }
                    prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)
                })();
                let next_gen = match precheck {
                    Ok(g) => g,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                if seq == live.last_sequence + 1 {
                    live.finalize_confirmed_commit(seq);
                } else if let Some(pending) = &mut live.pending_commit {
                    pending.confirmed_sequence = Some(seq);
                }
                live.generation = next_gen;
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    cur_epoch,
                    kdr1.as_bytes(),
                    None,
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "epoch", JsValue::from_f64(cur_epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "sequence", JsValue::from_f64(seq as f64))?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = abortPendingCommit)]
    pub fn abort_pending_commit(
        &self,
        pending_commit_id: JsValue,
        authorised_roster: JsValue,
    ) -> Result<Promise, JsValue> {
        let fresh_roster = snapshot_roster_map(&authorised_roster).map_err(RoomFailure::js)?;
        let id_res = parse_relay_id(&pending_commit_id);
        self.ingest_roster_sync(&fresh_roster, true)
            .map_err(RoomFailure::js)?;
        let expected_id = id_res.map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                let retained_cur = match live.check_roster_and_retain(
                    &op.actor.binding.device_id,
                    &own_key,
                    &fresh_roster,
                ) {
                    Ok(r) => r,
                    Err(err) => {
                        let _ = live.session.replace_authorised_roster(HashSet::new());
                        return Err(err);
                    }
                };
                if let Some(p) = &live.pending_commit {
                    for map in [&p.rollback_roster, &p.rollback_leaf_directory] {
                        for (id, pk) in map {
                            if let Some(fpk) = fresh_roster.get(id) {
                                if fpk != pk {
                                    let _ = live.session.replace_authorised_roster(HashSet::new());
                                    return Err(RoomFailure::UnauthorisedDevice);
                                }
                            }
                            if fresh_roster.iter().any(|(fid, fpk)| fpk == pk && fid != id) {
                                let _ = live.session.replace_authorised_roster(HashSet::new());
                                return Err(RoomFailure::UnauthorisedDevice);
                            }
                        }
                    }
                } else {
                    live.apply_retained_revocations(retained_cur);
                    op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                    op.finish(live)?;
                    return Err(RoomFailure::InvalidInput);
                }
                if live.pending_commit.as_ref().map_or(true, |p| {
                    p.id != expected_id || p.confirmed_sequence.is_some()
                }) {
                    live.apply_retained_revocations(retained_cur);
                    op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                    op.finish(live)?;
                    return Err(RoomFailure::Conflict);
                }
                let next_gen = match prev_gen
                    .checked_add(1)
                    .filter(|g| *g <= MAX_SAFE_INTEGER)
                    .ok_or(RoomFailure::Capacity)
                {
                    Ok(g) => g,
                    Err(err) => {
                        live.apply_retained_revocations(retained_cur);
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let mut pending = live
                    .pending_commit
                    .take()
                    .ok_or(RoomFailure::InvalidInput)?;
                let keys = derive_room_keys(&op.actor.binding.room, &live.wrapping_seed.0)?;
                let kms1 = SealedMlsState::from_bytes(&pending.rollback_kms1)
                    .map_err(RoomFailure::from)?;
                let mut retained_roster = BTreeMap::new();
                for (id, pk) in &pending.rollback_roster {
                    if fresh_roster.get(id) == Some(pk) {
                        retained_roster.insert(id.clone(), *pk);
                    }
                }
                let auth_keys: HashSet<Ed25519PublicKey> =
                    retained_roster.values().copied().collect();
                let restored_session = OpenMlsSession::restore_checkpoint(
                    op.actor.binding.room.clone(),
                    own_key,
                    pending.previous_epoch,
                    pending.rollback_generation,
                    auth_keys.clone(),
                    &kms1,
                    &keys.kms1_key.0,
                )
                .map_err(RoomFailure::from)?;
                let _ = ZeroizingVec(std::mem::take(&mut pending.rollback_kms1));
                let restored_out =
                    if let Some((m_ep, msgs, p_str)) = pending.rollback_outbound_megolm {
                        Some(
                            MegolmEpochSender::restore_pickle(
                                op.actor.binding.room.clone(),
                                m_ep,
                                msgs,
                                &p_str,
                                &keys.megolm_pickle_key.0,
                            )
                            .map_err(RoomFailure::from)?,
                        )
                    } else {
                        None
                    };
                let mut restored_in = BTreeMap::new();
                for snap in pending.rollback_inbound_megolm {
                    if auth_keys.contains(&snap.sender_key) {
                        let recv = MegolmEpochReceiver::restore_pickle(
                            op.actor.binding.room.clone(),
                            snap.epoch,
                            &snap.pickle,
                            snap.seen_indices,
                            snap.session_ids,
                            &keys.megolm_pickle_key.0,
                        )
                        .map_err(RoomFailure::from)?;
                        restored_in.insert(snap.sender_key, recv);
                    }
                }
                let mut rb_min_m = pending.rollback_min_megolm_epochs;
                rb_min_m.retain(|sk, _| auth_keys.contains(sk));
                let mut leaf_dir = pending.rollback_leaf_directory;
                for (id, pk) in &retained_roster {
                    leaf_dir.insert(id.clone(), *pk);
                }
                live.unacknowledged_receipts
                    .retain(|rec| auth_keys.contains(&rec.sender_key));
                live.session = restored_session;
                live.roster = retained_roster;
                live.leaf_directory = leaf_dir;
                live.seen_mls_digests = pending.rollback_seen_digests;
                live.next_megolm_sender_epoch = pending.rollback_next_megolm_epoch;
                live.min_megolm_epoch_by_sender = rb_min_m;
                live.known_megolm_session_ids = pending.rollback_known_megolm_sids;
                live.outbound_megolm = restored_out;
                live.inbound_megolm = restored_in;
                live.generation = next_gen;
                let rolled_epoch = live.session.epoch();
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.sync_known(&live)?;
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    rolled_epoch,
                    kdr1.as_bytes(),
                    None,
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "epoch", JsValue::from_f64(rolled_epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = addMembers)]
    pub fn add_members(
        &self,
        claimed_peers: JsValue,
        authorised_roster: JsValue,
    ) -> Result<Promise, JsValue> {
        let roster = snapshot_roster_map(&authorised_roster).map_err(RoomFailure::js)?;
        let peers_res = snapshot_peers(&claimed_peers).and_then(|p| {
            if p.is_empty() {
                Err(RoomFailure::InvalidInput)
            } else {
                Ok(p)
            }
        });
        self.ingest_roster_sync(&roster, true)
            .map_err(RoomFailure::js)?;
        let peers = peers_res.map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        {
            let mut k = self
                .actor
                .known_directory
                .try_borrow_mut()
                .map_err(|_| RoomFailure::Busy.js())?;
            let conflict = k.iter().any(|(id, pk)| {
                roster.get(id).is_some_and(|fpk| fpk != pk)
                    || roster.iter().any(|(fid, fpk)| fpk == pk && fid != id)
                    || peers.iter().any(|p| {
                        (&p.device_id == id && p.public_key != *pk)
                            || (p.public_key == *pk && &p.device_id != id)
                    })
            });
            if conflict {
                return Err(RoomFailure::UnauthorisedDevice.js());
            }
            for (id, pk) in &roster {
                k.insert(id.clone(), *pk);
            }
            for p in &peers {
                k.insert(p.device_id.clone(), p.public_key);
            }
        }
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let prev_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                let retained_on_failure = match live.check_roster_and_retain(
                    &op.actor.binding.device_id,
                    &own_key,
                    &roster,
                ) {
                    Ok(r) => r,
                    Err(err) => {
                        let _ = live.session.replace_authorised_roster(HashSet::new());
                        return Err(err);
                    }
                };
                let precheck: Result<u64, RoomFailure> = (|| {
                    if live.pending_commit.is_some() {
                        return Err(RoomFailure::Conflict);
                    }
                    for peer in &peers {
                        if roster.get(&peer.device_id) != Some(&peer.public_key) {
                            return Err(RoomFailure::UnauthorisedDevice);
                        }
                    }
                    let cur_leaves: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    let added_keys: HashSet<Ed25519PublicKey> =
                        peers.iter().map(|p| p.public_key).collect();
                    for pk in roster.values() {
                        if !cur_leaves.contains(pk) && !added_keys.contains(pk) {
                            return Err(RoomFailure::InvalidInput);
                        }
                    }
                    prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)
                })();
                let next_gen = match precheck {
                    Ok(g) => g,
                    Err(err) => {
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let (rollback_kms1, rb_out, rb_in) =
                    live.capture_commit_rollback(&op.actor.binding, next_gen)?;
                let auth_keys: HashSet<Ed25519PublicKey> = roster.values().copied().collect();
                let roster_ids: Vec<RelayId> = roster.keys().cloned().collect();
                let committed = (|| -> Result<_, RoomFailure> {
                    live.session
                        .replace_authorised_roster(auth_keys.clone())
                        .map_err(RoomFailure::from)?;
                    let additions: Vec<(&[u8], Ed25519PublicKey)> = peers
                        .iter()
                        .map(|p| (p.key_package.as_slice(), p.public_key))
                        .collect();
                    let bundle = live
                        .session
                        .add_members(&additions)
                        .map_err(RoomFailure::from)?;
                    let actual_leaves: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    if actual_leaves != auth_keys {
                        return Err(RoomFailure::InvalidInput);
                    }
                    let welcome_bytes =
                        bundle.welcome.clone().ok_or(RoomFailure::RestoreRequired)?;
                    let commit_req = sign_room_relay_request(
                        &live.session,
                        &op.actor.binding.membership,
                        &op.actor.binding.device_id,
                        RoomRelayStatement::CommitEpoch {
                            epoch: prev_epoch,
                            devices: &roster_ids,
                            ciphertext: &bundle.commit,
                            welcome: Some(&welcome_bytes),
                        },
                    )
                    .map_err(RoomFailure::from)?;
                    let req_body = commit_req.body().to_vec();
                    if req_body.len() > MAX_OUTBOX_ITEM_BYTES {
                        return Err(RoomFailure::Capacity);
                    }
                    let pending_id = deterministic_pending_id(&req_body)?;
                    Ok((bundle, welcome_bytes, req_body, pending_id))
                })();
                let (bundle, welcome_bytes, req_body, pending_id) = match committed {
                    Ok(v) => v,
                    Err(err) => {
                        let keys = derive_room_keys(&op.actor.binding.room, &live.wrapping_seed.0)?;
                        let kms1 = SealedMlsState::from_bytes(&rollback_kms1)
                            .map_err(RoomFailure::from)?;
                        let retained_keys: HashSet<_> =
                            retained_on_failure.values().copied().collect();
                        live.session = OpenMlsSession::restore_checkpoint(
                            op.actor.binding.room.clone(),
                            own_key,
                            prev_epoch,
                            next_gen,
                            retained_keys,
                            &kms1,
                            &keys.kms1_key.0,
                        )
                        .map_err(RoomFailure::from)?;
                        let _ = ZeroizingVec(rollback_kms1);
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let rb_roster = std::mem::replace(&mut live.roster, roster.clone());
                let rb_leaf = std::mem::replace(&mut live.leaf_directory, roster);
                let rb_seen = std::mem::take(&mut live.seen_mls_digests);
                let rb_next_m = live.next_megolm_sender_epoch;
                let rb_min_m = live.min_megolm_epoch_by_sender.clone();
                let rb_sids = live.known_megolm_session_ids.clone();
                live.outbound_megolm = None;
                live.generation = next_gen;
                live.pending_commit = Some(PendingOutboundCommit {
                    id: pending_id.clone(),
                    is_removal: false,
                    confirmed_sequence: None,
                    previous_epoch: prev_epoch,
                    epoch: bundle.epoch,
                    commit_bytes: bundle.commit.clone(),
                    welcome_bytes: Some(welcome_bytes.clone()),
                    request_body: req_body.clone(),
                    rollback_generation: next_gen,
                    rollback_kms1,
                    rollback_roster: rb_roster,
                    rollback_leaf_directory: rb_leaf,
                    rollback_seen_digests: rb_seen,
                    rollback_next_megolm_epoch: rb_next_m,
                    rollback_min_megolm_epochs: rb_min_m,
                    rollback_known_megolm_sids: rb_sids,
                    rollback_outbound_megolm: rb_out,
                    rollback_inbound_megolm: rb_in,
                });
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.sync_known(&live)?;
                op.check_deferred_pre_cas(&live, true)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    bundle.epoch,
                    kdr1.as_bytes(),
                    Some((&pending_id, &req_body)),
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "previousEpoch", JsValue::from_f64(prev_epoch as f64))?;
                set_prop(&out, "epoch", JsValue::from_f64(bundle.epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "commit", output_bytes(&bundle.commit)?.into())?;
                set_prop(&out, "welcome", output_bytes(&welcome_bytes)?.into())?;
                set_prop(&out, "commitRequestBody", output_bytes(&req_body)?.into())?;
                set_prop(
                    &out,
                    "pendingCommitId",
                    JsValue::from_str(pending_id.as_str()),
                )?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = removeMembers)]
    pub fn remove_members(
        &self,
        removed_device_ids: JsValue,
        authorised_roster: JsValue,
    ) -> Result<Promise, JsValue> {
        let roster = snapshot_roster_map(&authorised_roster).map_err(RoomFailure::js)?;
        let parse_removed = || -> Result<Vec<RelayId>, RoomFailure> {
            let removed_json = parse_uuid_list_json(&removed_device_ids, 1, MAX_MEMBERS as u32)
                .map_err(|_| RoomFailure::InvalidInput)?;
            let removed_raw: Vec<String> =
                serde_json::from_str(&removed_json).map_err(|_| RoomFailure::InvalidInput)?;
            let mut ids = Vec::with_capacity(removed_raw.len());
            let mut seen = HashSet::with_capacity(removed_raw.len());
            for s in removed_raw {
                let id = RelayId::parse(&s).map_err(RoomFailure::from)?;
                if id == self.actor.binding.device_id || !seen.insert(id.clone()) {
                    return Err(RoomFailure::InvalidInput);
                }
                ids.push(id);
            }
            Ok(ids)
        };
        let removed_res = parse_removed();
        let removed_ids = match removed_res {
            Ok(v) => {
                self.ingest_roster_sync(&roster, false)
                    .map_err(RoomFailure::js)?;
                v
            }
            Err(err) => {
                self.ingest_roster_sync(&roster, true)
                    .map_err(RoomFailure::js)?;
                return Err(err.js());
            }
        };
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let prev_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                let retained_on_failure = match live.check_roster_and_retain(
                    &op.actor.binding.device_id,
                    &own_key,
                    &roster,
                ) {
                    Ok(r) => r,
                    Err(err) => {
                        let _ = live.session.replace_authorised_roster(HashSet::new());
                        return Err(err);
                    }
                };
                let precheck: Result<(Vec<Ed25519PublicKey>, u64), RoomFailure> = (|| {
                    if live.pending_commit.is_some() {
                        return Err(RoomFailure::Conflict);
                    }
                    let cur_leaves: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    let auth_keys_check: HashSet<Ed25519PublicKey> =
                        roster.values().copied().collect();
                    for pk in &auth_keys_check {
                        if !cur_leaves.contains(pk) {
                            return Err(RoomFailure::InvalidInput);
                        }
                    }
                    let mut removed_keys = Vec::with_capacity(removed_ids.len());
                    let mut unmapped_count = 0usize;
                    for id in &removed_ids {
                        if roster.contains_key(id) {
                            return Err(RoomFailure::InvalidInput);
                        }
                        if let Some(key) = live.leaf_directory.get(id).copied() {
                            if !cur_leaves.contains(&key) {
                                return Err(RoomFailure::InvalidInput);
                            }
                            removed_keys.push(key);
                        } else {
                            unmapped_count += 1;
                        }
                    }
                    if unmapped_count > 0 {
                        let dir_keys: HashSet<Ed25519PublicKey> =
                            live.leaf_directory.values().copied().collect();
                        let mut orphan_keys: Vec<Ed25519PublicKey> = cur_leaves
                            .iter()
                            .copied()
                            .filter(|k| !auth_keys_check.contains(k) && !dir_keys.contains(k))
                            .collect();
                        orphan_keys.sort_unstable();
                        if unmapped_count != orphan_keys.len() {
                            return Err(RoomFailure::InvalidInput);
                        }
                        removed_keys.extend(orphan_keys);
                    }
                    let next_gen = prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)?;
                    Ok((removed_keys, next_gen))
                })(
                );
                let (removed_keys, next_gen) = match precheck {
                    Ok(v) => v,
                    Err(err) => {
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let (rollback_kms1, rb_out, rb_in) =
                    live.capture_commit_rollback(&op.actor.binding, next_gen)?;
                let auth_keys: HashSet<Ed25519PublicKey> = roster.values().copied().collect();
                let roster_ids: Vec<RelayId> = roster.keys().cloned().collect();
                let committed = (|| -> Result<_, RoomFailure> {
                    live.session
                        .replace_authorised_roster(auth_keys.clone())
                        .map_err(RoomFailure::from)?;
                    let bundle = live
                        .session
                        .remove_members(&removed_keys)
                        .map_err(RoomFailure::from)?;
                    let after_members: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    if after_members != auth_keys {
                        return Err(RoomFailure::InvalidInput);
                    }
                    let commit_req = sign_room_relay_request(
                        &live.session,
                        &op.actor.binding.membership,
                        &op.actor.binding.device_id,
                        RoomRelayStatement::CommitEpoch {
                            epoch: prev_epoch,
                            devices: &roster_ids,
                            ciphertext: &bundle.commit,
                            welcome: None,
                        },
                    )
                    .map_err(RoomFailure::from)?;
                    let req_body = commit_req.body().to_vec();
                    if req_body.len() > MAX_OUTBOX_ITEM_BYTES {
                        return Err(RoomFailure::Capacity);
                    }
                    let pending_id = deterministic_pending_id(&req_body)?;
                    Ok((bundle, after_members, req_body, pending_id))
                })();
                let (bundle, after_members, req_body, pending_id) = match committed {
                    Ok(v) => v,
                    Err(err) => {
                        let keys = derive_room_keys(&op.actor.binding.room, &live.wrapping_seed.0)?;
                        let kms1 = SealedMlsState::from_bytes(&rollback_kms1)
                            .map_err(RoomFailure::from)?;
                        let retained_keys: HashSet<_> =
                            retained_on_failure.values().copied().collect();
                        live.session = OpenMlsSession::restore_checkpoint(
                            op.actor.binding.room.clone(),
                            own_key,
                            prev_epoch,
                            next_gen,
                            retained_keys,
                            &kms1,
                            &keys.kms1_key.0,
                        )
                        .map_err(RoomFailure::from)?;
                        let _ = ZeroizingVec(rollback_kms1);
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let rb_roster = std::mem::replace(&mut live.roster, roster.clone());
                let rb_leaf = std::mem::replace(&mut live.leaf_directory, roster);
                let rb_seen = std::mem::take(&mut live.seen_mls_digests);
                let rb_next_m = live.next_megolm_sender_epoch;
                let rb_min_m = live.min_megolm_epoch_by_sender.clone();
                let rb_sids = live.known_megolm_session_ids.clone();
                live.purge_megolm_after_member_removal(&after_members);
                live.generation = next_gen;
                live.pending_commit = Some(PendingOutboundCommit {
                    id: pending_id.clone(),
                    is_removal: true,
                    confirmed_sequence: None,
                    previous_epoch: prev_epoch,
                    epoch: bundle.epoch,
                    commit_bytes: bundle.commit.clone(),
                    welcome_bytes: None,
                    request_body: req_body.clone(),
                    rollback_generation: next_gen,
                    rollback_kms1,
                    rollback_roster: rb_roster,
                    rollback_leaf_directory: rb_leaf,
                    rollback_seen_digests: rb_seen,
                    rollback_next_megolm_epoch: rb_next_m,
                    rollback_min_megolm_epochs: rb_min_m,
                    rollback_known_megolm_sids: rb_sids,
                    rollback_outbound_megolm: rb_out,
                    rollback_inbound_megolm: rb_in,
                });
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.sync_known(&live)?;
                op.check_deferred_pre_cas(&live, true)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    bundle.epoch,
                    kdr1.as_bytes(),
                    Some((&pending_id, &req_body)),
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "previousEpoch", JsValue::from_f64(prev_epoch as f64))?;
                set_prop(&out, "epoch", JsValue::from_f64(bundle.epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "commit", output_bytes(&bundle.commit)?.into())?;
                set_prop(&out, "commitRequestBody", output_bytes(&req_body)?.into())?;
                set_prop(
                    &out,
                    "pendingCommitId",
                    JsValue::from_str(pending_id.as_str()),
                )?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = rotateEpoch)]
    pub fn rotate_epoch(&self, authorised_roster: JsValue) -> Result<Promise, JsValue> {
        let roster = snapshot_roster_map(&authorised_roster).map_err(RoomFailure::js)?;
        self.ingest_roster_sync(&roster, true)
            .map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let prev_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                let retained_on_failure = match live.check_roster_and_retain(
                    &op.actor.binding.device_id,
                    &own_key,
                    &roster,
                ) {
                    Ok(r) => r,
                    Err(err) => {
                        let _ = live.session.replace_authorised_roster(HashSet::new());
                        return Err(err);
                    }
                };
                let precheck: Result<u64, RoomFailure> = (|| {
                    if live.pending_commit.is_some() {
                        return Err(RoomFailure::Conflict);
                    }
                    let cur_leaves: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    for pk in roster.values() {
                        if !cur_leaves.contains(pk) {
                            return Err(RoomFailure::InvalidInput);
                        }
                    }
                    prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)
                })();
                let next_gen = match precheck {
                    Ok(g) => g,
                    Err(err) => {
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let (rollback_kms1, rb_out, rb_in) =
                    live.capture_commit_rollback(&op.actor.binding, next_gen)?;
                let auth_keys: HashSet<Ed25519PublicKey> = roster.values().copied().collect();
                let roster_ids: Vec<RelayId> = roster.keys().cloned().collect();
                let committed = (|| -> Result<_, RoomFailure> {
                    live.session
                        .replace_authorised_roster(auth_keys.clone())
                        .map_err(RoomFailure::from)?;
                    let bundle = live.session.rotate().map_err(RoomFailure::from)?;
                    let actual_leaves: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    if actual_leaves != auth_keys {
                        return Err(RoomFailure::InvalidInput);
                    }
                    let commit_req = sign_room_relay_request(
                        &live.session,
                        &op.actor.binding.membership,
                        &op.actor.binding.device_id,
                        RoomRelayStatement::CommitEpoch {
                            epoch: prev_epoch,
                            devices: &roster_ids,
                            ciphertext: &bundle.commit,
                            welcome: None,
                        },
                    )
                    .map_err(RoomFailure::from)?;
                    let req_body = commit_req.body().to_vec();
                    if req_body.len() > MAX_OUTBOX_ITEM_BYTES {
                        return Err(RoomFailure::Capacity);
                    }
                    let pending_id = deterministic_pending_id(&req_body)?;
                    Ok((bundle, req_body, pending_id))
                })();
                let (bundle, req_body, pending_id) = match committed {
                    Ok(v) => v,
                    Err(err) => {
                        let keys = derive_room_keys(&op.actor.binding.room, &live.wrapping_seed.0)?;
                        let kms1 = SealedMlsState::from_bytes(&rollback_kms1)
                            .map_err(RoomFailure::from)?;
                        let retained_keys: HashSet<_> =
                            retained_on_failure.values().copied().collect();
                        live.session = OpenMlsSession::restore_checkpoint(
                            op.actor.binding.room.clone(),
                            own_key,
                            prev_epoch,
                            next_gen,
                            retained_keys,
                            &kms1,
                            &keys.kms1_key.0,
                        )
                        .map_err(RoomFailure::from)?;
                        let _ = ZeroizingVec(rollback_kms1);
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let rb_roster = std::mem::replace(&mut live.roster, roster.clone());
                let rb_leaf = std::mem::replace(&mut live.leaf_directory, roster);
                let rb_seen = std::mem::take(&mut live.seen_mls_digests);
                let rb_next_m = live.next_megolm_sender_epoch;
                let rb_min_m = live.min_megolm_epoch_by_sender.clone();
                let rb_sids = live.known_megolm_session_ids.clone();
                live.outbound_megolm = None;
                live.generation = next_gen;
                live.pending_commit = Some(PendingOutboundCommit {
                    id: pending_id.clone(),
                    is_removal: false,
                    confirmed_sequence: None,
                    previous_epoch: prev_epoch,
                    epoch: bundle.epoch,
                    commit_bytes: bundle.commit.clone(),
                    welcome_bytes: None,
                    request_body: req_body.clone(),
                    rollback_generation: next_gen,
                    rollback_kms1,
                    rollback_roster: rb_roster,
                    rollback_leaf_directory: rb_leaf,
                    rollback_seen_digests: rb_seen,
                    rollback_next_megolm_epoch: rb_next_m,
                    rollback_min_megolm_epochs: rb_min_m,
                    rollback_known_megolm_sids: rb_sids,
                    rollback_outbound_megolm: rb_out,
                    rollback_inbound_megolm: rb_in,
                });
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.sync_known(&live)?;
                op.check_deferred_pre_cas(&live, true)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    bundle.epoch,
                    kdr1.as_bytes(),
                    Some((&pending_id, &req_body)),
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "previousEpoch", JsValue::from_f64(prev_epoch as f64))?;
                set_prop(&out, "epoch", JsValue::from_f64(bundle.epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "commit", output_bytes(&bundle.commit)?.into())?;
                set_prop(&out, "commitRequestBody", output_bytes(&req_body)?.into())?;
                set_prop(
                    &out,
                    "pendingCommitId",
                    JsValue::from_str(pending_id.as_str()),
                )?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = applyCommit)]
    pub fn apply_commit(
        &self,
        commit_bytes: JsValue,
        sequence: JsValue,
        authorised_roster: JsValue,
    ) -> Result<Promise, JsValue> {
        let roster = snapshot_roster_map(&authorised_roster).map_err(RoomFailure::js)?;
        let commit_res = capture_public_bytes(&commit_bytes, 16, MAX_HANDSHAKE_BYTES as u32);
        let seq_res = parse_safe_u64(&sequence, 1);
        self.ingest_roster_sync(&roster, true)
            .map_err(RoomFailure::js)?;
        let commit = commit_res.map_err(RoomFailure::js)?;
        let seq = seq_res.map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let prev_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                let retained_on_failure = match live.check_roster_and_retain(
                    &op.actor.binding.device_id,
                    &own_key,
                    &roster,
                ) {
                    Ok(r) => r,
                    Err(err) => {
                        let _ = live.session.replace_authorised_roster(HashSet::new());
                        return Err(err);
                    }
                };
                if live
                    .pending_commit
                    .as_ref()
                    .is_some_and(|p| p.commit_bytes == commit)
                {
                    let own_echo_res: Result<(u64, u64, u64), RoomFailure> = (|| {
                        let p = live
                            .pending_commit
                            .as_ref()
                            .ok_or(RoomFailure::RestoreRequired)?;
                        if seq <= live.last_sequence {
                            return Err(RoomFailure::Replay);
                        }
                        if let Some(cs) = p.confirmed_sequence {
                            if cs != seq {
                                return Err(RoomFailure::Conflict);
                            }
                        }
                        if roster != live.roster {
                            return Err(RoomFailure::UnauthorisedDevice);
                        }
                        let ng = prev_gen
                            .checked_add(1)
                            .filter(|g| *g <= MAX_SAFE_INTEGER)
                            .ok_or(RoomFailure::Capacity)?;
                        Ok((p.previous_epoch, p.epoch, ng))
                    })(
                    );
                    let (p_prev, p_new, next_gen) = match own_echo_res {
                        Ok(v) => v,
                        Err(err) => {
                            live.apply_retained_revocations(retained_on_failure);
                            op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                            op.finish(live)?;
                            return Err(err);
                        }
                    };
                    if seq == live.last_sequence + 1 {
                        live.finalize_confirmed_commit(seq);
                    } else if let Some(pending) = &mut live.pending_commit {
                        pending.confirmed_sequence = Some(seq);
                    }
                    live.generation = next_gen;
                    let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                    op.sync_known(&live)?;
                    op.check_deferred_pre_cas(&live, false)?;
                    op.cas_room_state(&own_key, prev_gen, next_gen, p_new, kdr1.as_bytes(), None)
                        .await?;
                    let out = Object::new();
                    set_prop(&out, "previousEpoch", JsValue::from_f64(p_prev as f64))?;
                    set_prop(&out, "epoch", JsValue::from_f64(p_new as f64))?;
                    set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                    set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                    op.finish(live)?;
                    return Ok(out.into());
                }
                let precheck: Result<(Vec<Ed25519PublicKey>, u64, Option<u64>), RoomFailure> =
                    (|| {
                        let prior_cs = match &live.pending_commit {
                            None => None,
                            Some(p) => match p.confirmed_sequence {
                                Some(cs) if seq > cs => Some(cs),
                                _ => return Err(RoomFailure::Conflict),
                            },
                        };
                        if seq <= live.last_sequence {
                            return Err(RoomFailure::Replay);
                        }
                        let before_members = live
                            .session
                            .group_member_keys()
                            .map_err(RoomFailure::from)?;
                        let next_gen = prev_gen
                            .checked_add(1)
                            .filter(|g| *g <= MAX_SAFE_INTEGER)
                            .ok_or(RoomFailure::Capacity)?;
                        Ok((before_members, next_gen, prior_cs))
                    })();
                let (before_members, next_gen, prior_cs) = match precheck {
                    Ok(v) => v,
                    Err(err) => {
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let (rollback_kms1, _, _) =
                    live.capture_commit_rollback(&op.actor.binding, next_gen)?;
                let auth_keys: HashSet<Ed25519PublicKey> = roster.values().copied().collect();
                let applied_res = (|| -> Result<HashSet<Ed25519PublicKey>, RoomFailure> {
                    live.session
                        .replace_authorised_roster(auth_keys.clone())
                        .map_err(RoomFailure::from)?;
                    live.session
                        .apply_commit(&commit)
                        .map_err(RoomFailure::from)?;
                    let after_members: HashSet<Ed25519PublicKey> = live
                        .session
                        .group_member_keys()
                        .map_err(RoomFailure::from)?
                        .into_iter()
                        .collect();
                    if after_members != auth_keys {
                        return Err(RoomFailure::UnauthorisedDevice);
                    }
                    Ok(after_members)
                })();
                let after_members = match applied_res {
                    Ok(v) => {
                        let _ = ZeroizingVec(rollback_kms1);
                        v
                    }
                    Err(err) => {
                        let keys = derive_room_keys(&op.actor.binding.room, &live.wrapping_seed.0)?;
                        let kms1 = SealedMlsState::from_bytes(&rollback_kms1)
                            .map_err(RoomFailure::from)?;
                        let retained_keys: HashSet<_> =
                            retained_on_failure.values().copied().collect();
                        live.session = OpenMlsSession::restore_checkpoint(
                            op.actor.binding.room.clone(),
                            own_key,
                            prev_epoch,
                            next_gen,
                            retained_keys,
                            &kms1,
                            &keys.kms1_key.0,
                        )
                        .map_err(RoomFailure::from)?;
                        let _ = ZeroizingVec(rollback_kms1);
                        live.apply_retained_revocations(retained_on_failure);
                        op.fence(Some(&own_key), Some(prev_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                if let Some(cs) = prior_cs {
                    live.finalize_confirmed_commit(cs);
                }
                if before_members.iter().any(|k| !after_members.contains(k)) {
                    live.purge_megolm_after_member_removal(&after_members);
                } else {
                    live.inbound_megolm
                        .retain(|k, _| auth_keys.contains(k) && after_members.contains(k));
                    live.unacknowledged_receipts
                        .retain(|r| auth_keys.contains(&r.sender_key));
                }
                live.last_sequence = seq;
                live.leaf_directory = roster.clone();
                live.roster = roster;
                live.seen_mls_digests.clear();
                live.generation = next_gen;
                let new_epoch = live.session.epoch();
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.sync_known(&live)?;
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    new_epoch,
                    kdr1.as_bytes(),
                    None,
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "previousEpoch", JsValue::from_f64(prev_epoch as f64))?;
                set_prop(&out, "epoch", JsValue::from_f64(new_epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = sealMessage)]
    pub fn seal_message(&self, plaintext: JsValue) -> Result<Promise, JsValue> {
        let plain = capture_secret_bytes(&plaintext, 0, MAX_USER_PLAINTEXT_BYTES as u32)
            .map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(epoch), prev_gen)?;
                let framed_res: Result<(u64, MlsCiphertextEnvelope), RoomFailure> = (|| {
                    if live.has_unconfirmed_pending_commit() {
                        return Err(RoomFailure::Conflict);
                    }
                    let next_gen = prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)?;
                    let mut framed =
                        ZeroizingVec(Vec::with_capacity(MLS_APP_MSG_PREFIX.len() + plain.0.len()));
                    framed.0.extend_from_slice(MLS_APP_MSG_PREFIX);
                    framed.0.extend_from_slice(&plain.0);
                    let envelope = live.session.seal(&framed.0).map_err(RoomFailure::from)?;
                    Ok((next_gen, envelope))
                })(
                );
                let (next_gen, envelope) = match framed_res {
                    Ok(v) => v,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let send_req = sign_room_relay_request(
                    &live.session,
                    &op.actor.binding.membership,
                    &op.actor.binding.device_id,
                    RoomRelayStatement::SendApplication {
                        epoch: envelope.epoch,
                        ciphertext: &envelope.ciphertext,
                    },
                )
                .map_err(RoomFailure::from)?;
                live.generation = next_gen;
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, true)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    envelope.epoch,
                    kdr1.as_bytes(),
                    None,
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "epoch", JsValue::from_f64(envelope.epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(
                    &out,
                    "senderPublicKey",
                    output_bytes(&envelope.sender_device_key)?.into(),
                )?;
                set_prop(
                    &out,
                    "ciphertext",
                    output_bytes(&envelope.ciphertext)?.into(),
                )?;
                set_prop(
                    &out,
                    "sendRequestBody",
                    output_bytes(send_req.body())?.into(),
                )?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = openMessage)]
    pub fn open_message(
        &self,
        sender_public_key: JsValue,
        envelope_epoch: JsValue,
        ciphertext: JsValue,
        sequence: JsValue,
    ) -> Result<Promise, JsValue> {
        let sender_key: Ed25519PublicKey = capture_public_bytes(&sender_public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let env_epoch = parse_safe_u64(&envelope_epoch, 0).map_err(RoomFailure::js)?;
        let ct = capture_public_bytes(&ciphertext, 16, MAX_MLS_WIRE_BYTES as u32)
            .map_err(RoomFailure::js)?;
        let seq = parse_safe_u64(&sequence, 1).map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                let digest: [u8; 32] = Sha256::digest(&ct).into();

                let post_commit_leaves: HashSet<Ed25519PublicKey> = live
                    .session
                    .group_member_keys()
                    .map_err(RoomFailure::from)?
                    .into_iter()
                    .collect();

                let existing_for_seq = live
                    .unacknowledged_receipts
                    .iter()
                    .find(|r| r.sequence == seq);
                let receipt_hit = match existing_for_seq {
                    None => None,
                    Some(r) => {
                        if r.kind == ReceiptKind::MlsMessage
                            && r.epoch == env_epoch
                            && r.sender_key == sender_key
                            && r.digest == digest
                        {
                            Some(ZeroizingVec(r.plaintext.0.clone()))
                        } else {
                            op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                            op.finish(live)?;
                            return Err(RoomFailure::Replay);
                        }
                    }
                };
                if let Some(cached_plain) = receipt_hit {
                    let allowed = post_commit_leaves.contains(&sender_key)
                        && live.roster.values().any(|k| k == &sender_key)
                        && live.pending_commit.as_ref().map_or(true, |p| {
                            env_epoch == cur_epoch
                                || p.rollback_roster.values().any(|k| k == &sender_key)
                        });
                    let next_gen_res = if !allowed {
                        Err(RoomFailure::UnauthorisedDevice)
                    } else {
                        prev_gen
                            .checked_add(1)
                            .filter(|g| *g <= MAX_SAFE_INTEGER)
                            .ok_or(RoomFailure::Capacity)
                    };
                    let next_gen = match next_gen_res {
                        Ok(g) => g,
                        Err(err) => {
                            op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                            op.finish(live)?;
                            return Err(err);
                        }
                    };
                    live.generation = next_gen;
                    let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                    op.check_deferred_pre_cas(&live, false)?;
                    op.cas_room_state(
                        &own_key,
                        prev_gen,
                        next_gen,
                        cur_epoch,
                        kdr1.as_bytes(),
                        live.active_pending_send(),
                    )
                    .await?;
                    let out = Object::new();
                    set_prop(&out, "epoch", JsValue::from_f64(env_epoch as f64))?;
                    set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                    set_prop(&out, "senderPublicKey", output_bytes(&sender_key)?.into())?;
                    set_prop(&out, "plaintext", output_bytes(&cached_plain.0)?.into())?;
                    set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                    op.finish(live)?;
                    return Ok(out.into());
                }

                let room_scope = op.actor.binding.room.clone();
                let seed_bytes = ZeroizingKey(live.wrapping_seed.0);
                let live_roster_snap = live.roster.clone();
                let opened_res: Result<(u64, ZeroizingVec, Option<u64>), RoomFailure> = (|| {
                    if seq <= live.last_sequence {
                        return Err(RoomFailure::Replay);
                    }
                    if live.unacknowledged_receipts.len() >= MAX_UNACKNOWLEDGED_RECEIPTS {
                        return Err(RoomFailure::Capacity);
                    }
                    let next_gen = prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)?;
                    let validate_app = |raw: &[u8]| -> Result<ZeroizingVec, NativeCryptoError> {
                        if !raw.starts_with(MLS_APP_MSG_PREFIX) {
                            return Err(NativeCryptoError::InvalidInput);
                        }
                        let body = &raw[MLS_APP_MSG_PREFIX.len()..];
                        if body.len() > MAX_USER_PLAINTEXT_BYTES {
                            return Err(NativeCryptoError::InvalidInput);
                        }
                        Ok(ZeroizingVec(body.to_vec()))
                    };
                    let use_historical = match &live.pending_commit {
                        None => None,
                        Some(p) => match p.confirmed_sequence {
                            None => Some(None),
                            Some(cs) if seq < cs => Some(Some(cs)),
                            Some(cs) if seq == cs => return Err(RoomFailure::Conflict),
                            Some(cs) => {
                                if env_epoch != cur_epoch {
                                    return Err(RoomFailure::EpochMismatch);
                                }
                                if live.seen_mls_digests.contains(&digest) {
                                    return Err(RoomFailure::Replay);
                                }
                                if live.seen_mls_digests.len() >= MAX_SEEN_DIGESTS {
                                    return Err(RoomFailure::Capacity);
                                }
                                let plain = live
                                    .session
                                    .open_validated(
                                        &MlsCiphertextEnvelope {
                                            algorithm: CryptoAlgorithm::OpenMlsDraft,
                                            channel_id: room_scope.room(),
                                            epoch: env_epoch,
                                            sender_device_key: sender_key,
                                            ciphertext: ct,
                                        },
                                        validate_app,
                                    )
                                    .map_err(RoomFailure::from)?;
                                live.seen_mls_digests.push(digest);
                                return Ok((next_gen, plain, Some(cs)));
                            }
                        },
                    };
                    if let Some(opt_cs) = use_historical {
                        let pending = live
                            .pending_commit
                            .as_mut()
                            .ok_or(RoomFailure::RestoreRequired)?;
                        if env_epoch == cur_epoch {
                            return Err(RoomFailure::Conflict);
                        }
                        if env_epoch != pending.previous_epoch {
                            return Err(RoomFailure::EpochMismatch);
                        }
                        if pending.rollback_seen_digests.contains(&digest) {
                            return Err(RoomFailure::Replay);
                        }
                        if pending.rollback_seen_digests.len() >= MAX_SEEN_DIGESTS {
                            return Err(RoomFailure::Capacity);
                        }
                        let hist_auth: HashSet<Ed25519PublicKey> = pending
                            .rollback_roster
                            .iter()
                            .filter(|(id, pk)| {
                                post_commit_leaves.contains(*pk)
                                    && live_roster_snap.get(*id) == Some(*pk)
                            })
                            .map(|(_, pk)| *pk)
                            .collect();
                        if !hist_auth.contains(&sender_key) {
                            return Err(RoomFailure::UnauthorisedDevice);
                        }
                        let keys = derive_room_keys(&room_scope, &seed_bytes.0)?;
                        let kms1 = SealedMlsState::from_bytes(&pending.rollback_kms1)
                            .map_err(RoomFailure::from)?;
                        let mut hist_session = OpenMlsSession::restore_checkpoint(
                            room_scope.clone(),
                            own_key,
                            pending.previous_epoch,
                            pending.rollback_generation,
                            hist_auth,
                            &kms1,
                            &keys.kms1_key.0,
                        )
                        .map_err(RoomFailure::from)?;
                        let plain = hist_session
                            .open_validated(
                                &MlsCiphertextEnvelope {
                                    algorithm: CryptoAlgorithm::OpenMlsDraft,
                                    channel_id: room_scope.room(),
                                    epoch: env_epoch,
                                    sender_device_key: sender_key,
                                    ciphertext: ct,
                                },
                                validate_app,
                            )
                            .map_err(RoomFailure::from)?;
                        let resealed = hist_session
                            .seal_eviction_pending_checkpoint(next_gen, &keys.kms1_key.0)
                            .map_err(RoomFailure::from)?;
                        if resealed.as_bytes().len() > MAX_KRI1_KMS1_BYTES {
                            return Err(RoomFailure::Capacity);
                        }
                        let _ = ZeroizingVec(std::mem::replace(
                            &mut pending.rollback_kms1,
                            resealed.as_bytes().to_vec(),
                        ));
                        pending.rollback_generation = next_gen;
                        pending.rollback_seen_digests.push(digest);
                        let finalize_cs = opt_cs.filter(|&cs| seq.saturating_add(1) == cs);
                        Ok((next_gen, plain, finalize_cs))
                    } else {
                        if env_epoch != cur_epoch {
                            return Err(RoomFailure::EpochMismatch);
                        }
                        if live.seen_mls_digests.contains(&digest) {
                            return Err(RoomFailure::Replay);
                        }
                        if live.seen_mls_digests.len() >= MAX_SEEN_DIGESTS {
                            return Err(RoomFailure::Capacity);
                        }
                        let plain = live
                            .session
                            .open_validated(
                                &MlsCiphertextEnvelope {
                                    algorithm: CryptoAlgorithm::OpenMlsDraft,
                                    channel_id: room_scope.room(),
                                    epoch: env_epoch,
                                    sender_device_key: sender_key,
                                    ciphertext: ct,
                                },
                                validate_app,
                            )
                            .map_err(RoomFailure::from)?;
                        live.seen_mls_digests.push(digest);
                        Ok((next_gen, plain, None))
                    }
                })(
                );
                let (next_gen, plain, finalize_cs) = match opened_res {
                    Ok(v) => v,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                live.last_sequence = seq;
                if let Some(cs) = finalize_cs {
                    live.finalize_confirmed_commit(cs);
                    if seq > live.last_sequence {
                        live.last_sequence = seq;
                    }
                }
                live.generation = next_gen;
                live.unacknowledged_receipts.push(DeliveryReceipt {
                    kind: ReceiptKind::MlsMessage,
                    sequence: seq,
                    epoch: env_epoch,
                    sender_key,
                    digest,
                    megolm_epoch: 0,
                    session_id: String::new(),
                    plaintext: ZeroizingVec(plain.0.clone()),
                });
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    cur_epoch,
                    kdr1.as_bytes(),
                    live.active_pending_send(),
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "epoch", JsValue::from_f64(env_epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "senderPublicKey", output_bytes(&sender_key)?.into())?;
                set_prop(&out, "plaintext", output_bytes(&plain.0)?.into())?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = sealMegolmSessionKey)]
    pub fn seal_megolm_session_key(&self, rotate_if_present: JsValue) -> Result<Promise, JsValue> {
        let rotate = rotate_if_present
            .as_bool()
            .ok_or_else(|| RoomFailure::InvalidInput.js())?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                let precheck: Result<u64, RoomFailure> = (|| {
                    if live.has_unconfirmed_pending_commit() {
                        return Err(RoomFailure::Conflict);
                    }
                    live.session
                        .ensure_live_members()
                        .map_err(RoomFailure::from)?;
                    prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)
                })();
                let next_gen = match precheck {
                    Ok(g) => g,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let prev_next_m = live.next_megolm_sender_epoch;
                let prev_sender_pickle = {
                    let keys = derive_room_keys(&op.actor.binding.room, &live.wrapping_seed.0)?;
                    live.snapshot_outbound_pickle(&keys.megolm_pickle_key.0)?
                };
                let sealed_res = (|| -> Result<_, RoomFailure> {
                    let (key_obj, record_new_sid) = match &mut live.outbound_megolm {
                        None => {
                            let start_ep = live.next_megolm_sender_epoch;
                            let next_ep = start_ep
                                .checked_add(1)
                                .filter(|e| *e <= MAX_SAFE_INTEGER)
                                .ok_or(RoomFailure::Capacity)?;
                            let sender = MegolmEpochSender::new_at_epoch(
                                op.actor.binding.room.clone(),
                                start_ep,
                            )
                            .map_err(RoomFailure::from)?;
                            let sid = sender.session_id();
                            if live.known_megolm_session_ids.contains(&sid)
                                || live.known_megolm_session_ids.len() >= MAX_KNOWN_MEGOLM_SESSIONS
                            {
                                return Err(RoomFailure::Capacity);
                            }
                            let exported = sender.export_key();
                            live.next_megolm_sender_epoch = next_ep;
                            live.outbound_megolm = Some(sender);
                            (exported, Some(sid))
                        }
                        Some(sender) => {
                            if rotate {
                                let next_ep = sender
                                    .epoch()
                                    .checked_add(1)
                                    .and_then(|e| e.checked_add(1))
                                    .filter(|e| *e <= MAX_SAFE_INTEGER)
                                    .ok_or(RoomFailure::Capacity)?;
                                let exported = sender.rotate().map_err(RoomFailure::from)?;
                                let sid = sender.session_id();
                                if live.known_megolm_session_ids.contains(&sid)
                                    || live.known_megolm_session_ids.len()
                                        >= MAX_KNOWN_MEGOLM_SESSIONS
                                {
                                    return Err(RoomFailure::Capacity);
                                }
                                live.next_megolm_sender_epoch = next_ep;
                                (exported, Some(sid))
                            } else {
                                (sender.export_key(), None)
                            }
                        }
                    };
                    let sender_ref = live
                        .outbound_megolm
                        .as_ref()
                        .ok_or(RoomFailure::RestoreRequired)?;
                    let megolm_epoch = sender_ref.epoch();
                    let session_id = sender_ref.session_id();
                    let key_bytes = ZeroizingVec(key_obj.session_key_bytes());
                    let mut payload = ZeroizingVec(Vec::with_capacity(
                        MLS_MEGOLM_KEY_PREFIX.len() + 32 + 8 + key_bytes.0.len(),
                    ));
                    payload.0.extend_from_slice(MLS_MEGOLM_KEY_PREFIX);
                    payload.0.extend_from_slice(&own_key);
                    payload.0.extend_from_slice(&megolm_epoch.to_be_bytes());
                    payload.0.extend_from_slice(&key_bytes.0);
                    let envelope = live.session.seal(&payload.0).map_err(RoomFailure::from)?;
                    if let Some(sid) = record_new_sid {
                        live.known_megolm_session_ids.insert(sid);
                    }
                    Ok((megolm_epoch, session_id, envelope))
                })();
                let (megolm_epoch, session_id, envelope) = match sealed_res {
                    Ok(v) => v,
                    Err(err) => {
                        live.next_megolm_sender_epoch = prev_next_m;
                        if let Some((ep, msgs, p_str)) = prev_sender_pickle {
                            let keys =
                                derive_room_keys(&op.actor.binding.room, &live.wrapping_seed.0)?;
                            live.outbound_megolm = Some(
                                MegolmEpochSender::restore_pickle(
                                    op.actor.binding.room.clone(),
                                    ep,
                                    msgs,
                                    &p_str,
                                    &keys.megolm_pickle_key.0,
                                )
                                .map_err(RoomFailure::from)?,
                            );
                        } else {
                            live.outbound_megolm = None;
                        }
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let send_req = sign_room_relay_request(
                    &live.session,
                    &op.actor.binding.membership,
                    &op.actor.binding.device_id,
                    RoomRelayStatement::SendApplication {
                        epoch: envelope.epoch,
                        ciphertext: &envelope.ciphertext,
                    },
                )
                .map_err(RoomFailure::from)?;
                live.generation = next_gen;
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, true)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    cur_epoch,
                    kdr1.as_bytes(),
                    None,
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "mlsEpoch", JsValue::from_f64(envelope.epoch as f64))?;
                set_prop(&out, "megolmEpoch", JsValue::from_f64(megolm_epoch as f64))?;
                set_prop(&out, "sessionId", JsValue::from_str(&session_id))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(
                    &out,
                    "keyCiphertext",
                    output_bytes(&envelope.ciphertext)?.into(),
                )?;
                set_prop(
                    &out,
                    "sendRequestBody",
                    output_bytes(send_req.body())?.into(),
                )?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = openMegolmSessionKey)]
    pub fn open_megolm_session_key(
        &self,
        expected_sender_public_key: JsValue,
        mls_envelope_epoch: JsValue,
        key_ciphertext: JsValue,
        sequence: JsValue,
    ) -> Result<Promise, JsValue> {
        let sender_key: Ed25519PublicKey =
            capture_public_bytes(&expected_sender_public_key, 32, 32)
                .map_err(RoomFailure::js)?
                .try_into()
                .map_err(|_| RoomFailure::InvalidInput.js())?;
        let env_epoch = parse_safe_u64(&mls_envelope_epoch, 0).map_err(RoomFailure::js)?;
        let ct = capture_public_bytes(&key_ciphertext, 16, MAX_MLS_WIRE_BYTES as u32)
            .map_err(RoomFailure::js)?;
        let seq = parse_safe_u64(&sequence, 1).map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                let digest: [u8; 32] = Sha256::digest(&ct).into();

                let post_commit_leaves: HashSet<Ed25519PublicKey> = live
                    .session
                    .group_member_keys()
                    .map_err(RoomFailure::from)?
                    .into_iter()
                    .collect();

                let existing_for_seq = live
                    .unacknowledged_receipts
                    .iter()
                    .find(|r| r.sequence == seq);
                let receipt_hit = match existing_for_seq {
                    None => None,
                    Some(r) => {
                        if r.kind == ReceiptKind::MegolmKey
                            && r.epoch == env_epoch
                            && r.sender_key == sender_key
                            && r.digest == digest
                        {
                            Some((r.megolm_epoch, r.session_id.clone()))
                        } else {
                            op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                            op.finish(live)?;
                            return Err(RoomFailure::Replay);
                        }
                    }
                };
                if let Some((cached_m_ep, cached_sid)) = receipt_hit {
                    let allowed = post_commit_leaves.contains(&sender_key)
                        && live.roster.values().any(|k| k == &sender_key)
                        && live.pending_commit.as_ref().map_or(true, |p| {
                            env_epoch == cur_epoch
                                || p.rollback_roster.values().any(|k| k == &sender_key)
                        });
                    let next_gen_res = if !allowed {
                        Err(RoomFailure::UnauthorisedDevice)
                    } else {
                        prev_gen
                            .checked_add(1)
                            .filter(|g| *g <= MAX_SAFE_INTEGER)
                            .ok_or(RoomFailure::Capacity)
                    };
                    let next_gen = match next_gen_res {
                        Ok(g) => g,
                        Err(err) => {
                            op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                            op.finish(live)?;
                            return Err(err);
                        }
                    };
                    live.generation = next_gen;
                    let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                    op.check_deferred_pre_cas(&live, false)?;
                    op.cas_room_state(
                        &own_key,
                        prev_gen,
                        next_gen,
                        cur_epoch,
                        kdr1.as_bytes(),
                        live.active_pending_send(),
                    )
                    .await?;
                    let out = Object::new();
                    set_prop(&out, "mlsEpoch", JsValue::from_f64(env_epoch as f64))?;
                    set_prop(&out, "megolmEpoch", JsValue::from_f64(cached_m_ep as f64))?;
                    set_prop(&out, "sessionId", JsValue::from_str(&cached_sid))?;
                    set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                    set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                    op.finish(live)?;
                    return Ok(out.into());
                }

                let room_scope = op.actor.binding.room.clone();
                let seed_bytes = ZeroizingKey(live.wrapping_seed.0);
                let live_roster_snap = live.roster.clone();
                let opened_res = (|| -> Result<(u64, u64, String, Option<u64>), RoomFailure> {
                    if seq <= live.last_sequence {
                        return Err(RoomFailure::Replay);
                    }
                    if live.unacknowledged_receipts.len() >= MAX_UNACKNOWLEDGED_RECEIPTS {
                        return Err(RoomFailure::Capacity);
                    }
                    let next_gen = prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)?;
                    let use_historical = match &live.pending_commit {
                        None => None,
                        Some(p) => match p.confirmed_sequence {
                            None => Some(None),
                            Some(cs) if seq < cs => Some(Some(cs)),
                            Some(cs) if seq == cs => return Err(RoomFailure::Conflict),
                            Some(cs) => {
                                if env_epoch != cur_epoch {
                                    return Err(RoomFailure::EpochMismatch);
                                }
                                if !live.roster.values().any(|k| k == &sender_key) {
                                    return Err(RoomFailure::UnauthorisedDevice);
                                }
                                if live.seen_mls_digests.contains(&digest) {
                                    return Err(RoomFailure::Replay);
                                }
                                let existing_rx = live.inbound_megolm.get(&sender_key);
                                if live.seen_mls_digests.len() >= MAX_SEEN_DIGESTS
                                    || (existing_rx.is_none()
                                        && live.inbound_megolm.len() >= MAX_MEMBERS)
                                    || live.known_megolm_session_ids.len()
                                        >= MAX_KNOWN_MEGOLM_SESSIONS
                                {
                                    return Err(RoomFailure::Capacity);
                                }
                                let min_required = live
                                    .min_megolm_epoch_by_sender
                                    .get(&sender_key)
                                    .copied()
                                    .max(p.rollback_min_megolm_epochs.get(&sender_key).copied())
                                    .unwrap_or(1);
                                let known_sids = &live.known_megolm_session_ids;
                                let rb_sids = &p.rollback_known_megolm_sids;
                                let (delivered, sid) = live
                                    .session
                                    .open_validated(
                                        &MlsCiphertextEnvelope {
                                            algorithm: CryptoAlgorithm::OpenMlsDraft,
                                            channel_id: room_scope.room(),
                                            epoch: env_epoch,
                                            sender_device_key: sender_key,
                                            ciphertext: ct,
                                        },
                                        |raw| {
                                            let header_len = MLS_MEGOLM_KEY_PREFIX.len() + 32 + 8;
                                            if !raw.starts_with(MLS_MEGOLM_KEY_PREFIX)
                                                || raw.len() <= header_len
                                            {
                                                return Err(NativeCryptoError::InvalidInput);
                                            }
                                            let origin_pk = &raw[MLS_MEGOLM_KEY_PREFIX.len()
                                                ..MLS_MEGOLM_KEY_PREFIX.len() + 32];
                                            if origin_pk != sender_key {
                                                return Err(NativeCryptoError::UnauthorisedDevice);
                                            }
                                            let m_epoch = u64::from_be_bytes(
                                                raw[MLS_MEGOLM_KEY_PREFIX.len() + 32..header_len]
                                                    .try_into()
                                                    .map_err(|_| NativeCryptoError::InvalidInput)?,
                                            );
                                            if !(min_required..MAX_SAFE_INTEGER).contains(&m_epoch)
                                            {
                                                return Err(NativeCryptoError::EpochMismatch);
                                            }
                                            let sk = SessionKey::from_bytes(&raw[header_len..])
                                                .map_err(|_| {
                                                    NativeCryptoError::AuthenticationFailed
                                                })?;
                                            let epoch_key = MegolmEpochKey::from_session_key(
                                                room_scope.clone(),
                                                m_epoch,
                                                sk,
                                            );
                                            let probe = MegolmEpochReceiver::new(
                                                room_scope.clone(),
                                                &epoch_key,
                                            )?;
                                            let sid = probe.session_id();
                                            if known_sids.contains(&sid) || rb_sids.contains(&sid) {
                                                return Err(NativeCryptoError::Replay);
                                            }
                                            if let Some(rx) = existing_rx {
                                                if m_epoch <= rx.epoch() {
                                                    return Err(NativeCryptoError::EpochMismatch);
                                                }
                                                rx.can_install_session(&sid)?;
                                            }
                                            Ok((epoch_key, sid))
                                        },
                                    )
                                    .map_err(RoomFailure::from)?;
                                let megolm_epoch = if let Some(existing) =
                                    live.inbound_megolm.get_mut(&sender_key)
                                {
                                    existing
                                        .install_key(&delivered)
                                        .map_err(RoomFailure::from)?;
                                    existing.epoch()
                                } else {
                                    let receiver =
                                        MegolmEpochReceiver::new(room_scope.clone(), &delivered)
                                            .map_err(RoomFailure::from)?;
                                    let ep = receiver.epoch();
                                    live.inbound_megolm.insert(sender_key, receiver);
                                    ep
                                };
                                live.min_megolm_epoch_by_sender
                                    .insert(sender_key, megolm_epoch + 1);
                                live.known_megolm_session_ids.insert(sid.clone());
                                live.seen_mls_digests.push(digest);
                                return Ok((next_gen, megolm_epoch, sid, Some(cs)));
                            }
                        },
                    };
                    if let Some(opt_cs) = use_historical {
                        let pending = live
                            .pending_commit
                            .as_mut()
                            .ok_or(RoomFailure::RestoreRequired)?;
                        if env_epoch == cur_epoch {
                            return Err(RoomFailure::Conflict);
                        }
                        if env_epoch != pending.previous_epoch {
                            return Err(RoomFailure::EpochMismatch);
                        }
                        let hist_auth: HashSet<Ed25519PublicKey> = pending
                            .rollback_roster
                            .iter()
                            .filter(|(id, pk)| {
                                post_commit_leaves.contains(*pk)
                                    && live_roster_snap.get(*id) == Some(*pk)
                            })
                            .map(|(_, pk)| *pk)
                            .collect();
                        if !hist_auth.contains(&sender_key) {
                            return Err(RoomFailure::UnauthorisedDevice);
                        }
                        if pending.rollback_seen_digests.contains(&digest) {
                            return Err(RoomFailure::Replay);
                        }
                        let keys = derive_room_keys(&room_scope, &seed_bytes.0)?;
                        let hist_rx = pending
                            .rollback_inbound_megolm
                            .iter()
                            .find(|s| s.sender_key == sender_key)
                            .map(|s| {
                                MegolmEpochReceiver::restore_pickle(
                                    room_scope.clone(),
                                    s.epoch,
                                    &s.pickle,
                                    s.seen_indices.clone(),
                                    s.session_ids.clone(),
                                    &keys.megolm_pickle_key.0,
                                )
                            })
                            .transpose()
                            .map_err(RoomFailure::from)?;
                        if pending.rollback_seen_digests.len() >= MAX_SEEN_DIGESTS
                            || (hist_rx.is_none()
                                && pending.rollback_inbound_megolm.len() >= MAX_MEMBERS)
                            || pending.rollback_known_megolm_sids.len() >= MAX_KNOWN_MEGOLM_SESSIONS
                            || (!pending.is_removal
                                && !live.inbound_megolm.contains_key(&sender_key)
                                && live.inbound_megolm.len() >= MAX_MEMBERS)
                            || (!pending.is_removal
                                && live.known_megolm_session_ids.len() >= MAX_KNOWN_MEGOLM_SESSIONS)
                        {
                            return Err(RoomFailure::Capacity);
                        }
                        let min_req = pending
                            .rollback_min_megolm_epochs
                            .get(&sender_key)
                            .copied()
                            .max(live.min_megolm_epoch_by_sender.get(&sender_key).copied())
                            .unwrap_or(1);
                        let kms1 = SealedMlsState::from_bytes(&pending.rollback_kms1)
                            .map_err(RoomFailure::from)?;
                        let mut hist_session = OpenMlsSession::restore_checkpoint(
                            room_scope.clone(),
                            own_key,
                            pending.previous_epoch,
                            pending.rollback_generation,
                            hist_auth,
                            &kms1,
                            &keys.kms1_key.0,
                        )
                        .map_err(RoomFailure::from)?;
                        let cur_live_rx = if pending.is_removal {
                            None
                        } else {
                            live.inbound_megolm.get(&sender_key)
                        };
                        let rb_sids = &pending.rollback_known_megolm_sids;
                        let live_sids = &live.known_megolm_session_ids;
                        let (delivered, sid) = hist_session
                            .open_validated(
                                &MlsCiphertextEnvelope {
                                    algorithm: CryptoAlgorithm::OpenMlsDraft,
                                    channel_id: room_scope.room(),
                                    epoch: env_epoch,
                                    sender_device_key: sender_key,
                                    ciphertext: ct,
                                },
                                |raw| {
                                    let header_len = MLS_MEGOLM_KEY_PREFIX.len() + 32 + 8;
                                    if !raw.starts_with(MLS_MEGOLM_KEY_PREFIX)
                                        || raw.len() <= header_len
                                    {
                                        return Err(NativeCryptoError::InvalidInput);
                                    }
                                    let origin_pk = &raw[MLS_MEGOLM_KEY_PREFIX.len()
                                        ..MLS_MEGOLM_KEY_PREFIX.len() + 32];
                                    if origin_pk != sender_key {
                                        return Err(NativeCryptoError::UnauthorisedDevice);
                                    }
                                    let m_epoch = u64::from_be_bytes(
                                        raw[MLS_MEGOLM_KEY_PREFIX.len() + 32..header_len]
                                            .try_into()
                                            .map_err(|_| NativeCryptoError::InvalidInput)?,
                                    );
                                    if !(min_req..MAX_SAFE_INTEGER).contains(&m_epoch) {
                                        return Err(NativeCryptoError::EpochMismatch);
                                    }
                                    let sk = SessionKey::from_bytes(&raw[header_len..])
                                        .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
                                    let epoch_key = MegolmEpochKey::from_session_key(
                                        room_scope.clone(),
                                        m_epoch,
                                        sk,
                                    );
                                    let probe =
                                        MegolmEpochReceiver::new(room_scope.clone(), &epoch_key)?;
                                    let sid = probe.session_id();
                                    if rb_sids.contains(&sid) || live_sids.contains(&sid) {
                                        return Err(NativeCryptoError::Replay);
                                    }
                                    if let Some(rx) = &hist_rx {
                                        if m_epoch <= rx.epoch() {
                                            return Err(NativeCryptoError::EpochMismatch);
                                        }
                                        rx.can_install_session(&sid)?;
                                    }
                                    if let Some(rx) = cur_live_rx {
                                        if m_epoch <= rx.epoch() {
                                            return Err(NativeCryptoError::EpochMismatch);
                                        }
                                        rx.can_install_session(&sid)?;
                                    }
                                    Ok((epoch_key, sid))
                                },
                            )
                            .map_err(RoomFailure::from)?;
                        let resealed = hist_session
                            .seal_eviction_pending_checkpoint(next_gen, &keys.kms1_key.0)
                            .map_err(RoomFailure::from)?;
                        if resealed.as_bytes().len() > MAX_KRI1_KMS1_BYTES {
                            return Err(RoomFailure::Capacity);
                        }
                        let updated_hist_rx = if let Some(mut rx) = hist_rx {
                            rx.install_key(&delivered).map_err(RoomFailure::from)?;
                            rx
                        } else {
                            MegolmEpochReceiver::new(room_scope.clone(), &delivered)
                                .map_err(RoomFailure::from)?
                        };
                        if !pending.is_removal {
                            if let Some(existing) = live.inbound_megolm.get_mut(&sender_key) {
                                existing
                                    .install_key(&delivered)
                                    .map_err(RoomFailure::from)?;
                            } else {
                                let receiver =
                                    MegolmEpochReceiver::new(room_scope.clone(), &delivered)
                                        .map_err(RoomFailure::from)?;
                                live.inbound_megolm.insert(sender_key, receiver);
                            }
                            live.min_megolm_epoch_by_sender
                                .insert(sender_key, updated_hist_rx.epoch() + 1);
                            live.known_megolm_session_ids.insert(sid.clone());
                        }
                        let megolm_epoch = updated_hist_rx.epoch();
                        let (snap_ep, snap_pickle, snap_seen, snap_sids) = updated_hist_rx
                            .seal_pickle(&keys.megolm_pickle_key.0)
                            .map_err(RoomFailure::from)?;
                        let new_snap = InboundPickleSnapshot {
                            sender_key,
                            epoch: snap_ep,
                            pickle: snap_pickle,
                            seen_indices: snap_seen,
                            session_ids: snap_sids,
                        };
                        if let Some(slot) = pending
                            .rollback_inbound_megolm
                            .iter_mut()
                            .find(|s| s.sender_key == sender_key)
                        {
                            *slot = new_snap;
                        } else {
                            pending.rollback_inbound_megolm.push(new_snap);
                        }
                        pending
                            .rollback_min_megolm_epochs
                            .insert(sender_key, megolm_epoch + 1);
                        pending.rollback_known_megolm_sids.insert(sid.clone());
                        pending.rollback_seen_digests.push(digest);
                        let _ = ZeroizingVec(std::mem::replace(
                            &mut pending.rollback_kms1,
                            resealed.as_bytes().to_vec(),
                        ));
                        pending.rollback_generation = next_gen;
                        let finalize_cs = opt_cs.filter(|&cs| seq.saturating_add(1) == cs);
                        Ok((next_gen, megolm_epoch, sid, finalize_cs))
                    } else {
                        if env_epoch != cur_epoch {
                            return Err(RoomFailure::EpochMismatch);
                        }
                        if !live.roster.values().any(|k| k == &sender_key) {
                            return Err(RoomFailure::UnauthorisedDevice);
                        }
                        if live.seen_mls_digests.contains(&digest) {
                            return Err(RoomFailure::Replay);
                        }
                        let existing_rx = live.inbound_megolm.get(&sender_key);
                        if live.seen_mls_digests.len() >= MAX_SEEN_DIGESTS
                            || (existing_rx.is_none() && live.inbound_megolm.len() >= MAX_MEMBERS)
                            || live.known_megolm_session_ids.len() >= MAX_KNOWN_MEGOLM_SESSIONS
                        {
                            return Err(RoomFailure::Capacity);
                        }
                        let min_required = live
                            .min_megolm_epoch_by_sender
                            .get(&sender_key)
                            .copied()
                            .unwrap_or(1);
                        let known_sids = &live.known_megolm_session_ids;
                        let (delivered, sid) = live
                            .session
                            .open_validated(
                                &MlsCiphertextEnvelope {
                                    algorithm: CryptoAlgorithm::OpenMlsDraft,
                                    channel_id: room_scope.room(),
                                    epoch: env_epoch,
                                    sender_device_key: sender_key,
                                    ciphertext: ct,
                                },
                                |raw| {
                                    let header_len = MLS_MEGOLM_KEY_PREFIX.len() + 32 + 8;
                                    if !raw.starts_with(MLS_MEGOLM_KEY_PREFIX)
                                        || raw.len() <= header_len
                                    {
                                        return Err(NativeCryptoError::InvalidInput);
                                    }
                                    let origin_pk = &raw[MLS_MEGOLM_KEY_PREFIX.len()
                                        ..MLS_MEGOLM_KEY_PREFIX.len() + 32];
                                    if origin_pk != sender_key {
                                        return Err(NativeCryptoError::UnauthorisedDevice);
                                    }
                                    let m_epoch = u64::from_be_bytes(
                                        raw[MLS_MEGOLM_KEY_PREFIX.len() + 32..header_len]
                                            .try_into()
                                            .map_err(|_| NativeCryptoError::InvalidInput)?,
                                    );
                                    if !(min_required..MAX_SAFE_INTEGER).contains(&m_epoch) {
                                        return Err(NativeCryptoError::EpochMismatch);
                                    }
                                    let sk = SessionKey::from_bytes(&raw[header_len..])
                                        .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
                                    let epoch_key = MegolmEpochKey::from_session_key(
                                        room_scope.clone(),
                                        m_epoch,
                                        sk,
                                    );
                                    let probe =
                                        MegolmEpochReceiver::new(room_scope.clone(), &epoch_key)?;
                                    let sid = probe.session_id();
                                    if known_sids.contains(&sid) {
                                        return Err(NativeCryptoError::Replay);
                                    }
                                    if let Some(rx) = existing_rx {
                                        if m_epoch <= rx.epoch() {
                                            return Err(NativeCryptoError::EpochMismatch);
                                        }
                                        rx.can_install_session(&sid)?;
                                    }
                                    Ok((epoch_key, sid))
                                },
                            )
                            .map_err(RoomFailure::from)?;
                        let megolm_epoch = if let Some(existing) =
                            live.inbound_megolm.get_mut(&sender_key)
                        {
                            existing
                                .install_key(&delivered)
                                .map_err(RoomFailure::from)?;
                            existing.epoch()
                        } else {
                            let receiver = MegolmEpochReceiver::new(room_scope.clone(), &delivered)
                                .map_err(RoomFailure::from)?;
                            let ep = receiver.epoch();
                            live.inbound_megolm.insert(sender_key, receiver);
                            ep
                        };
                        live.min_megolm_epoch_by_sender
                            .insert(sender_key, megolm_epoch + 1);
                        live.known_megolm_session_ids.insert(sid.clone());
                        live.seen_mls_digests.push(digest);
                        Ok((next_gen, megolm_epoch, sid, None))
                    }
                })();
                let (next_gen, megolm_epoch, session_id, finalize_cs) = match opened_res {
                    Ok(v) => v,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                live.last_sequence = seq;
                if let Some(cs) = finalize_cs {
                    live.finalize_confirmed_commit(cs);
                    if seq > live.last_sequence {
                        live.last_sequence = seq;
                    }
                }
                live.generation = next_gen;
                live.unacknowledged_receipts.push(DeliveryReceipt {
                    kind: ReceiptKind::MegolmKey,
                    sequence: seq,
                    epoch: env_epoch,
                    sender_key,
                    digest,
                    megolm_epoch,
                    session_id: session_id.clone(),
                    plaintext: ZeroizingVec(Vec::new()),
                });
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    cur_epoch,
                    kdr1.as_bytes(),
                    live.active_pending_send(),
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "mlsEpoch", JsValue::from_f64(env_epoch as f64))?;
                set_prop(&out, "megolmEpoch", JsValue::from_f64(megolm_epoch as f64))?;
                set_prop(&out, "sessionId", JsValue::from_str(&session_id))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = sealMegolmMessage)]
    pub fn seal_megolm_message(&self, plaintext: JsValue) -> Result<Promise, JsValue> {
        let plain = capture_secret_bytes(&plaintext, 0, MAX_USER_PLAINTEXT_BYTES as u32)
            .map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                let precheck: Result<u64, RoomFailure> = (|| {
                    if live.has_unconfirmed_pending_commit() {
                        return Err(RoomFailure::Conflict);
                    }
                    live.session
                        .ensure_live_members()
                        .map_err(RoomFailure::from)?;
                    if live.outbound_megolm.is_none() {
                        return Err(RoomFailure::InvalidInput);
                    }
                    prev_gen
                        .checked_add(1)
                        .filter(|g| *g <= MAX_SAFE_INTEGER)
                        .ok_or(RoomFailure::Capacity)
                })();
                let next_gen = match precheck {
                    Ok(g) => g,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                let mut framed = ZeroizingVec(Vec::with_capacity(
                    MEGOLM_INNER_MSG_PREFIX.len() + 32 + plain.0.len(),
                ));
                framed.0.extend_from_slice(MEGOLM_INNER_MSG_PREFIX);
                framed.0.extend_from_slice(&own_key);
                framed.0.extend_from_slice(&plain.0);
                let sender = live
                    .outbound_megolm
                    .as_mut()
                    .ok_or(RoomFailure::InvalidInput)?;
                let packet = match sender.seal(&framed.0).map_err(RoomFailure::from) {
                    Ok(p) => p,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                drop(framed);
                let send_req = sign_room_relay_request(
                    &live.session,
                    &op.actor.binding.membership,
                    &op.actor.binding.device_id,
                    RoomRelayStatement::SendApplication {
                        epoch: cur_epoch,
                        ciphertext: &packet.ciphertext,
                    },
                )
                .map_err(RoomFailure::from)?;
                live.generation = next_gen;
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, true)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    cur_epoch,
                    kdr1.as_bytes(),
                    None,
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "megolmEpoch", JsValue::from_f64(packet.epoch as f64))?;
                set_prop(&out, "sessionId", JsValue::from_str(&packet.session_id))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "ciphertext", output_bytes(&packet.ciphertext)?.into())?;
                set_prop(
                    &out,
                    "sendRequestBody",
                    output_bytes(send_req.body())?.into(),
                )?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = openMegolmMessage)]
    pub fn open_megolm_message(
        &self,
        sender_public_key: JsValue,
        megolm_epoch: JsValue,
        session_id: JsValue,
        ciphertext: JsValue,
        sequence: JsValue,
    ) -> Result<Promise, JsValue> {
        let sender_key: Ed25519PublicKey = capture_public_bytes(&sender_public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let m_epoch = parse_safe_u64(&megolm_epoch, 1).map_err(RoomFailure::js)?;
        if m_epoch >= MAX_SAFE_INTEGER {
            return Err(RoomFailure::InvalidInput.js());
        }
        let sid = bounded_ascii(&session_id, 1, 128).map_err(|_| RoomFailure::InvalidInput.js())?;
        let ct = capture_public_bytes(&ciphertext, 16, (MAX_NATIVE_MESSAGE_BYTES + 1024) as u32)
            .map_err(RoomFailure::js)?;
        let seq = parse_safe_u64(&sequence, 1).map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                let digest: [u8; 32] = Sha256::digest(&ct).into();

                let post_commit_leaves: HashSet<Ed25519PublicKey> = live
                    .session
                    .group_member_keys()
                    .map_err(RoomFailure::from)?
                    .into_iter()
                    .collect();

                let existing_for_seq = live
                    .unacknowledged_receipts
                    .iter()
                    .find(|r| r.sequence == seq);
                let receipt_hit = match existing_for_seq {
                    None => None,
                    Some(r) => {
                        if r.kind == ReceiptKind::MegolmMessage
                            && r.megolm_epoch == m_epoch
                            && r.sender_key == sender_key
                            && r.session_id == sid
                            && r.digest == digest
                        {
                            Some((r.epoch, ZeroizingVec(r.plaintext.0.clone())))
                        } else {
                            op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                            op.finish(live)?;
                            return Err(RoomFailure::Replay);
                        }
                    }
                };
                if let Some((rec_ep, cached_plain)) = receipt_hit {
                    let allowed = post_commit_leaves.contains(&sender_key)
                        && live.roster.values().any(|k| k == &sender_key)
                        && live.pending_commit.as_ref().map_or(true, |p| {
                            rec_ep == cur_epoch
                                || p.rollback_roster.values().any(|k| k == &sender_key)
                        });
                    let next_gen_res = if !allowed {
                        Err(RoomFailure::UnauthorisedDevice)
                    } else {
                        prev_gen
                            .checked_add(1)
                            .filter(|g| *g <= MAX_SAFE_INTEGER)
                            .ok_or(RoomFailure::Capacity)
                    };
                    let next_gen = match next_gen_res {
                        Ok(g) => g,
                        Err(err) => {
                            op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                            op.finish(live)?;
                            return Err(err);
                        }
                    };
                    live.generation = next_gen;
                    let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                    op.check_deferred_pre_cas(&live, false)?;
                    op.cas_room_state(
                        &own_key,
                        prev_gen,
                        next_gen,
                        cur_epoch,
                        kdr1.as_bytes(),
                        live.active_pending_send(),
                    )
                    .await?;
                    let out = Object::new();
                    set_prop(&out, "megolmEpoch", JsValue::from_f64(m_epoch as f64))?;
                    set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                    set_prop(&out, "senderPublicKey", output_bytes(&sender_key)?.into())?;
                    set_prop(&out, "plaintext", output_bytes(&cached_plain.0)?.into())?;
                    set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                    op.finish(live)?;
                    return Ok(out.into());
                }

                let room_scope = op.actor.binding.room.clone();
                let seed_bytes = ZeroizingKey(live.wrapping_seed.0);
                let live_roster_snap = live.roster.clone();
                let opened_res: Result<(u64, u64, ZeroizingVec, Option<u64>), RoomFailure> =
                    (|| {
                        if seq <= live.last_sequence {
                            return Err(RoomFailure::Replay);
                        }
                        if live.unacknowledged_receipts.len() >= MAX_UNACKNOWLEDGED_RECEIPTS {
                            return Err(RoomFailure::Capacity);
                        }
                        let next_gen = prev_gen
                            .checked_add(1)
                            .filter(|g| *g <= MAX_SAFE_INTEGER)
                            .ok_or(RoomFailure::Capacity)?;
                        let unpack_inner =
                            |raw: ZeroizingVec| -> Result<ZeroizingVec, RoomFailure> {
                                let header_len = MEGOLM_INNER_MSG_PREFIX.len() + 32;
                                if !raw.0.starts_with(MEGOLM_INNER_MSG_PREFIX)
                                    || raw.0.len() < header_len
                                {
                                    return Err(RoomFailure::Crypto);
                                }
                                let embedded = &raw.0[MEGOLM_INNER_MSG_PREFIX.len()..header_len];
                                if embedded != sender_key {
                                    return Err(RoomFailure::UnauthorisedDevice);
                                }
                                let body = &raw.0[header_len..];
                                if body.len() > MAX_USER_PLAINTEXT_BYTES {
                                    return Err(RoomFailure::InvalidInput);
                                }
                                Ok(ZeroizingVec(body.to_vec()))
                            };
                        let use_historical = match &live.pending_commit {
                            None => None,
                            Some(p) => match p.confirmed_sequence {
                                None => Some(None),
                                Some(cs) if seq < cs => Some(Some(cs)),
                                Some(cs) if seq == cs => return Err(RoomFailure::Conflict),
                                Some(_) => None,
                            },
                        };
                        if let Some(opt_cs) = use_historical {
                            let pending = live
                                .pending_commit
                                .as_mut()
                                .ok_or(RoomFailure::RestoreRequired)?;
                            let hist_auth: HashSet<Ed25519PublicKey> = pending
                                .rollback_roster
                                .iter()
                                .filter(|(id, pk)| {
                                    post_commit_leaves.contains(*pk)
                                        && live_roster_snap.get(*id) == Some(*pk)
                                })
                                .map(|(_, pk)| *pk)
                                .collect();
                            if !hist_auth.contains(&sender_key) {
                                return Err(RoomFailure::UnauthorisedDevice);
                            }
                            let keys = derive_room_keys(&room_scope, &seed_bytes.0)?;
                            let snap_idx = pending
                                .rollback_inbound_megolm
                                .iter()
                                .position(|s| s.sender_key == sender_key)
                                .ok_or(RoomFailure::UnauthorisedDevice)?;
                            let mut hist_rx = {
                                let s = &pending.rollback_inbound_megolm[snap_idx];
                                MegolmEpochReceiver::restore_pickle(
                                    room_scope.clone(),
                                    s.epoch,
                                    &s.pickle,
                                    s.seen_indices.clone(),
                                    s.session_ids.clone(),
                                    &keys.megolm_pickle_key.0,
                                )
                                .map_err(RoomFailure::from)?
                            };
                            let pkt = MegolmPacket {
                                scope: room_scope.clone(),
                                epoch: m_epoch,
                                session_id: sid.clone(),
                                ciphertext: ct,
                            };
                            let raw = ZeroizingVec(hist_rx.open(&pkt).map_err(RoomFailure::from)?);
                            let plain = unpack_inner(raw)?;
                            if !pending.is_removal {
                                if let Some(cur_rx) = live.inbound_megolm.get_mut(&sender_key) {
                                    if cur_rx.epoch() == m_epoch && cur_rx.session_id() == sid {
                                        let _ = cur_rx
                                            .open(&pkt)
                                            .map(ZeroizingVec)
                                            .map_err(RoomFailure::from)?;
                                    }
                                }
                            }
                            let (snap_ep, snap_pickle, snap_seen, snap_sids) = hist_rx
                                .seal_pickle(&keys.megolm_pickle_key.0)
                                .map_err(RoomFailure::from)?;
                            pending.rollback_inbound_megolm[snap_idx] = InboundPickleSnapshot {
                                sender_key,
                                epoch: snap_ep,
                                pickle: snap_pickle,
                                seen_indices: snap_seen,
                                session_ids: snap_sids,
                            };
                            let finalize_cs = opt_cs.filter(|&cs| seq.saturating_add(1) == cs);
                            Ok((next_gen, pending.previous_epoch, plain, finalize_cs))
                        } else {
                            let post_cs = live
                                .pending_commit
                                .as_ref()
                                .and_then(|p| p.confirmed_sequence);
                            live.session
                                .ensure_live_members()
                                .map_err(RoomFailure::from)?;
                            let active_members: HashSet<Ed25519PublicKey> = live
                                .session
                                .group_member_keys()
                                .map_err(RoomFailure::from)?
                                .into_iter()
                                .collect();
                            if !active_members.contains(&sender_key)
                                || !live.roster.values().any(|k| k == &sender_key)
                            {
                                return Err(RoomFailure::UnauthorisedDevice);
                            }
                            let keys = derive_room_keys(&room_scope, &seed_bytes.0)?;
                            let prev_snap = {
                                let rx = live
                                    .inbound_megolm
                                    .get(&sender_key)
                                    .ok_or(RoomFailure::UnauthorisedDevice)?;
                                rx.seal_pickle(&keys.megolm_pickle_key.0)
                                    .map_err(RoomFailure::from)?
                            };
                            let receiver = live
                                .inbound_megolm
                                .get_mut(&sender_key)
                                .ok_or(RoomFailure::UnauthorisedDevice)?;
                            let raw = ZeroizingVec(
                                receiver
                                    .open(&MegolmPacket {
                                        scope: room_scope.clone(),
                                        epoch: m_epoch,
                                        session_id: sid.clone(),
                                        ciphertext: ct,
                                    })
                                    .map_err(RoomFailure::from)?,
                            );
                            match unpack_inner(raw) {
                                Ok(plain) => Ok((next_gen, cur_epoch, plain, post_cs)),
                                Err(err) => {
                                    let restored = MegolmEpochReceiver::restore_pickle(
                                        room_scope,
                                        prev_snap.0,
                                        &prev_snap.1,
                                        prev_snap.2,
                                        prev_snap.3,
                                        &keys.megolm_pickle_key.0,
                                    )
                                    .map_err(RoomFailure::from)?;
                                    live.inbound_megolm.insert(sender_key, restored);
                                    Err(err)
                                }
                            }
                        }
                    })();
                let (next_gen, receipt_epoch, plain, finalize_cs) = match opened_res {
                    Ok(v) => v,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                live.last_sequence = seq;
                if let Some(cs) = finalize_cs {
                    live.finalize_confirmed_commit(cs);
                    if seq > live.last_sequence {
                        live.last_sequence = seq;
                    }
                }
                live.generation = next_gen;
                live.unacknowledged_receipts.push(DeliveryReceipt {
                    kind: ReceiptKind::MegolmMessage,
                    sequence: seq,
                    epoch: receipt_epoch,
                    sender_key,
                    digest,
                    megolm_epoch: m_epoch,
                    session_id: sid,
                    plaintext: ZeroizingVec(plain.0.clone()),
                });
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    cur_epoch,
                    kdr1.as_bytes(),
                    live.active_pending_send(),
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "megolmEpoch", JsValue::from_f64(m_epoch as f64))?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "senderPublicKey", output_bytes(&sender_key)?.into())?;
                set_prop(&out, "plaintext", output_bytes(&plain.0)?.into())?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = acknowledgeDelivery)]
    pub fn acknowledge_delivery(&self, sequence: JsValue) -> Result<Promise, JsValue> {
        let seq = parse_safe_u64(&sequence, 1).map_err(RoomFailure::js)?;
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let own_key = live.session.device_key();
                let prev_gen = live.generation;
                let cur_epoch = live.session.epoch();
                op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                if seq > live.last_sequence {
                    op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                    op.finish(live)?;
                    return Err(RoomFailure::InvalidInput);
                }
                let Some(pos) = live
                    .unacknowledged_receipts
                    .iter()
                    .position(|r| r.sequence == seq)
                else {
                    op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                    let out = Object::new();
                    set_prop(&out, "acknowledged", JsValue::FALSE)?;
                    set_prop(&out, "generation", JsValue::from_f64(prev_gen as f64))?;
                    set_prop(&out, "sealedRoom", JsValue::NULL)?;
                    op.finish(live)?;
                    return Ok(out.into());
                };
                let next_gen = match prev_gen
                    .checked_add(1)
                    .filter(|g| *g <= MAX_SAFE_INTEGER)
                    .ok_or(RoomFailure::Capacity)
                {
                    Ok(g) => g,
                    Err(err) => {
                        op.fence(Some(&own_key), Some(cur_epoch), prev_gen)?;
                        op.finish(live)?;
                        return Err(err);
                    }
                };
                live.unacknowledged_receipts.remove(pos);
                live.generation = next_gen;
                let kdr1 = live.seal_kdr1(&op.actor.binding, next_gen)?;
                op.check_deferred_pre_cas(&live, false)?;
                op.cas_room_state(
                    &own_key,
                    prev_gen,
                    next_gen,
                    cur_epoch,
                    kdr1.as_bytes(),
                    live.active_pending_send(),
                )
                .await?;
                let out = Object::new();
                set_prop(&out, "acknowledged", JsValue::TRUE)?;
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(&out, "sealedRoom", output_bytes(kdr1.as_bytes())?.into())?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = exportSecret)]
    pub fn export_secret(&self, domain: JsValue) -> Result<Uint8Array, JsValue> {
        let label = bounded_ascii(&domain, 1, 64).map_err(|_| RoomFailure::InvalidInput.js())?;
        let parsed = MlsExporterDomain::parse(&label).map_err(|e| RoomFailure::from(e).js())?;
        self.with_live(|live, _| {
            if live.has_unconfirmed_pending_commit() {
                return Err(RoomFailure::Conflict);
            }
            let secret = ZeroizingVec(
                live.session
                    .export_epoch_secret(parsed)
                    .map_err(RoomFailure::from)?,
            );
            output_bytes(&secret.0)
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = epoch)]
    pub fn epoch(&self) -> Result<f64, JsValue> {
        self.with_live(|live, _| Ok(live.session.epoch() as f64))
            .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = generation)]
    pub fn generation(&self) -> Result<f64, JsValue> {
        self.with_live(|live, _| Ok(live.generation as f64))
            .map_err(RoomFailure::js)
    }

    pub fn close(&self) {
        self.actor.abort_active_cas();
        self.actor.closed.set(true);
        self.actor.restore_required.set(true);
        if let Ok(mut slot) = self.actor.state.try_borrow_mut() {
            slot.take();
        }
        if let Ok(mut d) = self.actor.deferred_roster.try_borrow_mut() {
            d.take();
        }
        if let Ok(mut k) = self.actor.known_directory.try_borrow_mut() {
            k.clear();
        }
    }
}

impl BrowserConfidentialRoom {
    fn quarantine_busy(&self) {
        self.actor.abort_active_cas();
        self.actor
            .operation
            .set(self.actor.operation.get().saturating_add(1));
        self.actor.restore_required.set(true);
        if let Ok(mut d) = self.actor.deferred_roster.try_borrow_mut() {
            d.take();
        }
    }

    fn ingest_roster_sync(
        &self,
        roster: &BTreeMap<RelayId, Ed25519PublicKey>,
        apply_peer_prune_now: bool,
    ) -> Result<(), RoomFailure> {
        if self.actor.closed.get() {
            return Err(RoomFailure::Closed);
        }
        if self.actor.busy.get() {
            let known = self
                .actor
                .known_directory
                .try_borrow()
                .map_err(|_| RoomFailure::Busy)?;
            let own_id = &self.actor.binding.device_id;
            let conflict = !roster.contains_key(own_id)
                || known
                    .get(own_id)
                    .is_some_and(|own_pk| roster.get(own_id) != Some(own_pk))
                || known.iter().any(|(id, pk)| {
                    roster.get(id).is_some_and(|fpk| fpk != pk)
                        || roster.iter().any(|(fid, fpk)| fpk == pk && fid != id)
                });
            drop(known);
            if conflict {
                self.quarantine_busy();
                return Err(RoomFailure::UnauthorisedDevice);
            }
            let mut def = self
                .actor
                .deferred_roster
                .try_borrow_mut()
                .map_err(|_| RoomFailure::Busy)?;
            match def.as_mut() {
                None => *def = Some(roster.clone()),
                Some(prev) => {
                    let def_conflict = prev.iter().any(|(id, pk)| {
                        roster.get(id).is_some_and(|fpk| fpk != pk)
                            || roster.iter().any(|(fid, fpk)| fpk == pk && fid != id)
                    });
                    if def_conflict {
                        drop(def);
                        self.quarantine_busy();
                        return Err(RoomFailure::UnauthorisedDevice);
                    }
                    prev.retain(|id, pk| roster.get(id) == Some(pk));
                }
            }
            return Err(RoomFailure::Busy);
        }
        if self.actor.restore_required.get() {
            return Err(RoomFailure::RestoreRequired);
        }
        let mut slot = self
            .actor
            .state
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy)?;
        let Some(live) = slot.as_mut() else {
            return Err(RoomFailure::InvalidInput);
        };
        let own_key = live.session.device_key();
        let retained_res = (|| {
            let r =
                live.check_roster_and_retain(&self.actor.binding.device_id, &own_key, roster)?;
            if let Some(p) = &live.pending_commit {
                for map in [&p.rollback_roster, &p.rollback_leaf_directory] {
                    for (id, pk) in map {
                        if let Some(fpk) = roster.get(id) {
                            if fpk != pk {
                                return Err(RoomFailure::UnauthorisedDevice);
                            }
                        }
                        if roster.iter().any(|(fid, fpk)| fpk == pk && fid != id) {
                            return Err(RoomFailure::UnauthorisedDevice);
                        }
                    }
                }
            }
            Ok(r)
        })();
        match retained_res {
            Ok(retained) => {
                if apply_peer_prune_now {
                    live.apply_retained_revocations(retained);
                }
                Ok(())
            }
            Err(err) => {
                let _ = live.session.replace_authorised_roster(HashSet::new());
                slot.take();
                self.actor.restore_required.set(true);
                Err(err)
            }
        }
    }

    fn with_live<T>(
        &self,
        f: impl FnOnce(&mut LiveRoom, &RoomOp) -> Result<T, RoomFailure>,
    ) -> Result<T, RoomFailure> {
        let mut op = self.actor.begin(true)?;
        let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
        let key = live.session.device_key();
        let epoch = live.session.epoch();
        op.fence(Some(&key), Some(epoch), live.generation)?;
        match f(&mut live, &op) {
            Ok(out) => {
                op.fence(Some(&key), Some(epoch), live.generation)?;
                op.finish(live)?;
                Ok(out)
            }
            Err(err) => {
                op.fence(Some(&key), Some(epoch), live.generation)?;
                op.finish(live)?;
                Err(err)
            }
        }
    }
}

impl Drop for BrowserConfidentialRoom {
    fn drop(&mut self) {
        self.close();
    }
}

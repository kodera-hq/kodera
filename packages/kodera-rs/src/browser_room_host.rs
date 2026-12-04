//! Hardened JS boundary shared by the confidential device and room WASM actors:
//! primordial-pinned input capture, host CAS dispatch with per-operation abort
//! controllers, acknowledgement checks, and peer/roster snapshots.
//!
//! Every JS value is snapshotted through these helpers before any actor state
//! changes; staged secret views are wiped as soon as the host has copied them.
//!
//! Room host contract: `compareAndSwapInitialRoom` and `compareAndSwapRoom`
//! receive an `AbortSignal` as their last argument. A roster conflict, `close`
//! or a failed fence aborts it while the host still owns copies of the
//! checkpoint and the signed pending send. The host must hand that signal to its
//! durable store (`ConfidentialStateStore.compareAndSwap(changes, { signal })`),
//! which refuses the write or aborts the pending IndexedDB transaction, so the
//! previous generation and outbox survive. A transaction already committing
//! cannot be undone: the actor then quarantines without releasing any output,
//! and the host may publish a stored pending send only through
//! `pendingCommit()` after `restoreRoom` re-validates it against a fresh roster.
//! `pendingCommit()` refuses with `UnauthorisedDevice`, releasing nothing, while
//! any leaf of the staged epoch is outside the current authorised roster; the
//! host then calls `abortPendingCommit` with the outbox id. Every call that
//! returns publishable bytes (`createRoom` with peers, `addMembers`,
//! `removeMembers`, `rotateEpoch`, `pendingCommit`, `sealMessage`,
//! `sealMegolmSessionKey`, `sealMegolmMessage`, `exportSecret`) passes one
//! release gate after its last await and its last `checkCurrent` callback: a
//! revocation queued meanwhile rejects it with `UnauthorisedDevice` and withholds
//! the output, while its durable write stands. While a staged epoch change
//! carries a superseded parked commit, fresh reads reject with `Conflict`; the
//! host retries them after confirming or aborting that change.

use std::collections::{BTreeMap, HashSet};

use base64::{engine::general_purpose::STANDARD, Engine as _};
use js_sys::{Object, Promise, Reflect, Uint8Array};
use serde::Deserialize;
use wasm_bindgen::prelude::*;

use crate::browser_room_state::{
    validate_kwe1_identifier, RoomFailure, ZeroizingKey, ZeroizingSalt, ZeroizingVec,
    KWE1_PREFIX_BYTES, MAX_KEY_PACKAGE_BYTES, MAX_KRI1_KMS1_BYTES, MAX_MEMBERS, MAX_SAFE_INTEGER,
    MAX_WORKER_VAULT_BYTES,
};
use crate::{
    Ed25519PublicKey, MlsDeviceStore, MlsDeviceStoreError, MlsDeviceWrite, OrganisationId, RelayId,
    SealedMlsDeviceState, MAX_SEALED_MLS_DEVICE_BYTES,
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
    pub(super) fn capture(value: &JsValue, min: u32, max: u32) -> Result<Uint8Array, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrErase)]
    pub(super) fn erase(value: &Uint8Array) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrUuid)]
    pub(super) fn bounded_uuid(value: &JsValue) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrAscii)]
    pub(super) fn bounded_ascii(value: &JsValue, min: u32, max: u32) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrPublicBytes)]
    pub(super) fn public_bytes(bytes: &Uint8Array) -> Result<Uint8Array, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCheckDeviceHost)]
    pub(super) fn check_device_host(host: &JsValue) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCheckRoomHost)]
    pub(super) fn check_room_host(host: &JsValue) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCurrent)]
    pub(super) fn check_current(host: &JsValue, context: &str) -> Result<bool, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCasDevice)]
    pub(super) fn cas_device(
        host: &JsValue,
        metadata: &str,
        sealed: &Uint8Array,
    ) -> Result<Promise, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCasInitialRoom)]
    pub(super) fn cas_initial_room(
        op_key: &str,
        host: &JsValue,
        metadata: &str,
        sealed_device: &Uint8Array,
        sealed_room: &Uint8Array,
    ) -> Result<Promise, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrCasRoom)]
    pub(super) fn cas_room(
        op_key: &str,
        host: &JsValue,
        metadata: &str,
        sealed_room: &Uint8Array,
        pending_id: &JsValue,
        pending_body: &JsValue,
    ) -> Result<Promise, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrAbortCas)]
    pub(super) fn abort_cas(op_key: &str) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrVerifyAck)]
    pub(super) fn verify_ack(ack: &JsValue, expected_json: &str) -> Result<(), JsValue>;
    #[wasm_bindgen(catch, js_name = kdrParsePeers)]
    pub(super) fn parse_peers_json(value: &JsValue) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrParseRoster)]
    pub(super) fn parse_roster_json(value: &JsValue) -> Result<String, JsValue>;
    #[wasm_bindgen(catch, js_name = kdrParseUuidList)]
    pub(super) fn parse_uuid_list_json(
        value: &JsValue,
        min: u32,
        max: u32,
    ) -> Result<String, JsValue>;
}

impl RoomFailure {
    pub(super) fn js(self) -> JsValue {
        JsValue::from_str(self.as_str())
    }
}

pub(super) fn parse_uuid_str(value: &JsValue) -> Result<String, RoomFailure> {
    bounded_uuid(value).map_err(|_| RoomFailure::InvalidInput)
}

pub(super) fn parse_relay_id(value: &JsValue) -> Result<RelayId, RoomFailure> {
    RelayId::parse(&parse_uuid_str(value)?).map_err(RoomFailure::from)
}

pub(super) fn parse_org_id(value: &JsValue) -> Result<OrganisationId, RoomFailure> {
    OrganisationId::parse(&parse_uuid_str(value)?).map_err(|_| RoomFailure::InvalidInput)
}

pub(super) fn capture_public_bytes(
    value: &JsValue,
    min: u32,
    max: u32,
) -> Result<Vec<u8>, RoomFailure> {
    let copy = capture(value, min, max).map_err(|_| RoomFailure::InvalidInput)?;
    Ok(copy.to_vec())
}

pub(super) fn capture_secret_bytes(
    value: &JsValue,
    min: u32,
    max: u32,
) -> Result<ZeroizingVec, RoomFailure> {
    let copy = capture(value, min, max).map_err(|_| RoomFailure::InvalidInput)?;
    let vec = ZeroizingVec(copy.to_vec());
    erase(&copy).map_err(|_| RoomFailure::InvalidInput)?;
    Ok(vec)
}

pub(super) fn capture_secret_key32(value: &JsValue) -> Result<ZeroizingKey, RoomFailure> {
    let secret = capture_secret_bytes(value, 32, 32)?;
    let key: [u8; 32] = secret
        .0
        .as_slice()
        .try_into()
        .map_err(|_| RoomFailure::InvalidInput)?;
    Ok(ZeroizingKey(key))
}

pub(super) fn capture_optional_salt16(
    value: &JsValue,
) -> Result<Option<ZeroizingSalt>, RoomFailure> {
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

pub(super) fn parse_safe_u64(value: &JsValue, min: u64) -> Result<u64, RoomFailure> {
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

pub(super) fn output_bytes(bytes: &[u8]) -> Result<Uint8Array, RoomFailure> {
    let staging = Uint8Array::from(bytes);
    let isolated = public_bytes(&staging).map_err(|_| RoomFailure::Storage)?;
    let _ = erase(&staging);
    Ok(isolated)
}

pub(super) fn set_prop(target: &Object, key: &str, value: JsValue) -> Result<(), RoomFailure> {
    Reflect::set(target, &JsValue::from_str(key), &value).map_err(|_| RoomFailure::Storage)?;
    Ok(())
}

/// Unwraps either a raw `KDV1` `SealedMlsDeviceState` + explicit 32-byte `wrapping_seed`,
/// or a `KWE1` worker vault (`56`-byte prefix containing `[4..20]` non-nil UUID +
/// `[20..52]` wrapping seed + nested `KDV1`) when `wrapping_seed` is `null` or `undefined`.
pub(super) fn extract_device_vault_and_seed(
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

pub(super) fn extract_room_wrapping_seed(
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

pub(super) struct StagedDeviceWrite {
    pub(super) expected_device_gen: u64,
    pub(super) next_device_gen: u64,
    pub(super) sealed_device: Vec<u8>,
    pub(super) initial_room: Option<(u64, u64, u64, Vec<u8>)>,
}

pub(super) struct MemoryDeviceStore {
    pub(super) staged: Option<StagedDeviceWrite>,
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
pub(super) struct PeerInput {
    #[serde(rename = "deviceId")]
    device_id: String,
    #[serde(rename = "publicKeyBase64")]
    public_key_base64: String,
    #[serde(rename = "keyPackageBase64")]
    key_package_base64: String,
}

#[derive(Deserialize)]
pub(super) struct RosterInput {
    #[serde(rename = "deviceId")]
    device_id: String,
    #[serde(rename = "publicKeyBase64")]
    public_key_base64: String,
}

pub(super) struct ParsedPeer {
    pub(super) device_id: RelayId,
    pub(super) public_key: Ed25519PublicKey,
    pub(super) key_package: Vec<u8>,
}

pub(super) fn snapshot_peers(value: &JsValue) -> Result<Vec<ParsedPeer>, RoomFailure> {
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

pub(super) fn snapshot_roster_map(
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

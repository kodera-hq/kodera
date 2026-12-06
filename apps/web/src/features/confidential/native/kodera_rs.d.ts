/* tslint:disable */
/* eslint-disable */

/**
 * Worker-local admitted device handle for KeyPackage replenishment, room-relay
 * statement signing, `KVKB1` key-backup signing/capsule operations, and
 * cross-signing verification bundle publication.
 */
export class BrowserConfidentialDevice {
    free(): void;
    [Symbol.dispose](): void;
    admitDevice(public_key: any, expected_generation: any, sealed_or_kwe1: any, wrapping_seed: any): Promise<any>;
    close(): void;
    deviceId(): string;
    generation(): number;
    constructor(host: any, owner: any, organisation: any, membership: any, device_id: any);
    openDevice(public_key: any, expected_generation: any, sealed_or_kwe1: any, wrapping_seed: any): Promise<any>;
    openKvkb1Capsule(account_id: any, expected_epoch: any, secret_material: any, capsule: any): Uint8Array;
    prepareDiscardKeyBackup(): any;
    prepareKeyPackage(): Promise<any>;
    prepareVerificationBundle(revision: any, master_seed: any, self_signing_seed: any): any;
    publicKey(): Uint8Array;
    sealKvkb1Capsule(account_id: any, backup_epoch: any, kdf_kind: any, iterations: any, secret_material: any, salt: any, plaintext: any): Uint8Array;
    signClaimKeyPackage(room_id: any, target_device_id: any, epoch: any): Uint8Array;
    signCreateRoom(channel_id: any, algorithm: any): Uint8Array;
    signPublishKeyBackup(backup_epoch: any, capsule: any, expected_account_id: any): Uint8Array;
    signRetireRoomDevice(room_id: any, target_device_id: any, epoch: any): Uint8Array;
    signRevokeDevice(target_device_id: any): Uint8Array;
    signVerificationBundle(revision: any, master_key: any, self_signing_key: any, cross_signing_signature: any, device_signature: any): Uint8Array;
    validateKvkb1Capsule(account_id: any, expected_epoch: any, capsule: any): any;
}

/**
 * Worker-local confidential room actor supporting RFC 9420 MLS (`io.kodera.mls.v1`),
 * hybrid Vodozemac Megolm (`m.megolm.v1.aes-sha2`) room-key distribution & ratcheting,
 * `KRI1`/`KDR1` durable state persistence, pending-commit recovery/rollback, and
 * domain-separated epoch secret export.
 */
export class BrowserConfidentialRoom {
    free(): void;
    [Symbol.dispose](): void;
    abortPendingCommit(pending_commit_id: any, authorised_roster: any): Promise<any>;
    acknowledgeDelivery(sequence: any): Promise<any>;
    addMembers(claimed_peers: any, authorised_roster: any): Promise<any>;
    applyCommit(commit_bytes: any, sequence: any, authorised_roster: any): Promise<any>;
    close(): void;
    confirmPendingCommit(pending_commit_id: any, sequence: any): Promise<any>;
    createRoom(device_public_key: any, device_generation: any, sealed_device_or_kwe1: any, wrapping_seed: any, claimed_peers: any): Promise<any>;
    epoch(): number;
    exportSecret(domain: any): Uint8Array;
    generation(): number;
    joinRoom(device_public_key: any, device_generation: any, sealed_device_or_kwe1: any, wrapping_seed: any, welcome_envelope_id: any, welcome_sequence: any, expected_epoch: any, welcome_bytes: any, authorised_roster: any): Promise<any>;
    constructor(host: any, owner: any, organisation: any, membership: any, room_id: any, device_id: any);
    openMegolmMessage(sender_public_key: any, megolm_epoch: any, session_id: any, ciphertext: any, sequence: any): Promise<any>;
    openMegolmSessionKey(expected_sender_public_key: any, mls_envelope_epoch: any, key_ciphertext: any, sequence: any): Promise<any>;
    openMessage(sender_public_key: any, envelope_epoch: any, ciphertext: any, sequence: any): Promise<any>;
    pendingCommit(): any;
    removeMembers(removed_device_ids: any, authorised_roster: any): Promise<any>;
    restoreRoom(device_public_key: any, expected_epoch: any, expected_generation: any, sealed_room: any, wrapping_seed_or_kwe1: any, authorised_roster: any): Promise<any>;
    rotateEpoch(authorised_roster: any): Promise<any>;
    sealMegolmMessage(plaintext: any): Promise<any>;
    sealMegolmSessionKey(rotate_if_present: any): Promise<any>;
    sealMessage(plaintext: any): Promise<any>;
}

/**
 * An empty actor is not a usable crypto session. Only a successful persisted
 * create/open enables publicKey/registrationRequest. Keep this object inside
 * the trusted dedicated worker; it is not a Core admission capability.
 */
export class BrowserMlsDevice {
    free(): void;
    [Symbol.dispose](): void;
    /**
     * Close is synchronous and cannot be blocked by an exported async borrow.
     * A pending operation may still commit storage but cannot publish a result.
     */
    close(): void;
    /**
     * Explicit create consent is private-worker policy, not server admission.
     * The supplied wrapping seed never appears in an output or generic callback.
     */
    createDevice(identity: any, wrapping_seed: any, consent: any): Promise<any>;
    /**
     * Allocate an empty worker-local actor, not a usable session or signer.
     */
    constructor(host: any, owner: any, organisation: any, membership: any);
    /**
     * Restore exactly the authoritative current pre-admission record. A missing
     * or corrupt record is never interpreted as consent to generate a signer.
     */
    openDevice(public_key: any, expected_generation: any, sealed: any, wrapping_seed: any): Promise<any>;
    publicKey(): any;
    /**
     * Closed RegisterDevice proof only. No idempotency/transport/admission is
     * implemented here; any RPC correlation identifier stays outside Rust.
     */
    registrationRequest(): any;
}

export class BrowserMlsHttpDevice {
    free(): void;
    [Symbol.dispose](): void;
    attemptHttp(): Promise<any>;
    close(): void;
    createHttpDevice(identity: any, wrapping_seed: any, consent: any): Promise<any>;
    /**
     * Private worker construction only; the production facade exposes no host injection.
     */
    constructor(host: any, owner: any, organisation: any, membership: any);
    openHttpDevice(public_key: any, native_generation: any, host_generation: any, sealed: any, manifest: any, wrapping_seed: any): Promise<any>;
    preparePublication(operation_id: any): Promise<any>;
    prepareRegistration(record_id: any, operation_id: any): Promise<any>;
    publicKey(): any;
}

export type InitInput = RequestInfo | URL | Response | BufferSource | WebAssembly.Module;

export interface InitOutput {
    readonly memory: WebAssembly.Memory;
    readonly __wbg_browserconfidentialdevice_free: (a: number, b: number) => void;
    readonly __wbg_browserconfidentialroom_free: (a: number, b: number) => void;
    readonly __wbg_browsermlsdevice_free: (a: number, b: number) => void;
    readonly __wbg_browsermlshttpdevice_free: (a: number, b: number) => void;
    readonly browserconfidentialdevice_admitDevice: (a: number, b: any, c: any, d: any, e: any) => [number, number, number];
    readonly browserconfidentialdevice_close: (a: number) => void;
    readonly browserconfidentialdevice_deviceId: (a: number) => [number, number, number, number];
    readonly browserconfidentialdevice_generation: (a: number) => [number, number, number];
    readonly browserconfidentialdevice_new: (a: any, b: any, c: any, d: any, e: any) => [number, number, number];
    readonly browserconfidentialdevice_openDevice: (a: number, b: any, c: any, d: any, e: any) => [number, number, number];
    readonly browserconfidentialdevice_openKvkb1Capsule: (a: number, b: any, c: any, d: any, e: any) => [number, number, number];
    readonly browserconfidentialdevice_prepareDiscardKeyBackup: (a: number) => [number, number, number];
    readonly browserconfidentialdevice_prepareKeyPackage: (a: number) => [number, number, number];
    readonly browserconfidentialdevice_prepareVerificationBundle: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browserconfidentialdevice_publicKey: (a: number) => [number, number, number];
    readonly browserconfidentialdevice_sealKvkb1Capsule: (a: number, b: any, c: any, d: any, e: any, f: any, g: any, h: any) => [number, number, number];
    readonly browserconfidentialdevice_signClaimKeyPackage: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browserconfidentialdevice_signCreateRoom: (a: number, b: any, c: any) => [number, number, number];
    readonly browserconfidentialdevice_signPublishKeyBackup: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browserconfidentialdevice_signRetireRoomDevice: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browserconfidentialdevice_signRevokeDevice: (a: number, b: any) => [number, number, number];
    readonly browserconfidentialdevice_signVerificationBundle: (a: number, b: any, c: any, d: any, e: any, f: any) => [number, number, number];
    readonly browserconfidentialdevice_validateKvkb1Capsule: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browserconfidentialroom_abortPendingCommit: (a: number, b: any, c: any) => [number, number, number];
    readonly browserconfidentialroom_acknowledgeDelivery: (a: number, b: any) => [number, number, number];
    readonly browserconfidentialroom_addMembers: (a: number, b: any, c: any) => [number, number, number];
    readonly browserconfidentialroom_applyCommit: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browserconfidentialroom_close: (a: number) => void;
    readonly browserconfidentialroom_confirmPendingCommit: (a: number, b: any, c: any) => [number, number, number];
    readonly browserconfidentialroom_createRoom: (a: number, b: any, c: any, d: any, e: any, f: any) => [number, number, number];
    readonly browserconfidentialroom_epoch: (a: number) => [number, number, number];
    readonly browserconfidentialroom_exportSecret: (a: number, b: any) => [number, number, number];
    readonly browserconfidentialroom_generation: (a: number) => [number, number, number];
    readonly browserconfidentialroom_joinRoom: (a: number, b: any, c: any, d: any, e: any, f: any, g: any, h: any, i: any, j: any) => [number, number, number];
    readonly browserconfidentialroom_new: (a: any, b: any, c: any, d: any, e: any, f: any) => [number, number, number];
    readonly browserconfidentialroom_openMegolmMessage: (a: number, b: any, c: any, d: any, e: any, f: any) => [number, number, number];
    readonly browserconfidentialroom_openMegolmSessionKey: (a: number, b: any, c: any, d: any, e: any) => [number, number, number];
    readonly browserconfidentialroom_openMessage: (a: number, b: any, c: any, d: any, e: any) => [number, number, number];
    readonly browserconfidentialroom_pendingCommit: (a: number) => [number, number, number];
    readonly browserconfidentialroom_removeMembers: (a: number, b: any, c: any) => [number, number, number];
    readonly browserconfidentialroom_restoreRoom: (a: number, b: any, c: any, d: any, e: any, f: any, g: any) => [number, number, number];
    readonly browserconfidentialroom_rotateEpoch: (a: number, b: any) => [number, number, number];
    readonly browserconfidentialroom_sealMegolmMessage: (a: number, b: any) => [number, number, number];
    readonly browserconfidentialroom_sealMegolmSessionKey: (a: number, b: any) => [number, number, number];
    readonly browserconfidentialroom_sealMessage: (a: number, b: any) => [number, number, number];
    readonly browsermlsdevice_close: (a: number) => void;
    readonly browsermlsdevice_createDevice: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browsermlsdevice_new: (a: any, b: any, c: any, d: any) => [number, number, number];
    readonly browsermlsdevice_openDevice: (a: number, b: any, c: any, d: any, e: any) => [number, number, number];
    readonly browsermlsdevice_publicKey: (a: number) => [number, number, number];
    readonly browsermlsdevice_registrationRequest: (a: number) => [number, number, number];
    readonly browsermlshttpdevice_attemptHttp: (a: number) => [number, number, number];
    readonly browsermlshttpdevice_close: (a: number) => void;
    readonly browsermlshttpdevice_createHttpDevice: (a: number, b: any, c: any, d: any) => [number, number, number];
    readonly browsermlshttpdevice_new: (a: any, b: any, c: any, d: any) => [number, number, number];
    readonly browsermlshttpdevice_openHttpDevice: (a: number, b: any, c: any, d: any, e: any, f: any, g: any) => [number, number, number];
    readonly browsermlshttpdevice_preparePublication: (a: number, b: any) => [number, number, number];
    readonly browsermlshttpdevice_prepareRegistration: (a: number, b: any, c: any) => [number, number, number];
    readonly browsermlshttpdevice_publicKey: (a: number) => [number, number, number];
    readonly wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined_______true_: (a: number, b: number, c: any, d: any) => void;
    readonly wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___wasm_bindgen_236d1d1e5881a767___JsValue__core_d941ad8722425d2e___result__Result_____wasm_bindgen_236d1d1e5881a767___JsError___true_: (a: number, b: number, c: any) => [number, number];
    readonly __wbindgen_malloc: (a: number, b: number) => number;
    readonly __wbindgen_realloc: (a: number, b: number, c: number, d: number) => number;
    readonly __wbindgen_free: (a: number, b: number, c: number) => void;
    readonly __wbindgen_exn_store: (a: number) => void;
    readonly __externref_table_alloc: () => number;
    readonly __wbindgen_externrefs: WebAssembly.Table;
    readonly __wbindgen_destroy_closure: (a: number, b: number) => void;
    readonly __externref_table_dealloc: (a: number) => void;
    readonly __wbindgen_start: () => void;
}

export type SyncInitInput = BufferSource | WebAssembly.Module;

/**
 * Instantiates the given `module`, which can either be bytes or
 * a precompiled `WebAssembly.Module`.
 *
 * @param {{ module: SyncInitInput }} module - Passing `SyncInitInput` directly is deprecated.
 *
 * @returns {InitOutput}
 */
export function initSync(module: { module: SyncInitInput } | SyncInitInput): InitOutput;

/**
 * If `module_or_path` is {RequestInfo} or {URL}, makes a request and
 * for everything else, calls `WebAssembly.instantiate` directly.
 *
 * @param {{ module_or_path: InitInput | Promise<InitInput> }} module_or_path - Passing `InitInput` directly is deprecated.
 *
 * @returns {Promise<InitOutput>}
 */
export default function __wbg_init (module_or_path?: { module_or_path: InitInput | Promise<InitInput> } | InitInput | Promise<InitInput>): Promise<InitOutput>;

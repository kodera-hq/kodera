/* @ts-self-types="./kodera_rs.d.ts" */
import { kdwAttemptInfo, kdwCapture, kdwCasV2, kdwCas, kdwClock, kdwCurrent, kdwErase, kdwOutcome, kdwPrepareAttempt, kdwPublicBytes, kdwSendAttempt, kdwUuid } from './snippets/kodera-rs-023c63906915e094/inline0.js';
import { kdrAbortCas, kdrAscii, kdrCapture, kdrCasDevice, kdrCasInitialRoom, kdrCasRoom, kdrCheckDeviceHost, kdrCheckRoomHost, kdrCurrent, kdrErase, kdrParsePeers, kdrParseRoster, kdrParseUuidList, kdrPublicBytes, kdrUuid, kdrVerifyAck } from './snippets/kodera-rs-023c63906915e094/inline1.js';


/**
 * Worker-local admitted device handle for KeyPackage replenishment, room-relay
 * statement signing, `KVKB1` key-backup signing/capsule operations, and
 * cross-signing verification bundle publication.
 */
export class BrowserConfidentialDevice {
    __destroy_into_raw() {
        const ptr = this.__wbg_ptr;
        this.__wbg_ptr = 0;
        BrowserConfidentialDeviceFinalization.unregister(this);
        return ptr;
    }
    free() {
        const ptr = this.__destroy_into_raw();
        wasm.__wbg_browserconfidentialdevice_free(ptr, 0);
    }
    /**
     * @param {any} public_key
     * @param {any} expected_generation
     * @param {any} sealed_or_kwe1
     * @param {any} wrapping_seed
     * @returns {Promise<any>}
     */
    admitDevice(public_key, expected_generation, sealed_or_kwe1, wrapping_seed) {
        const ret = wasm.browserconfidentialdevice_admitDevice(this.__wbg_ptr, public_key, expected_generation, sealed_or_kwe1, wrapping_seed);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    close() {
        wasm.browserconfidentialdevice_close(this.__wbg_ptr);
    }
    /**
     * @returns {string}
     */
    deviceId() {
        let deferred2_0;
        let deferred2_1;
        try {
            const ret = wasm.browserconfidentialdevice_deviceId(this.__wbg_ptr);
            var ptr1 = ret[0];
            var len1 = ret[1];
            if (ret[3]) {
                ptr1 = 0; len1 = 0;
                throw takeFromExternrefTable0(ret[2]);
            }
            deferred2_0 = ptr1;
            deferred2_1 = len1;
            return getStringFromWasm0(ptr1, len1);
        } finally {
            wasm.__wbindgen_free(deferred2_0, deferred2_1, 1);
        }
    }
    /**
     * @returns {number}
     */
    generation() {
        const ret = wasm.browserconfidentialdevice_generation(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return ret[0];
    }
    /**
     * @param {any} host
     * @param {any} owner
     * @param {any} organisation
     * @param {any} membership
     * @param {any} device_id
     */
    constructor(host, owner, organisation, membership, device_id) {
        const ret = wasm.browserconfidentialdevice_new(host, owner, organisation, membership, device_id);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        this.__wbg_ptr = ret[0];
        BrowserConfidentialDeviceFinalization.register(this, this.__wbg_ptr, this);
        return this;
    }
    /**
     * @param {any} public_key
     * @param {any} expected_generation
     * @param {any} sealed_or_kwe1
     * @param {any} wrapping_seed
     * @returns {Promise<any>}
     */
    openDevice(public_key, expected_generation, sealed_or_kwe1, wrapping_seed) {
        const ret = wasm.browserconfidentialdevice_openDevice(this.__wbg_ptr, public_key, expected_generation, sealed_or_kwe1, wrapping_seed);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} account_id
     * @param {any} expected_epoch
     * @param {any} secret_material
     * @param {any} capsule
     * @returns {Uint8Array}
     */
    openKvkb1Capsule(account_id, expected_epoch, secret_material, capsule) {
        const ret = wasm.browserconfidentialdevice_openKvkb1Capsule(this.__wbg_ptr, account_id, expected_epoch, secret_material, capsule);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {any}
     */
    prepareDiscardKeyBackup() {
        const ret = wasm.browserconfidentialdevice_prepareDiscardKeyBackup(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {Promise<any>}
     */
    prepareKeyPackage() {
        const ret = wasm.browserconfidentialdevice_prepareKeyPackage(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} revision
     * @param {any} master_seed
     * @param {any} self_signing_seed
     * @returns {any}
     */
    prepareVerificationBundle(revision, master_seed, self_signing_seed) {
        const ret = wasm.browserconfidentialdevice_prepareVerificationBundle(this.__wbg_ptr, revision, master_seed, self_signing_seed);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {Uint8Array}
     */
    publicKey() {
        const ret = wasm.browserconfidentialdevice_publicKey(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} account_id
     * @param {any} backup_epoch
     * @param {any} kdf_kind
     * @param {any} iterations
     * @param {any} secret_material
     * @param {any} salt
     * @param {any} plaintext
     * @returns {Uint8Array}
     */
    sealKvkb1Capsule(account_id, backup_epoch, kdf_kind, iterations, secret_material, salt, plaintext) {
        const ret = wasm.browserconfidentialdevice_sealKvkb1Capsule(this.__wbg_ptr, account_id, backup_epoch, kdf_kind, iterations, secret_material, salt, plaintext);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} room_id
     * @param {any} target_device_id
     * @param {any} epoch
     * @returns {Uint8Array}
     */
    signClaimKeyPackage(room_id, target_device_id, epoch) {
        const ret = wasm.browserconfidentialdevice_signClaimKeyPackage(this.__wbg_ptr, room_id, target_device_id, epoch);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} channel_id
     * @param {any} algorithm
     * @returns {Uint8Array}
     */
    signCreateRoom(channel_id, algorithm) {
        const ret = wasm.browserconfidentialdevice_signCreateRoom(this.__wbg_ptr, channel_id, algorithm);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} backup_epoch
     * @param {any} capsule
     * @param {any} expected_account_id
     * @returns {Uint8Array}
     */
    signPublishKeyBackup(backup_epoch, capsule, expected_account_id) {
        const ret = wasm.browserconfidentialdevice_signPublishKeyBackup(this.__wbg_ptr, backup_epoch, capsule, expected_account_id);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} room_id
     * @param {any} target_device_id
     * @param {any} epoch
     * @returns {Uint8Array}
     */
    signRetireRoomDevice(room_id, target_device_id, epoch) {
        const ret = wasm.browserconfidentialdevice_signRetireRoomDevice(this.__wbg_ptr, room_id, target_device_id, epoch);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} target_device_id
     * @returns {Uint8Array}
     */
    signRevokeDevice(target_device_id) {
        const ret = wasm.browserconfidentialdevice_signRevokeDevice(this.__wbg_ptr, target_device_id);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} revision
     * @param {any} master_key
     * @param {any} self_signing_key
     * @param {any} cross_signing_signature
     * @param {any} device_signature
     * @returns {Uint8Array}
     */
    signVerificationBundle(revision, master_key, self_signing_key, cross_signing_signature, device_signature) {
        const ret = wasm.browserconfidentialdevice_signVerificationBundle(this.__wbg_ptr, revision, master_key, self_signing_key, cross_signing_signature, device_signature);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} account_id
     * @param {any} expected_epoch
     * @param {any} capsule
     * @returns {any}
     */
    validateKvkb1Capsule(account_id, expected_epoch, capsule) {
        const ret = wasm.browserconfidentialdevice_validateKvkb1Capsule(this.__wbg_ptr, account_id, expected_epoch, capsule);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
}
if (Symbol.dispose) BrowserConfidentialDevice.prototype[Symbol.dispose] = BrowserConfidentialDevice.prototype.free;

/**
 * Worker-local confidential room actor supporting RFC 9420 MLS (`io.kodera.mls.v1`),
 * hybrid Vodozemac Megolm (`m.megolm.v1.aes-sha2`) room-key distribution & ratcheting,
 * `KRI1`/`KDR1` durable state persistence, pending-commit recovery/rollback, and
 * domain-separated epoch secret export.
 */
export class BrowserConfidentialRoom {
    __destroy_into_raw() {
        const ptr = this.__wbg_ptr;
        this.__wbg_ptr = 0;
        BrowserConfidentialRoomFinalization.unregister(this);
        return ptr;
    }
    free() {
        const ptr = this.__destroy_into_raw();
        wasm.__wbg_browserconfidentialroom_free(ptr, 0);
    }
    /**
     * @param {any} pending_commit_id
     * @param {any} authorised_roster
     * @returns {Promise<any>}
     */
    abortPendingCommit(pending_commit_id, authorised_roster) {
        const ret = wasm.browserconfidentialroom_abortPendingCommit(this.__wbg_ptr, pending_commit_id, authorised_roster);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} sequence
     * @returns {Promise<any>}
     */
    acknowledgeDelivery(sequence) {
        const ret = wasm.browserconfidentialroom_acknowledgeDelivery(this.__wbg_ptr, sequence);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} claimed_peers
     * @param {any} authorised_roster
     * @returns {Promise<any>}
     */
    addMembers(claimed_peers, authorised_roster) {
        const ret = wasm.browserconfidentialroom_addMembers(this.__wbg_ptr, claimed_peers, authorised_roster);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} commit_bytes
     * @param {any} sequence
     * @param {any} authorised_roster
     * @returns {Promise<any>}
     */
    applyCommit(commit_bytes, sequence, authorised_roster) {
        const ret = wasm.browserconfidentialroom_applyCommit(this.__wbg_ptr, commit_bytes, sequence, authorised_roster);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    close() {
        wasm.browserconfidentialroom_close(this.__wbg_ptr);
    }
    /**
     * @param {any} pending_commit_id
     * @param {any} sequence
     * @returns {Promise<any>}
     */
    confirmPendingCommit(pending_commit_id, sequence) {
        const ret = wasm.browserconfidentialroom_confirmPendingCommit(this.__wbg_ptr, pending_commit_id, sequence);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} device_public_key
     * @param {any} device_generation
     * @param {any} sealed_device_or_kwe1
     * @param {any} wrapping_seed
     * @param {any} claimed_peers
     * @returns {Promise<any>}
     */
    createRoom(device_public_key, device_generation, sealed_device_or_kwe1, wrapping_seed, claimed_peers) {
        const ret = wasm.browserconfidentialroom_createRoom(this.__wbg_ptr, device_public_key, device_generation, sealed_device_or_kwe1, wrapping_seed, claimed_peers);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {number}
     */
    epoch() {
        const ret = wasm.browserconfidentialroom_epoch(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return ret[0];
    }
    /**
     * @param {any} domain
     * @returns {Uint8Array}
     */
    exportSecret(domain) {
        const ret = wasm.browserconfidentialroom_exportSecret(this.__wbg_ptr, domain);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {number}
     */
    generation() {
        const ret = wasm.browserconfidentialroom_generation(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return ret[0];
    }
    /**
     * @param {any} device_public_key
     * @param {any} device_generation
     * @param {any} sealed_device_or_kwe1
     * @param {any} wrapping_seed
     * @param {any} welcome_envelope_id
     * @param {any} welcome_sequence
     * @param {any} expected_epoch
     * @param {any} welcome_bytes
     * @param {any} authorised_roster
     * @returns {Promise<any>}
     */
    joinRoom(device_public_key, device_generation, sealed_device_or_kwe1, wrapping_seed, welcome_envelope_id, welcome_sequence, expected_epoch, welcome_bytes, authorised_roster) {
        const ret = wasm.browserconfidentialroom_joinRoom(this.__wbg_ptr, device_public_key, device_generation, sealed_device_or_kwe1, wrapping_seed, welcome_envelope_id, welcome_sequence, expected_epoch, welcome_bytes, authorised_roster);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} host
     * @param {any} owner
     * @param {any} organisation
     * @param {any} membership
     * @param {any} room_id
     * @param {any} device_id
     */
    constructor(host, owner, organisation, membership, room_id, device_id) {
        const ret = wasm.browserconfidentialroom_new(host, owner, organisation, membership, room_id, device_id);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        this.__wbg_ptr = ret[0];
        BrowserConfidentialRoomFinalization.register(this, this.__wbg_ptr, this);
        return this;
    }
    /**
     * @param {any} sender_public_key
     * @param {any} megolm_epoch
     * @param {any} session_id
     * @param {any} ciphertext
     * @param {any} sequence
     * @returns {Promise<any>}
     */
    openMegolmMessage(sender_public_key, megolm_epoch, session_id, ciphertext, sequence) {
        const ret = wasm.browserconfidentialroom_openMegolmMessage(this.__wbg_ptr, sender_public_key, megolm_epoch, session_id, ciphertext, sequence);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} expected_sender_public_key
     * @param {any} mls_envelope_epoch
     * @param {any} key_ciphertext
     * @param {any} sequence
     * @returns {Promise<any>}
     */
    openMegolmSessionKey(expected_sender_public_key, mls_envelope_epoch, key_ciphertext, sequence) {
        const ret = wasm.browserconfidentialroom_openMegolmSessionKey(this.__wbg_ptr, expected_sender_public_key, mls_envelope_epoch, key_ciphertext, sequence);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} sender_public_key
     * @param {any} envelope_epoch
     * @param {any} ciphertext
     * @param {any} sequence
     * @returns {Promise<any>}
     */
    openMessage(sender_public_key, envelope_epoch, ciphertext, sequence) {
        const ret = wasm.browserconfidentialroom_openMessage(this.__wbg_ptr, sender_public_key, envelope_epoch, ciphertext, sequence);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {any}
     */
    pendingCommit() {
        const ret = wasm.browserconfidentialroom_pendingCommit(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} removed_device_ids
     * @param {any} authorised_roster
     * @returns {Promise<any>}
     */
    removeMembers(removed_device_ids, authorised_roster) {
        const ret = wasm.browserconfidentialroom_removeMembers(this.__wbg_ptr, removed_device_ids, authorised_roster);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} device_public_key
     * @param {any} expected_epoch
     * @param {any} expected_generation
     * @param {any} sealed_room
     * @param {any} wrapping_seed_or_kwe1
     * @param {any} authorised_roster
     * @returns {Promise<any>}
     */
    restoreRoom(device_public_key, expected_epoch, expected_generation, sealed_room, wrapping_seed_or_kwe1, authorised_roster) {
        const ret = wasm.browserconfidentialroom_restoreRoom(this.__wbg_ptr, device_public_key, expected_epoch, expected_generation, sealed_room, wrapping_seed_or_kwe1, authorised_roster);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} authorised_roster
     * @returns {Promise<any>}
     */
    rotateEpoch(authorised_roster) {
        const ret = wasm.browserconfidentialroom_rotateEpoch(this.__wbg_ptr, authorised_roster);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} plaintext
     * @returns {Promise<any>}
     */
    sealMegolmMessage(plaintext) {
        const ret = wasm.browserconfidentialroom_sealMegolmMessage(this.__wbg_ptr, plaintext);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} rotate_if_present
     * @returns {Promise<any>}
     */
    sealMegolmSessionKey(rotate_if_present) {
        const ret = wasm.browserconfidentialroom_sealMegolmSessionKey(this.__wbg_ptr, rotate_if_present);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} plaintext
     * @returns {Promise<any>}
     */
    sealMessage(plaintext) {
        const ret = wasm.browserconfidentialroom_sealMessage(this.__wbg_ptr, plaintext);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
}
if (Symbol.dispose) BrowserConfidentialRoom.prototype[Symbol.dispose] = BrowserConfidentialRoom.prototype.free;

/**
 * An empty actor is not a usable crypto session. Only a successful persisted
 * create/open enables publicKey/registrationRequest. Keep this object inside
 * the trusted dedicated worker; it is not a Core admission capability.
 */
export class BrowserMlsDevice {
    __destroy_into_raw() {
        const ptr = this.__wbg_ptr;
        this.__wbg_ptr = 0;
        BrowserMlsDeviceFinalization.unregister(this);
        return ptr;
    }
    free() {
        const ptr = this.__destroy_into_raw();
        wasm.__wbg_browsermlsdevice_free(ptr, 0);
    }
    /**
     * Close is synchronous and cannot be blocked by an exported async borrow.
     * A pending operation may still commit storage but cannot publish a result.
     */
    close() {
        wasm.browsermlsdevice_close(this.__wbg_ptr);
    }
    /**
     * Explicit create consent is private-worker policy, not server admission.
     * The supplied wrapping seed never appears in an output or generic callback.
     * @param {any} identity
     * @param {any} wrapping_seed
     * @param {any} consent
     * @returns {Promise<any>}
     */
    createDevice(identity, wrapping_seed, consent) {
        const ret = wasm.browsermlsdevice_createDevice(this.__wbg_ptr, identity, wrapping_seed, consent);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * Allocate an empty worker-local actor, not a usable session or signer.
     * @param {any} host
     * @param {any} owner
     * @param {any} organisation
     * @param {any} membership
     */
    constructor(host, owner, organisation, membership) {
        const ret = wasm.browsermlsdevice_new(host, owner, organisation, membership);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        this.__wbg_ptr = ret[0];
        BrowserMlsDeviceFinalization.register(this, this.__wbg_ptr, this);
        return this;
    }
    /**
     * Restore exactly the authoritative current pre-admission record. A missing
     * or corrupt record is never interpreted as consent to generate a signer.
     * @param {any} public_key
     * @param {any} expected_generation
     * @param {any} sealed
     * @param {any} wrapping_seed
     * @returns {Promise<any>}
     */
    openDevice(public_key, expected_generation, sealed, wrapping_seed) {
        const ret = wasm.browsermlsdevice_openDevice(this.__wbg_ptr, public_key, expected_generation, sealed, wrapping_seed);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {any}
     */
    publicKey() {
        const ret = wasm.browsermlsdevice_publicKey(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * Closed RegisterDevice proof only. No idempotency/transport/admission is
     * implemented here; any RPC correlation identifier stays outside Rust.
     * @returns {any}
     */
    registrationRequest() {
        const ret = wasm.browsermlsdevice_registrationRequest(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
}
if (Symbol.dispose) BrowserMlsDevice.prototype[Symbol.dispose] = BrowserMlsDevice.prototype.free;

export class BrowserMlsHttpDevice {
    __destroy_into_raw() {
        const ptr = this.__wbg_ptr;
        this.__wbg_ptr = 0;
        BrowserMlsHttpDeviceFinalization.unregister(this);
        return ptr;
    }
    free() {
        const ptr = this.__destroy_into_raw();
        wasm.__wbg_browsermlshttpdevice_free(ptr, 0);
    }
    /**
     * @returns {Promise<any>}
     */
    attemptHttp() {
        const ret = wasm.browsermlshttpdevice_attemptHttp(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    close() {
        wasm.browsermlshttpdevice_close(this.__wbg_ptr);
    }
    /**
     * @param {any} identity
     * @param {any} wrapping_seed
     * @param {any} consent
     * @returns {Promise<any>}
     */
    createHttpDevice(identity, wrapping_seed, consent) {
        const ret = wasm.browsermlshttpdevice_createHttpDevice(this.__wbg_ptr, identity, wrapping_seed, consent);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * Private worker construction only; the production facade exposes no host injection.
     * @param {any} host
     * @param {any} owner
     * @param {any} organisation
     * @param {any} membership
     */
    constructor(host, owner, organisation, membership) {
        const ret = wasm.browsermlshttpdevice_new(host, owner, organisation, membership);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        this.__wbg_ptr = ret[0];
        BrowserMlsHttpDeviceFinalization.register(this, this.__wbg_ptr, this);
        return this;
    }
    /**
     * @param {any} public_key
     * @param {any} native_generation
     * @param {any} host_generation
     * @param {any} sealed
     * @param {any} manifest
     * @param {any} wrapping_seed
     * @returns {Promise<any>}
     */
    openHttpDevice(public_key, native_generation, host_generation, sealed, manifest, wrapping_seed) {
        const ret = wasm.browsermlshttpdevice_openHttpDevice(this.__wbg_ptr, public_key, native_generation, host_generation, sealed, manifest, wrapping_seed);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} operation_id
     * @returns {Promise<any>}
     */
    preparePublication(operation_id) {
        const ret = wasm.browsermlshttpdevice_preparePublication(this.__wbg_ptr, operation_id);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @param {any} record_id
     * @param {any} operation_id
     * @returns {Promise<any>}
     */
    prepareRegistration(record_id, operation_id) {
        const ret = wasm.browsermlshttpdevice_prepareRegistration(this.__wbg_ptr, record_id, operation_id);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
    /**
     * @returns {any}
     */
    publicKey() {
        const ret = wasm.browsermlshttpdevice_publicKey(this.__wbg_ptr);
        if (ret[2]) {
            throw takeFromExternrefTable0(ret[1]);
        }
        return takeFromExternrefTable0(ret[0]);
    }
}
if (Symbol.dispose) BrowserMlsHttpDevice.prototype[Symbol.dispose] = BrowserMlsHttpDevice.prototype.free;
function __wbg_get_imports() {
    const import0 = {
        __proto__: null,
        __wbg___wbindgen_boolean_get_4f1baf9a00be3c74: function(arg0) {
            const v = arg0;
            const ret = typeof(v) === 'boolean' ? v : undefined;
            return isLikeNone(ret) ? 0xFFFFFF : ret ? 1 : 0;
        },
        __wbg___wbindgen_is_function_741ff2bb612836f5: function(arg0) {
            const ret = typeof(arg0) === 'function';
            return ret;
        },
        __wbg___wbindgen_is_null_c22311b1cc228e3a: function(arg0) {
            const ret = arg0 === null;
            return ret;
        },
        __wbg___wbindgen_is_undefined_be5b34249ff1fc15: function(arg0) {
            const ret = arg0 === undefined;
            return ret;
        },
        __wbg___wbindgen_number_get_934b640d0889af78: function(arg0, arg1) {
            const obj = arg1;
            const ret = typeof(obj) === 'number' ? obj : undefined;
            getDataViewMemory0().setFloat64((arg0 >>> 0) + 8 * 1, isLikeNone(ret) ? 0 : ret, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, !isLikeNone(ret), true);
        },
        __wbg___wbindgen_string_get_7ce8eee7fd327545: function(arg0, arg1) {
            const obj = arg1;
            const ret = typeof(obj) === 'string' ? obj : undefined;
            var ptr1 = isLikeNone(ret) ? 0 : passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            var len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        },
        __wbg___wbindgen_throw_4c88d8bf264fd984: function(arg0, arg1) {
            throw new Error(getStringFromWasm0(arg0, arg1));
        },
        __wbg__wbg_cb_unref_09736879a3f67559: function(arg0) {
            arg0._wbg_cb_unref();
        },
        __wbg_call_a410eb4b59ed5965: function() { return handleError(function (arg0, arg1, arg2) {
            const ret = arg0.call(arg1, arg2);
            return ret;
        }, arguments); },
        __wbg_getRandomValues_8b6f1f663e6f188d: function() { return handleError(function (arg0, arg1) {
            globalThis.crypto.getRandomValues(getArrayU8FromWasm0(arg0, arg1));
        }, arguments); },
        __wbg_kdrAbortCas_e28121b41237a9c5: function() { return handleError(function (arg0, arg1) {
            kdrAbortCas(getStringFromWasm0(arg0, arg1));
        }, arguments); },
        __wbg_kdrAscii_70bf410ee4a72dd5: function() { return handleError(function (arg0, arg1, arg2, arg3) {
            const ret = kdrAscii(arg1, arg2 >>> 0, arg3 >>> 0);
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdrCapture_c1708ce2b3177c73: function() { return handleError(function (arg0, arg1, arg2) {
            const ret = kdrCapture(arg0, arg1 >>> 0, arg2 >>> 0);
            return ret;
        }, arguments); },
        __wbg_kdrCasDevice_9249b3eb0bcc9f33: function() { return handleError(function (arg0, arg1, arg2, arg3) {
            const ret = kdrCasDevice(arg0, getStringFromWasm0(arg1, arg2), arg3);
            return ret;
        }, arguments); },
        __wbg_kdrCasInitialRoom_a195bee0eeeb5c20: function() { return handleError(function (arg0, arg1, arg2, arg3, arg4, arg5, arg6) {
            const ret = kdrCasInitialRoom(getStringFromWasm0(arg0, arg1), arg2, getStringFromWasm0(arg3, arg4), arg5, arg6);
            return ret;
        }, arguments); },
        __wbg_kdrCasRoom_f4e3a9a5d0be4ebb: function() { return handleError(function (arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7) {
            const ret = kdrCasRoom(getStringFromWasm0(arg0, arg1), arg2, getStringFromWasm0(arg3, arg4), arg5, arg6, arg7);
            return ret;
        }, arguments); },
        __wbg_kdrCheckDeviceHost_07d68c60eb927a5a: function() { return handleError(function (arg0) {
            kdrCheckDeviceHost(arg0);
        }, arguments); },
        __wbg_kdrCheckRoomHost_b3f1a43d2ece8171: function() { return handleError(function (arg0) {
            kdrCheckRoomHost(arg0);
        }, arguments); },
        __wbg_kdrCurrent_a5fdf398ceca9530: function() { return handleError(function (arg0, arg1, arg2) {
            const ret = kdrCurrent(arg0, getStringFromWasm0(arg1, arg2));
            return ret;
        }, arguments); },
        __wbg_kdrErase_1fa06885a32ee9fb: function() { return handleError(function (arg0) {
            kdrErase(arg0);
        }, arguments); },
        __wbg_kdrParsePeers_eecc64104792123d: function() { return handleError(function (arg0, arg1) {
            const ret = kdrParsePeers(arg1);
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdrParseRoster_25e9c2ba3454836b: function() { return handleError(function (arg0, arg1) {
            const ret = kdrParseRoster(arg1);
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdrParseUuidList_3cca18a6c6d4f45c: function() { return handleError(function (arg0, arg1, arg2, arg3) {
            const ret = kdrParseUuidList(arg1, arg2 >>> 0, arg3 >>> 0);
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdrPublicBytes_93da714a410d83e2: function() { return handleError(function (arg0) {
            const ret = kdrPublicBytes(arg0);
            return ret;
        }, arguments); },
        __wbg_kdrUuid_171eb2ebd9a9b61e: function() { return handleError(function (arg0, arg1) {
            const ret = kdrUuid(arg1);
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdrVerifyAck_6ed0e138bedcec56: function() { return handleError(function (arg0, arg1, arg2) {
            kdrVerifyAck(arg0, getStringFromWasm0(arg1, arg2));
        }, arguments); },
        __wbg_kdwAttemptInfo_97d94b033be90377: function() { return handleError(function (arg0, arg1, arg2) {
            const ret = kdwAttemptInfo(arg1, arg2);
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdwCapture_530882606adc2bbe: function() { return handleError(function (arg0, arg1, arg2) {
            const ret = kdwCapture(arg0, arg1 >>> 0, arg2 >>> 0);
            return ret;
        }, arguments); },
        __wbg_kdwCasV2_c3b523dd25926140: function() { return handleError(function (arg0, arg1, arg2, arg3, arg4) {
            const ret = kdwCasV2(arg0, getStringFromWasm0(arg1, arg2), arg3, arg4);
            return ret;
        }, arguments); },
        __wbg_kdwCas_202b9b6f2c2309a1: function() { return handleError(function (arg0, arg1, arg2, arg3) {
            const ret = kdwCas(arg0, getStringFromWasm0(arg1, arg2), arg3);
            return ret;
        }, arguments); },
        __wbg_kdwClock_708b85cba520154c: function() { return handleError(function (arg0) {
            const ret = kdwClock();
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdwCurrent_085df3c01cd42a26: function() { return handleError(function (arg0, arg1, arg2) {
            const ret = kdwCurrent(arg0, getStringFromWasm0(arg1, arg2));
            return ret;
        }, arguments); },
        __wbg_kdwErase_4874e35eecad0ad3: function() { return handleError(function (arg0) {
            kdwErase(arg0);
        }, arguments); },
        __wbg_kdwOutcome_76cd8faf0873fa06: function() { return handleError(function (arg0, arg1) {
            const ret = kdwOutcome(arg1);
            const ptr1 = passStringToWasm0(ret, wasm.__wbindgen_malloc, wasm.__wbindgen_realloc);
            const len1 = WASM_VECTOR_LEN;
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 1, len1, true);
            getDataViewMemory0().setInt32((arg0 >>> 0) + 4 * 0, ptr1, true);
        }, arguments); },
        __wbg_kdwPrepareAttempt_829628b7b7426286: function() { return handleError(function (arg0, arg1, arg2, arg3) {
            const ret = kdwPrepareAttempt(arg0, getStringFromWasm0(arg1, arg2), arg3);
            return ret;
        }, arguments); },
        __wbg_kdwPublicBytes_743803aa5d949e39: function() { return handleError(function (arg0) {
            const ret = kdwPublicBytes(arg0);
            return ret;
        }, arguments); },
        __wbg_kdwSendAttempt_bcf0511d44829922: function() { return handleError(function (arg0, arg1, arg2, arg3, arg4) {
            const ret = kdwSendAttempt(arg0, arg1, getStringFromWasm0(arg2, arg3), arg4);
            return ret;
        }, arguments); },
        __wbg_kdwUuid_591b6e011cb2222a: function() { return handleError(function (arg0) {
            const ret = kdwUuid(arg0);
            return ret;
        }, arguments); },
        __wbg_length_186163212ffe79c3: function(arg0) {
            const ret = arg0.length;
            return ret;
        },
        __wbg_new_cd4348290afae586: function() {
            const ret = new Object();
            return ret;
        },
        __wbg_new_from_slice_b8daf545a41c6aa0: function(arg0, arg1) {
            const ret = new Uint8Array(getArrayU8FromWasm0(arg0, arg1));
            return ret;
        },
        __wbg_new_typed_e09da9dae6ee5935: function(arg0, arg1) {
            try {
                var state0 = {a: arg0, b: arg1};
                var cb0 = (arg0, arg1) => {
                    const a = state0.a;
                    state0.a = 0;
                    try {
                        return wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined_______true_(a, state0.b, arg0, arg1);
                    } finally {
                        state0.a = a;
                    }
                };
                const ret = new Promise(cb0);
                return ret;
            } finally {
                state0.a = 0;
            }
        },
        __wbg_now_463ac581d2fc7ea3: function() {
            const ret = Date.now();
            return ret;
        },
        __wbg_prototypesetcall_13162965d1fe7aa3: function(arg0, arg1, arg2) {
            Uint8Array.prototype.set.call(getArrayU8FromWasm0(arg0, arg1), arg2);
        },
        __wbg_queueMicrotask_1e8503a8a690f0a3: function(arg0) {
            const ret = arg0.queueMicrotask;
            return ret;
        },
        __wbg_queueMicrotask_4a1a4d8dd332373b: function(arg0) {
            queueMicrotask(arg0);
        },
        __wbg_resolve_dbf78ab4942478b0: function(arg0) {
            const ret = Promise.resolve(arg0);
            return ret;
        },
        __wbg_set_2793479888329cb6: function() { return handleError(function (arg0, arg1, arg2) {
            const ret = Reflect.set(arg0, arg1, arg2);
            return ret;
        }, arguments); },
        __wbg_static_accessor_GLOBAL_THIS_003ee833af9699fc: function() {
            const ret = typeof globalThis === 'undefined' ? undefined : globalThis;
            return isLikeNone(ret) ? 0 : addToExternrefTable0(ret);
        },
        __wbg_static_accessor_GLOBAL_e4293fb22cbe77da: function() {
            const ret = typeof global === 'undefined' ? undefined : global;
            return isLikeNone(ret) ? 0 : addToExternrefTable0(ret);
        },
        __wbg_static_accessor_SELF_53bb20457401453d: function() {
            const ret = typeof self === 'undefined' ? undefined : self;
            return isLikeNone(ret) ? 0 : addToExternrefTable0(ret);
        },
        __wbg_static_accessor_WINDOW_b5e0810bfecb7feb: function() {
            const ret = typeof window === 'undefined' ? undefined : window;
            return isLikeNone(ret) ? 0 : addToExternrefTable0(ret);
        },
        __wbg_then_656f253a5dd7d8ea: function(arg0, arg1, arg2) {
            const ret = arg0.then(arg1, arg2);
            return ret;
        },
        __wbg_then_e3f7f2d365708be8: function(arg0, arg1) {
            const ret = arg0.then(arg1);
            return ret;
        },
        __wbindgen_generic_0000000000000001: function(arg0, arg1) {
            // Cast intrinsic for `Closure(Closure { owned: true, function: Function { arguments: [Externref], shim_idx: 690, ret: Result(Unit), inner_ret: Some(Result(Unit)) }, mutable: true }) -> Externref`.
            const ret = makeMutClosure(arg0, arg1, wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___wasm_bindgen_236d1d1e5881a767___JsValue__core_d941ad8722425d2e___result__Result_____wasm_bindgen_236d1d1e5881a767___JsError___true_);
            return ret;
        },
        __wbindgen_generic_0000000000000002: function(arg0) {
            // Cast intrinsic for `F64 -> Externref`.
            const ret = arg0;
            return ret;
        },
        __wbindgen_generic_0000000000000003: function(arg0, arg1) {
            // Cast intrinsic for `Ref(String) -> Externref`.
            const ret = getStringFromWasm0(arg0, arg1);
            return ret;
        },
        __wbindgen_init_externref_table: function() {
            const table = wasm.__wbindgen_externrefs;
            table.set(0, undefined);
            table.set(1024, undefined);
            table.set(1025, null);
            table.set(1026, true);
            table.set(1027, false);
        },
    };
    return {
        __proto__: null,
        "./kodera_rs_bg.js": import0,
    };
}

function wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___wasm_bindgen_236d1d1e5881a767___JsValue__core_d941ad8722425d2e___result__Result_____wasm_bindgen_236d1d1e5881a767___JsError___true_(arg0, arg1, arg2) {
    const ret = wasm.wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___wasm_bindgen_236d1d1e5881a767___JsValue__core_d941ad8722425d2e___result__Result_____wasm_bindgen_236d1d1e5881a767___JsError___true_(arg0, arg1, arg2);
    if (ret[1]) {
        throw takeFromExternrefTable0(ret[0]);
    }
}

function wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined_______true_(arg0, arg1, arg2, arg3) {
    wasm.wasm_bindgen_236d1d1e5881a767___convert__closures_____invoke___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined___js_sys_1615a6b042125773___Function_fn_wasm_bindgen_236d1d1e5881a767___JsValue_____wasm_bindgen_236d1d1e5881a767___sys__Undefined_______true_(arg0, arg1, arg2, arg3);
}

const BrowserConfidentialDeviceFinalization = (typeof FinalizationRegistry === 'undefined')
    ? { register: () => {}, unregister: () => {} }
    : new FinalizationRegistry(ptr => wasm.__wbg_browserconfidentialdevice_free(ptr, 1));
const BrowserConfidentialRoomFinalization = (typeof FinalizationRegistry === 'undefined')
    ? { register: () => {}, unregister: () => {} }
    : new FinalizationRegistry(ptr => wasm.__wbg_browserconfidentialroom_free(ptr, 1));
const BrowserMlsDeviceFinalization = (typeof FinalizationRegistry === 'undefined')
    ? { register: () => {}, unregister: () => {} }
    : new FinalizationRegistry(ptr => wasm.__wbg_browsermlsdevice_free(ptr, 1));
const BrowserMlsHttpDeviceFinalization = (typeof FinalizationRegistry === 'undefined')
    ? { register: () => {}, unregister: () => {} }
    : new FinalizationRegistry(ptr => wasm.__wbg_browsermlshttpdevice_free(ptr, 1));

function addToExternrefTable0(obj) {
    const idx = wasm.__externref_table_alloc();
    wasm.__wbindgen_externrefs.set(idx, obj);
    return idx;
}

const CLOSURE_DTORS = (typeof FinalizationRegistry === 'undefined')
    ? { register: () => {}, unregister: () => {} }
    : new FinalizationRegistry(state => wasm.__wbindgen_destroy_closure(state.a, state.b));

function getArrayU8FromWasm0(ptr, len) {
    ptr = ptr >>> 0;
    return getUint8ArrayMemory0().subarray(ptr / 1, ptr / 1 + len);
}

let cachedDataViewMemory0 = null;
function getDataViewMemory0() {
    if (cachedDataViewMemory0 === null || cachedDataViewMemory0.buffer.detached === true || (cachedDataViewMemory0.buffer.detached === undefined && cachedDataViewMemory0.buffer !== wasm.memory.buffer)) {
        cachedDataViewMemory0 = new DataView(wasm.memory.buffer);
    }
    return cachedDataViewMemory0;
}

function getStringFromWasm0(ptr, len) {
    ptr = ptr >>> 0;
    return decodeText(getUint8ArrayMemory0().subarray(ptr, ptr + len));
}

let cachedUint8ArrayMemory0 = null;
function getUint8ArrayMemory0() {
    if (cachedUint8ArrayMemory0 === null || cachedUint8ArrayMemory0.byteLength === 0) {
        cachedUint8ArrayMemory0 = new Uint8Array(wasm.memory.buffer);
    }
    return cachedUint8ArrayMemory0;
}

function handleError(f, args) {
    try {
        return f.apply(this, args);
    } catch (e) {
        const idx = addToExternrefTable0(e);
        wasm.__wbindgen_exn_store(idx);
    }
}

function isLikeNone(x) {
    return x === undefined || x === null;
}

function makeMutClosure(arg0, arg1, f) {
    const state = { a: arg0, b: arg1, cnt: 1 };
    const real = (...args) => {

        // First up with a closure we increment the internal reference
        // count. This ensures that the Rust closure environment won't
        // be deallocated while we're invoking it.
        state.cnt++;
        const a = state.a;
        state.a = 0;
        try {
            return f(a, state.b, ...args);
        } finally {
            state.a = a;
            real._wbg_cb_unref();
        }
    };
    real._wbg_cb_unref = () => {
        if (--state.cnt === 0) {
            wasm.__wbindgen_destroy_closure(state.a, state.b);
            state.a = 0;
            CLOSURE_DTORS.unregister(state);
        }
    };
    CLOSURE_DTORS.register(real, state, state);
    return real;
}

function passStringToWasm0(arg, malloc, realloc) {
    if (realloc === undefined) {
        const buf = cachedTextEncoder.encode(arg);
        const ptr = malloc(buf.length, 1) >>> 0;
        getUint8ArrayMemory0().subarray(ptr, ptr + buf.length).set(buf);
        WASM_VECTOR_LEN = buf.length;
        return ptr;
    }

    let len = arg.length;
    let ptr = malloc(len, 1) >>> 0;

    const mem = getUint8ArrayMemory0();

    let offset = 0;

    for (; offset < len; offset++) {
        const code = arg.charCodeAt(offset);
        if (code > 0x7F) break;
        mem[ptr + offset] = code;
    }
    if (offset !== len) {
        if (offset !== 0) {
            arg = arg.slice(offset);
        }
        ptr = realloc(ptr, len, len = offset + arg.length * 3, 1) >>> 0;
        const view = getUint8ArrayMemory0().subarray(ptr + offset, ptr + len);
        const ret = cachedTextEncoder.encodeInto(arg, view);

        offset += ret.written;
        ptr = realloc(ptr, len, offset, 1) >>> 0;
    }

    WASM_VECTOR_LEN = offset;
    return ptr;
}

function takeFromExternrefTable0(idx) {
    const value = wasm.__wbindgen_externrefs.get(idx);
    wasm.__externref_table_dealloc(idx);
    return value;
}

let cachedTextDecoder = new TextDecoder('utf-8', { ignoreBOM: true });
cachedTextDecoder.decode();
const MAX_SAFARI_DECODE_BYTES = 2146435072;
let numBytesDecoded = 0;
function decodeText(bytes) {
    numBytesDecoded += bytes.length;
    if (numBytesDecoded >= MAX_SAFARI_DECODE_BYTES) {
        cachedTextDecoder = new TextDecoder('utf-8', { ignoreBOM: true });
        cachedTextDecoder.decode();
        numBytesDecoded = bytes.length;
    }
    return cachedTextDecoder.decode(bytes);
}

const cachedTextEncoder = new TextEncoder();

if (!('encodeInto' in cachedTextEncoder)) {
    cachedTextEncoder.encodeInto = function (arg, view) {
        const buf = cachedTextEncoder.encode(arg);
        view.set(buf);
        return {
            read: arg.length,
            written: buf.length
        };
    };
}

let WASM_VECTOR_LEN = 0;

let wasmModule, wasmInstance, wasm;
function __wbg_finalize_init(instance, module) {
    wasmInstance = instance;
    wasm = instance.exports;
    wasmModule = module;
    cachedDataViewMemory0 = null;
    cachedUint8ArrayMemory0 = null;
    wasm.__wbindgen_start();
    return wasm;
}

async function __wbg_load(module, imports) {
    if (typeof Response === 'function' && module instanceof Response) {
        if (!module.ok) {
            throw new Error(`failed to fetch Wasm: ${module.status} ${module.statusText} fetching '${module.url}'`);
        }

        if (typeof WebAssembly.instantiateStreaming === 'function') {
            try {
                return await WebAssembly.instantiateStreaming(module, imports);
            } catch (e) {
                const validResponse = expectedResponseType(module.type);

                if (validResponse && module.headers.get('Content-Type') !== 'application/wasm') {
                    console.warn("`WebAssembly.instantiateStreaming` failed because your server does not serve Wasm with `application/wasm` MIME type. Falling back to `WebAssembly.instantiate` which is slower. Original error:\n", e);

                } else { throw e; }
            }
        }

        const bytes = await module.arrayBuffer();
        return await WebAssembly.instantiate(bytes, imports);
    } else {
        const instance = await WebAssembly.instantiate(module, imports);

        if (instance instanceof WebAssembly.Instance) {
            return { instance, module };
        } else {
            return instance;
        }
    }

    function expectedResponseType(type) {
        switch (type) {
            case 'basic': case 'cors': case 'default': return true;
        }
        return false;
    }
}

function initSync(module) {
    if (wasm !== undefined) return wasm;


    if (module !== undefined) {
        if (Object.getPrototypeOf(module) === Object.prototype) {
            ({module} = module)
        } else {
            console.warn('using deprecated parameters for `initSync()`; pass a single object instead')
        }
    }

    const imports = __wbg_get_imports();
    if (!(module instanceof WebAssembly.Module)) {
        module = new WebAssembly.Module(module);
    }
    const instance = new WebAssembly.Instance(module, imports);
    return __wbg_finalize_init(instance, module);
}

let __wbg_init_promise;
async function __wbg_init(module_or_path) {
    if (wasm !== undefined) return wasm;
    if (__wbg_init_promise === undefined) {
        __wbg_init_promise = __wbg_init_once(module_or_path);
        __wbg_init_promise.catch(() => { __wbg_init_promise = undefined; });
    }
    return __wbg_init_promise;
}

async function __wbg_init_once(module_or_path) {

    if (module_or_path !== undefined) {
        if (Object.getPrototypeOf(module_or_path) === Object.prototype) {
            ({module_or_path} = module_or_path)
        } else {
            console.warn('using deprecated parameters for the initialization function; pass a single object instead')
        }
    }

    if (module_or_path === undefined) {
        module_or_path = new URL('kodera_rs_bg.wasm', import.meta.url);
    }
    const imports = __wbg_get_imports();

    if (typeof module_or_path === 'string' || (typeof Request === 'function' && module_or_path instanceof Request) || (typeof URL === 'function' && module_or_path instanceof URL)) {
        module_or_path = fetch(module_or_path);
    }

    const { instance, module } = await __wbg_load(await module_or_path, imports);

    return __wbg_finalize_init(instance, module);
}

export { initSync, __wbg_init as default };

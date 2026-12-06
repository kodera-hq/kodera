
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

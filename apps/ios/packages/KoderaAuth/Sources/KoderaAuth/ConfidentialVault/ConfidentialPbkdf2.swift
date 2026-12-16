import Foundation
import CommonCrypto
import Darwin

public enum ConfidentialPbkdf2: Sendable {
    /// Call only with KDF parameters validated by the authoritative backup-header inspector.
    /// This primitive neither parses backup headers nor authorises identity transfer/admission.
    public static func derive(passphrase: String, salt: Data, iterations: Int,
                              derivedKeyLength: Int = 32) throws -> ConfidentialSecretBytes {
        guard (600_000...2_000_000).contains(iterations), (16...64).contains(salt.count),
              derivedKeyLength == 32, !passphrase.isEmpty, passphrase.utf8.count <= 4096 else {
            throw ConfidentialVaultError.invalidInput
        }
        var password = Array(passphrase.utf8)
        defer {
            password.withUnsafeMutableBytes { raw in
                if let base = raw.baseAddress { _ = memset_s(base, raw.count, 0, raw.count) }
            }
        }
        return try ConfidentialSecretBytes(initializing: { output in
            let status = try password.withUnsafeBufferPointer { passBuf in
                try passBuf.withMemoryRebound(to: Int8.self) { pass in
                    try salt.withUnsafeBytes { saltBytes in
                        let result = output.bindMemory(to: UInt8.self)
                        guard let passPtr = pass.baseAddress,
                              let saltPtr = saltBytes.bindMemory(to: UInt8.self).baseAddress,
                              let outPtr = result.baseAddress else { throw ConfidentialVaultError.invalidInput }
                        return CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), passPtr, pass.count,
                            saltPtr, saltBytes.count, CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA512),
                            UInt32(iterations), outPtr, 32)
                    }
                }
            }
            guard status == kCCSuccess else { throw ConfidentialVaultError.hostCipherUnavailable }
        })
    }
}

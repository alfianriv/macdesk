import CryptoKit
import Foundation

/// Pre-shared-key channel: AES-256-GCM, fresh keys per connection.
///
/// Handshake (raw bytes): client sends 32 random bytes, agent replies 32 random bytes.
/// Keys = HKDF-SHA256(ikm: secret, salt: clientNonce || serverNonce, info: "macdesk v1 c2s" / "s2c").
/// Frames: [u32 BE length][ciphertext || 16-byte tag]; nonce = 4 zero bytes || u64 BE counter,
/// implicit and strictly sequential per direction (TCP keeps order), so replays/reorders fail to open.
/// The secret never crosses the wire; a peer without it can't produce a frame the other side accepts.
final class SecureChannel {
    private let sendKey: SymmetricKey
    private let recvKey: SymmetricKey
    private var sendCounter: UInt64 = 0
    private var recvCounter: UInt64 = 0

    init(secret: Data, clientNonce: Data, serverNonce: Data, isServer: Bool) {
        let salt = clientNonce + serverNonce
        func key(_ info: String) -> SymmetricKey {
            HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret), salt: salt,
                                   info: Data(info.utf8), outputByteCount: 32)
        }
        let c2s = key("macdesk v1 c2s"), s2c = key("macdesk v1 s2c")
        sendKey = isServer ? s2c : c2s
        recvKey = isServer ? c2s : s2c
    }

    /// Not thread-safe: callers serialize seal+send so counters match wire order.
    func seal(_ plain: Data) throws -> Data {
        let box = try AES.GCM.seal(plain, using: sendKey, nonce: Self.nonce(sendCounter))
        sendCounter += 1
        return box.ciphertext + box.tag
    }

    func open(_ frame: Data) throws -> Data {
        guard frame.count >= 16 else { throw CryptoKitError.authenticationFailure }
        let box = try AES.GCM.SealedBox(nonce: Self.nonce(recvCounter), ciphertext: frame.dropLast(16), tag: frame.suffix(16))
        let plain = try AES.GCM.open(box, using: recvKey)
        recvCounter += 1
        return plain
    }

    private static func nonce(_ counter: UInt64) -> AES.GCM.Nonce {
        var bytes = Data(count: 4)
        withUnsafeBytes(of: counter.bigEndian) { bytes.append(contentsOf: $0) }
        return try! AES.GCM.Nonce(data: bytes)
    }
}

/// 32-byte secret in ~/.macdesk/secret (base64url). MACDESK_TOKEN overrides.
func loadSecret() -> Data {
    if let env = ProcessInfo.processInfo.environment["MACDESK_TOKEN"], let d = Data(base64url: env), d.count >= 32 { return d }
    let dir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".macdesk")
    let file = dir.appendingPathComponent("secret")
    if let s = try? String(contentsOf: file).trimmingCharacters(in: .whitespacesAndNewlines), let d = Data(base64url: s), d.count >= 32 {
        return d
    }
    var bytes = [UInt8](repeating: 0, count: 32)
    precondition(SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess)
    let secret = Data(bytes)
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    try? secret.base64url.write(to: file, atomically: true, encoding: .utf8)
    try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path)
    return secret
}

func randomBytes(_ n: Int) -> Data {
    var bytes = [UInt8](repeating: 0, count: n)
    precondition(SecRandomCopyBytes(kSecRandomDefault, n, &bytes) == errSecSuccess)
    return Data(bytes)
}

/// Public id for discovery: first 8 bytes of SHA-256(secret), hex. Reveals nothing about the secret.
func hostId(_ secret: Data) -> String {
    SHA256.hash(data: secret).prefix(8).map { String(format: "%02x", $0) }.joined()
}

extension Data {
    var base64url: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    init?(base64url s: String) {
        var b = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        b += String(repeating: "=", count: (4 - b.count % 4) % 4)
        self.init(base64Encoded: b)
    }
}
